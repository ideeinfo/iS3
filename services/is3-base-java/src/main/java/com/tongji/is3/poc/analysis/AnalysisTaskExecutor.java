package com.tongji.is3.poc.analysis;

import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.queue.WorkQueueLeaseWorker;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

@Component
class AnalysisTaskExecutor {
    private static final Logger LOG = LoggerFactory.getLogger(AnalysisTaskExecutor.class);
    private static final Duration LEASE_TIME = Duration.ofSeconds(90);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final WorkQueueLeaseWorker queue;
    private final AnalysisTasks tasks;
    private final AnalysisWorkerClient worker;
    private final DataServiceAdapter files;
    private final Semaphore capacity = new Semaphore(2);
    private final java.util.concurrent.ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    AnalysisTaskExecutor(JdbcTemplate jdbc, PlatformTransactionManager tx, WorkQueueLeaseWorker queue,
                         AnalysisTasks tasks, AnalysisWorkerClient worker, DataServiceAdapter files) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(tx);
        this.queue = queue;
        this.tasks = tasks;
        this.worker = worker;
        this.files = files;
    }

    @Scheduled(fixedDelayString = "${is3.compute.poll-ms:800}")
    void dispatch() {
        if (!worker.configured() || executor.isShutdown() || !capacity.tryAcquire()) return;
        executor.submit(() -> {
            try {
                dispatchOne();
            } catch (RuntimeException failure) {
                LOG.warn("计算任务队列轮询失败，异常类型={}", failure.getClass().getSimpleName());
            } finally {
                capacity.release();
            }
        });
    }

    @PreDestroy
    void close() {
        executor.shutdownNow();
    }

    boolean dispatchOne() {
        var projects = jdbc.queryForList("""
            SELECT project_id FROM work_queue WHERE kind=?
            AND (state='queued' AND available_at<=now() OR state='leased' AND lease_until<=now())
            GROUP BY project_id ORDER BY min(CASE WHEN state='leased' THEN lease_until ELSE available_at END)
            LIMIT 32
            """, String.class, AnalysisTasks.QUEUE_KIND);
        for (String project : projects) {
            var next = queue.claim(project, AnalysisTasks.QUEUE_KIND, LEASE_TIME);
            if (next.isPresent()) {
                process(next.get());
                return true;
            }
            recordExhausted(project);
        }
        return false;
    }

    private void process(WorkQueueLeaseWorker.Lease lease) {
        UUID id = UUID.fromString(lease.businessRef());
        String project = lease.projectId();
        transaction.executeWithoutResult(status -> {
            jdbc.update("""
                UPDATE analysis_task_attempt SET finished_at=now(),outcome='interrupted',error_code='LEASE_EXPIRED'
                WHERE project_id=? AND queue_job_id=? AND attempt<? AND finished_at IS NULL
                """, project, lease.jobId(), lease.attempt());
            jdbc.update("""
                INSERT INTO analysis_task_attempt (project_id,task_id,queue_job_id,attempt)
                VALUES (?,?,?,?) ON CONFLICT DO NOTHING
                """, project, id, lease.jobId(), lease.attempt());
        });
        try {
            var task = tasks.find(project, id);
            if (!lease.jobId().equals(task.queueJobId())) return;
            var identity = new SessionIdentity(project, "IS3-ANALYSIS-WORKER", Set.of("worker"), Set.of(), true);
            var asset = files.requireAsset(identity, task.input().assetId(), task.input().version());
            if (!task.inputSha256().equals(asset.sha256()) || asset.bytes() > AnalysisWorkerClient.MAX_INPUT_BYTES) {
                failed(lease, id, "ANALYSIS_INPUT_CHANGED", false);
                return;
            }
            byte[] data;
            try (var verified = files.verify(asset)) {
                data = Files.readAllBytes(verified.path());
            }
            byte[] output = worker.run(task, data).toString().getBytes(StandardCharsets.UTF_8);
            queue.complete(lease, () -> {
                String result = "ANALYSIS-" + id;
                files.uploadBytes(identity, result, AnalysisTasks.RESULT_VERSION, output, "application/json", "project",
                    result + ".json");
                jdbc.update("""
                    UPDATE analysis_task SET result_asset_id=?,result_version=?,finished_at=now()
                    WHERE project_id=? AND task_id=? AND queue_job_id=?
                    """, result, AnalysisTasks.RESULT_VERSION, project, id, lease.jobId());
                finishAttempt(lease, "succeeded", null);
            });
        } catch (PlatformException failure) {
            failed(lease, id, failure.code(), failure.status().is5xxServerError());
        } catch (IOException failure) {
            failed(lease, id, "ANALYSIS_INPUT_UNAVAILABLE", true);
        } catch (RuntimeException failure) {
            LOG.warn("计算任务执行失败，任务={} 异常类型={}", id, failure.getClass().getSimpleName());
            failed(lease, id, "ANALYSIS_EXECUTION_FAILED", true);
        }
    }

    private void failed(WorkQueueLeaseWorker.Lease lease, UUID id, String code, boolean transientError) {
        if (!transientError) {
            queue.complete(lease, () -> markFailed(lease, id, code, true));
            return;
        }
        transaction.executeWithoutResult(status -> {
            if (queue.retry(lease, Duration.ofSeconds(lease.attempt() * 2L))) {
                markFailed(lease, id, code, queue.isLastAttempt(lease));
            }
        });
    }

    private void markFailed(WorkQueueLeaseWorker.Lease lease, UUID id, String code, boolean terminal) {
        finishAttempt(lease, "failed", code);
        if (terminal) {
            jdbc.update("UPDATE analysis_task SET finished_at=now() WHERE project_id=? AND task_id=? AND queue_job_id=?",
                lease.projectId(), id, lease.jobId());
        }
    }

    private void finishAttempt(WorkQueueLeaseWorker.Lease lease, String outcome, String error) {
        jdbc.update("""
            UPDATE analysis_task_attempt SET finished_at=now(),outcome=?,error_code=?
            WHERE project_id=? AND queue_job_id=? AND attempt=? AND finished_at IS NULL
            """, outcome, error, lease.projectId(), lease.jobId(), lease.attempt());
    }

    private void recordExhausted(String project) {
        transaction.executeWithoutResult(status -> {
            jdbc.update("""
                UPDATE analysis_task_attempt a SET finished_at=now(),outcome='interrupted',error_code='LEASE_EXPIRED'
                FROM work_queue q WHERE a.project_id=? AND (a.project_id,a.queue_job_id)=(q.project_id,q.job_id)
                  AND q.kind=? AND q.state='held' AND a.finished_at IS NULL
                """, project, AnalysisTasks.QUEUE_KIND);
            jdbc.update("""
                UPDATE analysis_task t SET finished_at=now() FROM work_queue q
                WHERE t.project_id=? AND (t.project_id,t.queue_job_id)=(q.project_id,q.job_id)
                  AND q.kind=? AND q.state='held' AND t.finished_at IS NULL
                """, project, AnalysisTasks.QUEUE_KIND);
        });
    }
}
