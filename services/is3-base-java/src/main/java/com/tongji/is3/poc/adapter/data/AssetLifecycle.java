package com.tongji.is3.poc.adapter.data;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.CatalogAsset;
import com.tongji.is3.poc.registry.ProjectSetupRegistry;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
class AssetLifecycle {
    private static final Map<String, String> BUILTIN = Map.of("/", "/", "/models", "models", "/gis", "gis", "/tables", "tables");
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final DataServiceAdapter assets;
    private final AuditEventStore audit;
    private final ProjectSetupRegistry setup;

    AssetLifecycle(JdbcTemplate jdbc, ObjectMapper json, DataServiceAdapter assets, AuditEventStore audit,
                   ProjectSetupRegistry setup) {
        this.jdbc = jdbc;
        this.json = json;
        this.assets = assets;
        this.audit = audit;
        this.setup = setup;
    }

    List<Folder> folders(SessionIdentity actor) {
        String project = requireProject(actor);
        return jdbc.query("""
            WITH folders AS (
                SELECT path, name FROM (VALUES ('/','/'),('/models','models'),('/gis','gis'),('/tables','tables')) b(path,name)
                UNION ALL SELECT folder_path,display_name FROM asset_folder WHERE project_id=?
            ), counts AS (
                SELECT folder_path, count(*) AS file_count FROM asset_version
                WHERE deleted_at IS NULL AND project_id=? GROUP BY folder_path
            )
            SELECT path,name,COALESCE(file_count,0) FROM folders LEFT JOIN counts ON path=folder_path ORDER BY path
            """, (rs, index) -> new Folder(rs.getString(1), rs.getString(2), rs.getLong(3)), project, project);
    }

    @Transactional
    public Folder createFolder(SessionIdentity actor, FolderInput input) {
        String project = requireProject(actor);
        String path = normalize(input.folderPath());
        if (BUILTIN.containsKey(path)) throw folderConflict();
        String parent = path.substring(0, path.lastIndexOf('/'));
        requireFolder(project, parent.isEmpty() ? "/" : parent);
        String name = input.displayName() == null || input.displayName().isBlank()
            ? path.substring(path.lastIndexOf('/') + 1) : input.displayName().strip();
        if (!DataServiceAdapter.validFilename(name)) throw invalid("displayName");
        try {
            jdbc.update("INSERT INTO asset_folder(project_id,folder_path,display_name,created_by) VALUES (?,?,?,?)",
                project, path, name, actor.principal());
        } catch (DuplicateKeyException duplicate) {
            throw folderConflict();
        }
        record(actor, path, "createAssetFolder");
        return new Folder(path, name, 0);
    }

    @Transactional
    public CatalogAsset update(SessionIdentity actor, String id, String version, JsonNode input) {
        String project = requireProject(actor);
        lockProject(project);
        if (deleted(project, id, version)) throw new PlatformException(409, "ASSET_DELETED", "请先从回收站恢复文件");
        String name = input.path("filename").textValue();
        if (input.has("filename") && (name == null || !DataServiceAdapter.validFilename(name.strip()))) {
            throw invalid("filename");
        }
        String folder = null;
        if (input.has("folderPath")) {
            folder = normalize(input.path("folderPath").textValue());
            requireFolder(project, folder);
        }
        String tags = null;
        if (input.has("tags")) {
            if (!input.get("tags").isArray() || input.get("tags").size() > 40) throw invalid("tags");
            var values = new ArrayList<String>();
            for (var node : input.get("tags")) {
                String tag = node.textValue();
                if (tag == null || tag.isBlank() || tag.length() > 80 || tag.codePoints().anyMatch(Character::isISOControl)) {
                    throw invalid("tags");
                }
                values.add(tag.strip());
            }
            tags = json.valueToTree(values.stream().distinct().toList()).toString();
        }
        jdbc.update("""
            UPDATE asset_version SET source_filename=COALESCE(?,source_filename),
                folder_path=COALESCE(?,folder_path),tags_json=COALESCE(CAST(? AS jsonb),tags_json)
            WHERE project_id=? AND asset_id=? AND version=?
            """, name == null ? null : name.strip(), folder, tags, project, id, version);
        record(actor, id + "/" + version, "updateAssetMetadata");
        return assets.catalogAsset(actor, id, version);
    }

