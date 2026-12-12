package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.analysis.SpatialAnalysis;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.TwinBlueprint;
import com.tongji.is3.poc.generated.model.DutyWorkflow;
import com.tongji.is3.poc.generated.model.SetupChange;
import com.tongji.is3.poc.generated.model.SetupCheck;
import com.tongji.is3.poc.generated.model.SetupDraftRequest;
import com.tongji.is3.poc.generated.model.SetupDraftState;
import com.tongji.is3.poc.generated.model.SetupIssue;
import com.tongji.is3.poc.generated.model.SetupRevision;
import com.tongji.is3.poc.generated.model.RegistryTemplateRef;
import com.tongji.is3.poc.generated.model.SetupState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.ConcurrentLruCache;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Service
public class ProjectSetupRegistry {
    private static final Logger LOG = LoggerFactory.getLogger(ProjectSetupRegistry.class);
    private static final String ASSET = "PROJECT-SETUP";
    private static final Set<String> CONFIGURATION_READ_ROLES = Set.of("project_admin", "viewer", "worker", "operator");
    private final JdbcTemplate jdbc;
    private final DataServiceAdapter assets;
    private final ObjectMapper json;
    private final AuditEventStore audit;
    private final Clock clock;
    private final jakarta.validation.Validator validator;
    private final SpatialAnalysis spatial;
    private final ConcurrentLruCache<DataServiceAdapter.Asset,JsonNode> cache;
    private final ProjectConfigurationRows configurationRows;

    public ProjectSetupRegistry(JdbcTemplate jdbc, DataServiceAdapter assets, ObjectMapper json, AuditEventStore audit, Clock clock,
                                jakarta.validation.Validator validator, SpatialAnalysis spatial) {
        this.jdbc=jdbc; this.assets=assets; this.json=json; this.audit=audit; this.clock=clock; this.validator=validator;
        cache=new ConcurrentLruCache<>(64, this::read);
        this.configurationRows = new ProjectConfigurationRows(jdbc, json);
        this.spatial=spatial;
    }

    static void adoptSeed(JdbcTemplate jdbc, String project) {
        int created = jdbc.update("""
            INSERT INTO project_setup_head (project_id,asset_id,version,generation)
            SELECT project_id,asset_id,version,1 FROM asset_version WHERE project_id=? AND asset_id=? AND version='1'
            ON CONFLICT (project_id) DO NOTHING
            """, project, ASSET);
        if (created==1) jdbc.update("""
            INSERT INTO project_setup_publication (project_id,generation,asset_id,version,author,published_at)
            VALUES (?,1,?,'1','seed:v1',?)
            """, project, ASSET, Instant.now().toString());
    }

    // Only a pristine, checksum-matched seed can advance. A user's publish or rollback increments the generation.
    static void advanceSeed(JdbcTemplate jdbc, String project, JsonNode upgrade) {
        String next = upgrade.required("to").asText();
        var advanced = jdbc.query("""
            UPDATE project_setup_head h SET version=?,generation=h.generation+1
            WHERE h.project_id=? AND h.asset_id=? AND h.version=? AND NOT EXISTS (
                SELECT 1 FROM project_setup_publication p WHERE p.project_id=h.project_id
                AND p.author NOT IN ('migration:v1', 'seed:v1', 'seed:workflow-upgrade'))
              AND EXISTS (SELECT 1 FROM asset_version a WHERE a.project_id=h.project_id AND a.asset_id=h.asset_id
                          AND a.version=h.version AND a.sha256=?)
              AND EXISTS (SELECT 1 FROM asset_version a WHERE a.project_id=h.project_id AND a.asset_id=h.asset_id AND a.version=?)
            RETURNING h.generation
            """, (row, n) -> row.getLong(1), next, project, ASSET, upgrade.required("from").asText(), upgrade.required("fromSha256").asText(), next);
        if (!advanced.isEmpty()) jdbc.update("""
            INSERT INTO project_setup_publication (project_id,generation,asset_id,version,author,published_at)
            VALUES (?,?,?,?,'seed:workflow-upgrade',?)
            """, project, advanced.get(0), ASSET, next, Instant.now().toString());
    }

