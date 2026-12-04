package com.tongji.is3.poc.twin;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.AssetRef;
import com.tongji.is3.poc.generated.model.ModelJobRequest;
import com.tongji.is3.poc.queue.WorkQueueLeaseWorker;
import com.tongji.is3.poc.queue.WorkQueueLeaseWorker.Lease;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
public class ModelConversionWorker {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final DataServiceAdapter assets;
    private final WorkQueueLeaseWorker queue;
    private final AuditEventStore audit;
    private final String executable;
    private final AtomicBoolean busy = new AtomicBoolean();
    private final java.util.concurrent.ExecutorService executor = Executors.newSingleThreadExecutor(
        Thread.ofVirtual().name("is3-model-conversion").factory());

    public ModelConversionWorker(JdbcTemplate jdbc, ObjectMapper json, DataServiceAdapter assets,
        WorkQueueLeaseWorker queue, AuditEventStore audit, @Value("${is3.models.converter:/usr/local/bin/is3-fbx}") String executable) {
        this.jdbc = jdbc;
        this.json = json;
        this.assets = assets;
        this.queue = queue;
        this.audit = audit;
        this.executable = executable;
    }

    @Scheduled(fixedDelayString = "${is3.models.poll-ms:3000}")
    public void schedule() {
        if (!busy.compareAndSet(false,true)) return;
        executor.submit(() -> {
            try { processOne(); }
            catch (RuntimeException e) {
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("模型调度暂未完成，下一轮重试：{}", e.getClass().getSimpleName());
            } finally { busy.set(false); }
        });
    }

    @PreDestroy
    public void stop() { executor.shutdownNow(); }

    public void processOne() {
        jdbc.update("""
            WITH exhausted AS (
              UPDATE model_job j SET state='failed' FROM work_queue q WHERE q.project_id=j.project_id AND q.job_id=j.job_id
                AND q.kind='model.fbx' AND q.state='held' AND j.state IN ('queued','running')
              RETURNING j.project_id,j.model_id,j.version)
            UPDATE config_version c SET config_json=jsonb_set(c.config_json::jsonb,'{message}',to_jsonb(CAST(? AS text)))::text
              FROM exhausted e WHERE c.project_id=e.project_id AND c.config_id='model:' || e.model_id AND c.version=e.version
            """, "多次执行中断，可核对原件后重试");
        List<String> projects = jdbc.queryForList("""
            SELECT project_id FROM work_queue WHERE kind='model.fbx'
            AND ((state='queued' AND available_at<=now()) OR (state='leased' AND lease_until<=now()))
            GROUP BY project_id ORDER BY min(COALESCE(lease_until,available_at)), project_id LIMIT 8
            """,String.class);
        for (String project : projects) {
            var claim = queue.claim(project,"model.fbx",Duration.ofMinutes(5));
            if (claim.isPresent()) { convert(claim.get()); return; }
        }
    }