    @Transactional
    public void delete(SessionIdentity actor, String id, String version, boolean dryRun) {
        String project = requireProject(actor);
        lockProject(project);
        if (deleted(project, id, version)) return;
        assets.requireAsset(actor, id, version);
        var references = new ArrayList<>(references(project, id, version));
        var current = setup.effectiveRevision(project);
        if (current.version() != null && contains(current.document(), id, version)) {
            references.add(new Reference("projectConfiguration", current.version(), "PROJECT-SETUP"));
        }
        if (!references.isEmpty()) {
            throw new PlatformException(409, "ASSET_IN_USE", "此文件版本仍被引用，无法移入回收站",
                List.of(), Map.of("references", references));
        }
        if (!dryRun) {
            jdbc.update("""
                UPDATE asset_version SET deleted_at=now(),deleted_by=? WHERE project_id=? AND asset_id=? AND version=?
                """, actor.principal(), project, id, version);
            record(actor, id + "/" + version, "recycleAssetVersion");
        }
    }

    @Transactional
    public CatalogAsset restore(SessionIdentity actor, String id, String version) {
        String project = requireProject(actor);
        lockProject(project);
        if (deleted(project, id, version)) {
            jdbc.update("""
                UPDATE asset_version SET deleted_at=NULL,deleted_by=NULL WHERE project_id=? AND asset_id=? AND version=?
                """, project, id, version);
            record(actor, id + "/" + version, "restoreAssetVersion");
        }
        return assets.catalogAsset(actor, id, version);
    }

    private List<Reference> references(String project, String id, String version) {
        return jdbc.query("""
            WITH target(project_id,asset_id,version,vars) AS (
                SELECT ?::text,?::text,?::text,jsonb_build_object('id',?::text,'ver',?::text)
            )
            SELECT CASE c.kind WHEN 'scene' THEN 'scene' ELSE 'modelRegistration' END AS type,
                   c.config_id || '/' || c.version AS ref,c.config_id AS label
            FROM config_version c JOIN target t USING(project_id)
            WHERE (c.kind='scene' AND c.state='published'
                OR c.kind='model' AND (c.state='published' OR c.state='draft' AND EXISTS (
                    SELECT 1 FROM model_job j WHERE j.project_id=c.project_id AND 'model:' || j.model_id=c.config_id
                        AND j.version=c.version AND j.state IN ('queued','running')
                ))) AND jsonb_path_exists(c.config_json::jsonb,
                    '$.** ? (@.assetId == $id && @.version == $ver)', t.vars)
            UNION SELECT 'projectConfiguration',h.version,h.asset_id FROM project_setup_head h
                JOIN target t ON (h.project_id,h.asset_id,h.version)=(t.project_id,t.asset_id,t.version)
            UNION SELECT 'runInput',r.run_id,r.run_id FROM run_input r
                JOIN target t ON (r.project_id,r.asset_id,r.asset_ver)=(t.project_id,t.asset_id,t.version)
            UNION SELECT 'runSummary',r.run_id,r.run_id FROM flood_run_summary r
                JOIN target t ON (r.project_id,r.asset_id,r.version)=(t.project_id,t.asset_id,t.version)
            UNION SELECT 'runResult',r.result_id,r.result_id FROM result_frame r
                JOIN target t ON (r.project_id,r.asset_id,r.asset_ver)=(t.project_id,t.asset_id,t.version)
            UNION SELECT 'runResult',r.result_id,r.result_id FROM result_record r JOIN target t USING(project_id)
                WHERE jsonb_path_exists(r.manifest_json::jsonb,'$.** ? (@.assetId == $id && @.version == $ver)',t.vars)
            UNION SELECT 'runResult',r.run_id,r.object_id FROM spatial_run_result r JOIN target t USING(project_id)
                WHERE jsonb_path_exists(r.payload,'$.** ? (@.assetId == $id && @.version == $ver)',t.vars)
            UNION SELECT 'publicationReceipt',r.receipt_id,r.publication_id FROM terminal_receipt r
                JOIN target t ON (r.project_id,r.evidence_id,r.evidence_ver)=(t.project_id,t.asset_id,t.version)
            UNION SELECT 'zoneBoundary',z.object_id,z.object_id FROM facility_zone_profile z
                JOIN target t ON (z.project_id,z.source_asset_id,z.source_asset_version)=(t.project_id,t.asset_id,t.version)
            UNION SELECT 'zoneResultMapping',z.facility_id,z.facility_id FROM facility_zone_result_mapping z
                JOIN target t ON (z.project_id,z.asset_id,z.asset_version)=(t.project_id,t.asset_id,t.version)
            UNION SELECT 'zoneBindings',z.facility_id,z.facility_id FROM iot_facility_zone_binding_set z
                JOIN target t ON (z.project_id,z.asset_id,z.asset_version)=(t.project_id,t.asset_id,t.version)
            UNION SELECT 'analysisInput',a.task_id::text,a.operator_id FROM analysis_task a
                JOIN target t ON (a.project_id,a.input_asset_id,a.input_version)=(t.project_id,t.asset_id,t.version)
            UNION SELECT 'analysisResult',a.task_id::text,a.operator_id FROM analysis_task a
                JOIN target t ON (a.project_id,a.result_asset_id,a.result_version)=(t.project_id,t.asset_id,t.version)
            ORDER BY type,ref
            """, (rs, row) -> new Reference(rs.getString(1), rs.getString(2), rs.getString(3)),
            project, id, version, id, version);
    }

