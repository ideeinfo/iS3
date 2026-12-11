package com.tongji.is3.poc.scene;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.analysis.AnalysisResultStore;
import com.tongji.is3.poc.analysis.GridNodeSampler;
import com.tongji.is3.poc.analysis.RunOrchestrator;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.contract.DisplayCheckSample;
import com.tongji.is3.poc.generated.model.DisplayCheckResult;
import com.tongji.is3.poc.generated.model.LayerBinding;
import com.tongji.is3.poc.generated.model.Manifest;
import com.tongji.is3.poc.generated.model.PublishScene200Response;
import com.tongji.is3.poc.generated.model.PublishSceneRequest;
import com.tongji.is3.poc.generated.model.RunState;
import com.tongji.is3.poc.generated.model.Sample;
import com.tongji.is3.poc.generated.model.Scene;
import com.tongji.is3.poc.generated.model.VerifyDisplayRequest;
import com.tongji.is3.poc.registry.ProjectSetupRegistry;
import com.tongji.is3.poc.registry.ProjectSetupRegistry.EffectiveRevision;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import static com.tongji.is3.poc.scene.SceneConfigurationStore.engine;
import static com.tongji.is3.poc.scene.SceneConfigurationStore.invalid;

@Service
public class SceneDisplayVerification {
    private static final DateTimeFormatter CHECK_TIME = new DateTimeFormatterBuilder().appendInstant(6).toFormatter();

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final SceneConfigurationStore configs;
    private final RunOrchestrator runs;
    private final AnalysisResultStore results;
    private final ProjectSetupRegistry setups;
    private final AuditEventStore audit;
    private final String site;

    public SceneDisplayVerification(JdbcTemplate jdbc, ObjectMapper json, SceneConfigurationStore configs,
                                    RunOrchestrator runs, AnalysisResultStore results, ProjectSetupRegistry setups, AuditEventStore audit,
                                    @Value("${is3.site:fixed}") String site) {
        this.jdbc = jdbc;
        this.json = json;
        this.configs = configs;
        this.runs = runs;
        this.results = results;
        this.setups = setups;
        this.audit = audit;
        this.site = site;
    }

    public void requireVerificationScope(SessionIdentity session, String runId, VerifyDisplayRequest request) {
        configs.require(session, request.sceneId(), request.sceneVersion(), false);
        runs.requireRun(session, runId);
        for (DisplayCheckSample sample : request.samples()) {
            if (sample == null) {
                throw invalid("核对点不能为空", "samples");
            }
            session.requireObject(session.projectId(), sample.objectId());
        }
    }