    private void convert(Lease lease) {
        Path directory = null;
        try {
            var request = json.readValue(lease.payloadJson(),ModelJobRequest.class);
            var identity = new SessionIdentity(lease.projectId(),"model-converter",Set.of("worker"),Set.of(),true);
            jdbc.update("""
                UPDATE model_job j SET state='running' FROM work_queue q WHERE j.project_id=? AND j.job_id=?
                AND q.project_id=j.project_id AND q.job_id=j.job_id AND q.state='leased' AND q.attempts=?
                """, lease.projectId(), lease.jobId(), lease.attempt());
            var ref = request.sourceAsset();
            var source = assets.requireAsset(identity,ref.assetId(),ref.version());
            directory = Files.createTempDirectory("is3-model-conversion-");
            var output = directory.resolve("model.glb");
            try (var verified = assets.verify(source)) {
                var receipt = runNative(verified.path(),output,source.sha256());
                queue.complete(lease,() -> publish(identity,request,source,output,receipt));
            }
        } catch (PlatformException e) {
            if (e.status().is4xxClientError() || queue.isLastAttempt(lease)) fail(lease,e.getMessage());
            else queue.retry(lease,Duration.ofSeconds(10L*lease.attempt()));
        } catch (IOException | RuntimeException e) {
            if (queue.isLastAttempt(lease)) fail(lease,"转换器或存储暂不可用，可检查后重试");
            else queue.retry(lease,Duration.ofSeconds(10L*lease.attempt()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            queue.retry(lease,Duration.ZERO);
        } finally {
            if (directory != null) {
                for (String name : List.of("model.glb","model.glb.bin","receipt.json","process.log")) {
                    try { Files.deleteIfExists(directory.resolve(name)); } catch (IOException ignored) { }
                }
                try { Files.deleteIfExists(directory); } catch (IOException ignored) { }
            }
        }
    }

    private Receipt runNative(Path input, Path output, String sha) throws IOException, InterruptedException {
        Path receipt = output.resolveSibling("receipt.json");
        Path log = output.resolveSibling("process.log");
        Process process = new ProcessBuilder(executable,input.toString(),output.toString(),receipt.toString(),sha)
            .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            if (!process.waitFor(150,TimeUnit.SECONDS)) throw new IOException("模型转换超时");
            if (process.exitValue()!=0) {
                String error;
                try (var stream = Files.newInputStream(log)) { error = new String(stream.readNBytes(512),StandardCharsets.UTF_8).strip(); }
                throw new PlatformException(422,"INVALID_MODEL",error.isEmpty() ? "原件不能转换为工程网格" : error);
            }
            var result = json.readValue(receipt.toFile(),Receipt.class);
            if (!sha.equals(result.sourceSha256()) || result.components()==null || result.meshes()<1
                || result.triangles()<1 || result.components().size()!=result.meshes()
                || !result.converter().startsWith("ufbx-") || Files.size(output) < 24) {
                throw new IOException("转换回执与原件不一致");
            }
            return result;
        } finally {
            if (process.isAlive()) { process.destroyForcibly(); process.waitFor(10,TimeUnit.SECONDS); }
        }
    }

    private void publish(SessionIdentity identity, ModelJobRequest request, DataServiceAdapter.Asset source,
                         Path output, Receipt receipt) {
        // 作业标识在项目内唯一；相同作业恢复后沿用同一产物版本。
        String id = "GLB-"+UUID.nameUUIDFromBytes(request.jobId().getBytes(StandardCharsets.UTF_8));
        var file = assets.storeModelOutput(identity,id,request.version(),new FileSystemResource(output),source);
        var config = new TwinGroupService.ModelConfiguration(request,receipt.components(),source.sha256(),
            new AssetRef(file.assetId(),file.version()),file.sha256(),receipt.converter(),null);
        var data = json.valueToTree(config);
        jdbc.update("UPDATE config_version SET state='published',config_json=? WHERE project_id=? AND config_id=? AND version=?",
            data.toString(),identity.projectId(),"model:"+request.modelId(),request.version());
        jdbc.update("UPDATE model_job SET state='published' WHERE project_id=? AND job_id=?",identity.projectId(),request.jobId());
        var event = json.createObjectNode().put("inputSha256",source.sha256()).put("outputSha256",file.sha256())
            .put("outputAsset",file.assetId()).put("converter",receipt.converter()).put("meshes",receipt.meshes())
            .put("triangles",receipt.triangles()).put("version",request.version());
        event.set("boundsMeters",json.valueToTree(receipt.boundsMeters()));
        audit.append(identity.projectId(),request.jobId(),identity.principal(),"modelConversionPublished",event);
    }

    private void fail(Lease lease, String message) {
        queue.complete(lease,() -> {
            jdbc.update("""
                UPDATE config_version c SET config_json=jsonb_set(c.config_json::jsonb,'{message}',to_jsonb(CAST(? AS text)))::text
                FROM model_job j WHERE j.project_id=? AND j.job_id=? AND c.project_id=j.project_id
                AND c.config_id='model:' || j.model_id AND c.version=j.version
                """,message,lease.projectId(),lease.jobId());
            jdbc.update("UPDATE model_job SET state='failed' WHERE project_id=? AND job_id=?",lease.projectId(),lease.jobId());
            audit.append(lease.projectId(),lease.jobId(),"model-converter","modelConversionFailed",json.createObjectNode().put("message",message));
        });
    }

    record Receipt(String sourceSha256, String converter, Map<String,String> components, int meshes,
                   long triangles, List<List<Double>> boundsMeters) {}
}
