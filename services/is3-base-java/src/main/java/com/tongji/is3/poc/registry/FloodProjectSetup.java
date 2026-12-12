package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.analysis.FloodGridAnalysis;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.AssetRef;
import com.tongji.is3.poc.generated.model.FloodGridSetupCheck;
import com.tongji.is3.poc.generated.model.FloodGridSetupRequest;
import com.tongji.is3.poc.generated.model.SetupChange;
import com.tongji.is3.poc.generated.model.SetupState;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

@Service
public class FloodProjectSetup {
    private static final String MODEL_LAYER = "flood-site-model";
    private static final String SITE_ASSET = "FLOOD-SITE";
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final DataServiceAdapter assets;
    private final ProjectSetupRegistry setups;
    private final FloodGridAnalysis grids;
    private final FloodSiteSetup sites;

    public FloodProjectSetup(JdbcTemplate jdbc, ObjectMapper json, DataServiceAdapter assets,
                            ProjectSetupRegistry setups, FloodGridAnalysis grids, FloodSiteSetup sites) {
        this.jdbc = jdbc;
        this.json = json;
        this.assets = assets;
        this.setups = setups;
        this.grids = grids;
        this.sites = sites;
    }

    @Transactional(readOnly = true)
    public FloodGridSetupCheck preview(SessionIdentity identity, FloodGridSetupRequest request) {
        var context = prepare(identity, request);
        var grid = context.grid();
        return new FloodGridSetupCheck(request.frames().size(), grid.geometry().cellSize(), grid.row(), grid.column(),
            context.site() == null ? null : context.site().report());
    }

    @Transactional
    public SetupState publish(SessionIdentity identity, FloodGridSetupRequest request) {
        requireEditor(identity);
        String projectId = identity.projectId();
        jdbc.queryForObject("SELECT project_id FROM project WHERE project_id=? FOR UPDATE", String.class, projectId);
        var context = prepare(identity, request);
        long next = request.expectedGeneration() + 1;
        String version = "flood." + next;
        var terrain = new AssetRef(SITE_ASSET, version);
        var active = setups.effectiveDocument(projectId);
        ObjectNode configuration = active instanceof ObjectNode document ? document.deepCopy() : json.createObjectNode();
        apply(configuration, request, context, terrain, next);
        sites.apply(identity, configuration, context.site(), version,
            context.project().originLon(), context.project().originLat(), context.project().crs());
        try {
            byte[] site = json.writeValueAsBytes(Map.of("objectId", request.objectId(),
                "localXY", List.of(request.eastingM(), request.northingM()), "xyRef", context.project().crs(),
                "verticalDatum", context.project().datum(), "groundM", request.groundM(), "sillM", request.sillM()));
            assets.uploadBytes(identity, terrain.assetId(), terrain.version(), site, "application/json",
                "project", terrain.assetId() + ".json");
        } catch (IOException failure) {
            throw new IllegalStateException("无法生成入口空间参数", failure);
        }
        return setups.publishGenerated(identity, new SetupChange(request.expectedGeneration(), version, json.convertValue(configuration, new TypeReference<>() {})));
    }