    public DisplayCheckResult verify(SessionIdentity session, String runId, VerifyDisplayRequest request) {
        Scene scene = configs.require(session, request.sceneId(), request.sceneVersion(), true).scene();
        RunState run = runs.getRun(session, runId);
        Manifest manifest = boundResult(session, scene, request.resultId());
        if (!run.resultIds().contains(request.resultId()) || run.ingest() != RunState.IngestEnum.READY) {
            throw invalid("该运行尚未接收指定成果", "resultId");
        }
        if (!site.equals(request.site().getValue()) || (request.engineMode() != null
            && !engine(scene).equals(request.engineMode().getValue()))) {
            throw invalid("核值端或引擎与该场景版本不符", "site", "engineMode");
        }
        if (!manifest.gridVersion().equals(request.gridVersion()) || !scene.gridVersion().equals(request.gridVersion())) {
            throw new PlatformException(422, "GRID_MISMATCH", "核值须使用当前成果和场景对应的网格版本", List.of("gridVersion"));
        }
        if (request.samples().isEmpty()) {
            throw invalid("请选择至少一个核对点", "samples");
        }
        CheckPlan plan = checkPlan(setups.lockEffectiveRevision(session.projectId()), scene, manifest);

        Map<Instant, GridNodeSampler> grids = new HashMap<>();
        Set<LocatedTime> submitted = new HashSet<>();
        Map<Spot, Set<Instant>> matchingAnchorFrames = new HashMap<>();
        List<Reading> evidence = new ArrayList<>();
        List<String> mismatches = new ArrayList<>();
        boolean mappedFailure = false;
        boolean valueMismatch = false;
        for (DisplayCheckSample sample : request.samples()) {
            if (sample == null) {
                throw invalid("核对点不能为空", "samples");
            }
            session.requireObject(session.projectId(), sample.objectId());
            if (!scene.scopeObjectIds().contains(sample.objectId())) {
                throw invalid("核对点不属于该场景范围", "samples.objectId");
            }
            Spot spot = new Spot(sample.objectId(), sample.row(), sample.col(), sample.node());
            Instant frame = sample.simulationTime().toInstant();
            if (!submitted.add(new LocatedTime(spot, frame))) {
                throw invalid("同一时刻的同一点不能重复提交", "samples");
            }
            Comparison check = compare(session, scene, manifest, plan, sample, grids);
            evidence.add(new Reading(sample, check.value(), check.quality(), check.correct()));
            if (!check.mapped()) {
                mappedFailure = true;
                mismatches.add(label(sample) + " 无法映射到该时刻的成果原值");
            } else if (!check.correct()) {
                valueMismatch = true;
                mismatches.add(label(sample) + " 展示值或单位与成果原值不符");
            } else if (check.anchor() && check.value() != null) {
                matchingAnchorFrames.computeIfAbsent(spot, ignored -> new HashSet<>()).add(frame);
            }
        }

        boolean complete = !mappedFailure && !valueMismatch
            && matchingAnchorFrames.values().stream().anyMatch(frames -> frames.containsAll(plan.frames()));
        DisplayCheckResult.OutcomeEnum outcome = valueMismatch ? DisplayCheckResult.OutcomeEnum.MISMATCH
            : mappedFailure ? DisplayCheckResult.OutcomeEnum.UNMAPPED : DisplayCheckResult.OutcomeEnum.VERIFIED;
        OffsetDateTime checked = Objects.requireNonNull(jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class))
            .withOffsetSameInstant(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
        JsonNode details = json.valueToTree(new Evidence(scene.objectId(), plan.configurationVersion(), plan.frameIds(), complete, evidence));

        jdbc.update("""
            INSERT INTO scene_check (project_id,run_id,scene_id,scene_ver,result_id,site,engine_mode,grid_ver,checked_at,outcome,sample_json)
            VALUES (?,?,?,?,?,?,?,?,?,?,?)
            """, session.projectId(), runId, scene.sceneId(), scene.version(), manifest.resultId(), site, engine(scene),
            manifest.gridVersion(), CHECK_TIME.format(checked.toInstant()), outcome.getValue(), details.toString());
        String display = complete ? "ready" : outcome == DisplayCheckResult.OutcomeEnum.VERIFIED ? "pending" : "unmapped";
        jdbc.update("UPDATE business_run SET display_state=?, revision=revision+1 WHERE project_id=? AND run_id=?",
            display, session.projectId(), runId);
        audit.append(session.projectId(), runId, session.principal(), "analysis.displayCheck",
            json.createObjectNode().put("sceneId", scene.sceneId()).put("sceneVersion", scene.version())
                .put("engineMode", engine(scene)).put("site", site).put("outcome", outcome.getValue()).put("ready", complete));
        return new DisplayCheckResult(outcome, checked, mismatches, runs.getRun(session, runId));
    }

    public PublishScene200Response publish(SessionIdentity session, String sceneId, String version, PublishSceneRequest request) {
        jdbc.queryForObject("SELECT project_id FROM project WHERE project_id=? FOR UPDATE", String.class, session.projectId());
        Scene scene = configs.require(session, sceneId, version, true).scene();
        if (!scene.objectId().equals(request.checkObjectId())) {
            throw invalid("提交对象须与场景的核验对象一致", "checkObjectId");
        }
        boolean hasResultLayers = scene.layerBindings().stream()
            .anyMatch(layer -> layer.resultId() != null
                && (layer.mode() == LayerBinding.ModeEnum.GROUND_RASTER || layer.mode() == LayerBinding.ModeEnum.NODE_VALUES));
        if (scene.sceneMode() == Scene.SceneModeEnum.SPATIAL_LAYERS && !hasResultLayers) {
            if (scene.spatialLayers() == null || scene.spatialLayers().isEmpty()) {
                throw invalid("纯空间场景至少需要配置一个有效空间图层", "spatialLayers");
            }
            configs.validateReferences(scene, session);
            configs.markPublished(session, scene);
            audit.append(session.projectId(), sceneId + ":" + version, session.principal(), "scene.publishSpatial",
                json.createObjectNode().put("sceneId", sceneId).put("version", version)
                    .put("layerCount", scene.spatialLayers().size()));
            return new PublishScene200Response(version, PublishScene200Response.StateEnum.PUBLISHED);
        }
        if (request.resultId() == null || request.resultId().isBlank()) {
            throw invalid("成果叠加场景发布须提供核验成果编号", "resultId");
        }
        boundResult(session, scene, request.resultId());
        EffectiveRevision revision = setups.lockEffectiveRevision(session.projectId());
        for (String resultId : scene.layerBindings().stream().map(LayerBinding::resultId).filter(Objects::nonNull).distinct().toList()) {
            Manifest manifest = boundResult(session, scene, resultId);
            CheckPlan plan = checkPlan(revision, scene, manifest);
            LatestEvidence last = jdbc.query("""
                SELECT outcome,sample_json FROM scene_check
                WHERE project_id=? AND scene_id=? AND scene_ver=? AND result_id=? AND site=? AND engine_mode=? AND grid_ver=?
                ORDER BY checked_at DESC LIMIT 1
                """, (row, ignored) -> new LatestEvidence(row.getString(1), decode(row.getString(2))), session.projectId(), sceneId,
                version, manifest.resultId(), site, engine(scene), manifest.gridVersion()).stream().findFirst().orElse(null);
            if (last == null || !"verified".equals(last.outcome()) || !last.details().path("ready").asBoolean(false)
                || !scene.objectId().equals(last.details().path("anchorObjectId").asText())
                || !last.details().has("requiredFrames")) {
                throw new PlatformException(422, "MISSING_INPUT", "请先核对该场景同一位置的全部指定源帧", List.of("resultId"));
            }
            if (!Objects.equals(plan.configurationVersion(), last.details().path("configurationVersion").asText(null))) {
                throw new PlatformException(409, "VERSION_CONFLICT", "工程配置已变更，请在当前修订重新核值", List.of("resultId"));
            }
            if (!last.details().path("requiredFrames").equals(json.valueToTree(plan.frameIds()))) {
                throw new PlatformException(422, "MISSING_INPUT", "当前配置所需的源帧尚未全部核值", List.of("resultId"));
            }
        }
        configs.markPublished(session, scene);
        return new PublishScene200Response(version, PublishScene200Response.StateEnum.PUBLISHED);
    }

