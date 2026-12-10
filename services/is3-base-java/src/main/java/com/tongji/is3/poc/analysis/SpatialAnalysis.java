package com.tongji.is3.poc.analysis;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.adapter.DataServiceAdapter.Asset;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.AssetRef;
import com.tongji.is3.poc.generated.model.RunRequest;
import com.tongji.is3.poc.generated.model.SetupIssue;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Component
public class SpatialAnalysis {
    static final String SERVICE = "SPATIAL-REGION-STATS";
    static final String SERVICE_VERSION = "1";
    private static final long MIB = 1024L * 1024;
    private static final Set<String> LINKABLE_KINDS = Set.of("facility", "zone", "entrance", "component", "area");
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final DataServiceAdapter assets;
    private final RestClient client;
    private final String url;
    private final String token;

    public SpatialAnalysis(JdbcTemplate jdbc, ObjectMapper json, DataServiceAdapter assets,
            @Value("${IS3_SPATIAL_WORKER_URL:}") String url, @Value("${IS3_SPATIAL_WORKER_TOKEN:}") String token) {
        this.jdbc = jdbc;
        this.json = json;
        this.assets = assets;
        this.url = url;
        this.token = token;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2000);
        factory.setReadTimeout(14000);
        this.client = RestClient.builder().requestFactory(factory).build();
    }

    record ObjectLink(String objectId, List<String> featureIds) {}
    record Depth(AssetRef asset, OffsetDateTime sampledAt) {}
    record Region(String objectId, AssetRef model, AssetRef boundary, AssetRef footprints, String featureIdField,
                  AssetRef terrain, String verticalDatum, Depth depth, List<ObjectLink> objects) {}
    record Inputs(Region region, Asset boundary, Asset footprints, Asset terrain, Asset depth) {}
    record WorkerRequest(String objectId, String featureIdField, List<ObjectLink> objects, boolean validateOnly) {}

    public List<SetupIssue> validate(SessionIdentity identity, JsonNode proposed, JsonNode effective) {
        var definitions = proposed.path("spatialRegions");
        if (definitions.isMissingNode()) return List.of();
        if (!definitions.isArray() || definitions.size() > 12)
            return List.of(new SetupIssue("spatialRegions", "每个工程最多可登记 12 个计算区域"));
        var issues = new ArrayList<SetupIssue>();
        var regionIds = new HashSet<String>();
        for (int i = 0; i < definitions.size(); i++) {
            var entry = definitions.get(i);
            try {
                var region = decode(entry);
                if (!regionIds.add(region.objectId())) throw invalid("计算区域重复");
                var input = inputs(identity, region);
                if (!contains(effective.path("spatialRegions"), entry)) calculate(input, true);
            } catch (PlatformException error) {
                if (error.status().value() == 503) throw error;
                issues.add(new SetupIssue("spatialRegions[" + i + "]", error.getMessage()));
            }
        }
        return issues;
    }

    private static boolean contains(JsonNode array, JsonNode value) {
        for (var item : array) if (item.equals(value)) return true;
        return false;
    }

    Inputs prepare(SessionIdentity identity, JsonNode configuration, String version, RunRequest run) {
        if (!run.snapshotId().equals(version))
            throw new PlatformException(409, "VERSION_CONFLICT", "工程配置已更新。请重新读取区域和输入版本。");
        for (var entry : configuration.path("spatialRegions")) {
            if (!entry.path("objectId").asText().equals(run.objectId())) continue;
            var region = decode(entry);
            if (!new LinkedHashSet<>(run.inputs()).equals(references(region)))
                throw invalid("计算输入与已发布的区域关联不一致");
            return inputs(identity, region);
        }
        throw invalid("请先发布此区域的空间关联");
    }

    private static Set<AssetRef> references(Region region) {
        var files = new LinkedHashSet<>(List.of(region.model(), region.boundary(), region.footprints(), region.terrain()));
        if (region.depth() != null) files.add(region.depth().asset());
        return files;
    }

    private Region decode(JsonNode entry) {
        Region region;
        try {
            region = json.readerFor(Region.class).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).readValue(entry);
        } catch (java.io.IOException | IllegalArgumentException error) {
            throw invalid("区域模型绑定格式无效");
        }
        if (region == null || !identifier(region.objectId()) || !valid(region.model()) || !valid(region.boundary())
            || !valid(region.footprints()) || !valid(region.terrain()) || !identifier(region.featureIdField())
            || !identifier(region.verticalDatum()) || region.objects() == null || region.objects().size() > 128
            || region.depth() != null && (!valid(region.depth().asset()) || region.depth().sampledAt() == null))
            throw invalid("请完整填写目标区域、数据版本、要素编号字段和高程基准");
        var linked = new HashSet<String>();
        for (var row : region.objects()) {
            if (row == null || !identifier(row.objectId()) || region.objectId().equals(row.objectId())
                || !linked.add(row.objectId()) || row.featureIds() == null || row.featureIds().isEmpty()
                || row.featureIds().size() > 64 || row.featureIds().stream().anyMatch(id -> !identifier(id))
                || new HashSet<>(row.featureIds()).size() != row.featureIds().size())
                throw invalid("建筑要素需要关联到不同的有效对象，每个对象最多 64 个要素");
        }
        return region;
    }

    private Inputs inputs(SessionIdentity identity, Region region) {
        identity.requireObject(identity.projectId(), region.objectId());
        var descendants = jdbc.query("""
            WITH RECURSIVE scope(object_id) AS (
              SELECT object_id FROM facility WHERE project_id=? AND object_id=? AND kind='area'
              UNION
              SELECT r.child_id FROM object_relation r JOIN scope s ON s.object_id=r.parent_id
               WHERE r.project_id=? AND r.valid_from::timestamptz<=statement_timestamp()
               AND (r.valid_to IS NULL OR r.valid_to::timestamptz>statement_timestamp())
            )
            SELECT f.object_id, f.kind FROM facility f JOIN scope s ON s.object_id=f.object_id WHERE f.project_id=?
            """, rs -> {
                var map = new java.util.HashMap<String, String>();
                while (rs.next()) map.put(rs.getString(1), rs.getString(2));
                return map;
            }, identity.projectId(), region.objectId(), identity.projectId(), identity.projectId());
        if (!descendants.containsKey(region.objectId())) throw invalid("请选择本工程登记的区域对象");
        for (var link : region.objects()) {
            identity.requireObject(identity.projectId(), link.objectId());
            if (!descendants.containsKey(link.objectId()) || !LINKABLE_KINDS.contains(descendants.get(link.objectId())))
                throw invalid("工程对象 " + link.objectId() + " 不在该区域台账下");
        }
        var model = assets.catalogAsset(identity, region.model().assetId(), region.model().version());
        String name = java.util.Objects.toString(model.fileName(), "").toLowerCase(Locale.ROOT);
        if (!Set.of("model/gltf-binary", "model/gltf+json", "model/fbx", "application/vnd.autodesk.fbx").contains(model.mediaType())
            && !name.endsWith(".glb") && !name.endsWith(".gltf") && !name.endsWith(".fbx"))
            throw invalid("请选择已登记的三维模型版本");
        return new Inputs(region, asset(identity, region.boundary(), false), asset(identity, region.footprints(), false),
            asset(identity, region.terrain(), true), region.depth() == null ? null : asset(identity, region.depth().asset(), true));
    }

    private Asset asset(SessionIdentity identity, AssetRef ref, boolean raster) {
        var entry = assets.requireAsset(identity, ref.assetId(), ref.version());
        var types = raster ? Set.of("image/tiff", "image/geotiff", "application/geotiff")
            : Set.of("application/geo+json", "application/json");
        if (!types.contains(entry.mediaType()) || entry.bytes() <= 0 || entry.bytes() > (raster ? 16 : 4) * MIB)
            throw invalid("输入 " + ref.assetId() + " 的格式或大小不适合区域计算");
        return entry;
    }

    JsonNode calculate(Inputs input, boolean validateOnly) {
        if (url.isBlank() || token.isBlank())
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "区域空间计算服务尚未配置");
        var request = new WorkerRequest(input.region().objectId(), input.region().featureIdField(), input.region().objects(), validateOnly);
        try (var boundary = assets.verify(input.boundary()); var footprints = assets.verify(input.footprints());
             var terrain = assets.verify(input.terrain()); var depth = input.depth() == null ? null : assets.verify(input.depth())) {
            var content = new LinkedMultiValueMap<String, Object>();
            content.add("spec", json.writeValueAsString(request));
            content.add("boundary", new FileSystemResource(boundary.path()));
            content.add("footprints", new FileSystemResource(footprints.path()));
            content.add("terrain", new FileSystemResource(terrain.path()));
            if (depth != null) content.add("depth", new FileSystemResource(depth.path()));
            var result = client.post().uri(url).headers(h -> h.setBearerAuth(token)).contentType(MediaType.MULTIPART_FORM_DATA)
                .body(content).retrieve().body(JsonNode.class);
            if (result == null || !identifier(result.path("crs").asText()) || !result.path("objects").isArray())
                throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "空间计算回执格式无效");
            return result;
        } catch (RestClientResponseException error) {
            if (error.getStatusCode().value() == 422 || error.getStatusCode().value() == 413)
                throw invalid(workerIssue(error));
            throw unavailable();
        } catch (RestClientException error) {
            throw unavailable();
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Cannot encode spatial inputs", error);
        }
    }

    private String workerIssue(RestClientResponseException error) {
        try {
            var detail = json.readTree(error.getResponseBodyAsString()).path("detail");
            if (detail.isTextual() && detail.asText().length() <= 240) return detail.asText();
        } catch (JsonProcessingException ignored) {
            // The worker may return a generic HTTP error without a JSON body.
        }
        return "区域计算的边界、要素或栅格数据无效";
    }

    void persist(String project, RunRequest run, Inputs inputs, JsonNode result, List<com.tongji.is3.poc.generated.model.FileMeta> files) {
        var region = inputs.region();
        Map<String, List<String>> features = new java.util.LinkedHashMap<>();
        features.put(region.objectId(), List.of());
        for (var link : region.objects()) features.put(link.objectId(), link.featureIds());
        var ids = new HashSet<String>();
        var computedAt = OffsetDateTime.now(ZoneOffset.UTC);
        for (var row : result.path("objects")) {
            String object = row.path("objectId").asText();
            if (!features.containsKey(object) || !ids.add(object) || !row.path("areaM2").isNumber()
                || row.path("areaM2").asDouble() <= 0 || !coverage(row.path("ground"))
                || region.depth() != null && !coverage(row.path("depth")))
                throw new IllegalStateException("Invalid spatial worker object receipt");
            var payload = json.createObjectNode().put("runId", run.runId()).put("configurationVersion", run.snapshotId())
                .put("regionId", region.objectId()).put("objectId", object).put("computedAt", computedAt.toString())
                .put("crs", result.path("crs").asText()).put("verticalDatum", region.verticalDatum());
            payload.set("model", json.valueToTree(region.model()));
            payload.set("featureIds", json.valueToTree(features.get(object)));
            payload.set("inputs", json.valueToTree(files));
            payload.set("areaM2", row.path("areaM2"));
            payload.set("ground", row.path("ground"));
            if (region.depth() != null) {
                var depth = row.path("depth").deepCopy();
                if (depth instanceof com.fasterxml.jackson.databind.node.ObjectNode node)
                    node.put("sampledAt", region.depth().sampledAt().toString());
                payload.set("depth", depth);
            }
            jdbc.update("""
                INSERT INTO spatial_run_result (project_id,run_id,object_id,computed_at,payload) VALUES (?,?,?,?,?::jsonb)
                """, project, run.runId(), object, computedAt, payload.toString());
        }
        if (!ids.equals(features.keySet())) throw new IllegalStateException("Incomplete spatial worker receipt");
    }

    JsonNode result(SessionIdentity identity, String object, String runId) {
        identity.requireObject(identity.projectId(), object);
        String filter = runId == null ? "" : " AND run_id=?";
        List<JsonNode> rows = jdbc.query("""
            SELECT payload FROM spatial_run_result WHERE project_id=? AND object_id=?
            """ + filter + " ORDER BY computed_at DESC,run_id DESC LIMIT 1", (rs, index) -> {
                try { return json.readTree(rs.getString(1)); }
                catch (JsonProcessingException error) { throw new IllegalStateException("Cannot read spatial result", error); }
            }, runId == null ? new Object[]{identity.projectId(), object} : new Object[]{identity.projectId(), object, runId});
        return rows.stream().findFirst().orElseThrow(() -> new PlatformException(404, "NOT_FOUND", "当前对象暂无空间成果"));
    }

    private static boolean coverage(JsonNode value) {
        var fraction = value.path("coverage");
        return fraction.isNumber() && fraction.asDouble() >= 0 && fraction.asDouble() <= 1;
    }

    private static boolean valid(AssetRef reference) {
        return reference != null && identifier(reference.assetId()) && identifier(reference.version());
    }

    private static boolean identifier(String value) {
        return value != null && !value.isBlank() && value.length() <= 128 && value.codePoints().noneMatch(Character::isISOControl);
    }

    private static PlatformException invalid(String message) {
        return new PlatformException(422, "INVALID_SPATIAL_INPUT", message, List.of("spatialRegions"));
    }

    private static PlatformException unavailable() {
        return new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "区域空间计算服务暂不可用");
    }
}
