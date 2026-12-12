package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.contract.PreviewImportRequest;
import com.tongji.is3.poc.generated.model.CommitImport201Response;
import com.tongji.is3.poc.generated.model.CommitImportRequest;
import com.tongji.is3.poc.generated.model.ListedObject;
import com.tongji.is3.poc.generated.model.MetaDictionary;
import com.tongji.is3.poc.generated.model.MetaDictionaryFieldsInner.DataTypeEnum;
import com.tongji.is3.poc.generated.model.MetaDictionaryFieldsInner.TagEnum;
import com.tongji.is3.poc.generated.model.ObjectRow;
import com.tongji.is3.poc.generated.model.Preview;
import com.tongji.is3.poc.generated.model.PreviewItemsInner;
import com.tongji.is3.poc.generated.model.PreviewItemsInner.StatusEnum;
import com.tongji.is3.poc.generated.model.PublishDictionary201Response;
import com.tongji.is3.poc.generated.model.RegistryTemplate;
import com.tongji.is3.poc.generated.model.RegistryTemplateFieldMap;
import com.tongji.is3.poc.registry.RegistryImportPlanner.Catalog;
import com.tongji.is3.poc.registry.RegistryImportPlanner.ObjectEntry;
import com.tongji.is3.poc.registry.RegistryImportPlanner.Relation;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.tongji.is3.poc.registry.RegistryImportPlanner.invalid;

@Service
public class RegistryService {
    static final DateTimeFormatter UTC_MICROS = new DateTimeFormatterBuilder().appendInstant(6).toFormatter();
    private final RegistryImportPlanner planner = new RegistryImportPlanner();
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    private final AuditEventStore audit;