    private record Head(long generation,String version) {}
    private Head head(String project) {
        return jdbc.query("SELECT generation,version FROM project_setup_head WHERE project_id=?",
            (r,i) -> new Head(r.getLong(1),r.getString(2)), project).stream().findFirst().orElse(new Head(0,null));
    }
    private JsonNode read(DataServiceAdapter.Asset asset) {
        try (var verified=assets.verify(asset)) {
            JsonNode node=json.readTree(verified.path().toFile());
            if (node != null && node.isObject()) return node;
        } catch (IOException e) { throw invalidDocument(); }
        throw invalidDocument();
    }
    private static PlatformException invalidDocument() {
        return new PlatformException(422,"INVALID_SETUP","工程配置必须是有效的 JSON 对象",List.of("configuration"));
    }
    @Transactional
    public int importActiveSnapshots() {
        var pending = jdbc.queryForList("""
            SELECT h.project_id FROM project_setup_head h
            WHERE NOT EXISTS (
                SELECT 1 FROM project_configuration_revision r
                WHERE r.project_id=h.project_id AND r.version=h.version
            ) ORDER BY h.project_id
            """, String.class);
        int imported = 0;
        for (String project : pending) {
            jdbc.queryForObject("SELECT project_id FROM project WHERE project_id=? FOR UPDATE", String.class, project);
            String version = head(project).version();
            if (version != null && configurationRows.find(project, version).isEmpty()) {
                var snapshot = snapshot(project, version).orElseThrow(() ->
                    new IllegalStateException("活动工程配置快照缺失：" + project + "/" + version));
                imported += configurationRows.importRevision(project, version, snapshot);
            }
        }
        return imported;
    }

