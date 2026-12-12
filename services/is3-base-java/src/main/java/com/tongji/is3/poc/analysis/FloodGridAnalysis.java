package com.tongji.is3.poc.analysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.AssetRef;
import com.tongji.is3.poc.generated.model.FileMeta;
import com.tongji.is3.poc.generated.model.FloodGridFrameInput;
import com.tongji.is3.poc.generated.model.FloodGridSetupRequest;
import com.tongji.is3.poc.generated.model.Manifest;
import com.tongji.is3.poc.generated.model.RunRequest;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
public class FloodGridAnalysis {
    public static final String SERVICE = "FLOOD-GRID-ANALYSIS";
    public static final String VERSION = "1";
    private static final long MAX_SOURCE_BYTES = 8L * 1024 * 1024;
    private static final long MAX_CELLS = 1_000_000;
    private static final int MAX_FRAMES = 24;
    private final DataServiceAdapter assets;
    private final ObjectMapper json;

    public FloodGridAnalysis(DataServiceAdapter assets, ObjectMapper json) {
        this.assets = assets;
        this.json = json;
    }

    public record Grid(GridNodeSampler.Geometry geometry, BigDecimal noData, int row, int column) {
        public BigDecimal upperLeftCenterE() {
            return geometry.xul().add(geometry.cellSize().divide(BigDecimal.valueOf(2)));
        }

        public BigDecimal upperLeftCenterN() {
            return geometry.yul().subtract(geometry.cellSize().divide(BigDecimal.valueOf(2)));
        }

        boolean matches(Grid other) {
            return geometry.rows() == other.geometry.rows() && geometry.cols() == other.geometry.cols()
                && geometry.xul().compareTo(other.geometry.xul()) == 0 && geometry.yul().compareTo(other.geometry.yul()) == 0
                && geometry.cellSize().compareTo(other.geometry.cellSize()) == 0 && noData.compareTo(other.noData) == 0;
        }
    }

    public Grid inspect(SessionIdentity identity, FloodGridSetupRequest request) {
        validateFrames(request.frames());
        Grid first = null;
        for (var frame : request.frames()) {
            var asset = assets.requireAsset(identity, frame.asset().assetId(), frame.asset().version());
            var raster = read(asset);
            try {
                raster.depthSummary(request.thresholdM());
            } catch (IllegalArgumentException error) {
                throw invalid(frame.asset().assetId() + " · " + error.getMessage(), "frames");
            }
            var grid = grid(raster, request);
            requireSameGrid(first, grid);
            first = grid;
        }
        return first;
    }

    static void validateFrames(List<FloodGridFrameInput> frames) {
        if (frames == null || frames.isEmpty() || frames.size() > MAX_FRAMES)
            throw invalid("请提供 1 至 24 个时次", "frames");
        java.time.OffsetDateTime previous = null;
        for (var frame : frames) {
            if (frame == null || frame.asset() == null || frame.simulationTime() == null
                || previous != null && !previous.isBefore(frame.simulationTime()))
                throw invalid("时次须严格递增，并关联 ASC 文件版本", "frames");
            previous = frame.simulationTime();
        }
    }

    // 随业务运行冻结配置修订，避免重复配置改变排队中的输入。
    record Plan(FloodGridSetupRequest request, String resultId, String gridVersion, String crs, String datum) {}

    Plan admit(SessionIdentity identity, JsonNode document, RunRequest run) {
        var flood = document.path("flood");
        var inputs = flood.path("gridAnalysis");
        if (!inputs.isObject() || !run.runId().equals(flood.path("runId").asText()) || run.parentRunId() != null
            || !run.objectId().equals(inputs.path("areaId").asText()))
            throw invalid("请选择当前已发布配置中的区域分析运行", "runId");
        var request = json.convertValue(inputs, FloodGridSetupRequest.class);
        validateFrames(request.frames());
        if (!run.inputs().equals(request.frames().stream().map(FloodGridFrameInput::asset).distinct().toList()))
            throw invalid("分析输入与已发布水深时次的文件版本不符", "inputs");
        identity.requireObject(identity.projectId(), request.objectId());
        return new Plan(request, flood.path("resultId").asText(), flood.path("scene").path("gridVersion").asText(),
            flood.path("scene").path("view").path("crs").asText(), flood.path("gridDatum").asText());
    }

    record Outcome(Manifest manifest, String csv) {}