    public RegistryService(JdbcTemplate jdbc, ObjectMapper json, Clock clock, AuditEventStore audit) {
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public List<ListedObject> listObjects(SessionIdentity identity, String parentId) {
        return listObjects(identity, parentId, false);
    }

    @Transactional(readOnly = true)
    public List<ListedObject> listObjects(SessionIdentity identity, String parentId, boolean includeArchived) {
        String project = identity.projectId();
        if (parentId != null) identity.requireObject(project, parentId);
        Map<String, String> parents = catalog(project).parentsAt(clock.instant());
        return jdbc.query("""
            SELECT object_id,kind,label,description,metadata_json,archived_at
            FROM facility WHERE project_id=? AND (? OR archived_at IS NULL) ORDER BY object_id
            """, (rs, index) -> {
                String id = rs.getString("object_id");
                String parent = parents.get(id);
                try {
                    var metadata = json.readValue(rs.getString("metadata_json"),
                        new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
                    return new ListedObject(id, permitted(identity, parent) ? parent : null,
                        rs.getString("kind"), rs.getString("label"), rs.getString("description"), metadata,
                        rs.getObject("archived_at", OffsetDateTime.class));
                } catch (JsonProcessingException invalid) {
                    throw new IllegalStateException("对象属性格式无效", invalid);
                }
            }, project, includeArchived).stream()
            .filter(object -> permitted(identity, object.objectId()))
            .filter(object -> parentId == null || parentId.equals(parents.get(object.objectId())))
            .toList();
    }

    @Transactional
    public Preview preview(SessionIdentity identity, PreviewImportRequest request) {
        String project = identity.projectId();
        lockProject(project);
        RegistryTemplate template = request.templateRef() == null ? null : getTemplate(
            identity, request.templateRef().templateId(), request.templateRef().version());
        List<ObjectRow> rows = template == null ? request.rows() : mappedRows(request, template.fieldMap());
        requireRowScope(identity, rows);
        Catalog catalog = activeCatalog(project);
        var evaluation = planner.evaluate(rows, catalog, clock.instant());
        String previewId = "IMP-" + UUID.randomUUID();
        String state = encode(new SavedPreview(identity.principal(), rows, evaluation.items(), template, digest(catalog)));
        jdbc.update("""
            UPDATE import_preview SET state = 'stale'
            WHERE project_id = ? AND state = 'previewed' AND proposed_json::jsonb->>'principal' = ?
            """, project, identity.principal());
        jdbc.update("""
            INSERT INTO import_preview (project_id, preview_id, input_hash, proposed_json, state)
            VALUES (?, ?, ?, ?, 'previewed')
            """, project, previewId, digest(request), state);
        return new Preview(previewId, evaluation.items());
    }

    public void requireCommitScope(SessionIdentity identity, String previewId, List<Integer> rowNumbers) {
        PreviewEntry entry = getPreview(identity.projectId(), previewId);
        if (entry == null) {
            throw notFound("未找到指定预览");
        }
        requireRowScope(identity, entry.payload().rows().stream().filter(row -> rowNumbers.contains(row.rowNo())).toList());
    }

    @Transactional
    public CommitImport201Response commit(SessionIdentity identity, String previewId, CommitImportRequest request) {
        String project = identity.projectId();
        lockProject(project);
        PreviewEntry entry = getPreview(project, previewId);
        if (entry == null) {
            throw notFound("未找到指定预览");
        }
        Catalog catalog = catalog(project);
        SavedPreview preview = entry.payload();
        if (!"previewed".equals(entry.state()) || !preview.catalogHash().equals(digest(catalog))
            || !templateStillPublished(project, preview.template())) {
            throw conflict("预览或关联版本已变更，请重新预览");
        }
        var approved = new HashSet<>(request.approvedRows());
        if (approved.isEmpty() || approved.size() != request.approvedRows().size()) {
            throw invalid("请选择唯一的预览行");
        }
        List<ObjectRow> selected = preview.rows().stream().filter(row -> approved.contains(row.rowNo())).toList();
        boolean rejected = preview.items().stream().filter(item -> approved.contains(item.rowNo()))
            .anyMatch(item -> !committable(item.status()));
        if (selected.size() != approved.size() || rejected) {
            throw invalid("所选行必须为预览中可提交的记录");
        }
        requireRowScope(identity, selected);
        Instant effectiveAt = (request.effectiveAt() == null ? clock.instant() : request.effectiveAt().toInstant())
            .truncatedTo(ChronoUnit.MICROS);
        var evaluation = planner.evaluate(selected, catalog, effectiveAt);
        if (evaluation.items().stream().anyMatch(item -> !committable(item.status()))) {
            throw invalid("所选记录在生效时刻缺少已提交的上级或存在归属冲突");
        }
        List<ObjectRow> ordered = evaluation.orderedRows();
        List<Relation> revised = planner.revisedHistory(catalog, ordered, effectiveAt);
        for (ObjectRow row : ordered) {
            if (jdbc.update("""
                INSERT INTO facility (project_id, object_id, kind, label) VALUES (?, ?, ?, ?)
                ON CONFLICT (project_id, object_id) DO UPDATE SET kind = EXCLUDED.kind, label = EXCLUDED.label
                WHERE facility.archived_at IS NULL
                """, project, row.objectId(), row.kind().getValue(), row.name()) != 1) {
                throw conflict("导入对象已停用，请先恢复对象");
            }
        }
        persistChangedRelations(project, catalog.relations(), revised);
        List<String> objectIds = ordered.stream().map(ObjectRow::objectId).toList();
        String batchId = "REG-" + UUID.randomUUID();
        var decision = json.createObjectNode().put("batchId", batchId).put("approvedBy", identity.principal())
            .put("effectiveAt", UTC_MICROS.format(effectiveAt));
        decision.set("approvedRows", json.valueToTree(request.approvedRows()));
        decision.set("objectIds", json.valueToTree(objectIds));
        jdbc.update("""
            UPDATE import_preview SET state = 'committed', decision_json = ?
            WHERE project_id = ? AND preview_id = ?
            """, decision.toString(), project, previewId);
        audit.append(project, batchId, identity.principal(), "registryCommitted", decision);
        return new CommitImport201Response(batchId, objectIds);
    }

    @Transactional
    public RegistryTemplate saveTemplate(SessionIdentity identity, String templateId, String version,
                                         RegistryTemplate body) {
        if (!templateId.equals(body.templateId()) || !version.equals(body.version())) {
            throw invalid("模板标识和版本必须与请求路径一致");
        }
        RegistryTemplateFieldMap fieldMap = body.fieldMap();
        var columns = new HashSet<>(List.of(fieldMap.objectId(), fieldMap.parentId(), fieldMap.kind(), fieldMap.name()));
        if (columns.size() != 4 || columns.stream().anyMatch(String::isBlank)) {
            throw invalid("模板必须使用四个不同且非空的源列名");
        }
        String project = identity.projectId();
        lockProject(project);
        int inserted = jdbc.update("""
            INSERT INTO config_version (project_id, config_id, version, kind, state, config_json)
            VALUES (?, ?, ?, 'registry_template', 'published', ?)
            ON CONFLICT (project_id, config_id, version) DO NOTHING
            """, project, templateId, version, encode(body));
        if (inserted == 0 && !body.equals(loadTemplate(project, templateId, version))) {
            throw conflict("模板版本已存在，请使用新版本");
        }
        if (inserted == 1) {
            audit.append(project, templateId, identity.principal(), "saveRegistryTemplate",
                json.createObjectNode().put("version", version));
        }
        return body;
    }

    @Transactional(readOnly = true)
    public RegistryTemplate getTemplate(SessionIdentity identity, String templateId, String version) {
        RegistryTemplate value = loadTemplate(identity.projectId(), templateId, version);
        if (value == null) {
            throw notFound("未找到指定字段模板版本");
        }
        return value;
    }

    @Transactional(readOnly = true)
    public List<MetaDictionary> listPublishedDictionaries(SessionIdentity identity) {
        return jdbc.query("""
            SELECT schema_json FROM meta_dict
            WHERE project_id = ? AND state = 'published'
            ORDER BY dict_code, version
            """, (row, index) -> readDictionary(row.getString(1)), identity.projectId());
    }

    MetaDictionary requirePublishedDictionary(String projectId, String code, String version) {
        return jdbc.query("""
            SELECT schema_json FROM meta_dict
            WHERE project_id=? AND dict_code=? AND version=? AND state='published'
            """, (row, index) -> readDictionary(row.getString(1)), projectId, code, version).stream().findFirst()
            .orElseThrow(() -> new PlatformException(404, "DICTIONARY_NOT_FOUND", "当前工程不存在此已发布字典版本"));
    }

    private MetaDictionary readDictionary(String storedSchema) {
        JsonNode schema = decode(storedSchema, JsonNode.class);
        // 早期通用字典的样本字段省略了标签，沿用普通属性语义。
        if ("general".equals(schema.path("kind").asText())) {
            for (JsonNode field : schema.path("fields")) {
                if (field instanceof ObjectNode entry && !entry.hasNonNull("tag")) {
                    entry.put("tag", TagEnum.ATTR.getValue());
                }
            }
        }
        return decode(schema.toString(), MetaDictionary.class);
    }

    @Transactional
    public PublishDictionary201Response publishDictionary(SessionIdentity identity, MetaDictionary body) {
        validateDictionary(body);
        String project = identity.projectId();
        lockProject(project);
        int inserted = jdbc.update("""
            INSERT INTO meta_dict (project_id, dict_code, version, kind, label, schema_json, state)
            VALUES (?, ?, ?, ?, ?, ?, 'published')
            ON CONFLICT (project_id, dict_code, version) DO NOTHING
            """, project, body.dictCode(), body.version(), body.kind().getValue(), body.label(), encode(body));
        if (inserted == 0) {
            throw conflict("字典版本已存在，请使用新版本");
        }
        audit.append(project, body.dictCode(), identity.principal(), "dictionaryPublished",
            json.createObjectNode().put("version", body.version()));
        return new PublishDictionary201Response(body.dictCode(), body.version(),
            PublishDictionary201Response.StateEnum.PUBLISHED);
    }

    private void validateDictionary(MetaDictionary body) {
        Set<String> fields = new HashSet<>();
        if (body.fields().isEmpty() || body.fields().stream().anyMatch(field -> !fields.add(field.code()))) {
            throw invalid("字典字段不能为空且字段代码不能重复");
        }
        if (body.kind() == MetaDictionary.KindEnum.TIMESERIES) {
            var times = body.fields().stream().filter(field -> field.tag() == TagEnum.TS_TIME).toList();
            if (times.size() != 1 || times.getFirst().dataType() != DataTypeEnum.TIMESTAMP
                || body.fields().stream().noneMatch(field -> field.tag() == TagEnum.TS_IDENTITY)
                || body.fields().stream().noneMatch(field -> field.tag() == TagEnum.TS_FIELD)) {
                throw invalid("时序字典需要一个 timestamp 时间字段，以及标识与度量字段");
            }
        }
    }

    void persistChangedRelations(String project, List<Relation> old, List<Relation> revised) {
        var existing = new HashSet<>(old);
        var desired = new HashSet<>(revised);
        for (Relation row : old) {
            if (!desired.contains(row)) {
                jdbc.update("""
                    DELETE FROM object_relation
                    WHERE project_id = ? AND child_id = ? AND valid_from::timestamptz = ?
                    """, project, row.child(), row.start().atOffset(ZoneOffset.UTC));
            }
        }
        for (Relation row : revised) {
            if (!existing.contains(row)) {
                jdbc.update("""
                    INSERT INTO object_relation (project_id, child_id, parent_id, valid_from, valid_to)
                    VALUES (?, ?, ?, ?, ?)
                    """, project, row.child(), row.parent(), UTC_MICROS.format(row.start()),
                    row.end() == null ? null : UTC_MICROS.format(row.end()));
            }
        }
    }

    Catalog catalog(String project) {
        List<ObjectEntry> objects = jdbc.query("""
            SELECT object_id, kind, label FROM facility WHERE project_id = ? ORDER BY object_id
            """, (row, index) -> new ObjectEntry(row.getString(1), row.getString(2), row.getString(3)), project);
        List<Relation> relations = jdbc.query("""
            SELECT child_id, parent_id, valid_from::timestamptz, valid_to::timestamptz
            FROM object_relation WHERE project_id = ? ORDER BY child_id, valid_from::timestamptz
            """, (row, index) -> {
            OffsetDateTime end = row.getObject(4, OffsetDateTime.class);
            return new Relation(row.getString(1), row.getString(2), row.getObject(3, OffsetDateTime.class).toInstant(),
                end == null ? null : end.toInstant());
        }, project);
        return new Catalog(objects, relations);
    }

    private Catalog activeCatalog(String project) {
        Catalog all = catalog(project);
        Set<String> archived = new HashSet<>(jdbc.queryForList("""
            SELECT object_id FROM facility WHERE project_id=? AND archived_at IS NOT NULL
            """, String.class, project));
        return new Catalog(all.objects().stream().filter(object -> !archived.contains(object.id())).toList(),
            all.relations());
    }

    void lockProject(String project) {
        var statuses = jdbc.query("""
            SELECT status FROM project WHERE project_id = ? FOR NO KEY UPDATE
            """, (row, index) -> row.getString(1), project);
        if (statuses.isEmpty()) throw new PlatformException(403, "FORBIDDEN_SCOPE", "项目不在会话授权范围内");
        if (!"active".equals(statuses.getFirst())) {
            throw new PlatformException(409, "PROJECT_ARCHIVED", "工程已归档，请先恢复工程");
        }
    }

    private void requireRowScope(SessionIdentity identity, List<ObjectRow> rows) {
        for (ObjectRow row : rows) {
            identity.requireObject(identity.projectId(), row.objectId());
            identity.requireObject(identity.projectId(), row.parentId());
        }
    }

    private static boolean permitted(SessionIdentity identity, String objectId) {
        return objectId != null && (identity.allObjects() || identity.objectIds().contains(objectId));
    }

    private static boolean committable(StatusEnum status) {
        return status == StatusEnum.READY || status == StatusEnum.UNCHANGED;
    }

    private boolean templateStillPublished(String project, RegistryTemplate template) {
        return template == null || template.equals(loadTemplate(project, template.templateId(), template.version()));
    }

    private RegistryTemplate loadTemplate(String project, String id, String version) {
        return jdbc.query("""
            SELECT config_json FROM config_version WHERE project_id = ? AND config_id = ? AND version = ?
            AND kind = 'registry_template' AND state = 'published'
            """, (row, index) -> decode(row.getString(1), RegistryTemplate.class), project, id, version)
            .stream().findFirst().orElse(null);
    }

    private PreviewEntry getPreview(String project, String id) {
        return jdbc.query("""
            SELECT state, proposed_json FROM import_preview WHERE project_id = ? AND preview_id = ?
            """, (row, index) -> new PreviewEntry(row.getString(1), decode(row.getString(2), SavedPreview.class)),
            project, id).stream().findFirst().orElse(null);
    }

    private List<ObjectRow> mappedRows(PreviewImportRequest request, RegistryTemplateFieldMap map) {
        return request.sourceRows().stream().map(source -> {
            int row = source.rowNo();
            Map<String, String> values = source.values();
            try {
                return new ObjectRow(row, sourceValue(values, map.objectId()), sourceValue(values, map.parentId()),
                    ObjectRow.KindEnum.fromValue(RegistryObjectKind.canonical(sourceValue(values, map.kind()))), sourceValue(values, map.name()));
            } catch (IllegalArgumentException error) {
                throw invalid("第 " + row + " 行缺少模板字段或对象类别无效");
            }
        }).toList();
    }

    private static String sourceValue(Map<String, String> row, String key) {
        String value = row.get(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing " + key);
        }
        return value;
    }

    private String digest(Object value) {
        try {
            byte[] bytes = encode(value).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private String encode(Object data) {
        try {
            return json.writeValueAsString(data);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not encode registry record", e);
        }
    }

    private <T> T decode(String data, Class<T> type) {
        try {
            return json.readValue(data, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not decode stored registry record", e);
        }
    }

    static PlatformException conflict(String message) {
        return new PlatformException(409, "VERSION_CONFLICT", message);
    }

    static PlatformException notFound(String message) {
        return new PlatformException(404, "NOT_FOUND", message);
    }

    private record PreviewEntry(String state, SavedPreview payload) {}
    private record SavedPreview(String principal, List<ObjectRow> rows, List<PreviewItemsInner> items,
                                RegistryTemplate template, String catalogHash) {}
}
