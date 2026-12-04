package com.tongji.is3.poc.offline;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.analysis.AnalysisResultStore;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.IdempotencyAspect;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.AssetRef;
import com.tongji.is3.poc.generated.model.FileMeta;
import com.tongji.is3.poc.generated.model.ModelPackage;
import com.tongji.is3.poc.generated.model.RunRequest;
import com.tongji.is3.poc.generated.model.Sync;
import com.tongji.is3.poc.generated.model.SyncState;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

@Service
public class SyncBatchService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final OfflinePackageService packages;
    private final OfflineFileStore files;
    private final AnalysisResultStore results;
    private final AuditEventStore audit;
    private final String scope;

    public SyncBatchService(JdbcTemplate jdbc, ObjectMapper json, OfflinePackageService packages, OfflineFileStore files,
                            AnalysisResultStore results, AuditEventStore audit, @Value("${is3.mode:local}") String mode) {
        this.jdbc = jdbc;
        this.json = json;
        this.packages = packages;
        this.files = files;
        this.results = results;
        this.audit = audit;
        this.scope = "sandbox".equals(mode) ? "sandbox" : "project";
    }

    @Transactional
    public SyncState begin(SessionIdentity session, Sync manifest, Instant now) {
        String project = session.projectId();
        session.requireObject(project, manifest.objectId());
        lock(project, manifest.batchId());
        String body = encode(manifest);
        String hash = digest(body);
        Batch prior = find(project, manifest.batchId());
        if (prior != null) {
            session.requireObject(project, prior.manifest().objectId());
            if (!prior.digest().equals(hash)) {
                throw conflict("该批次编号已用于其他来源或选传清单");
            }
            SyncState state = describe(project, prior);
            return "accepted".equals(prior.status())
                ? new SyncState(state.batchId(), SyncState.StateEnum.ALREADY_RECEIVED, state.verifiedFiles(), state.missing())
                : state;
        }
        ModelPackage permit = requirePermit(session, manifest, now);
        requireEvent(project, manifest.eventId());
        Map<AssetRef, FileMeta> selected = validateManifest(manifest, permit.assets().stream().map(SyncBatchService::reference).toList());
        String envelope = encode(new BatchEnvelope(permit.packageId(), manifest));
        jdbc.update("""
            INSERT INTO sync_batch (project_id,origin_node,batch_id,local_run_id,digest,status,manifest_json)
            VALUES (?,?,?,?,?,'waitingFiles',?)
            """, project, manifest.originNode(), manifest.batchId(), manifest.runId(), hash, envelope);
        for (FileMeta item : selected.values()) {
            jdbc.update("""
                INSERT INTO offline_sync_file (project_id,batch_id,asset_id,asset_ver,byte_size,sha256,media_type)
                VALUES (?,?,?,?,?,?,?)
                """, project, manifest.batchId(), item.assetId(), item.version(), item.byteSize(), item.sha256(), item.mediaType());
        }
        return describe(project, new Batch(manifest, permit.packageId(), hash, "waitingFiles"));
    }

    @Transactional
    public SyncState put(SessionIdentity session, String batchId, String id, String version, Resource body, Instant now) {
        String project = session.projectId();
        lock(project, batchId);
        Batch batch = requireBatch(session, batchId);
        var chosen = entries(project, batchId).stream()
            .filter(file -> id.equals(file.meta().assetId()) && version.equals(file.meta().version())).findFirst()
            .orElseThrow(() -> notFound("该文件版本不在选传清单中"));
        if ("accepted".equals(batch.status())) {
            files.verifyAndStore(project, chosen.meta(), body, chosen.storageKey());
            return describe(project, batch);
        }
        ModelPackage permit = packages.frozenPermit(session, batch.packageId(), batch.manifest().originNode(),
            batch.manifest().objectId(), serviceKey(batch.manifest()), now);
        String key = files.verifyAndStore(project, chosen.meta(), body, chosen.storageKey());
        if (chosen.storageKey() == null) {
            jdbc.update("""
                UPDATE offline_sync_file SET storage_key=? WHERE project_id=? AND batch_id=? AND asset_id=? AND asset_ver=?
                """, key, project, batchId, id, version);
        }
        List<StagedFile> staged = entries(project, batchId);
        if (staged.stream().allMatch(file -> file.storageKey() != null)) {
            accept(session, batch, permit, staged);
            return new SyncState(batchId, SyncState.StateEnum.ACCEPTED, staged.size(), List.of());
        }
        return describe(project, batch);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public SyncState status(SessionIdentity session, String batchId) {
        return describe(session.projectId(), requireBatch(session, batchId));
    }

    private void accept(SessionIdentity session, Batch batch, ModelPackage permit, List<StagedFile> staged) {
        String project = session.projectId();
        Sync manifest = batch.manifest();
        for (StagedFile file : staged) {
            files.register(project, file.meta(), file.storageKey(), scope);
        }
        var result = manifest.resultManifest();
        OffsetDateTime firstFrame = result.files().stream().map(frame -> frame.simulationTime())
            .min(OffsetDateTime.timeLineOrder()).orElseThrow().withOffsetSameInstant(ZoneOffset.UTC);
        // The returned manifest supplies the local snapshot ID and first result frame, not a copy of the vehicle inputs.
        var request = new RunRequest(manifest.runId(), manifest.eventId(), manifest.serviceId(), manifest.serviceVersion(),
            manifest.objectId(), firstFrame, manifest.snapshotId(), List.of(), null, null, null);
        var snapshot = new VehicleSnapshot(manifest.originNode() + ":" + manifest.batchId(), request, List.of(), List.of());
        try {
            jdbc.update("""
                INSERT INTO business_run (project_id,run_id,event_id,object_id,service_id,service_ver,snapshot_id,
                  snapshot_json,scenario_start,origin_node,sync_batch_id,task_id,compute,ingest,display_state,revision)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,'succeeded','ready','pending',1)
                """, project, manifest.runId(), manifest.eventId(), manifest.objectId(), manifest.serviceId(),
                manifest.serviceVersion(), manifest.snapshotId(), encode(snapshot), firstFrame.toString(),
                manifest.originNode(), manifest.batchId(), result.taskId());
            results.persistOffers(project, manifest.runId(), List.of(result));
        } catch (DuplicateKeyException error) {
            throw conflict("车载运行、任务或成果编号已用于其他记录");
        }
        jdbc.update("UPDATE sync_batch SET status='accepted' WHERE project_id=? AND batch_id=?", project, manifest.batchId());
        audit.append(project, manifest.batchId(), session.principal(), "offlineBatchAccepted", json.createObjectNode()
            .put("originNode", manifest.originNode()).put("localRunId", manifest.runId()).put("packageId", permit.packageId())
            .put("verifiedFiles", staged.size()));
    }

    public static Map<AssetRef, FileMeta> validateManifest(Sync request, List<AssetRef> permittedAssets) {
        if (request.batchId().isBlank() || request.originNode().isBlank() || request.runId().isBlank()
            || request.snapshotId().isBlank()) {
            throw invalid("请填写来源节点、批次号、本地运行和快照编号");
        }
        var manifest = request.resultManifest();
        if (!request.objectId().equals(manifest.objectId()) || manifest.files().isEmpty() || request.files().isEmpty()) {
            throw invalid("成果对象和选传文件须与车载运行一致");
        }
        Map<AssetRef, FileMeta> selected = new HashMap<>();
        for (FileMeta item : request.files()) {
            if (item == null || item.assetId().isBlank() || item.version().isBlank() || item.byteSize() < 0
                || !item.sha256().matches("[0-9a-f]{64}")) {
                throw invalid("文件清单缺少有效的版本、大小或 SHA-256");
            }
            if (item.byteSize() > OfflineFileStore.MAX_FILE_BYTES) {
                throw OfflineFileStore.tooLarge();
            }
            try {
                MediaType.parseMediaType(item.mediaType());
            } catch (IllegalArgumentException error) {
                throw invalid("选传文件类型不正确");
            }
            if (selected.putIfAbsent(reference(item), item) != null) {
                throw invalid("选传文件版本不能重复");
            }
        }
        var declared = new HashSet<>(request.assetRefs());
        if (declared.size() != request.assetRefs().size() || !declared.equals(selected.keySet())) {
            throw invalid("需上传的文件版本与选传清单不一致");
        }
        var timeline = new HashSet<Instant>();
        var used = new HashSet<AssetRef>();
        for (var frame : manifest.files()) {
            if (frame == null || frame.file() == null || frame.simulationTime() == null || !timeline.add(frame.simulationTime().toInstant())) {
                throw invalid("成果帧的时间不能重复或留空");
            }
            AssetRef ref = reference(frame.file());
            if (!frame.file().equals(selected.get(ref))) {
                throw invalid("成果帧与申报文件的版本、大小或摘要不一致");
            }
            used.add(ref);
        }
        AssetRef mapping = manifest.index().mappingAsset();
        if (mapping != null) {
            if (selected.containsKey(mapping)) {
                used.add(mapping);
            } else if (!permittedAssets.contains(mapping)) {
                throw invalid("成果索引需要离线包中已授权的资产版本");
            }
        }
        if (!selected.keySet().equals(used)) {
            throw invalid("选传清单包含成果未引用的文件");
        }
        return Map.copyOf(selected);
    }

    private void requireEvent(String project, String eventId) {
        Boolean event = jdbc.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM event_record WHERE project_id=? AND event_id=?)
            """, Boolean.class, project, eventId);
        if (!Boolean.TRUE.equals(event)) {
            throw invalid("无法在固定端核对车辆成果引用的事件");
        }
    }

    private ModelPackage requirePermit(SessionIdentity session, Sync batch, Instant now) {
        return packages.permit(session, batch.originNode(), batch.objectId(), serviceKey(batch), now);
    }

    private static String serviceKey(Sync batch) {
        return batch.serviceId() + "@" + batch.serviceVersion();
    }

    private static AssetRef reference(FileMeta file) {
        return new AssetRef(file.assetId(), file.version());
    }

    private SyncState describe(String project, Batch batch) {
        List<StagedFile> staged = entries(project, batch.manifest().batchId());
        var missing = staged.stream().filter(file -> file.storageKey() == null).map(file -> reference(file.meta())).toList();
        return new SyncState(batch.manifest().batchId(), SyncState.StateEnum.fromValue(batch.status()),
            staged.size() - missing.size(), missing);
    }

    private List<StagedFile> entries(String project, String batch) {
        return jdbc.query("""
            SELECT asset_id,asset_ver,byte_size,sha256,media_type,storage_key FROM offline_sync_file
            WHERE project_id=? AND batch_id=? ORDER BY asset_id,asset_ver
            """, (row, index) -> new StagedFile(new FileMeta(row.getString(1), row.getString(2), row.getInt(3),
            row.getString(4), row.getString(5)), row.getString(6)), project, batch);
    }

    private Batch requireBatch(SessionIdentity session, String id) {
        Batch batch = find(session.projectId(), id);
        if (batch == null) {
            throw notFound("找不到本项目中的选传批次");
        }
        session.requireObject(session.projectId(), batch.manifest().objectId());
        return batch;
    }

    private Batch find(String project, String id) {
        return jdbc.query("SELECT digest,status,manifest_json FROM sync_batch WHERE project_id=? AND batch_id=?", (row, index) -> {
            var data = decode(row.getString("manifest_json"));
            return new Batch(data.manifest(), data.packageId(), row.getString("digest"), row.getString("status"));
        }, project, id).stream().findFirst().orElse(null);
    }

    private void lock(String project, String id) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", result -> null,
            "is3:offline-batch:" + project.length() + ":" + project + id);
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Cannot persist offline batch", error);
        }
    }

    private BatchEnvelope decode(String value) {
        try {
            return json.readValue(value, BatchEnvelope.class);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Invalid persisted offline batch", error);
        }
    }

    private static String digest(String body) {
        return IdempotencyAspect.canonicalBodySha256(body.getBytes(StandardCharsets.UTF_8));
    }

    private static PlatformException conflict(String message) {
        return new PlatformException(409, "VERSION_CONFLICT", message);
    }

    private static PlatformException invalid(String message) {
        return new PlatformException(422, "INVALID_OFFLINE_BATCH", message);
    }

    private static PlatformException notFound(String message) {
        return new PlatformException(404, "NOT_FOUND", message);
    }

    private record Batch(Sync manifest, String packageId, String digest, String status) {}
    private record BatchEnvelope(String packageId, Sync manifest) {}
    private record StagedFile(FileMeta meta, String storageKey) {}
    private record VehicleSnapshot(String requestKey, RunRequest run, List<FileMeta> inputFiles, List<String> missing) {}
}
