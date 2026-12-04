package com.tongji.is3.poc.analysis;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.adapter.DataServiceAdapter.Asset;
import com.tongji.is3.poc.generated.model.ReadyResultEntry;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.AssetRef;
import com.tongji.is3.poc.generated.model.FileMeta;
import com.tongji.is3.poc.generated.model.Manifest;
import com.tongji.is3.poc.generated.model.ManifestFilesInner;
import com.tongji.is3.poc.generated.model.RunRequest;
import com.tongji.is3.poc.generated.model.Sample;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;

@Component
public class AnalysisResultStore {
    private static final String REPLAY_MANIFEST = "application/vnd.is3.result-manifest+json";
    private static final int MAX_MANIFEST_BYTES = 1024 * 1024;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final DataServiceAdapter data;

    public AnalysisResultStore(JdbcTemplate jdbc, ObjectMapper json, DataServiceAdapter data) {
        this.jdbc = jdbc;
        this.json = json;
        this.data = data;
    }

    public List<FileMeta> registeredInputs(String project, List<AssetRef> inputs) {
        if (new HashSet<>(inputs).size() != inputs.size()) {
            throw invalid("输入资料中存在重复版本", "inputs");
        }
        return inputs.stream().flatMap(ref -> lookup(project, ref.assetId(), ref.version()).stream()).map(this::meta).toList();
    }

    public List<String> missingInputs(List<String> required, List<AssetRef> requested, List<FileMeta> available) {
        var missing = new LinkedHashSet<>(required);
        missing.removeAll(available.stream().map(FileMeta::assetId).toList());
        requested.stream().filter(ref -> available.stream().noneMatch(meta -> meta.assetId().equals(ref.assetId())
            && meta.version().equals(ref.version()))).map(AssetRef::assetId).forEach(missing::add);
        return List.copyOf(missing);
    }