    private Manifest boundResult(SessionIdentity session, Scene scene, String resultId) {
        boolean linked = scene.layerBindings().stream().anyMatch(layer -> resultId.equals(layer.resultId())
            && (layer.mode() == LayerBinding.ModeEnum.GROUND_RASTER || layer.mode() == LayerBinding.ModeEnum.NODE_VALUES));
        if (!linked) {
            throw invalid("场景版本没有关联指定成果", "resultId");
        }
        Manifest manifest;
        try {
            manifest = results.manifest(session, resultId);
        } catch (PlatformException failure) {
            if (failure.status().value() == 404) {
                throw invalid("当前项目尚未接收该成果", "resultId");
            }
            throw failure;
        }
        if (!scene.gridVersion().equals(manifest.gridVersion())) {
            throw new PlatformException(422, "GRID_MISMATCH", "场景网格与原值网格不符", List.of("gridVersion"));
        }
        if (!scene.scopeObjectIds().contains(manifest.objectId())) {
            throw invalid("场景版本未包含成果所属对象", "scopeObjectIds");
        }
        boolean compatible = scene.layerBindings().stream().filter(binding -> resultId.equals(binding.resultId())).allMatch(binding ->
            (binding.mode() == LayerBinding.ModeEnum.GROUND_RASTER && manifest.indexKind() == Manifest.IndexKindEnum.RASTER)
                || (binding.mode() == LayerBinding.ModeEnum.NODE_VALUES && manifest.indexKind() == Manifest.IndexKindEnum.NODE));
        if (!compatible) {
            throw invalid("成果索引类型与场景图层不匹配", "layerBindings");
        }
        return manifest;
    }

    private Comparison compare(SessionIdentity session, Scene scene, Manifest manifest, CheckPlan plan, DisplayCheckSample point,
                               Map<Instant, GridNodeSampler> grids) {
        if (manifest.files().stream().noneMatch(frame -> frame.simulationTime().isEqual(point.simulationTime()))) {
            return Comparison.unmapped();
        }
        if (manifest.indexKind() == Manifest.IndexKindEnum.RASTER) {
            if (point.row() == null || point.col() == null || point.node() != null) {
                return Comparison.unmapped();
            }
            GridNodeSampler grid = grids.computeIfAbsent(point.simulationTime().toInstant(), time ->
                results.rasterFrame(session, manifest, point.simulationTime()));
            try {
                var cell = grid.sampleCell(point.row(), point.col());
                var expectedCell = grid.geometry().locate(plan.easting(), plan.northing());
                boolean anchor = scene.objectId().equals(point.objectId()) && expectedCell.filter(cell.index()::equals).isPresent()
                    && (plan.cell() == null || plan.cell().equals(cell.index()));
                return matchedValue(point, cell.value(), manifest.unit(), anchor);
            } catch (IllegalArgumentException noCell) {
                return Comparison.unmapped();
            }
        }
        try {
            Sample source = results.sample(session, manifest.resultId(), point.simulationTime(), point.objectId(),
                manifest.gridVersion(), point.row(), point.col(), point.node());
            if (source.quality() == Sample.QualityEnum.NOT_COMPUTED) {
                return Comparison.unmapped();
            }
            boolean rawUnits = source.sourceUnit().equals(point.unit());
            return matchedValue(point, rawUnits ? source.sourceValue() : source.displayValue(),
                rawUnits ? source.sourceUnit() : source.displayUnit(), scene.objectId().equals(point.objectId()));
        } catch (PlatformException badIndex) {
            if (badIndex.status().value() == 422 && "INVALID_REQUEST".equals(badIndex.code())) {
                return Comparison.unmapped();
            }
            throw badIndex;
        }
    }