    Outcome calculate(String project, RunRequest run, Plan plan, List<FileMeta> frozenFiles) {
        var identity = new SessionIdentity(project, "IS3-FLOOD-GRID-WORKER", Set.of("worker"), Set.of(), true);
        var files = new ArrayList<Map<String, Object>>();
        var csv = new StringBuilder("simulation_time,row,column,point_depth_m,wet_cells,inundated_area_m2,deep_area_m2,volume_m3,max_depth_m\r\n");
        Grid first = null;
        for (var frame : plan.request().frames()) {
            var ref = frame.asset();
            var asset = assets.requireAsset(identity, ref.assetId(), ref.version());
            var meta = frozenFiles.stream().filter(f -> ref.assetId().equals(f.assetId()) && ref.version().equals(f.version()))
                .findFirst().orElseThrow(() -> invalid("分析输入缺少冻结版本", "inputs"));
            if (!asset.sha256().equals(meta.sha256()) || asset.bytes() != meta.byteSize())
                throw invalid("原件与运行登记的文件摘要不一致", "inputs");
            var raster = read(asset);
            var grid = grid(raster, plan.request());
            requireSameGrid(first, grid);
            first = grid;
            GridNodeSampler.DepthSummary summary;
            try {
                summary = raster.depthSummary(plan.request().thresholdM());
            } catch (IllegalArgumentException badDepth) {
                throw invalid("水深栅格含无效数值，请提供以米为单位的非负深度", "frames");
            }
            files.add(Map.of("simulationTime", frame.simulationTime(), "file", meta));
            csv.append(frame.simulationTime()).append(',').append(grid.row()).append(',').append(grid.column())
                .append(',').append(raster.sampleCell(grid.row(), grid.column()).value())
                .append(',').append(summary.wetCells()).append(',').append(summary.inundatedAreaM2())
                .append(',').append(summary.deepAreaM2()).append(',').append(summary.volumeM3())
                .append(',').append(summary.maxDepthM()).append("\r\n");
        }
        var model = plan.request().model();
        var manifest = Map.ofEntries(Map.entry("resultId", plan.resultId()), Map.entry("taskId", taskId(run)),
            Map.entry("objectId", run.objectId()), Map.entry("modelVersion", model.assetId()+"-v"+model.version()),
            Map.entry("gridVersion", plan.gridVersion()), Map.entry("spatialRef", plan.crs()),
            Map.entry("verticalDatum", plan.datum()), Map.entry("quantity", "depth"), Map.entry("unit", "m"),
            Map.entry("indexKind", "raster"), Map.entry("files", files),
            Map.entry("index", Map.of("indexBase", 1, "cellSizeM", first.geometry().cellSize(),
                "fullUpperLeftCenter", List.of(first.upperLeftCenterE(), first.upperLeftCenterN()),
                "rowDirection", "south", "noData", first.noData())));
        return new Outcome(json.convertValue(manifest, Manifest.class), csv.toString());
    }

    void saveSummary(String project, String runId, Outcome outcome) {
        var identity = new SessionIdentity(project, "IS3-FLOOD-GRID-WORKER", Set.of("worker"), Set.of(), true);
        String id = runId + "-SUMMARY";
        assets.uploadBytes(identity, id, VERSION, outcome.csv().getBytes(StandardCharsets.UTF_8),
            "text/csv", "project", id + ".csv");
    }

    static String taskId(RunRequest run) {
        return "GRID-" + run.runId();
    }

    private GridNodeSampler read(DataServiceAdapter.Asset asset) {
        if (asset.bytes() > MAX_SOURCE_BYTES || !Set.of("text/plain", "application/octet-stream").contains(asset.mediaType()))
            throw invalid("请选用 8 MiB 以内的水深 ASC 原件", "frames");
        try (var verified = assets.verify(asset); var reader = Files.newBufferedReader(verified.path())) {
            return GridNodeSampler.readAsc(reader, MAX_CELLS);
        } catch (IOException failure) {
            throw invalid("ASC 原件的网格头、行列数或水深格式无效", "frames");
        }
    }

    private Grid grid(GridNodeSampler raster, FloodGridSetupRequest request) {
        var geom = raster.geometry();
        if (geom.cellSize().compareTo(new BigDecimal("0.001")) < 0
            || geom.cellSize().compareTo(BigDecimal.valueOf(10000)) > 0
            || geom.xul().abs().compareTo(BigDecimal.valueOf(1e7)) > 0
            || geom.yul().abs().compareTo(BigDecimal.valueOf(1e7)) > 0
            || !Double.isFinite(raster.noData().doubleValue()))
            throw invalid("请使用有效的米制坐标、像元尺寸和 NoData 标记", "frames");
        var point = raster.sampleAt(request.eastingM(), request.northingM())
            .filter(cell -> cell.value() != null && cell.value().signum() >= 0)
            .orElseThrow(() -> invalid("核值点不在有效水深网格内，请核对东、北坐标", "eastingM", "northingM"));
        return new Grid(geom, raster.noData(), point.index().row(), point.index().col());
    }

    private void requireSameGrid(Grid first, Grid next) {
        if (first != null && !first.matches(next))
            throw invalid("所有水深时次须使用相同的网格范围、行列、分辨率及 NoData 标记", "frames");
    }

    private static PlatformException invalid(String message, String... fields) {
        return new PlatformException(422, "INVALID_FLOOD_GRID", message, List.of(fields));
    }
}