    @Transactional
    public int importArchivedSnapshots() {
        record Revision(String projectId, String version) {}
        var pending = jdbc.query("""
            SELECT DISTINCT p.project_id, p.version FROM project_setup_publication p
            JOIN asset_version a USING (project_id, asset_id, version)
            WHERE a.deleted_at IS NULL AND NOT EXISTS (
                SELECT 1 FROM project_configuration_revision r
                WHERE r.project_id=p.project_id AND r.version=p.version
            ) ORDER BY p.project_id, p.version
            """, (row, index) -> new Revision(row.getString(1), row.getString(2)));
        int imported = 0;
        for (var revision : pending) {
            try {
                var snapshot = snapshot(revision.projectId(), revision.version());
                if (snapshot.isPresent()) {
                    imported += configurationRows.importRevision(revision.projectId(), revision.version(), snapshot.get());
                }
            } catch (PlatformException error) {
                if (!Set.of(404, 422).contains(error.status().value())) throw error;
                LOG.warn("历史工程配置快照不可用，工程 {} 修订 {}", revision.projectId(), revision.version());
            }
        }
        return imported;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> configurationRevision(SessionIdentity identity, String version) {
        if (!canReadConfiguration(identity)) throw new PlatformException(403, "FORBIDDEN_SCOPE", "工程配置需要项目级授权");
        var configuration = configurationRows.find(identity.projectId(), version)
            .orElseThrow(() -> new PlatformException(404, "NOT_FOUND", "工程配置版本不存在", List.of("version")));
        return json.convertValue(configuration, new TypeReference<>() {});
    }

    private boolean canReadConfiguration(SessionIdentity identity) {
        return identity.allObjects() && identity.roles().stream().anyMatch(CONFIGURATION_READ_ROLES::contains);
    }

    private Optional<JsonNode> snapshot(String project, String version) {
        return assets.projectSetup(project, version).map(cache::get);
    }

    private JsonNode document(String project, String version) {
        if (version == null) return MissingNode.getInstance();
        return configurationRows.find(project, version).orElseThrow(() ->
            new PlatformException(503, "CONFIGURATION_NOT_READY", "活动工程配置尚未迁移", List.of("version")));
    }
    /** Callers consume only the declared capabilities or adapter descriptors for their scoped project. */
    public JsonNode effectiveDocument(String project) {
        return document(project,head(project).version());
    }
    public record EffectiveRevision(String version, JsonNode document) {}

    public EffectiveRevision effectiveRevision(String project) {
        var current = head(project);
        return new EffectiveRevision(current.version(), document(project, current.version()));
    }

    public EffectiveRevision lockEffectiveRevision(String project) {
        String version = lockedVersion(project);
        return new EffectiveRevision(version, document(project, version));
    }

    /** Keep the referenced revision current throughout the enclosing placement transaction. */
    public JsonNode lockPlacementSetup(String project, String expected) {
        String version = lockedVersion(project);
        if (expected != null && !expected.equals(version))
            throw new PlatformException(409,"VERSION_CONFLICT","工程配置已变更，请重新选择布点来源",List.of("markerCoord.placement.configurationVersion"));
        return document(project, version);
    }

    private String lockedVersion(String project) {
        return jdbc.query("SELECT version FROM project_setup_head WHERE project_id=? FOR SHARE",
            (r,i) -> r.getString(1), project).stream().findFirst().orElse(null);
    }

    @Transactional(readOnly=true)
    public SetupState state(SessionIdentity identity) {
        String project=identity.projectId();
        Head head=head(project);
        boolean raw=canReadConfiguration(identity);
        boolean manage=identity.allObjects() && identity.roles().contains("project_admin");
        var history=manage ? jdbc.query("""
            SELECT h.version,a.sha256,h.author,h.published_at FROM project_setup_publication h
            JOIN asset_version a ON a.project_id=h.project_id AND a.asset_id=h.asset_id AND a.version=h.version
            WHERE h.project_id=? AND h.generation<=? ORDER BY h.generation DESC
            """, (r,i) -> new SetupRevision(r.getString(1),r.getString(2),r.getString(3),r.getString(4)),
            project, head.generation()) : List.<SetupRevision>of();
        JsonNode doc = document(project, head.version());
        var draft = doc.path("workflows").path("blueprint");
        boolean canReadDraft = identity.allObjects() && identity.roles().stream()
            .anyMatch(Set.of("project_admin","iot_engineer","config_assistant")::contains);
        TwinBlueprint blueprint = null;
        if (canReadDraft && doc.path("capabilities").path("blueprint").asBoolean(true) && draft.isObject()) {
            try { blueprint = json.treeToValue(draft, TwinBlueprint.class); }
            catch (com.fasterxml.jackson.core.JsonProcessingException unreadable) { throw invalidDocument(); }
        }
        var translations = new java.util.LinkedHashMap<String,String>();
        if (blueprint != null && blueprint.needsHumanConfirm() != null) {
            var notes = doc.path("workflows").path("blueprintNotesEn");
            for (String note : blueprint.needsHumanConfirm()) {
                if (notes.path(note).isTextual()) translations.put(note, notes.get(note).textValue());
            }
        }
        DutyWorkflow duty = null;
        var definition = doc.path("workflows").path("duty");
        if (identity.allObjects() && definition.isObject() && doc.path("capabilities").path("duty").asBoolean(true)
            && identity.roles().stream().anyMatch(Set.of("project_admin","operator","viewer","authorizer","worker")::contains)) {
            try { duty = json.treeToValue(definition, DutyWorkflow.class); }
            catch (com.fasterxml.jackson.core.JsonProcessingException unreadable) { throw invalidDocument(); }
        }
        var templates = identity.roles().contains("project_admin") ? jdbc.query("""
            SELECT config_id,version FROM config_version
            WHERE project_id=? AND kind='registry_template' AND state='published' ORDER BY config_id,version
            """, (row, i) -> new RegistryTemplateRef(row.getString(1), row.getString(2)), project) : List.<RegistryTemplateRef>of();
        return new SetupState(head.generation(), head.version(), raw, SetupValidation.capabilities(doc), history, blueprint, translations, duty, templates);
    }

    private JsonNode candidate(SessionIdentity identity, SetupChange change) {
        if (!identity.allObjects()) throw new PlatformException(403,"FORBIDDEN_SCOPE","发布需要工程级授权");
        var existing = configurationRows.find(identity.projectId(), change.version())
            .or(() -> snapshot(identity.projectId(), change.version()));
        if (change._configuration()==null)
            return existing.orElseThrow(() -> new PlatformException(404,"NOT_FOUND","请先登记工程配置版本",List.of("version")));
        JsonNode proposed=json.valueToTree(change._configuration());
        if (existing.isPresent() && !existing.get().equals(proposed))
            throw new PlatformException(409,"VERSION_CONFLICT","该版本已登记其他内容，请使用新的版本号",List.of("version"));
        return proposed;
    }
    private List<SetupIssue> validate(SessionIdentity identity, JsonNode proposed, JsonNode effective) {
        var issues=new java.util.ArrayList<>(SetupValidation.check(proposed, (id,version) -> {
            try { assets.requireAsset(identity,id,version); return true; }
            catch (PlatformException failure) {
                if (failure.status().value()==404 || failure.status().value()==403) return false;
                throw failure;
            }
        }));
        SetupWorkflowValidation.check(proposed, issues, json, validator);
        if (issues.isEmpty()) {
            validateFacilityPlacementModels(identity, proposed.path("profile").path("facilityPlacementModels"), issues);
            validateSpatialAssets(identity, proposed, issues);
            validateFacilityReplayBindings(identity, proposed.path("profile").path("surveyedFacility"), issues);
        }
        if (issues.isEmpty() && proposed.has("spatialRegions")) issues.addAll(spatial.validate(identity, proposed, effective));
        return issues;
    }

    private void validateFacilityPlacementModels(SessionIdentity identity, JsonNode links, List<SetupIssue> issues) {
        for (int i = 0; i < links.size(); i++) {
            var link = links.get(i);
            String field = "profile.facilityPlacementModels[" + i + "]";
            var facilityId = link.path("facilityId").asText();
            if (!Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM facility WHERE project_id=? AND object_id=? AND kind='facility')
                """, Boolean.class, identity.projectId(), facilityId))) {
                issues.add(new SetupIssue(field + ".facilityId", "请选择当前工程已登记的设施"));
            }
            var model = link.path("model");
            var asset = assets.catalogAsset(identity, model.path("assetId").asText(), model.path("version").asText());
            String type = asset.mediaType().split(";", 2)[0].strip().toLowerCase(java.util.Locale.ROOT);
            String name = java.util.Objects.toString(asset.fileName(), "").toLowerCase(java.util.Locale.ROOT);
            if (!java.util.Set.of("model/gltf-binary", "model/gltf+json", "model/fbx", "application/vnd.autodesk.fbx").contains(type)
                && !name.endsWith(".glb") && !name.endsWith(".gltf") && !name.endsWith(".fbx")) {
                issues.add(new SetupIssue(field + ".model", "布点模型需要已登记的 GLB、glTF 或 FBX 版本"));
            }
        }
    }

    private void validateFacilityReplayBindings(SessionIdentity identity, JsonNode facility, List<SetupIssue> issues) {
        var bindings = facility.path("replayBindings");
        if (bindings.isMissingNode()) return;
        String prefix = "profile.surveyedFacility.replayBindings";
        if (!bindings.isArray() || bindings.size() > 64) {
            issues.add(new SetupIssue(prefix, "模拟分区关联需要数组，最多支持 64 条"));
            return;
        }
        if (bindings.isEmpty()) return;
        var ref = facility.path("replay");
        var replay = spatialDocument(identity, ref, "profile.surveyedFacility.replay", issues);
        if (replay == null) {
            if (ref.isMissingNode()) issues.add(new SetupIssue(prefix, "请先登记设施模拟资产及版本"));
            return;
        }
        if (!matchesFacilityReplay(facility, replay)) {
            issues.add(new SetupIssue(prefix, "模拟资产的设施、模型版本、工程单位或坐标基准不符"));
            return;
        }
        var zones = new HashSet<String>();
        for (var zone : replay.path("zones")) {
            if (zone.path("ring").isArray() && zone.path("ring").size() >= 3) zones.add(zone.path("id").asText());
        }
        var usedZones = new HashSet<String>();
        var usedPoints = new HashSet<String>();
        for (int i = 0; i < bindings.size(); i++) {
            var entry = bindings.get(i);
            String field = prefix + "[" + i + "]";
            String zone = entry.path("zoneId").asText();
            String point = entry.path("pointId").asText();
            String device = entry.path("deviceId").asText();
            String wire = entry.path("channelCode").asText();
            if (!entry.path("zoneId").isTextual() || zone.isBlank() || !zones.contains(zone) || !usedZones.add(zone)) {
                issues.add(new SetupIssue(field + ".zoneId", "请选择模拟资产中未关联的分区"));
            }
            if (List.of("pointId", "deviceId", "channelCode").stream().anyMatch(key -> !entry.path(key).isTextual())
                || point.isBlank() || device.isBlank() || wire.isBlank() || !usedPoints.add(point)) {
                issues.add(new SetupIssue(field, "请填写设施下唯一测点及已启用的设备通道"));
                continue;
            }
            boolean active = Boolean.TRUE.equals(jdbc.queryForObject("""
                WITH RECURSIVE descendants(object_id, path) AS (
                  SELECT CAST(? AS text), ARRAY[CAST(? AS text)]
                  UNION ALL
                  SELECT r.child_id, d.path || r.child_id
                  FROM descendants d
                  JOIN object_relation r ON r.project_id=? AND r.parent_id=d.object_id AND r.valid_to IS NULL
                  WHERE NOT (r.child_id = ANY(d.path))
                )
                SELECT EXISTS (
                  SELECT 1 FROM channel_binding b
                  JOIN descendants d ON d.object_id=b.point_id
                  JOIN config_version t ON (t.project_id,t.config_id,t.version)=(b.project_id,b.template_id,b.template_ver)
                  WHERE b.project_id=? AND b.point_id=? AND b.device_id=? AND b.channel=?
                    AND b.channel_id IS NOT NULL AND b.valid_to IS NULL AND d.object_id <> ?
                    AND t.config_json::jsonb->>'targetUnit'='m'
                )
                """, Boolean.class, facility.path("id").asText(), facility.path("id").asText(),
                identity.projectId(), identity.projectId(), point, device, wire, facility.path("id").asText()));
            if (!active) issues.add(new SetupIssue(field, "所选测点须属于该设施，并与已启用的米制通道一致"));
        }
    }

    public JsonNode requireFacilityReplay(SessionIdentity identity, JsonNode facility) {
        var replayRef = facility.path("replay");
        if (!replayRef.isObject())
            throw new PlatformException(404, "NOT_FOUND", "本工程暂无设施模拟资料");
        identity.requireObject(identity.projectId(), facility.path("id").asText());
        var model = facility.path("model");
        assets.requireAsset(identity, model.path("assetId").asText(), model.path("version").asText());
        JsonNode replay = read(assets.requireAsset(identity, replayRef.path("assetId").asText(), replayRef.path("version").asText()));
        if (!matchesFacilityReplay(facility, replay))
            throw new PlatformException(422, "FACILITY_SOURCE_MISMATCH", "模拟资产的设施、模型版本、工程单位或坐标基准不符");
        return replay;
    }

    private static boolean matchesFacilityReplay(JsonNode facility, JsonNode replay) {
        var model = facility.path("model");
        var anchor = facility.path("anchor");
        return "scenario-simulation".equals(replay.path("kind").asText())
            && "m".equals(replay.path("unit").asText())
            && "facility-local-ENU".equals(replay.path("coordinateSystem").asText())
            && anchor.path("verticalDatum").asText().equals(replay.path("verticalDatum").asText())
            && anchor.path("heightM").isNumber() && replay.path("referenceHeightM").isNumber()
            && anchor.path("heightM").asDouble() == replay.path("referenceHeightM").asDouble()
            && facility.path("id").asText().equals(replay.path("objectId").asText())
            && model.path("assetId").asText().equals(replay.path("modelRef").path("assetId").asText())
            && model.path("version").asText().equals(replay.path("modelRef").path("version").asText());
    }

    private void validateSpatialAssets(SessionIdentity identity, JsonNode doc, List<SetupIssue> issues) {
        var geography = doc.path("geography");
        var anchor = doc.path("profile").path("surveyedFacility").path("anchor");
        if (geography.isMissingNode() && anchor.isMissingNode()) return;
        var scene = spatialDocument(identity, geography.path("scene"), "geography.scene", issues);
        if (scene != null && (!identity.projectId().equals(scene.path("projectId").asText())
            || scene.path("crs").asText().isBlank() || scene.path("sources").path("verticalDatum").asText().isBlank()))
            issues.add(new SetupIssue("geography.scene", "地理清单的工程、坐标系或高程基准不符"));

        var globe = spatialDocument(identity, geography.path("globe"), "geography.globe", issues);
        if (globe != null && (!identity.projectId().equals(globe.path("projectId").asText())
            || !validSurfaceMetadata(globe)))
            issues.add(new SetupIssue("geography.globe", "场景地形的工程、坐标范围或基准不符"));

        var terrain = geography.path("region").path("terrain");
        var regional = spatialDocument(identity, terrain.path("asset"), "geography.region.terrain.asset", issues);
        String regionalDatum = terrain.path("verticalDatum").asText();
        if (regional != null) {
            if (!validSurfaceMetadata(regional) || !validHeightGrid(regional))
                issues.add(new SetupIssue("geography.region.terrain.asset", "区域高程格网的坐标范围或尺寸不符"));
            if (!regionalDatum.equals(regional.path("verticalDatum").asText()))
                issues.add(new SetupIssue("geography.region.terrain.verticalDatum", "声明基准与格网高程基准不符"));
            if (globe != null && !regionalDatum.equals(globe.path("verticalDatum").asText()))
                issues.add(new SetupIssue("geography.region.terrain.verticalDatum", "区域地形与场景地形的高程基准不一致"));
        }

        if (!anchor.isMissingNode()) {
            String surfaceDatum = globe != null ? globe.path("verticalDatum").asText() : regional != null ? regionalDatum : "";
            if (!anchor.path("verticalDatum").asText().equals(surfaceDatum))
                issues.add(new SetupIssue("profile.surveyedFacility.anchor.verticalDatum", "设施与地形的高程基准不一致"));
        }
    }

    private JsonNode spatialDocument(SessionIdentity identity, JsonNode reference, String field, List<SetupIssue> issues) {
        if (reference.isMissingNode()) return null;
        try {
            return read(assets.requireAsset(identity, reference.path("assetId").asText(), reference.path("version").asText()));
        } catch (PlatformException failure) {
            if (failure.status().is5xxServerError()) throw failure;
            issues.add(new SetupIssue(field, "无法读取或校验本工程的地理资料"));
            return null;
        }
    }

    private static boolean validSurfaceMetadata(JsonNode terrain) {
        return "EPSG:4326".equals(terrain.path("crs").asText())
            && !terrain.path("verticalDatum").asText().isBlank() && SetupValidation.geographicBounds(terrain.path("bounds"));
    }

    private static boolean validHeightGrid(JsonNode terrain) {
        var columns = terrain.path("columns");
        var rows = terrain.path("rows");
        if (!columns.isIntegralNumber() || !rows.isIntegralNumber() || !columns.canConvertToInt() || !rows.canConvertToInt()
            || columns.intValue() < 2 || rows.intValue() < 2) return false;
        long samples = (long) columns.intValue() * rows.intValue();
        var heightData = terrain.has("heightsCm") ? terrain.path("heightsCm") : terrain.path("heightsM");
        String encoded = heightData.asText();
        if (samples > 1024 * 1024 || encoded.length() != 4 * ((samples * 2 + 2) / 3)) return false;
        try { return java.util.Base64.getDecoder().decode(encoded).length == samples * 2; }
        catch (IllegalArgumentException invalid) { return false; }
    }
    @Transactional(readOnly=true)
    public SetupCheck preview(SessionIdentity identity, SetupChange change) {
        var proposed = candidate(identity, change);
        var before = head(identity.projectId());
        if (before.generation() != change.expectedGeneration()) {
            throw new PlatformException(409, "VERSION_CONFLICT", "工程修订已变化，请刷新后重新预检", List.of("expectedGeneration"));
        }
        var effective = document(identity.projectId(), before.version());
        var issues = validate(identity, proposed, effective);
        var differences = issues.isEmpty() ? SetupDifferences.compare(effective, proposed)
            : List.<com.tongji.is3.poc.generated.model.SetupDifference>of();
        return new SetupCheck(issues.isEmpty(), issues, differences);
    }
    @Transactional
    public SetupState publish(SessionIdentity identity, SetupChange change) {
        return publish(identity, change, null);
    }

    @Transactional
    public SetupState publish(SessionIdentity identity, SetupChange change, Long expectedDraftRevision) {
        return publishRevision(identity, change, expectedDraftRevision == null ? 0L : expectedDraftRevision);
    }

    @Transactional
    public SetupState publishBusiness(SessionIdentity identity, com.tongji.is3.poc.generated.model.BusinessSetupRequest input) {
        String project = identity.projectId();
        if (!identity.allObjects() || !identity.roles().contains("project_admin"))
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "需要本工程的工程与数据管理员岗位");
        lockWritableProject(project);
        if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT is_protected FROM project WHERE project_id=?", Boolean.class, project)))
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "不可替换官方示范工程");
        if (head(project).generation() != 0 || input.setup().expectedGeneration() != 0)
            throw new PlatformException(409, "VERSION_CONFLICT", "仅允许首次发布，请刷新工程");
        BusinessSetupOutputs.store(identity, input, assets, json);
        return publishGenerated(identity, input.setup());
    }

    // 业务表单以生效版本为基线，既不读取也不消费独立的编辑器草稿。
    @Transactional
    public SetupState publishGenerated(SessionIdentity identity, SetupChange change) {
        return publishRevision(identity, change, null);
    }

    private SetupState publishRevision(SessionIdentity identity, SetupChange change, Long draftToConsume) {
        String project=identity.projectId();
        lockWritableProject(project);
        Head before=head(project);
        JsonNode proposed=candidate(identity,change);
        boolean alreadyCurrent = change.version().equals(before.version());
        if (!alreadyCurrent && before.generation()!=change.expectedGeneration()) throw new PlatformException(409,"VERSION_CONFLICT","其他人已发布新修订，请刷新后预检",List.of("expectedGeneration"));
        var issues=validate(identity,proposed,document(project,before.version()));
        if (!issues.isEmpty()) throw new PlatformException(422,"INVALID_SETUP",issues.getFirst().message(),
            issues.stream().map(SetupIssue::field).toList());
        if (alreadyCurrent) return state(identity);
        long draftRevision = draftToConsume == null ? 0L : checkDraft(project, draftToConsume);
        if (assets.projectSetup(project,change.version()).isEmpty()) {
            try {
                assets.uploadAsset(identity,ASSET,change.version(),new ByteArrayResource(json.writeValueAsBytes(proposed)),
                    "application/json","project");
            } catch (IOException e) { throw invalidDocument(); }
        }
        configurationRows.importRevision(project, change.version(), proposed);
        long generation=before.generation()+1;
        jdbc.update("""
            INSERT INTO project_setup_head (project_id,asset_id,version,generation) VALUES (?,?,?,?)
            ON CONFLICT (project_id) DO UPDATE SET version=excluded.version,generation=excluded.generation
            """,project,ASSET,change.version(),generation);
        jdbc.update("""
            INSERT INTO project_setup_publication (project_id,generation,asset_id,version,author,published_at)
            VALUES (?,?,?,?,?,?)
            """, project,generation,ASSET,change.version(),identity.principal(),clock.instant().toString());
        if (draftRevision > 0) jdbc.update("DELETE FROM project_setup_draft WHERE project_id=? AND draft_revision=?",
            project, draftRevision);
        var detail=json.createObjectNode().put("version",change.version()).put("generation",generation);
        if (before.version()!=null) detail.put("previousVersion",before.version());
        audit.append(project,ASSET,identity.principal(),"publishProjectSetup",detail);
        return state(identity);
    }

    @Transactional(readOnly = true)
    public SetupDraftState getDraft(SessionIdentity identity) {
        if (!identity.allObjects()) throw new PlatformException(403, "FORBIDDEN_SCOPE", "读取草稿需要工程级授权");
        String project = identity.projectId();
        Head current = head(project);
        var rows = jdbc.query("""
            SELECT base_generation, revision_version, draft_json, updated_by, updated_at, draft_revision
            FROM project_setup_draft WHERE project_id=?
            """, (row, index) -> {
            long baseGen = row.getLong("base_generation");
            String rev = row.getString("revision_version");
            Map<String, Object> config = readDraftMap(row.getString("draft_json"));
            String updatedBy = row.getString("updated_by");
            String updatedAt = row.getTimestamp("updated_at").toInstant().toString();
            return new SetupDraftState(true, current.generation(), baseGen, baseGen != current.generation(),
                rev, config, updatedBy, updatedAt, row.getLong("draft_revision"));
        }, project);
        return rows.stream().findFirst()
            .orElseGet(() -> new SetupDraftState(false, current.generation(), null, false, null, null, null, null, 0L));
    }

    @Transactional
    public SetupDraftState saveDraft(SessionIdentity identity, SetupDraftRequest request, Long expectedDraftRevision) {
        if (!identity.allObjects()) throw new PlatformException(403, "FORBIDDEN_SCOPE", "保存草稿需要工程级授权");
        if (request == null || request._configuration() == null || request.baseGeneration() == null || request.baseGeneration() < 0) {
            throw new PlatformException(422, "INVALID_SETUP", "请提供有效的草稿配置对象与基线代次", List.of("configuration"));
        }
        String revision = request.revisionVersion() == null ? "" : request.revisionVersion().strip();
        if (revision.length() > 64) {
            throw new PlatformException(422, "INVALID_SETUP", "草稿修订版本号不能超过 64 个字符", List.of("revisionVersion"));
        }
        JsonNode node = json.valueToTree(request._configuration());
        if (node == null || !node.isObject()) {
            throw invalidDocument();
        }
        String payload;
        try {
            payload = json.writeValueAsString(node);
        } catch (IOException error) {
            throw invalidDocument();
        }
        String project = identity.projectId();
        lockWritableProject(project);
        checkDraft(project, expectedDraftRevision);
        Instant now = clock.instant();
        jdbc.update("""
            INSERT INTO project_setup_draft (project_id, base_generation, revision_version, draft_json, updated_by, updated_at)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT (project_id) DO UPDATE SET
              draft_revision = excluded.draft_revision,
              base_generation = excluded.base_generation,
              revision_version = excluded.revision_version,
              draft_json = excluded.draft_json,
              updated_by = excluded.updated_by,
              updated_at = excluded.updated_at
            """, project, request.baseGeneration(), revision, payload, identity.principal(), java.sql.Timestamp.from(now));
        audit.append(project, ASSET, identity.principal(), "saveProjectSetupDraft",
            json.createObjectNode().put("baseGeneration", request.baseGeneration()).put("revisionVersion", revision));
        return getDraft(identity);
    }

    @Transactional
    public SetupDraftState deleteDraft(SessionIdentity identity, Long expectedDraftRevision) {
        if (!identity.allObjects()) throw new PlatformException(403, "FORBIDDEN_SCOPE", "重置草稿需要工程级授权");
        String project = identity.projectId();
        lockWritableProject(project);
        long revision = checkDraft(project, expectedDraftRevision);
        int removed = jdbc.update("DELETE FROM project_setup_draft WHERE project_id=? AND draft_revision=?", project, revision);
        if (removed > 0) {
            audit.append(project, ASSET, identity.principal(), "deleteProjectSetupDraft", json.createObjectNode());
        }
        Head current = head(project);
        return new SetupDraftState(false, current.generation(), null, false, null, null, null, null, 0L);
    }

    private void lockWritableProject(String project) {
        String status = jdbc.queryForObject("SELECT status FROM project WHERE project_id=? FOR UPDATE", String.class, project);
        if (!"active".equals(status)) throw new PlatformException(409, "PROJECT_ARCHIVED", "工程已归档，请先恢复工程");
    }

    private long checkDraft(String project, Long expected) {
        long current = jdbc.queryForObject("""
            SELECT COALESCE((SELECT draft_revision FROM project_setup_draft WHERE project_id=?),0)
            """, Long.class, project);
        if (current != (expected == null ? 0 : expected)) {
            throw new PlatformException(409, "DRAFT_CONFLICT", "草稿已由其他人更新，请核对后再保存",
                List.of("expectedDraftRevision"));
        }
        return current;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readDraftMap(String raw) {
        try {
            return json.readValue(raw, Map.class);
        } catch (IOException error) {
            throw invalidDocument();
        }
    }
}
