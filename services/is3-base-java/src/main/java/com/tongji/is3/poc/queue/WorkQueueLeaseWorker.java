package com.tongji.is3.poc.queue;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;

@Component
public class WorkQueueLeaseWorker {
    // Both selections skip locked rows. The attempt predicates keep the two updates disjoint.
    private static final String CLAIM = """
        WITH exhausted AS (
            SELECT project_id, job_id FROM work_queue
             WHERE project_id = ? AND kind = ? AND attempts >= ?
               AND (state = 'queued' OR (state = 'leased' AND lease_until <= ?))
             FOR UPDATE SKIP LOCKED
        ), hold_exhausted AS (
            UPDATE work_queue job SET state = 'held', lease_until = NULL
             FROM exhausted
             WHERE job.project_id = exhausted.project_id AND job.job_id = exhausted.job_id
        ), candidate AS (
            SELECT project_id, job_id FROM work_queue
             WHERE project_id = ? AND kind = ? AND attempts < ?
               AND ((state = 'queued' AND available_at <= ?) OR
                    (state = 'leased' AND lease_until <= ?))
             ORDER BY CASE WHEN state = 'leased' THEN lease_until ELSE available_at END, job_id
             LIMIT 1 FOR UPDATE SKIP LOCKED
        )
        UPDATE work_queue job
           SET state = 'leased', attempts = job.attempts + 1, lease_until = ?
          FROM candidate
         WHERE job.project_id = candidate.project_id AND job.job_id = candidate.job_id
         RETURNING job.project_id, job.job_id, job.kind, job.business_ref,
                   job.payload_json, job.attempts, job.lease_until
        """;

    private static final String ACTIVE_LEASE = """
        WITH current_lease AS (
            SELECT project_id, job_id FROM work_queue
             WHERE project_id = ? AND job_id = ? AND kind = ?
               AND state = 'leased' AND attempts = ? AND lease_until > ?
             FOR UPDATE SKIP LOCKED
        )
        """;

    private static final String UPDATE_ACTIVE_LEASE = """
          FROM current_lease
         WHERE job.project_id = current_lease.project_id AND job.job_id = current_lease.job_id
        """;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final Clock clock;
    private final int maxAttempts;

    public WorkQueueLeaseWorker(JdbcTemplate jdbc, PlatformTransactionManager transactionManager, Clock clock,
                                @Value("${is3.queue.max-attempts:3}") int maxAttempts) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.transaction = new TransactionTemplate(transactionManager);
        this.clock = Objects.requireNonNull(clock, "clock");
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be positive");
        }
        this.maxAttempts = maxAttempts;
    }

    public void enqueue(String projectId, String jobId, String kind, String businessRef, String payloadJson) {
        jdbc.update("""
            INSERT INTO work_queue (project_id, job_id, kind, business_ref, payload_json, state, available_at)
            VALUES (?, ?, ?, ?, ?, 'queued', ?)
            """, nonBlank(projectId, "projectId"), nonBlank(jobId, "jobId"), nonBlank(kind, "kind"),
            nonBlank(businessRef, "businessRef"), nonBlank(payloadJson, "payloadJson"), now());
    }

    public Optional<Lease> claim(String projectId, String kind, Duration leaseDuration) {
        nonBlank(projectId, "projectId");
        nonBlank(kind, "kind");
        OffsetDateTime now = now();
        OffsetDateTime expiresAt = leaseDeadline(now, leaseDuration);
        return jdbc.query(CLAIM, WorkQueueLeaseWorker::readLease,
            projectId, kind, maxAttempts, now, projectId, kind, maxAttempts, now, now, expiresAt)
            .stream().findFirst();
    }

    public Optional<Lease> renew(Lease lease, Duration leaseDuration) {
        Objects.requireNonNull(lease, "lease");
        OffsetDateTime now = now();
        OffsetDateTime expiresAt = leaseDeadline(now, leaseDuration);
        return jdbc.query(ACTIVE_LEASE + """
                UPDATE work_queue job SET lease_until = GREATEST(job.lease_until, ?)
                """ + UPDATE_ACTIVE_LEASE + """
                RETURNING job.project_id, job.job_id, job.kind, job.business_ref,
                          job.payload_json, job.attempts, job.lease_until
                """, WorkQueueLeaseWorker::readLease,
                lease.projectId(), lease.jobId(), lease.kind(), lease.attempt(), now, expiresAt)
            .stream().findFirst();
    }

    public boolean complete(Lease lease) {
        return finish(lease, null);
    }

    /**
     * Persists related database changes in the same transaction as completion, after securing the lease.
     */
    public boolean complete(Lease lease, Runnable persistResult) {
        return finish(lease, Objects.requireNonNull(persistResult, "persistResult"));
    }

    public boolean isLastAttempt(Lease lease) { return lease.attempt() >= maxAttempts; }

    public boolean retry(Lease lease, Duration backoff) {
        Objects.requireNonNull(lease, "lease");
        if (Objects.requireNonNull(backoff, "backoff").isNegative()) {
            throw new IllegalArgumentException("backoff must not be negative");
        }
        OffsetDateTime now = now();
        OffsetDateTime availableAt = now.plus(backoff).truncatedTo(ChronoUnit.MICROS);
        return jdbc.update(ACTIVE_LEASE + """
                UPDATE work_queue job
                   SET state = CASE WHEN job.attempts >= ? THEN 'held' ELSE 'queued' END,
                       lease_until = NULL, available_at = ?
                """ + UPDATE_ACTIVE_LEASE,
            lease.projectId(), lease.jobId(), lease.kind(), lease.attempt(), now, maxAttempts, availableAt) == 1;
    }

    private boolean finish(Lease lease, Runnable persistResult) {
        Objects.requireNonNull(lease, "lease");
        return Boolean.TRUE.equals(transaction.execute(status -> {
            boolean changed = jdbc.update(ACTIVE_LEASE + """
                    UPDATE work_queue job SET state = 'done', lease_until = NULL
                    """ + UPDATE_ACTIVE_LEASE,
                lease.projectId(), lease.jobId(), lease.kind(), lease.attempt(), now()) == 1;
            if (changed && persistResult != null) {
                persistResult.run();
            }
            return changed;
        }));
    }

    private OffsetDateTime now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC);
    }

    private static OffsetDateTime leaseDeadline(OffsetDateTime now, Duration duration) {
        OffsetDateTime deadline = now.plus(Objects.requireNonNull(duration, "leaseDuration"))
            .truncatedTo(ChronoUnit.MICROS);
        if (!deadline.isAfter(now)) {
            throw new IllegalArgumentException("leaseDuration must be at least one microsecond");
        }
        return deadline;
    }

    private static String nonBlank(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(label + " must not be blank");
        }
        return value;
    }

    private static Lease readLease(ResultSet row, int ignored) throws SQLException {
        return new Lease(row.getString("project_id"), row.getString("job_id"), row.getString("kind"),
            row.getString("business_ref"), row.getString("payload_json"), row.getInt("attempts"),
            row.getObject("lease_until", OffsetDateTime.class).toInstant());
    }

    public record Lease(String projectId, String jobId, String kind, String businessRef,
                        String payloadJson, int attempt, Instant expiresAt) {}
}
