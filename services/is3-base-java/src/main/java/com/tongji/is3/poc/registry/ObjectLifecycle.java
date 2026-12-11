package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.MetaDictionary;
import com.tongji.is3.poc.generated.model.ObjectRow;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
class ObjectLifecycle {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._~-]{0,127}");
    private final JdbcTemplate jdbc;
    private final RegistryService registry;
    private final ObjectMapper json;
    private final Clock clock;
    private final AuditEventStore audit;

    ObjectLifecycle(JdbcTemplate jdbc, RegistryService registry, ObjectMapper json, Clock clock, AuditEventStore audit) {
        this.jdbc = jdbc;
        this.registry = registry;
        this.json = json;
        this.clock = clock;
        this.audit = audit;
    }

    @Transactional
    public Result create(SessionIdentity identity, JsonNode input) {
        String project = identity.projectId();
        registry.lockProject(project);
        String kind = kind(input.path("kind").textValue());
        String id = input.path("objectId").textValue();
        if (id == null) id = kind.toUpperCase(Locale.ROOT) + "-" + UUID.randomUUID().toString().substring(0, 12);
        if (!ID.matcher(id).matches()) throw invalid("objectId");
        identity.requireObject(project, id);
        String name = name(input);
        String description = description(input);
        JsonNode metadata = metadata(input);
        String parent = parent(input);
        try {
            jdbc.update("""
                INSERT INTO facility(project_id,object_id,kind,label,description,metadata_json)
                VALUES (?,?,?,?,?,CAST(? AS jsonb))
                """, project, id, kind, name, description, metadata.toString());
        } catch (DuplicateKeyException duplicate) {
            throw new PlatformException(409, "OBJECT_ID_CONFLICT", "工程中已存在同编号对象");
        }
        if (parent != null) move(identity, id, parent);
        if (input.has("attributes")) saveAttributes(project, id, input.get("attributes"));
        record(identity, id, "createRegistryObject");
        return new Result(id, parent, kind, name, description, metadata, null);
    }

    @Transactional
    public Result update(SessionIdentity identity, String id, JsonNode input) {
        String project = identity.projectId();
        registry.lockProject(project);
        var object = read(identity, id);
        if (object.archivedAt() != null) throw archivedParent(false);
        String kind = input.hasNonNull("kind") ? kind(input.get("kind").textValue()) : object.kind();
        String name = name(input);
        String description = input.has("description") ? description(input) : object.description();
        JsonNode metadata = input.has("metadataJson") ? metadata(input) : object.metadataJson();
        String parent = input.has("parentId") ? parent(input) : object.parentId();
        if (!Objects.equals(parent, object.parentId())) move(identity, id, parent);
        jdbc.update("""
            UPDATE facility SET kind=?,label=?,description=?,metadata_json=CAST(? AS jsonb)
            WHERE project_id=? AND object_id=?
            """, kind, name, description, metadata.toString(), project, id);
        if (input.has("attributes")) saveAttributes(project, id, input.get("attributes"));
        record(identity, id, "updateRegistryObject");
        return new Result(id, parent, kind, name, description, metadata, null);
    }

    @Transactional
    public void archive(SessionIdentity identity, String id, boolean dryRun) {
        String project = identity.projectId();
        registry.lockProject(project);
        var object = read(identity, id);
        if (object.archivedAt() != null) return;
        List<Reference> references = jdbc.query("""
            WITH target(project_id,object_id) AS (VALUES (?::text,?::text))
            SELECT 'child' AS type,f.object_id AS ref,f.label FROM object_relation r
                JOIN target t ON (r.project_id,r.parent_id)=(t.project_id,t.object_id)
                JOIN facility f ON (f.project_id,f.object_id)=(r.project_id,r.child_id)
                WHERE (r.valid_to IS NULL OR r.valid_to::timestamptz>now()) AND f.archived_at IS NULL
            UNION
            SELECT 'channelBinding',b.device_id || '/' || b.channel,b.device_id || ' · ' || b.channel
                FROM channel_binding b JOIN target t ON (b.project_id,b.point_id)=(t.project_id,t.object_id)
                WHERE b.valid_to IS NULL OR b.valid_to::timestamptz>now()
            UNION
            SELECT 'deviceChannel',c.channel_id::text,c.device_id || ' · ' || r.wire_code
                FROM iot_channel_revision r JOIN iot_device_channel c USING(project_id,channel_id)
                JOIN target t ON (r.project_id,r.point_id)=(t.project_id,t.object_id)
                WHERE c.retired_at IS NULL AND r.state IN ('draft','enabled')
            UNION
            SELECT 'businessRun',r.run_id,r.run_id FROM business_run r
                JOIN target t ON (r.project_id,r.object_id)=(t.project_id,t.object_id)
            UNION
            SELECT 'analysisTask',a.task_id::text,a.operator_id FROM analysis_task a
                JOIN target t ON (a.project_id,a.object_id)=(t.project_id,t.object_id)
            UNION
            SELECT 'publication',p.publication_id,p.publication_id FROM publication p JOIN event_record e USING(project_id,event_id)
                JOIN target t ON (e.project_id,e.object_id)=(t.project_id,t.object_id)
            UNION
            SELECT 'businessData',d.dataset_id,d.label FROM business_dataset d JOIN business_data_row r USING(project_id,dataset_id)
                JOIN target t ON (r.project_id,r.object_id)=(t.project_id,t.object_id) WHERE r.deleted_at IS NULL
            UNION
            SELECT 'scene',c.config_id || '/' || c.version,c.config_id FROM config_version c JOIN target t USING(project_id)
                WHERE c.kind='scene' AND c.state='published'
                AND (c.config_json::jsonb->>'objectId'=t.object_id
                    OR jsonb_exists(c.config_json::jsonb->'scopeObjectIds',t.object_id))
            ORDER BY type,ref
            """, (rs, row) -> new Reference(rs.getString(1), rs.getString(2), rs.getString(3)), project, id);
        if (!references.isEmpty()) {
            throw new PlatformException(409, "REFERENCED_OBJECT", "对象仍被引用，无法停用",
                List.of(), Map.of("references", references));
        }
        if (!dryRun) {
            jdbc.update("UPDATE facility SET archived_at=now(),archived_by=? WHERE project_id=? AND object_id=?",
                identity.principal(), project, id);
            record(identity, id, "archiveRegistryObject");
        }
    }

    @Transactional
    public Result restore(SessionIdentity identity, String id) {
        String project = identity.projectId();
        registry.lockProject(project);
        var object = read(identity, id);
        if (object.archivedAt() != null) {
            if (object.parentId() != null && read(identity, object.parentId()).archivedAt() != null) {
                throw archivedParent(true);
            }
            jdbc.update("UPDATE facility SET archived_at=NULL,archived_by=NULL WHERE project_id=? AND object_id=?", project, id);
            record(identity, id, "restoreRegistryObject");
        }
        return read(identity, id);
    }

    @Transactional(readOnly = true)
    public Optional<AttributeSet> attributes(SessionIdentity identity, String objectId) {
        read(identity, objectId);
        return jdbc.query("""
            SELECT dict_code,dict_version,values_json::text FROM object_dictionary_attributes
            WHERE project_id=? AND object_id=?
            """, (row, index) -> new AttributeSet(row.getString(1), row.getString(2), attributeValues(row.getString(3))),
            identity.projectId(), objectId).stream().findFirst();
    }

    private void saveAttributes(String project, String objectId, JsonNode input) {
        if (input.isNull()) {
            jdbc.update("DELETE FROM object_dictionary_attributes WHERE project_id=? AND object_id=?", project, objectId);
            return;
        }
        if (!input.isObject()) throw invalid("attributes");
        String code = input.path("dictCode").textValue();
        String version = input.path("dictVersion").textValue();
        if (code == null || code.isBlank() || version == null || version.isBlank()) throw invalid("attributes");
        var dictionary = registry.requirePublishedDictionary(project, code, version);
        if (dictionary.kind() != MetaDictionary.KindEnum.GENERAL) throw invalid("attributes.dictCode");
        JsonNode values = input.get("values");
        DictionaryValues.requireValid(dictionary, values);
        jdbc.update("""
            INSERT INTO object_dictionary_attributes(project_id,object_id,dict_code,dict_version,values_json)
            VALUES (?,?,?,?,?::jsonb) ON CONFLICT (project_id,object_id) DO UPDATE
            SET dict_code=excluded.dict_code, dict_version=excluded.dict_version, values_json=excluded.values_json
            """, project, objectId, code, version, values.toString());
    }

    private JsonNode attributeValues(String stored) {
        try {
            return json.readTree(stored);
        } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
            throw new IllegalStateException("已登记的对象属性无法读取", malformed);
        }
    }

    private void move(SessionIdentity identity, String id, String parent) {
        if (id.equals(parent)) throw cycle();
        if (parent != null && read(identity, parent).archivedAt() != null) throw archivedParent(true);
        var catalog = registry.catalog(identity.projectId());
        List<RegistryImportPlanner.Relation> revised;
        try {
            revised = new RegistryImportPlanner().changeParent(catalog, id, parent,
                clock.instant().truncatedTo(ChronoUnit.MICROS));
        } catch (PlatformException conflict) {
            throw cycle();
        }
        registry.persistChangedRelations(identity.projectId(), catalog.relations(), revised);
    }

    private Result read(SessionIdentity identity, String id) {
        String project = identity.projectId();
        identity.requireObject(project, id);
        String parent = registry.catalog(project).parentsAt(clock.instant()).get(id);
        return jdbc.query("""
            SELECT kind,label,description,metadata_json,archived_at FROM facility WHERE project_id=? AND object_id=?
            """, (rs, row) -> {
                try {
                    return new Result(id, parent, rs.getString(1), rs.getString(2), rs.getString(3),
                        json.readTree(rs.getString(4)), rs.getObject(5, OffsetDateTime.class));
                } catch (com.fasterxml.jackson.core.JsonProcessingException bad) {
                    throw new IllegalStateException("对象属性格式无效", bad);
                }
            }, project, id).stream().findFirst()
            .orElseThrow(() -> new PlatformException(404, "OBJECT_NOT_FOUND", "工程对象不存在"));
    }

    private void record(SessionIdentity identity, String id, String action) {
        audit.append(identity.projectId(), id, identity.principal(), action, json.createObjectNode());
    }

    private static String kind(String value) {
        if (value == null) throw invalid("kind");
        String kind = RegistryObjectKind.canonical(value);
        if ("zone".equals(kind)) return kind;
        try {
            return ObjectRow.KindEnum.fromValue(kind).getValue();
        } catch (IllegalArgumentException unknown) {
            throw invalid("kind");
        }
    }

    private static String name(JsonNode input) {
        String value = input.path("name").textValue();
        if (value == null || value.isBlank() || value.strip().length() > 160) throw invalid("name");
        return value.strip();
    }

    private static String description(JsonNode input) {
        if (!input.hasNonNull("description")) return null;
        String value = input.get("description").textValue();
        if (value == null || value.length() > 4000) throw invalid("description");
        return value.strip();
    }

    private static String parent(JsonNode input) {
        if (!input.hasNonNull("parentId")) return null;
        String value = input.get("parentId").textValue();
        if (value == null || !ID.matcher(value).matches()) throw invalid("parentId");
        return value;
    }

    private JsonNode metadata(JsonNode input) {
        if (!input.hasNonNull("metadataJson")) return json.createObjectNode();
        JsonNode data = input.get("metadataJson");
        if (!data.isObject()) throw invalid("metadataJson");
        return data;
    }

    private static PlatformException invalid(String field) {
        return new PlatformException(400, "INVALID_OBJECT", "请检查工程对象字段", List.of(field));
    }

    private static PlatformException cycle() {
        return new PlatformException(400, "CYCLE_DETECTED", "上级对象不能是自身或其下属对象");
    }

    private static PlatformException archivedParent(boolean parent) {
        return new PlatformException(409, parent ? "PARENT_ARCHIVED" : "OBJECT_ARCHIVED",
            parent ? "请先恢复上级对象" : "请先恢复该对象");
    }

    record Result(String objectId, String parentId, String kind, String name, String description,
                  JsonNode metadataJson, OffsetDateTime archivedAt) {}
    record Reference(String type, String id, String label) {}
    record AttributeSet(String dictCode, String dictVersion, JsonNode values) {}
}