    private Context prepare(SessionIdentity identity, FloodGridSetupRequest request) {
        requireEditor(identity);
        String projectId = identity.projectId();
        var project = jdbc.query("""
            SELECT p.case_id,p.name,p.name_en,p.vertical_datum,p.cell_size_m,p.is_protected,p.status,s.local_crs,
                   s.origin_lon,s.origin_lat
            FROM project p JOIN project_spatial s USING (project_id) WHERE project_id=?
            """, (row, index) -> new Project(row.getString("case_id"), row.getString("name"),
                row.getString("name_en"), row.getString("local_crs"), row.getString("vertical_datum"),
                row.getBigDecimal("cell_size_m"), row.getBoolean("is_protected"), row.getString("status"),
                row.getBigDecimal("origin_lon"), row.getBigDecimal("origin_lat")), projectId)
            .stream().findFirst().orElseThrow(() -> invalid("请先登记当前工程的坐标空间基准", "project"));
        if (project.protectedProject() || !"active".equals(project.status()))
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "受保护或已归档的工程仅供查看");
        if (!java.util.Objects.equals(request.expectedGeneration(), setups.state(identity).generation()))
            throw new PlatformException(409, "VERSION_CONFLICT", "工程配置已更新，请刷新后重新预检");
        if (request.sillM().compareTo(request.groundM()) < 0)
            throw invalid("入口槛高须大于或等于地坪高程", "sillM");
        try {
            ZoneId.of(request.timeZone());
        } catch (DateTimeException failure) {
            throw invalid("请选择有效的显示时区", "timeZone");
        }
        requireKind(projectId, request.areaId(), "area", "areaId");
        requireKind(projectId, request.pointId(), "point", "pointId");
        if (!descendant(projectId, request.objectId(), request.areaId()))
            throw invalid("核值对象须属于所选分析区域", "objectId");
        if (!descendant(projectId, request.pointId(), request.objectId()))
            throw invalid("观测测点须属于所选核值对象", "pointId");
        if (request.site() != null && request.site().facility() != null
            && !descendant(projectId, request.site().facility().facilityId(), request.areaId()))
            throw invalid("复演设施须属于所选分析区域", "site.facility.facilityId");
        var leads = request.leadMinutes();
        if (leads != null && !leads.equals(leads.stream().distinct().sorted().toList()))
            throw invalid("推演时次须按分钟升序填写且不得重复", "leadMinutes");
        var model = assets.requireAsset(identity, request.model().assetId(), request.model().version());
        if (!List.of("model/gltf-binary", "model/gltf+json").contains(model.mediaType()))
            throw invalid("请选择已登记的 GLB/glTF 场景模型", "model");
        var grid = grids.inspect(identity, request);
        if (project.cellSize() != null && grid.geometry().cellSize().compareTo(project.cellSize()) != 0)
            throw invalid("ASC 像元尺寸与项目登记的网格分辨率不一致", "frames");
        return new Context(project, grid, sites.prepare(identity, request.site()));
    }

    private void requireEditor(SessionIdentity identity) {
        if (!identity.allObjects() || !identity.roles().contains("project_admin"))
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "需要工程与数据管理员的工程级授权");
    }

    private void requireKind(String project, String objectId, String kind, String field) {
        boolean found = Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM facility WHERE project_id=? AND object_id=? AND kind=? AND archived_at IS NULL)
            """, Boolean.class, project, objectId, kind));
        if (!found) throw invalid("请选择当前工程有效的区域或测点", field);
    }

    private boolean descendant(String project, String child, String parent) {
        return !child.equals(parent) && Boolean.TRUE.equals(jdbc.queryForObject("""
            WITH RECURSIVE ancestors(id) AS (
              SELECT object_id FROM facility WHERE project_id=? AND object_id=? AND archived_at IS NULL
              UNION
              SELECT r.parent_id FROM ancestors a JOIN object_relation r ON r.child_id=a.id
                JOIN facility p ON p.project_id=r.project_id AND p.object_id=r.parent_id AND p.archived_at IS NULL
              WHERE r.project_id=? AND r.valid_from::timestamptz<=now()
                AND (r.valid_to IS NULL OR r.valid_to::timestamptz>now())
            )
            SELECT EXISTS(SELECT 1 FROM ancestors WHERE id=?)
            """, Boolean.class, project, child, project, parent));
    }

    private void apply(ObjectNode doc, FloodGridSetupRequest request, Context context, AssetRef terrain, long next) {
        doc.put("schemaVersion", 2);
        var capabilities = doc.withObjectProperty("capabilities");
        capabilities.put("scene", true).put("analysis", true).put("flood", true);
        applyProfile(doc.withObjectProperty("profile"), context.project(), request.model());

        String runId = "FLOOD-RUN-" + next;
        String eventId = "FLOOD-EVENT-" + next;
        String resultId = "FLOOD-DEPTH-" + next;
        String gridVersion = "FLOOD-GRID-" + next;
        var previous = doc.path("flood");
        String previousRunId = previous.path("gridAnalysis").isObject() ? previous.path("runId").asText() : "";
        var priorRuns = doc.path("runs").deepCopy();
        ArrayNode runs = doc.putArray("runs");
        for (var plan : priorRuns) {
            if (!plan.path("body").path("runId").asText().equals(previousRunId)) runs.add(plan);
        }
        var services = doc.withArray("services");
        for (var plan : runs)
            addService(services, plan.path("body").path("serviceId").asText(), plan.path("body").path("serviceVersion").asText());
        addService(services, FloodGridAnalysis.SERVICE, FloodGridAnalysis.VERSION);
        var plan = runs.addObject().put("key", runId).put("result", resultId);
        var start = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(request.frames().getFirst().simulationTime());
        plan.putObject("event").put("eventId", eventId).put("objectId", request.areaId())
            .put("source", "manual").put("sourceTime", start).put("summary", "防洪栅格分析");
        var body = plan.putObject("body").put("runId", runId).put("eventId", eventId)
            .put("serviceId", FloodGridAnalysis.SERVICE).put("serviceVersion", FloodGridAnalysis.VERSION)
            .put("objectId", request.areaId()).put("scenarioStart", start).put("snapshotId", gridVersion);
        var sourceFrames = request.frames().stream().map(frame -> frame.asset()).toList();
        body.set("inputs", json.valueToTree(sourceFrames.stream().distinct().toList()));

        var flood = doc.putObject("flood").put("runId", runId).put("resultId", resultId).put("pointId", request.pointId())
            .put("gridDatum", context.project().datum());
        flood.set("gridAnalysis", json.valueToTree(request));
        flood.set("terrain", json.valueToTree(terrain));
        flood.set("sourceFrames", json.valueToTree(sourceFrames));
        flood.putObject("sampleCell").put("row", context.grid().row()).put("col", context.grid().column());
        var times = flood.putArray("times");
        request.frames().forEach(frame -> times.add(DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(frame.simulationTime())));
        var leadTimes = flood.putObject("replay").put("thresholdM", request.thresholdM()).put("initialIndex", 0)
            .put("timeZone", request.timeZone()).putArray("leadMinutes");
        if (request.leadMinutes() != null) request.leadMinutes().forEach(leadTimes::add);
        var scene = flood.putObject("scene").put("sceneId", "FLOOD-SCENE").put("version", terrain.version())
            .put("gridVersion", gridVersion).put("noData", context.grid().noData()).put("rawUnit", "m")
            .put("timeField", "simulationTime").put("objectId", request.objectId()).put("engineMode", "builtin");
        scene.set("model", json.valueToTree(request.model()));
        scene.putArray("layers").add("terrain").add("displayModel").add("depthRaster").add("observations");
        scene.putArray("breaksM").add(0.05).add(0.15).add(0.3).add(0.5);
        scene.putArray("colorRamp").add("#DBEFF5").add("#A7D9ED").add("#5AA9CB").add("#2879A9").add("#174D79");
        scene.putArray("scopeObjectIds").add(request.areaId()).add(request.objectId());
        var links = scene.putArray("layerBindings");
        links.addObject().put("layerId", "displayModel").put("mode", "originalModel").set("asset", json.valueToTree(request.model()));
        links.addObject().put("layerId", "depthRaster").put("mode", "groundRaster").put("resultId", resultId).put("gridVersion", gridVersion);
        links.addObject().put("layerId", "observations").put("mode", "pointSeries").put("pointId", request.pointId());
        var view = scene.putObject("view").put("crs", context.project().crs()).put("fovDeg", 45);
        view.putArray("target").add(request.eastingM()).add(request.northingM()).add(request.groundM());
        view.putArray("eye").add(request.eastingM().subtract(BigDecimal.valueOf(170)))
            .add(request.northingM().subtract(BigDecimal.valueOf(255))).add(request.groundM().add(BigDecimal.valueOf(216.8)));
    }

    private void applyProfile(ObjectNode profile, Project project, AssetRef model) {
        profile.put("caseId", project.caseId()).put("studioMode", "cesium-flood-gate")
            .put("sceneTitleZh", project.name() + "防洪场景").put("sceneTitleEn", project.nameEn() + " flood scene")
            .put("cockpitHintZh", "查看水深成果和核值点。").put("cockpitHintEn", "View flood depths and the verification point.");
        profile.putObject("registration").put("primaryAssetId", model.assetId()).put("primaryVersion", model.version())
            .put("labelZh", "工程三维模型").put("labelEn", "Engineering 3D model").put("supportsBuiltinJob", true);
        profile.putObject("homePreview").put("mode", "raster-grid").put("kpiTitleZh", "水深栅格").put("kpiTitleEn", "Depth raster");
        profile.withArray("colorRules");
        var oldLayers = profile.path("modelLayers").deepCopy();
        var layers = profile.putArray("modelLayers");
        for (var layer : oldLayers) if (!MODEL_LAYER.equals(layer.path("id").asText())) layers.add(layer);
        layers.addObject().put("id", MODEL_LAYER).put("assetId", model.assetId()).put("version", model.version())
            .put("role", "interactive").put("labelZh", "防洪场景模型").put("labelEn", "Flood scene model");
    }

    private void addService(ArrayNode services, String serviceId, String serviceVersion) {
        for (var service : services)
            if (serviceId.equals(service.path("serviceId").asText()) && serviceVersion.equals(service.path("serviceVersion").asText())) return;
        services.addObject().put("serviceId", serviceId).put("serviceVersion", serviceVersion);
    }

    private static PlatformException invalid(String message, String field) {
        return new PlatformException(422, "INVALID_FLOOD_GRID", message, List.of(field));
    }

    private record Project(String caseId, String name, String nameEn, String crs, String datum, BigDecimal cellSize,
                           boolean protectedProject, String status, BigDecimal originLon, BigDecimal originLat) {}
    private record Context(Project project, FloodGridAnalysis.Grid grid, FloodSiteSetup.Prepared site) {}
}