    private static boolean contains(JsonNode document, String id, String version) {
        if (document.isObject() && id.equals(document.path("assetId").asText())
            && version.equals(document.path("version").asText())) return true;
        for (JsonNode child : document) if (child.isContainerNode() && contains(child, id, version)) return true;
        return false;
    }

    private void lockProject(String project) {
        jdbc.queryForObject("SELECT project_id FROM project WHERE project_id=? FOR NO KEY UPDATE", String.class, project);
    }

    private boolean deleted(String project, String id, String version) {
        return jdbc.query("""
            SELECT deleted_at IS NOT NULL FROM asset_version WHERE project_id=? AND asset_id=? AND version=? FOR UPDATE
            """, (rs, i) -> rs.getBoolean(1), project, id, version).stream().findFirst()
            .orElseThrow(() -> new PlatformException(404, "NOT_FOUND", "文件版本不存在"));
    }

    private void requireFolder(String project, String path) {
        if (!BUILTIN.containsKey(path) && !Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM asset_folder WHERE project_id=? AND folder_path=?)
            """, Boolean.class, project, path))) {
            throw new PlatformException(404, "FOLDER_NOT_FOUND", "目标目录不存在");
        }
    }

    static String normalize(String path) {
        if (path == null || !path.startsWith("/") || path.length() > 512 || path.indexOf('\\') >= 0
            || path.codePoints().anyMatch(Character::isISOControl)) throw invalid("folderPath");
        var segments = Arrays.stream(path.split("/")).filter(segment -> !segment.isEmpty()).toList();
        if (segments.stream().anyMatch(segment -> !segment.equals(segment.strip()) || Set.of(".", "..").contains(segment)
            || !DataServiceAdapter.validFilename(segment))) throw invalid("folderPath");
        return "/" + String.join("/", segments);
    }

    private void record(SessionIdentity identity, String ref, String action) {
        audit.append(identity.projectId(), ref, identity.principal(), action, json.createObjectNode());
    }

    private static String requireProject(SessionIdentity identity) {
        if (!identity.allObjects()) throw new PlatformException(403, "FORBIDDEN_SCOPE", "文件管理需要工程级授权");
        return identity.projectId();
    }

    private static PlatformException invalid(String field) {
        return new PlatformException(400, "INVALID_ASSET", "请检查文件或目录字段", List.of(field));
    }

    private static PlatformException folderConflict() {
        return new PlatformException(409, "FOLDER_EXISTS", "同名目录已存在");
    }

    record FolderInput(String folderPath, String displayName) {}
    record Folder(String folderPath, String displayName, long fileCount) {}
    record Reference(String type, String id, String label) {}
}