    public Manifest registeredReplay(SessionIdentity identity, RunRequest run, List<FileMeta> inputs) {
        List<FileMeta> descriptions = inputs.stream().filter(file -> REPLAY_MANIFEST.equals(file.mediaType())).toList();
        if (descriptions.size() != 1 || descriptions.getFirst().byteSize() > MAX_MANIFEST_BYTES) {
            throw invalid("复演需要一份已登记的成果清单，大小不得超过 1 MiB", "inputs");
        }

        FileMeta description = descriptions.getFirst();
        Asset registered = data.requireAsset(identity, description.assetId(), description.version());
        Manifest manifest;
        try (var verified = data.verify(registered)) {
            manifest = json.readerFor(Manifest.class)
                .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readValue(verified.path().toFile());
        } catch (IOException failure) {
            throw invalid("成果清单格式有误", "manifest");
        }
        if (manifest == null || !run.objectId().equals(manifest.objectId())
            || manifest.resultId() == null || !manifest.resultId().matches("[A-Za-z0-9][A-Za-z0-9._~-]*")
            || manifest.indexKind() == null || manifest.index() == null
            || !hasText(manifest.modelVersion()) || !hasText(manifest.gridVersion()) || !hasText(manifest.spatialRef())
            || !hasText(manifest.verticalDatum()) || !hasText(manifest.quantity()) || !hasText(manifest.unit())
            || manifest.files() == null || manifest.files().isEmpty()) {
            throw invalid("成果清单须声明当前运行对象、时次和索引口径", "manifest");
        }
        var times = new HashSet<java.time.Instant>();
        for (ManifestFilesInner frame : manifest.files()) {
            if (frame == null || frame.simulationTime() == null || !times.add(frame.simulationTime().toInstant())) {
                throw invalid("成果文件须绑定唯一时次", "simulationTime");
            }
            FileMeta file = frame.file();
            if (file == null || !hasText(file.assetId()) || !hasText(file.version()) || file.byteSize() == null
                || file.sha256() == null || !file.sha256().matches("[0-9a-fA-F]{64}") || !hasText(file.mediaType())) {
                throw invalid("成果文件须声明资产编号、版本、大小、类型与摘要", "files");
            }
            data.requireAsset(identity, file.assetId(), file.version());
        }
        return new Manifest(manifest.resultId(), "FILE-" + run.runId(), manifest.objectId(), manifest.modelVersion(),
            manifest.gridVersion(), manifest.spatialRef(), manifest.verticalDatum(), manifest.quantity(), manifest.unit(),
            manifest.indexKind(), manifest.files(), manifest.index());
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    public void verifyOffers(String project, String runId, String objectId, String taskId, List<Manifest> offers) {
        var seen = new HashSet<String>();
        for (Manifest offer : offers) {
            if (!taskId.equals(offer.taskId()) || !objectId.equals(offer.objectId()) || !seen.add(offer.resultId())
                || offer.files().isEmpty()) {
                throw invalid("专业成果清单与运行对象或任务不一致", "manifest");
            }
            boolean reused = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM result_record WHERE project_id=? AND result_id=? AND run_id<>?)
                """, Boolean.class, project, offer.resultId(), runId));
            if (reused) {
                throw new PlatformException(409, "VERSION_CONFLICT", "成果编号已登记给其他运行");
            }
            for (FileMeta file : offer.files().stream().map(ManifestFilesInner::file).distinct().toList()) {
                try (var verified = data.verify(approvedAsset(project, file))) {
                    if (!Files.isRegularFile(verified.path())) {
                        throw new DigestMismatch(file.assetId());
                    }
                    if (offer.indexKind() == Manifest.IndexKindEnum.TWIN_METRIC) {
                        TwinMetricTable.read(json.readTree(verified.path().toFile()), offer.index());
                    }
                } catch (IOException failure) {
                    throw invalid("对象指标文件必须是有效 JSON", "files");
                } catch (PlatformException failure) {
                    if ("ASSET_INTEGRITY_MISMATCH".equals(failure.code()) || failure.status().value() == 404) {
                        throw new DigestMismatch(file.assetId());
                    }
                    throw failure;
                }
            }
        }
    }

    public void persistOffers(String project, String runId, List<Manifest> offers) {
        for (Manifest offer : offers) {
            jdbc.update("""
                INSERT INTO result_record (project_id,result_id,run_id,object_id,model_ver,grid_ver,quantity,native_unit,manifest_json)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, project, offer.resultId(), runId, offer.objectId(), offer.modelVersion(), offer.gridVersion(),
                offer.quantity(), offer.unit(), encode(offer));
            for (ManifestFilesInner frame : offer.files()) {
                FileMeta file = frame.file();
                jdbc.update("INSERT INTO result_frame (project_id,result_id,simulation_time,asset_id,asset_ver) VALUES (?,?,?,?,?)",
                    project, offer.resultId(), frame.simulationTime().withOffsetSameInstant(ZoneOffset.UTC).toString(),
                    file.assetId(), file.version());
            }
        }
    }

    public List<String> resultIds(String project, String runId) {
        return jdbc.queryForList("SELECT result_id FROM result_record WHERE project_id=? AND run_id=? ORDER BY result_id",
            String.class, project, runId);
    }

    public List<ReadyResultEntry> listReady(SessionIdentity identity, String resultId) {
        if (!identity.allObjects() && identity.objectIds().isEmpty()) return List.of();
        var params = new MapSqlParameterSource("project", identity.projectId()).addValue("id", resultId);
        String scope = "";
        if (!identity.allObjects()) {
            scope = " AND r.object_id IN (:allowed)";
            params.addValue("allowed", identity.objectIds());
        }
        return new NamedParameterJdbcTemplate(jdbc).query("""
            SELECT r.result_id,r.run_id,r.grid_ver,r.native_unit
            FROM result_record r JOIN business_run b USING (project_id,run_id)
            WHERE r.project_id=:project AND b.ingest='ready' AND (CAST(:id AS text) IS NULL OR r.result_id=:id)
            """ + scope + " ORDER BY r.result_id", params, (row, n) ->
            new ReadyResultEntry(row.getString(1), row.getString(2), row.getString(3), row.getString(4)));
    }

    public Manifest manifest(SessionIdentity identity, String resultId) {
        Manifest result = jdbc.query("""
            SELECT r.manifest_json FROM result_record r JOIN business_run b USING (project_id,run_id)
            WHERE r.project_id=? AND r.result_id=? AND b.ingest='ready'
            """, (row, n) -> decode(row.getString(1), Manifest.class), identity.projectId(), resultId).stream().findFirst()
            .orElseThrow(() -> new PlatformException(404, "NOT_FOUND", "找不到已接收的成果"));
        identity.requireObject(identity.projectId(), result.objectId());
        return result;
    }

    public Manifest manifestWithFileNames(SessionIdentity identity, String resultId) {
        Manifest source = manifest(identity, resultId);
        var names = new HashMap<AssetRef, java.util.Optional<String>>();
        var frames = source.files().stream().map(frame -> {
            var file = frame.file();
            var key = new AssetRef(file.assetId(), file.version());
            var name = names.computeIfAbsent(key, ref -> data.readableFilename(identity, ref.assetId(), ref.version()));
            return new ManifestFilesInner(frame.simulationTime(), file, name.orElse(null));
        }).toList();
        return new Manifest(source.resultId(), source.taskId(), source.objectId(), source.modelVersion(),
            source.gridVersion(), source.spatialRef(), source.verticalDatum(), source.quantity(), source.unit(),
            source.indexKind(), frames, source.index());
    }

    public GridNodeSampler rasterFrame(SessionIdentity identity, Manifest manifest, OffsetDateTime time) {
        identity.requireObject(identity.projectId(), manifest.objectId());
        var frame = manifest.files().stream().filter(item -> item.simulationTime().isEqual(time)).findFirst()
            .orElseThrow(() -> invalid("成果未生成该时刻的栅格文件", "simulationTime"));
        try (var verified = data.verify(approvedAsset(identity.projectId(), frame.file()));
             var reader = Files.newBufferedReader(verified.path())) {
            return GridNodeSampler.readAsc(reader);
        } catch (DigestMismatch mismatch) {
            throw new PlatformException(422, "ASSET_INTEGRITY_MISMATCH", "栅格文件与已接收成果不一致");
        } catch (IOException failure) {
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "无法读取栅格原文件");
        }
    }

    public Sample sample(SessionIdentity identity, String resultId, OffsetDateTime time, String object,
                         String grid, Integer row, Integer col, Integer node) {
        Manifest manifest = manifest(identity, resultId);
        identity.requireObject(identity.projectId(), object);
        if (!manifest.gridVersion().equals(grid)) {
            throw new PlatformException(422, "GRID_MISMATCH", "采样值须使用成果清单对应的网格版本", List.of("gridVersion"));
        }
        if (!manifest.objectId().equals(object) && !descendant(identity.projectId(), object, manifest.objectId())) {
            throw invalid("点选对象不属于成果范围", "objectId");
        }
        Manifest.IndexKindEnum kind = manifest.indexKind();
        String label = requireIndex(kind, row, col, node);
        String displayUnit = kind == Manifest.IndexKindEnum.NODE && "m".equals(manifest.unit()) ? "mm" : manifest.unit();
        var frame = manifest.files().stream().filter(item -> item.simulationTime().isEqual(time)).findFirst();
        if (frame.isEmpty()) {
            return new Sample(resultId, object, time, grid, manifest.quantity(), null, manifest.unit(), null, displayUnit,
                Sample.QualityEnum.NOT_COMPUTED, label);
        }

        BigDecimal value;
        try (var verified = data.verify(approvedAsset(identity.projectId(), frame.get().file()))) {
            if (kind == Manifest.IndexKindEnum.RASTER) {
                try (var reader = Files.newBufferedReader(verified.path())) {
                    value = GridNodeSampler.readAsc(reader).sampleCell(row, col).value();
                } catch (IllegalArgumentException badCell) {
                    throw invalid("行列号超出网格覆盖范围", "row", "col");
                }
            } else {
                JsonNode file = json.readTree(verified.path().toFile());
                value = switch (kind) {
                    case NODE -> sampleNode(file, object, node, time);
                    case CURVE -> sampleCurve(file, object, time);
                    case TWIN_METRIC -> TwinMetricTable.read(file, manifest.index()).get(object);
                    case RASTER -> throw new IllegalStateException("Raster already handled");
                };
            }
        } catch (IOException failure) {
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "无法读取成果原文件");
        }
        BigDecimal display = value != null && !displayUnit.equals(manifest.unit())
            ? value.movePointRight(3) : value;
        return new Sample(resultId, object, time, grid, manifest.quantity(), value, manifest.unit(), display, displayUnit,
            value == null ? Sample.QualityEnum.NO_DATA : Sample.QualityEnum.VALID, label);
    }

    private String requireIndex(Manifest.IndexKindEnum kind, Integer row, Integer col, Integer node) {
        return switch (kind) {
            case RASTER -> {
                if (row == null || col == null || node != null || row < 1 || col < 1) {
                    throw invalid("栅格采样须提供正整数行列号", "row", "col");
                }
                yield "row=" + row + ",col=" + col;
            }
            case NODE -> {
                if (node == null || row != null || col != null || node < 1) {
                    throw invalid("结构采样须提供节点号", "node");
                }
                yield "node=" + node;
            }
            case CURVE, TWIN_METRIC -> {
                if (row != null || col != null || node != null) {
                    throw invalid("曲线与对象指标按对象和时刻采样", "row", "col", "node");
                }
                yield "objectId";
            }
        };
    }

    private static BigDecimal sampleNode(JsonNode file, String object, Integer node, OffsetDateTime time) {
        if (file.path("node").intValue() != node || !object.equals(file.path("objectId").asText())) {
            throw invalid("该结构对象不存在此节点", "node");
        }
        return sampleCurve(file, object, time);
    }

    private static BigDecimal sampleCurve(JsonNode file, String object, OffsetDateTime time) {
        if (!object.equals(file.path("objectId").asText())) {
            throw invalid("该对象不属于当前原值曲线", "objectId");
        }
        for (JsonNode point : file.path("frames")) {
            if (OffsetDateTime.parse(point.path(0).asText()).isEqual(time) && point.path(1).isNumber()) {
                return point.path(1).decimalValue();
            }
        }
        return null;
    }

    private boolean descendant(String project, String object, String root) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
            WITH RECURSIVE parents(id) AS (
                SELECT CAST(? AS TEXT)
                UNION
                SELECT relation.parent_id FROM object_relation relation JOIN parents ON relation.child_id=parents.id
                WHERE relation.project_id=? AND relation.valid_to IS NULL
            ) SELECT EXISTS(SELECT 1 FROM parents WHERE id=?)
            """, Boolean.class, object, project, root));
    }

    private Asset approvedAsset(String project, FileMeta file) {
        Asset asset = lookup(project, file.assetId(), file.version()).orElseThrow(() -> new DigestMismatch(file.assetId()));
        if (file.byteSize().longValue() != asset.bytes() || !file.mediaType().equals(asset.mediaType())
            || !file.sha256().equalsIgnoreCase(asset.sha256())) {
            throw new DigestMismatch(file.assetId());
        }
        return asset;
    }

    private Optional<Asset> lookup(String project, String assetId, String version) {
        return jdbc.query("""
            SELECT asset_id,version,media_type,byte_size,sha256,storage_key,scope
            FROM asset_version WHERE project_id=? AND asset_id=? AND version=?
            """, (row, ignored) -> new Asset(row.getString(1), row.getString(2), row.getString(3), row.getLong(4),
            row.getString(5), row.getString(6), row.getString(7)), project, assetId, version).stream().findFirst();
    }

    private FileMeta meta(Asset asset) {
        if (asset.bytes() > Integer.MAX_VALUE) {
            throw invalid("文件长度超过专业契约范围", asset.id());
        }
        return new FileMeta(asset.id(), asset.version(), (int) asset.bytes(), asset.sha256(), asset.mediaType());
    }

    private String encode(Manifest value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot encode professional manifest", failure);
        }
    }

    private <T> T decode(String value, Class<T> type) {
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot decode professional manifest", failure);
        }
    }

    private static PlatformException invalid(String message, String... fields) {
        return new PlatformException(422, "INVALID_REQUEST", message, List.of(fields));
    }

    static final class DigestMismatch extends RuntimeException {
        private final String assetId;

        DigestMismatch(String assetId) {
            this.assetId = assetId;
        }

        String assetId() {
            return assetId;
        }
    }
}
