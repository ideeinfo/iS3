package com.tongji.is3.poc.adapter.data;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.AssetRef;
import com.tongji.is3.poc.generated.model.ConvertOsgbAssetRequest;
import com.tongji.is3.poc.generated.model.ConvertOsgbAssetResponse;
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
import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

@Service
public class OsgbConversionService {
    private final DataServiceAdapter assets;
    private final UploadSessionService uploads;
    private final ObjectMapper json;
    private final AuditEventStore audit;
    private final RestClient client;
    private final String workerUrl;
    private final String workerToken;

    public OsgbConversionService(
        DataServiceAdapter assets,
        UploadSessionService uploads,
        ObjectMapper json,
        AuditEventStore audit,
        @Value("${IS3_SPATIAL_WORKER_URL:}") String workerUrl,
        @Value("${IS3_SPATIAL_WORKER_TOKEN:}") String workerToken
    ) {
        this.assets = assets;
        this.uploads = uploads;
        this.json = json;
        this.audit = audit;
        this.workerUrl = workerUrl;
        this.workerToken = workerToken;

        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5000);
        factory.setReadTimeout(120000);
        this.client = RestClient.builder().requestFactory(factory).build();
    }

    public ConvertOsgbAssetResponse convert(
        SessionIdentity identity, String assetId, String version, ConvertOsgbAssetRequest request
    ) {
        if (!identity.allObjects()) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "原生 OSGB 转换需要工程与数据管理员权限");
        }
        if (workerUrl == null || workerUrl.isBlank() || workerToken == null || workerToken.isBlank()) {
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "空间处理与 OSGB 转换服务未配置");
        }
        DataServiceAdapter.Asset source = assets.requireAsset(identity, assetId, version);
        String outId = request.outputAssetId().strip();
        String outVer = request.outputVersion().strip();

        ObjectNode spec = json.createObjectNode();
        if (request.maxTiles() != null) spec.put("maxTiles", request.maxTiles());
        if (request.originLon() != null) spec.put("originLon", request.originLon().doubleValue());
        if (request.originLat() != null) spec.put("originLat", request.originLat().doubleValue());
        if (request.originHeightM() != null) spec.put("originHeightM", request.originHeightM().doubleValue());

        JsonNode workerOut;
        try (var verified = assets.verify(source)) {
            var form = new LinkedMultiValueMap<String, Object>();
            form.add("spec", spec.toString());
            form.add("archive", new FileSystemResource(verified.path()) {
                @Override
                public String getFilename() {
                    return "osgb-source.zip";
                }
            });
            URI parsed = URI.create(workerUrl.strip());
            String endpoint = parsed.getScheme() + "://" + parsed.getAuthority() + "/internal/v1/convert-osgb";
            try {
                String raw = client.post()
                    .uri(endpoint)
                    .header("Authorization", "Bearer " + workerToken)
                    .contentType(MediaType.MULTIPART_FORM_DATA)
                    .body(form)
                    .retrieve()
                    .body(String.class);
                workerOut = json.readTree(raw);
            } catch (RestClientResponseException error) {
                String detail = extractDetail(error.getResponseBodyAsString());
                if (error.getStatusCode().value() == 422 || error.getStatusCode().value() == 413) {
                    throw new PlatformException(422, "INVALID_OSGB_ARCHIVE", detail);
                }
                throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "OSGB 转换服务异常：" + detail);
            } catch (RestClientException | java.io.IOException error) {
                throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "无法连接空间处理与 OSGB 转换服务");
            }
        }

        List<UploadSessionService.GeneratedBundleFile> files = new ArrayList<>();
        for (JsonNode f : workerOut.path("files")) {
            byte[] content = Base64.getDecoder().decode(f.path("contentBase64").asText(""));
            files.add(new UploadSessionService.GeneratedBundleFile(
                f.path("relativePath").asText(),
                f.path("mediaType").asText("application/octet-stream"),
                content
            ));
        }

        var registered = uploads.registerGeneratedTilesetBundle(identity, outId, outVer, source.scope(), files);

        audit.append(identity.projectId(), outId + "@" + outVer, identity.principal(),
            "assets.convertOsgb", json.createObjectNode()
                .put("sourceAssetId", source.id())
                .put("sourceVersion", source.version())
                .put("sourceSrs", workerOut.path("sourceSrs").asText())
                .put("convertedTileCount", workerOut.path("convertedTileCount").asInt())
                .put("elapsedMs", workerOut.path("elapsedMs").asInt())
                .put("peakRssMb", workerOut.path("peakRssMb").asDouble()));

        return new ConvertOsgbAssetResponse(
            new AssetRef(source.id(), source.version()),
            registered.catalogAsset(),
            workerOut.path("converter").asText(),
            workerOut.path("sourceSrs").asText(),
            BigDecimal.valueOf(workerOut.path("originLon").asDouble()),
            BigDecimal.valueOf(workerOut.path("originLat").asDouble()),
            BigDecimal.valueOf(workerOut.path("originHeightM").asDouble()),
            workerOut.path("sourceOsgbCount").asInt(),
            workerOut.path("convertedTileCount").asInt(),
            workerOut.path("totalVertices").asInt(),
            workerOut.path("totalTriangles").asInt(),
            workerOut.path("elapsedMs").asInt(),
            BigDecimal.valueOf(workerOut.path("peakRssMb").asDouble()),
            registered.entryCount(),
            registered.entryFileKey()
        );
    }

    private String extractDetail(String body) {
        try {
            JsonNode node = json.readTree(body);
            if (node.hasNonNull("detail")) return node.path("detail").asText();
        } catch (Exception ignored) {}
        return body == null || body.isBlank() ? "OSGB 压缩包解析失败" : body;
    }
}
