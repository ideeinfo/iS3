package com.tongji.is3.poc.twin;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.AssetRef;
import com.tongji.is3.poc.generated.model.ModelJobSummary;
import com.tongji.is3.poc.generated.model.PublishedTwinGroup;
import com.tongji.is3.poc.generated.model.CreateModelJob202Response;
import com.tongji.is3.poc.generated.model.CreateTwinGroup201Response;
import com.tongji.is3.poc.generated.model.ListedObject;
import com.tongji.is3.poc.generated.model.ModelJobRequest;
import com.tongji.is3.poc.generated.model.ModelJobRequestSpatialTransform;
import com.tongji.is3.poc.generated.model.TwinGroupRequest;
import com.tongji.is3.poc.generated.model.TwinGroupRequestSubBindingsInner;
import com.tongji.is3.poc.generated.model.TwinInstanceList;
import com.tongji.is3.poc.generated.model.TwinInstanceListInstancesInner;
import com.tongji.is3.poc.queue.WorkQueueLeaseWorker;
import com.tongji.is3.poc.registry.RegistryService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Service
public class TwinGroupService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final DataServiceAdapter assets;
    private final RegistryService registry;
    private final WorkQueueLeaseWorker work;
    private final AuditEventStore audit;

    public TwinGroupService(JdbcTemplate jdbc, ObjectMapper json, DataServiceAdapter assets,
                            RegistryService registry, WorkQueueLeaseWorker work, AuditEventStore audit) {
        this.jdbc = jdbc;
        this.json = json;
        this.assets = assets;
        this.registry = registry;
        this.work = work;
        this.audit = audit;
    }

    @Transactional
    public CreateModelJob202Response createModelJob(SessionIdentity identity, ModelJobRequest request) {
        requireProjectWide(identity);
        validateTransform(request.spatialTransform());
        boolean suitgp = request.engineMode() == ModelJobRequest.EngineModeEnum.SUITGP;
        if (suitgp && (request.suitgpProjectId() == null || request.suitgpProjectId().isBlank())) {
            throw invalid("需要已获许可的 SUITGP 工程标识");
        }
        if (!suitgp && request.sourceAsset() == null) {
            throw invalid("需要已登记的原始模型资产版本");
        }
        var source = request.sourceAsset() == null ? null : assets.requireAsset(identity,
            request.sourceAsset().assetId(), request.sourceAsset().version());
        boolean published = !suitgp && "gltf".equals(request.sourceFormat().getValue());
        Map<String, String> components = published ? readGltfComponents(source) : Map.of();
        String state = published ? "published" : "queued";
        String project = identity.projectId();
        int inserted = jdbc.update("""
            INSERT INTO model_job (project_id, job_id, model_id, version, layer_role, source_format,
              engine_mode, suitgp_project_id, transform_json, state)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (project_id, job_id) DO NOTHING
            """, project, request.jobId(), request.modelId(), request.version(), request.layerRole().getValue(),
            request.sourceFormat().getValue(), request.engineMode().getValue(), request.suitgpProjectId(),
            encode(request.spatialTransform()), state);
        if (inserted == 0) {
            if (!suitgp && request.sourceFormat() == ModelJobRequest.SourceFormatEnum.FBX && retryFailed(project, request)) {
                audit.append(project, request.jobId(), identity.principal(), "modelConversionRetried",
                    json.createObjectNode().put("version", request.version()));
                return new CreateModelJob202Response(request.jobId(), request.modelId(),
                    CreateModelJob202Response.EngineModeEnum.BUILTIN, CreateModelJob202Response.StateEnum.QUEUED);
            }
            throw conflict("模型处理任务标识已存在");
        }
        int model = jdbc.update("""
            INSERT INTO config_version (project_id, config_id, version, kind, state, config_json)
            VALUES (?, ?, ?, 'model', ?, ?) ON CONFLICT (project_id, config_id, version) DO NOTHING
            """, project, "model:" + request.modelId(), request.version(), published ? "published" : "draft",
            encode(new ModelConfiguration(request, components, source == null ? null : source.sha256(),
                published ? request.sourceAsset() : null, published ? source.sha256() : null,
                published ? "builtin-gltf/1" : null, published || !suitgp && request.sourceFormat() == ModelJobRequest.SourceFormatEnum.FBX
                    ? null : "等待外部转换服务接入")));
        if (model == 0) {
            throw conflict("模型版本已存在，请使用新版本");
        }
        if (!published) {
            var kind = !suitgp && request.sourceFormat() == ModelJobRequest.SourceFormatEnum.FBX ? "model.fbx" : "model.convert";
            work.enqueue(project, request.jobId(), kind, request.modelId(), encode(request));
        }
        audit.append(project, request.jobId(), identity.principal(), "modelJobRegistered",
            json.createObjectNode().put("modelId", request.modelId()).put("state", state));
        return new CreateModelJob202Response(request.jobId(), request.modelId(),
            CreateModelJob202Response.EngineModeEnum.fromValue(request.engineMode().getValue()),
            CreateModelJob202Response.StateEnum.fromValue(state));
    }

    private boolean retryFailed(String project, ModelJobRequest request) {
        int updated = jdbc.update("""
            UPDATE model_job j SET state='queued' FROM work_queue q
            WHERE j.project_id=? AND j.job_id=? AND j.state='failed' AND q.project_id=j.project_id
              AND q.job_id=j.job_id AND q.kind='model.fbx' AND q.payload_json::jsonb=CAST(? AS jsonb)
            """, project, request.jobId(), encode(request));
        if (updated == 0) return false;
        jdbc.update("UPDATE work_queue SET state='queued',attempts=0,available_at=now(),lease_until=NULL WHERE project_id=? AND job_id=?",
            project, request.jobId());
        jdbc.update("UPDATE config_version SET config_json=(config_json::jsonb-'message')::text WHERE project_id=? AND config_id=? AND version=?",
            project, "model:"+request.modelId(), request.version());
        return true;
    }

    @Transactional
    public CreateTwinGroup201Response createTwinGroup(SessionIdentity identity, TwinGroupRequest request) {
        requireProjectWide(identity);
        String project = identity.projectId();
        if (jdbc.query("""
            SELECT 1 FROM meta_dict WHERE project_id = ? AND dict_code = ? AND version = ? AND state = 'published'
            """, (row, index) -> row.getInt(1), project, request.mainDictCode(), request.mainDictVersion()).isEmpty()) {
            throw invalid("孪生组需要已发布的主表字典版本");
        }
        ModelConfiguration model = jdbc.query("""
            SELECT config_json FROM config_version WHERE project_id = ? AND config_id = ?
              AND kind = 'model' AND state = 'published' AND (CAST(? AS text) IS NULL OR version=?)
            ORDER BY publication_seq DESC LIMIT 1
            """, (row, index) -> decode(row.getString(1), ModelConfiguration.class),
            project, "model:" + request.modelId(), request.modelVersion(), request.modelVersion()).stream().findFirst().orElseThrow(
                () -> invalid("孪生组需要已发布的模型版本"));
        AssetRef source = model.request().sourceAsset();
        String sha = source == null || model.sourceSha256() != null ? model.sourceSha256()
            : assets.requireAsset(identity, source.assetId(), source.version()).sha256();
        var twins = new GroupConfiguration(model.request().version(), source, sha, model.components(),
            request.subBindings().stream().map(TwinGroupRequestSubBindingsInner::subType).distinct().toList(),
            model.outputAsset(), model.outputSha256());
        int created = jdbc.update("""
            INSERT INTO twin_group (project_id, group_id, template_code, label, model_id, main_dict_code, main_dict_ver,
              filter_json, sub_bindings_json, state)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'published') ON CONFLICT (project_id, group_id) DO NOTHING
            """, project, request.groupId(), request.templateCode(), request.label(), request.modelId(),
            request.mainDictCode(), request.mainDictVersion(), encode(request.filter()), encode(request.subBindings()));
        if (created == 0) {
            throw conflict("孪生组标识已存在");
        }
        int snapshot = jdbc.update("""
            INSERT INTO config_version (project_id, config_id, version, kind, state, config_json)
            VALUES (?, ?, '1', 'twin_group', 'published', ?)
            ON CONFLICT (project_id, config_id, version) DO NOTHING
            """, project, "twin-group:" + request.groupId(), encode(twins));
        if (snapshot == 0) {
            throw conflict("孪生组快照版本已存在");
        }
        int count = instances(identity, json.valueToTree(request.filter()), twins).size();
        audit.append(project, request.groupId(), identity.principal(), "twinGroupPublished",
            json.createObjectNode().put("instanceCount", count).put("modelVersion", twins.modelVersion()));
        return new CreateTwinGroup201Response(request.groupId(), count, CreateTwinGroup201Response.StateEnum.PUBLISHED);
    }

    public List<ModelJobSummary> listModelJobs(SessionIdentity identity) {
        if (!identity.allObjects()) return List.of();
        return jdbc.query("""
            SELECT j.job_id, j.model_id, j.version, j.source_format, j.state, c.config_json
            FROM model_job j JOIN config_version c ON c.project_id=j.project_id
              AND c.config_id='model:' || j.model_id AND c.version=j.version AND c.kind='model'
            WHERE j.project_id=? ORDER BY c.publication_seq DESC NULLS LAST, j.model_id, j.job_id
            """, (row, index) -> {
                var config = decode(row.getString("config_json"), ModelConfiguration.class);
                var source = config.request().sourceAsset();
                return new ModelJobSummary(row.getString("job_id"), row.getString("model_id"),
                    row.getString("version"), row.getString("source_format"), row.getString("state"),
                    source, config.sourceSha256(), config.outputAsset(), config.outputSha256(),
                    config.converter(), config.message() == null && "queued".equals(row.getString("state"))
                        && (config.request().engineMode() == ModelJobRequest.EngineModeEnum.SUITGP
                        || config.request().sourceFormat() != ModelJobRequest.SourceFormatEnum.FBX)
                        ? "等待外部转换服务接入" : config.message(), config.request());
            }, identity.projectId());
    }

    public List<PublishedTwinGroup> listTwinGroups(SessionIdentity identity) {
        var groups = jdbc.query("""
            SELECT g.group_id,g.model_id,c.config_json FROM twin_group g JOIN config_version c
              ON c.project_id=g.project_id AND c.config_id='twin-group:' || g.group_id
              AND c.kind='twin_group' AND c.version='1' AND c.state='published'
            WHERE g.project_id=? AND g.state='published' ORDER BY g.group_id
            """, (row, index) -> {
                var config = decode(row.getString("config_json"), GroupConfiguration.class);
                return new PublishedTwinGroup(row.getString("group_id"), row.getString("model_id"),
                    config.modelVersion(), config.sourceAsset(), config.sourceSha256());
            }, identity.projectId());
        if (identity.allObjects()) return groups;
        return groups.stream().filter(group -> !listTwinInstances(identity, group.groupId()).instances().isEmpty()).toList();
    }

    @Transactional(readOnly = true)
    public TwinInstanceList listTwinInstances(SessionIdentity identity, String groupId) {
        Group group = jdbc.query("""
            SELECT grp.template_code, grp.filter_json, snapshot.config_json
            FROM twin_group grp
            JOIN config_version snapshot
              ON snapshot.project_id = grp.project_id AND snapshot.config_id = 'twin-group:' || grp.group_id
              AND snapshot.kind = 'twin_group' AND snapshot.state = 'published' AND snapshot.version = '1'
            WHERE grp.project_id = ? AND grp.group_id = ? AND grp.state = 'published'
            """, (row, index) -> new Group(row.getString(1), decode(row.getString(2), JsonNode.class),
            decode(row.getString(3), GroupConfiguration.class)), identity.projectId(), groupId)
            .stream().findFirst().orElseThrow(() -> new PlatformException(404, "NOT_FOUND", "未找到指定孪生组"));
        return new TwinInstanceList(groupId, group.templateCode(), instances(identity, group.filter(), group.config()));
    }

    private List<TwinInstanceListInstancesInner> instances(SessionIdentity identity, JsonNode filter,
                                                          GroupConfiguration config) {
        List<ListedObject> visible = registry.listObjects(identity, null);
        var properties = new HashMap<String, JsonNode>();
        if (filter.fieldNames().hasNext()) {
            var extra = new HashSet<String>();
            filter.fieldNames().forEachRemaining(extra::add);
            extra.removeAll(List.of("objectId", "parentId", "kind", "name", "label"));
            if (!extra.isEmpty()) {
                jdbc.query("""
                    SELECT substring(config_id FROM length('object-attrs:') + 1), config_json FROM config_version
                    WHERE project_id = ? AND kind = 'object_attributes' AND state = 'published' AND version = '1'
                      AND starts_with(config_id, 'object-attrs:')
                    """, (org.springframework.jdbc.core.RowCallbackHandler) row ->
                        properties.put(row.getString(1), decode(row.getString(2), JsonNode.class)), identity.projectId());
            }
        }
        return visible.stream().filter(object -> matches(object, filter, properties.get(object.objectId())))
            .map(object -> new TwinInstanceListInstancesInner(object.objectId(), object.name(),
                config.components().getOrDefault(object.objectId(), object.objectId()), config.subTypes())).toList();
    }

    private static boolean matches(ListedObject object, JsonNode filter, JsonNode attributes) {
        var expected = filter.fields();
        while (expected.hasNext()) {
            var entry = expected.next();
            String actual = switch (entry.getKey()) {
                case "objectId" -> object.objectId();
                case "parentId" -> object.parentId();
                case "kind" -> object.kind();
                case "name", "label" -> object.name();
                default -> attributes == null ? null : attributes.path(entry.getKey()).asText(null);
            };
            if (!Objects.equals(actual, entry.getValue().asText())) {
                return false;
            }
        }
        return true;
    }

    private Map<String, String> readGltfComponents(DataServiceAdapter.Asset asset) {
        try (var verified = assets.verify(asset)) {
            JsonNode document = readGltfDocument(json, verified.path());
            if (document == null || !"2.0".equals(document.path("asset").path("version").asText())) {
                throw invalid("原模型不是有效的 glTF 2.0 文件");
            }
            var mappings = new HashMap<String, String>();
            for (JsonNode node : document.path("nodes")) {
                JsonNode extras = node.path("extras");
                String objectId = extras.path("objectId").asText();
                if (!objectId.isBlank()) {
                    mappings.putIfAbsent(objectId, extras.path("customModelId").asText(objectId));
                }
            }
            return mappings;
        } catch (IOException e) {
            throw invalid("不能读取 glTF 模型结构");
        }
    }

    static JsonNode readGltfDocument(ObjectMapper json, Path path) throws IOException {
        try (var input = new BufferedInputStream(Files.newInputStream(path))) {
            input.mark(20);
            byte[] header = input.readNBytes(20);
            if (header.length < 4 || header[0] != 'g' || header[1] != 'l' || header[2] != 'T' || header[3] != 'F') {
                input.reset();
                return json.readTree(input);
            }
            if (header.length != 20) throw new IOException("GLB 文件头不完整");
            var fields = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
            int chunkSize = fields.getInt(12);
            long bytes = Integer.toUnsignedLong(fields.getInt(8));
            if (fields.getInt(4) != 2 || bytes != Files.size(path) || fields.getInt(16) != 0x4e4f534a
                || chunkSize <= 0 || chunkSize % 4 != 0 || chunkSize > bytes - 20) {
                throw new IOException("GLB 版本或 JSON 块无效");
            }
            byte[] document = input.readNBytes(chunkSize);
            if (document.length != chunkSize) throw new IOException("GLB JSON 块不完整");
            return json.readTree(document);
        }
    }

    private static void validateTransform(ModelJobRequestSpatialTransform transform) {
        List<BigDecimal> origin = transform.originLonLat();
        if (origin.size() != 2 || origin.stream().anyMatch(Objects::isNull)
            || origin.get(0).abs().compareTo(BigDecimal.valueOf(180)) > 0
            || origin.get(1).abs().compareTo(BigDecimal.valueOf(90)) > 0
            || invalidVector(transform.offsetM()) || invalidVector(transform.rotationDeg())) {
            throw invalid("经纬度、偏移与旋转的维度或数值无效");
        }
    }

    private static boolean invalidVector(List<BigDecimal> value) {
        return value != null && (value.size() != 3 || value.stream().anyMatch(Objects::isNull));
    }

    public static void requireProjectWide(SessionIdentity identity) {
        if (!identity.allObjects()) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "模型和孪生组修改需要项目级授权");
        }
    }

    private String encode(Object body) {
        try {
            return json.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not encode twin configuration", e);
        }
    }

    private <T> T decode(String body, Class<T> type) {
        try {
            return json.readValue(body, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not read stored twin configuration", e);
        }
    }

    private static PlatformException invalid(String message) {
        return new PlatformException(422, "INVALID_MODEL_OR_TWIN", message);
    }

    private static PlatformException conflict(String message) {
        return new PlatformException(409, "VERSION_CONFLICT", message);
    }

    record ModelConfiguration(ModelJobRequest request, Map<String, String> components, String sourceSha256,
                              AssetRef outputAsset, String outputSha256, String converter, String message) {}
    private record GroupConfiguration(String modelVersion, AssetRef sourceAsset, String sourceSha256,
                                      Map<String, String> components, List<String> subTypes,
                                      AssetRef outputAsset, String outputSha256) {}
    private record Group(String templateCode, JsonNode filter, GroupConfiguration config) {}
}
