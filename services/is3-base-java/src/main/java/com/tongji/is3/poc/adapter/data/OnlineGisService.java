package com.tongji.is3.poc.adapter.data;

import com.tongji.is3.poc.common.HeightGrid;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.CatalogAsset;
import com.tongji.is3.poc.generated.model.OnlineGisDemCandidate;
import com.tongji.is3.poc.generated.model.OnlineGisDemSummary;
import com.tongji.is3.poc.generated.model.OnlineGisFetchRequest;
import com.tongji.is3.poc.generated.model.OnlineGisFetchResponse;
import com.tongji.is3.poc.generated.model.OnlineGisImagerySummary;
import com.tongji.is3.poc.generated.model.OnlineGisSearchRequest;
import com.tongji.is3.poc.generated.model.OnlineGisSearchResponse;
import com.tongji.is3.poc.generated.model.OnlineGisSentinelCandidate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Service
public class OnlineGisService {
    private final DataServiceAdapter assets;
    private final IntegrationConfigService integrations;
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final AuditEventStore audit;
    private final RestClient client;
    private final String workerUrl;
    private final String workerToken;

    public OnlineGisService(
        DataServiceAdapter assets,
        IntegrationConfigService integrations,
        JdbcClient jdbc,
        ObjectMapper json,
        AuditEventStore audit,
        @Value("${IS3_SPATIAL_WORKER_URL:}") String workerUrl,
        @Value("${IS3_SPATIAL_WORKER_TOKEN:}") String workerToken
    ) {
        this.assets = assets;
        this.integrations = integrations;
        this.jdbc = jdbc;
        this.json = json;
        this.audit = audit;
        this.workerUrl = workerUrl;
        this.workerToken = workerToken;

        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5000);
        factory.setReadTimeout(60000);
        this.client = RestClient.builder().requestFactory(factory).build();
    }

    public OnlineGisSearchResponse search(SessionIdentity identity, OnlineGisSearchRequest request) {
        requireAdminAndWorker(identity);
        ObjectNode body = json.createObjectNode();
        ArrayNode bboxArr = body.putArray("bbox");
        for (BigDecimal v : request.bbox()) {
            bboxArr.add(v.doubleValue());
        }
        if (request.startDate() != null && !request.startDate().isBlank()) {
            body.put("startDate", request.startDate().strip());
        }
        if (request.endDate() != null && !request.endDate().isBlank()) {
            body.put("endDate", request.endDate().strip());
        }
        if (request.maxCloudCover() != null) {
            body.put("maxCloudCover", request.maxCloudCover().doubleValue());
        }
        if (request.limit() != null) {
            body.put("limit", request.limit());
        }
        var cdse = integrations.resolveCdseCredentials();
        if (cdse.isConfigured()) {
            body.put("cdseClientId", cdse.clientId());
            body.put("cdseClientSecret", cdse.clientSecret());
        }

        JsonNode out = postWorker("/internal/v1/online-gis/search", body);
        JsonNode demNode = out.path("demCandidate");
        OnlineGisDemCandidate demCandidate = new OnlineGisDemCandidate(
            demNode.path("product").asText("Copernicus DEM GLO-30 (COG)"),
            demNode.path("tileName").asText(""),
            demNode.path("sourceUrl").asText(""),
            demNode.path("resolutionM").asInt(30),
            demNode.path("verticalDatum").asText("EGM2008"),
            demNode.path("note").asText(""),
            tileNames(demNode)
        );

        List<OnlineGisSentinelCandidate> candidates = new ArrayList<>();
        if (out.path("sentinel2Candidates").isArray()) {
            for (JsonNode item : out.path("sentinel2Candidates")) {
                candidates.add(new OnlineGisSentinelCandidate(
                    item.path("id").asText(""),
                    item.path("datetime").isTextual() ? item.path("datetime").asText() : null,
                    item.hasNonNull("cloudCover") ? BigDecimal.valueOf(item.path("cloudCover").asDouble()) : null,
                    item.path("platform").isTextual() ? item.path("platform").asText() : null,
                    item.path("resolutionM").asInt(10)
                ));
            }
        }
        String warning = out.path("warning").isTextual() ? out.path("warning").asText() : null;
        return new OnlineGisSearchResponse(toDecimals(out.path("bbox")), demCandidate, candidates, warning);
    }

    public OnlineGisFetchResponse fetch(SessionIdentity identity, OnlineGisFetchRequest request) {
        requireAdminAndWorker(identity);
        boolean doDem = request.fetchDem() == null || Boolean.TRUE.equals(request.fetchDem());
        boolean doS2 = request.fetchSentinel2() == null || Boolean.TRUE.equals(request.fetchSentinel2());
        if (!doDem && !doS2) {
            throw new PlatformException(422, "INVALID_ONLINE_GIS_REQUEST", "请至少选择获取地形（DEM）或卫星影像（Sentinel-2）之一");
        }

        String batchId = "OGIS-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
        String bboxJson = toJsonArray(request.bbox());
        List<String> warnings = new ArrayList<>();
        CatalogAsset demAsset = null;
        OnlineGisDemSummary demSummary = null;
        CatalogAsset imageryAsset = null;
        OnlineGisImagerySummary imagerySummary = null;

        if (doDem) {
            String jobId = batchId + "-DEM";
            String demAssetId = firstNonBlank(request.demAssetId(), "COPERNICUS-DEM");
            String demVersion = firstNonBlank(request.demVersion(), "1");
            insertJob(jobId, identity, "copernicus-dem", "dem", bboxJson, json.valueToTree(request).toString());
            try {
                ObjectNode body = json.createObjectNode();
                ArrayNode bboxArr = body.putArray("bbox");
                for (BigDecimal v : request.bbox()) bboxArr.add(v.doubleValue());
                body.put("verticalDatum", firstNonBlank(request.verticalDatum(), "EGM2008"));
                if (request.geoidOffsetM() != null) {
                    body.put("geoidOffsetM", request.geoidOffsetM().doubleValue());
                }
                JsonNode workerOut = postWorker("/internal/v1/online-gis/fetch-dem", body);

                HeightGrid.centimetres(workerOut);
                String credit = "Copernicus DEM GLO-30 (ESA / AWS Open Data)";
                ObjectNode derivedDoc = (ObjectNode) workerOut.deepCopy();
                derivedDoc.put("projectId", identity.projectId());
                derivedDoc.put("credit", credit);
                byte[] payload = derivedDoc.toString().getBytes(StandardCharsets.UTF_8);

                demAsset = assets.uploadBytes(identity, demAssetId, demVersion, payload,
                    "application/json", "project", demAssetId.toLowerCase(Locale.ROOT) + "-copernicus-dem.json");

                demSummary = new OnlineGisDemSummary(
                    workerOut.path("sourceProduct").asText("Copernicus DEM GLO-30"),
                    workerOut.path("verticalDatum").asText("EGM2008"),
                    BigDecimal.valueOf(workerOut.path("geoidOffsetM").asDouble()),
                    workerOut.path("geoidSource").asText("estimated-egm2008"),
                    toDecimals(workerOut.path("nativeRangeM")),
                    toDecimals(workerOut.path("ellipsoidRangeM")),
                    workerOut.path("columns").asInt(),
                    workerOut.path("rows").asInt(),
                    credit, tileNames(workerOut), workerOut.path("heightEncoding").asText("int16-le-cm")
                );
                finishJob(jobId, "succeeded", demAssetId, demVersion, null);
            } catch (RuntimeException err) {
                finishJob(jobId, "failed", null, null, err.getMessage());
                throw err;
            }
        }

        if (doS2) {
            String jobId = batchId + "-S2";
            String imgAssetId = firstNonBlank(request.imageryAssetId(), "SENTINEL2-RGB");
            String imgVersion = firstNonBlank(request.imageryVersion(), "1");
            insertJob(jobId, identity, "cdse-sentinel2", "sentinel2", bboxJson, json.valueToTree(request).toString());
            try {
                var cdse = integrations.resolveCdseCredentials();
                if (!cdse.isConfigured()) {
                    throw new PlatformException(422, "INTEGRATION_UNCONFIGURED", "尚未配置或启用 Copernicus CDSE OAuth 凭据，请先在系统管理中配置");
                }
                ObjectNode body = json.createObjectNode();
                ArrayNode bboxArr = body.putArray("bbox");
                for (BigDecimal v : request.bbox()) bboxArr.add(v.doubleValue());
                if (request.startDate() != null && !request.startDate().isBlank()) {
                    body.put("startDate", request.startDate().strip());
                }
                if (request.endDate() != null && !request.endDate().isBlank()) {
                    body.put("endDate", request.endDate().strip());
                }
                if (request.maxCloudCover() != null) {
                    body.put("maxCloudCover", request.maxCloudCover().doubleValue());
                }
                if (request.width() != null) body.put("width", request.width());
                if (request.height() != null) body.put("height", request.height());
                body.put("cdseClientId", cdse.clientId());
                body.put("cdseClientSecret", cdse.clientSecret());

                JsonNode workerOut = postWorker("/internal/v1/online-gis/fetch-sentinel2", body);
                String pngB64 = workerOut.path("pngBase64").asText("");
                if (pngB64.isEmpty()) {
                    throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "Sentinel-2 未返回有效 PNG 影像数据");
                }
                byte[] pngBytes = Base64.getDecoder().decode(pngB64);
                String credit = "Contains modified Copernicus Sentinel data (ESA CDSE)";
                imageryAsset = assets.uploadBytes(identity, imgAssetId, imgVersion, pngBytes,
                    "image/png", "project", imgAssetId.toLowerCase(Locale.ROOT) + "-sentinel2.png");

                imagerySummary = new OnlineGisImagerySummary(
                    workerOut.path("sourceProduct").asText("Copernicus Sentinel-2 L2A"),
                    workerOut.path("outputWidth").asInt(),
                    workerOut.path("outputHeight").asInt(),
                    pngBytes.length,
                    credit
                );
                finishJob(jobId, "succeeded", imgAssetId, imgVersion, null);
            } catch (RuntimeException err) {
                finishJob(jobId, "failed", null, null, err.getMessage());
                throw err;
            }
        }

        audit.append(identity.projectId(), batchId, identity.principal(),
            "spatial.fetchOnlineGis", json.createObjectNode()
                .put("fetchDem", doDem)
                .put("fetchSentinel2", doS2)
                .put("demAssetId", demAsset == null ? "" : demAsset.assetId())
                .put("imageryAssetId", imageryAsset == null ? "" : imageryAsset.assetId()));

        return new OnlineGisFetchResponse(batchId, request.bbox(), demAsset, demSummary, imageryAsset, imagerySummary, warnings);
    }

    private void insertJob(String jobId, SessionIdentity identity, String provider, String kind, String bboxJson, String paramsJson) {
        jdbc.sql("""
            INSERT INTO online_gis_job (job_id, project_id, provider, layer_kind, bbox_json, params_json, state, created_by)
            VALUES (:jobId, :projectId, :provider, :kind, CAST(:bbox AS jsonb), CAST(:params AS jsonb), 'running', :createdBy)
            """)
            .param("jobId", jobId)
            .param("projectId", identity.projectId())
            .param("provider", provider)
            .param("kind", kind)
            .param("bbox", bboxJson)
            .param("params", paramsJson)
            .param("createdBy", identity.principal())
            .update();
    }

    private void finishJob(String jobId, String state, String outAssetId, String outVersion, String errMsg) {
        jdbc.sql("""
            UPDATE online_gis_job
            SET state = :state,
                output_asset_id = :outId,
                output_asset_version = :outVer,
                error_message = :err,
                completed_at = now()
            WHERE job_id = :jobId
            """)
            .param("state", state)
            .param("outId", outAssetId)
            .param("outVer", outVersion)
            .param("err", errMsg)
            .param("jobId", jobId)
            .update();
    }

    private JsonNode postWorker(String path, ObjectNode payload) {
        URI parsed = URI.create(workerUrl.strip());
        String endpoint = parsed.getScheme() + "://" + parsed.getAuthority() + path;
        try {
            String raw = client.post()
                .uri(endpoint)
                .header("Authorization", "Bearer " + workerToken)
                .contentType(MediaType.APPLICATION_JSON)
                .body(payload.toString())
                .retrieve()
                .body(String.class);
            return json.readTree(raw);
        } catch (RestClientResponseException error) {
            String detail = extractWorkerDetail(error.getResponseBodyAsString());
            int code = error.getStatusCode().value();
            if (code == 422 || code == 400) {
                throw new PlatformException(422, "INVALID_ONLINE_GIS_REQUEST", detail);
            }
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "在线 GIS 服务调用异常：" + detail);
        } catch (RestClientException | java.io.IOException error) {
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "无法连接空间计算与在线 GIS 服务");
        }
    }

    private void requireAdminAndWorker(SessionIdentity identity) {
        if (!identity.allObjects()) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "在线获取地形与卫星影像需要工程与数据管理员权限");
        }
        if (workerUrl == null || workerUrl.isBlank() || workerToken == null || workerToken.isBlank()) {
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "空间处理与在线 GIS 服务未配置");
        }
    }

    private String extractWorkerDetail(String body) {
        try {
            JsonNode node = json.readTree(body);
            if (node.hasNonNull("detail")) return node.path("detail").asText();
        } catch (Exception ignored) {}
        return body == null || body.isBlank() ? "外部数据源返回异常" : body;
    }

    private String toJsonArray(List<BigDecimal> values) {
        try {
            return json.writeValueAsString(values);
        } catch (Exception e) {
            return "[]";
        }
    }

    private static List<BigDecimal> toDecimals(JsonNode array) {
        if (array == null || !array.isArray()) return List.of();
        List<BigDecimal> out = new ArrayList<>(array.size());
        for (JsonNode n : array) {
            out.add(n.decimalValue());
        }
        return out;
    }

    private static String firstNonBlank(String val, String fallback) {
        return val == null || val.isBlank() ? fallback : val.strip();
    }
    private static List<String> tileNames(JsonNode node) {
        List<String> result = new java.util.ArrayList<>();
        node.path("tileNames").forEach(tile -> result.add(tile.asText()));
        if (result.isEmpty() && node.hasNonNull("tileName")) result.add(node.get("tileName").asText());
        return List.copyOf(result);
    }
}