    private static Comparison matchedValue(DisplayCheckSample point, BigDecimal original, String unit, boolean anchor) {
        boolean matches = unit.equals(point.unit()) && (original == null ? point.displayValue() == null
            : point.displayValue() != null && original.compareTo(point.displayValue()) == 0);
        return new Comparison(true, matches, anchor, original, original == null ? "noData" : "valid");
    }

    private static CheckPlan checkPlan(EffectiveRevision revision, Scene scene, Manifest manifest) {
        List<Instant> available = manifest.files().stream().map(frame -> frame.simulationTime().toInstant()).distinct().sorted().toList();
        List<Instant> frames = available;
        BigDecimal easting = scene.view().target().get(0);
        BigDecimal northing = scene.view().target().get(1);
        GridNodeSampler.Index cell = null;
        JsonNode flood = revision.document().path("flood");
        JsonNode configured = flood.path("scene");
        if (manifest.indexKind() == Manifest.IndexKindEnum.RASTER && manifest.resultId().equals(flood.path("resultId").asText())
            && scene.sceneId().equals(configured.path("sceneId").asText())) {
            if (!scene.objectId().equals(configured.path("objectId").asText()) || !scene.view().crs().equals(configured.path("view").path("crs").asText())) {
                throw invalid("场景对象或坐标基准与当前工程的核值配置不符", "flood.scene");
            }
            JsonNode target = configured.path("view").path("target");
            if (!target.isArray() || target.size() < 2 || !target.get(0).isNumber() || !target.get(1).isNumber()) {
                throw invalid("请登记有效的核值位置", "flood.scene.view.target");
            }
            easting = target.get(0).decimalValue();
            northing = target.get(1).decimalValue();
            JsonNode sample = flood.path("sampleCell");
            if (sample.isObject()) {
                cell = new GridNodeSampler.Index(sample.path("row").asInt(), sample.path("col").asInt());
            }
            JsonNode times = flood.path("times");
            if (!times.isArray()) {
                throw invalid("请登记核值时刻列表", "flood.times");
            }
            frames = new ArrayList<>();
            for (JsonNode time : times) {
                try {
                    frames.add(OffsetDateTime.parse(time.asText()).toInstant());
                } catch (DateTimeParseException invalidTime) {
                    throw invalid("请登记有效的核值时刻", "flood.times");
                }
            }
        }
        if (frames.isEmpty() || !new HashSet<>(available).containsAll(frames)) {
            throw new PlatformException(422, "MISSING_INPUT", "该成果缺少核值配置要求的源帧", List.of("resultId", "flood.times"));
        }
        return new CheckPlan(revision.version(), List.copyOf(frames), easting, northing, cell);
    }

    private static String label(DisplayCheckSample sample) {
        return sample.objectId() + " @ " + sample.simulationTime();
    }

    private JsonNode decode(String evidence) {
        try {
            return json.readTree(evidence);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot read persisted scene check", failure);
        }
    }

    private record Spot(String objectId, Integer row, Integer col, Integer node) {}
    private record LocatedTime(Spot spot, Instant frame) {}
    private record Reading(DisplayCheckSample displayed, BigDecimal original, String quality, boolean correct) {}
    private record CheckPlan(String configurationVersion, List<Instant> frames, BigDecimal easting, BigDecimal northing,
                             GridNodeSampler.Index cell) {
        List<String> frameIds() {
            return frames.stream().map(Instant::toString).toList();
        }
    }
    private record Evidence(String anchorObjectId, String configurationVersion, List<String> requiredFrames,
                            boolean ready, List<Reading> readings) {}
    private record LatestEvidence(String outcome, JsonNode details) {}
    private record Comparison(boolean mapped, boolean correct, boolean anchor, BigDecimal value, String quality) {
        static Comparison unmapped() {
            return new Comparison(false, false, false, null, "notComputed");
        }
    }
}
