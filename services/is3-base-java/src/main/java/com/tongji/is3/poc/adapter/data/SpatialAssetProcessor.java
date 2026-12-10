package com.tongji.is3.poc.adapter.data;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.AssetRef;
import com.tongji.is3.poc.generated.model.CatalogAsset;
import com.tongji.is3.poc.generated.model.ProcessSpatialAssetRequest;
import com.tongji.is3.poc.generated.model.ProcessSpatialAssetResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

@Service
public class SpatialAssetProcessor {
    private final DataServiceAdapter assets;
    private final ObjectMapper json;
    private final AuditEventStore audit;
    private final RestClient client;
    private final String url;
    private final String token;

    public SpatialAssetProcessor(
        DataServiceAdapter assets,
        ObjectMapper json,
        AuditEventStore audit,
        @Value("${IS3_SPATIAL_WORKER_URL:}") String url,
        @Value("${IS3_SPATIAL_WORKER_TOKEN:}") String token
    ) {
        this.assets = assets;
        this.json = json;
        this.audit = audit;
        this.url = url;
        this.token = token;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3000);
        factory.setReadTimeout(30000);
        this.client = RestClient.builder().requestFactory(factory).build();
    }

    public ProcessSpatialAssetResponse process(
        SessionIdentity identity, String assetId, String version, ProcessSpatialAssetRequest request
    ) {
        if (!identity.allObjects()) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "空间处理需要工程级管理员授权");
        }
        if (url == null || url.isBlank() || token == null || token.isBlank()) {
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "离线空间处理服务未配置");
        }
        DataServiceAdapter.Asset source = assets.requireAsset(identity, assetId, version);
        String outId = request.outputAssetId().strip();
        String outVer = request.outputVersion().strip();
        String credit = request.credit() != null && !request.credit().isBlank()
            ? request.credit().strip()
            : ("自有测绘" + (request.kind() == ProcessSpatialAssetRequest.KindEnum.DEM ? "地形" : "正射影像"));

        try (var verified = assets.verify(source)) {
            if (request.kind() == ProcessSpatialAssetRequest.KindEnum.DEM) {
                return processDem(identity, source, verified, request, outId, outVer, credit);
            }
            return processOrtho(identity, source, verified, request, outId, outVer, credit);
        }
    }

    private ProcessSpatialAssetResponse processDem(
        SessionIdentity identity, DataServiceAdapter.Asset source, DataServiceAdapter.VerifiedAsset verified,
        ProcessSpatialAssetRequest req, String outId, String outVer, String credit
    ) {
        ObjectNode spec = json.createObjectNode();
        spec.put("verticalDatum", req.verticalDatum() != null && !req.verticalDatum().isBlank()
            ? req.verticalDatum().strip() : "EGM2008");
        if (req.geoidOffsetM() != null) {
            spec.put("geoidOffsetM", req.geoidOffsetM().doubleValue());
        }
        if (req.maxGridDim() != null) {
            spec.put("maxGridDim", req.maxGridDim());
        }
        JsonNode workerOut = invokeWorker("/internal/v1/process-dem", "dem", verified, spec);

        ObjectNode derivedDoc = (ObjectNode) workerOut.deepCopy();
        derivedDoc.put("projectId", identity.projectId());
        derivedDoc.put("credit", credit);
        ObjectNode srcRef = derivedDoc.putObject("sourceAsset");
        srcRef.put("assetId", source.id());
        srcRef.put("version", source.version());

        byte[] payload = derivedDoc.toString().getBytes(StandardCharsets.UTF_8);
        CatalogAsset derived = assets.uploadBytes(identity, outId, outVer, payload,
            "application/json", source.scope(), outId.toLowerCase() + "-terrain.json");

        audit.append(identity.projectId(), outId + "@" + outVer, identity.principal(),
            "assets.processSpatialDem", json.createObjectNode()
                .put("sourceAssetId", source.id())
                .put("sourceVersion", source.version())
                .put("verticalDatum", workerOut.path("verticalDatum").asText())
                .put("geoidOffsetM", workerOut.path("geoidOffsetM").asDouble()));

        return new ProcessSpatialAssetResponse(
            ProcessSpatialAssetResponse.KindEnum.DEM,
            new AssetRef(source.id(), source.version()),
            derived,
            workerOut.path("sourceCrs").asText(null),
            workerOut.path("crs").asText("EPSG:4326"),
            toDecimals(workerOut.path("bounds")),
            workerOut.path("verticalDatum").asText(null),
            workerOut.has("geoidOffsetM") ? BigDecimal.valueOf(workerOut.path("geoidOffsetM").asDouble()) : null,
            workerOut.path("geoidSource").asText(null),
            toDecimals(workerOut.path("nativeRangeM")),
            toDecimals(workerOut.path("ellipsoidRangeM")),
            workerOut.path("columns").asInt(),
            workerOut.path("rows").asInt(),
            credit
        );
    }

    private ProcessSpatialAssetResponse processOrtho(
        SessionIdentity identity, DataServiceAdapter.Asset source, DataServiceAdapter.VerifiedAsset verified,
        ProcessSpatialAssetRequest req, String outId, String outVer, String credit
    ) {
        ObjectNode spec = json.createObjectNode();
        if (req.maxDim() != null) {
            spec.put("maxDim", req.maxDim());
        }
        JsonNode workerOut = invokeWorker("/internal/v1/process-ortho", "ortho", verified, spec);
        String pngB64 = workerOut.path("pngBase64").asText("");
        if (pngB64.isEmpty()) {
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "空间处理未返回有效正射影像数据");
        }
        byte[] pngBytes = Base64.getDecoder().decode(pngB64);
        CatalogAsset derived = assets.uploadBytes(identity, outId, outVer, pngBytes,
            "image/png", source.scope(), outId.toLowerCase() + "-ortho.png");

        audit.append(identity.projectId(), outId + "@" + outVer, identity.principal(),
            "assets.processSpatialOrtho", json.createObjectNode()
                .put("sourceAssetId", source.id())
                .put("sourceVersion", source.version())
                .put("outputWidth", workerOut.path("outputWidth").asInt())
                .put("outputHeight", workerOut.path("outputHeight").asInt()));

        return new ProcessSpatialAssetResponse(
            ProcessSpatialAssetResponse.KindEnum.ORTHO,
            new AssetRef(source.id(), source.version()),
            derived,
            workerOut.path("sourceCrs").asText(null),
            workerOut.path("crs").asText("EPSG:4326"),
            toDecimals(workerOut.path("bounds")),
            null, null, null, null, null,
            workerOut.path("outputWidth").asInt(),
            workerOut.path("outputHeight").asInt(),
            credit
        );
    }

    private JsonNode invokeWorker(String path, String partName, DataServiceAdapter.VerifiedAsset verified, ObjectNode spec) {
        var form = new LinkedMultiValueMap<String, Object>();
        form.add("spec", spec.toString());
        form.add(partName, new FileSystemResource(verified.path()) {
            @Override
            public String getFilename() {
                return partName + ".tif";
            }
        });
        java.net.URI parsed = java.net.URI.create(url.strip());
        String base = parsed.getScheme() + "://" + parsed.getAuthority();
        String endpoint = base + path;
        try {
            String raw = client.post()
                .uri(endpoint)
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(form)
                .retrieve()
                .body(String.class);
            return json.readTree(raw);
        } catch (RestClientResponseException error) {
            String detail = extractWorkerDetail(error.getResponseBodyAsString());
            if (error.getStatusCode().value() == 422 || error.getStatusCode().value() == 413) {
                throw new PlatformException(422, "INVALID_SPATIAL_RASTER", detail);
            }
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "空间处理服务异常：" + detail);
        } catch (RestClientException | java.io.IOException error) {
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "无法连接离线空间处理服务");
        }
    }

    private String extractWorkerDetail(String body) {
        try {
            JsonNode node = json.readTree(body);
            if (node.hasNonNull("detail")) return node.path("detail").asText();
        } catch (Exception ignored) {}
        return body == null || body.isBlank() ? "栅格格式或坐标系无效" : body;
    }

    private static List<BigDecimal> toDecimals(JsonNode array) {
        if (array == null || !array.isArray()) return List.of();
        List<BigDecimal> out = new ArrayList<>(array.size());
        for (JsonNode n : array) {
            out.add(n.decimalValue());
        }
        return out;
    }
}
