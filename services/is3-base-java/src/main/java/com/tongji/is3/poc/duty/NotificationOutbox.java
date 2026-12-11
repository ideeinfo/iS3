package com.tongji.is3.poc.duty;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.Publication;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
public class NotificationOutbox {
    private static final Logger LOG = LoggerFactory.getLogger(NotificationOutbox.class);
    private static final RowMapper<Delivery> DELIVERY = (row, i) -> new Delivery(
        row.getObject("delivery_id", UUID.class), row.getString("state"), row.getInt("attempt"),
        row.getObject("requested_at", OffsetDateTime.class), row.getObject("updated_at", OffsetDateTime.class),
        row.getString("result_code"), row.getString("confirmed_by"), row.getString("confirmation_reference"));
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final NotificationChannels channels;
    private final AuditEventStore audit;
    private final ObjectMapper json;
    private final Clock clock;
    private final AtomicBoolean working = new AtomicBoolean();
    private final java.util.concurrent.ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public NotificationOutbox(JdbcTemplate jdbc, PlatformTransactionManager transactionManager, NotificationChannels channels,
                              AuditEventStore audit, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        this.channels = channels;
        this.audit = audit;
        this.json = json;
        this.clock = clock;
    }

    Delivery enqueue(SessionIdentity identity, Publication publication, String fingerprint) {
        String project = identity.projectId();
        var now = now();
        var queued = jdbc.query("""
            INSERT INTO publication_delivery
                (project_id,publication_id,pub_ver,channel_fingerprint,state,requested_at,updated_at)
            VALUES (?,?,?,?,'queued',?,?)
            ON CONFLICT (project_id,publication_id,pub_ver) DO UPDATE SET
                state='queued',requested_at=excluded.requested_at,updated_at=excluded.updated_at,result_code=NULL
            WHERE publication_delivery.state='failed' AND publication_delivery.channel_fingerprint=excluded.channel_fingerprint
            RETURNING *
            """, DELIVERY, project, publication.publicationId(), publication.version(), fingerprint, now, now);
        if (queued.isEmpty()) return delivery(project, publication.publicationId(), publication.version());
        var state = queued.getFirst();
        audit.append(project, publication.publicationId(), identity.principal(), "publication.delivery.enqueue",
            json.createObjectNode().put("version", publication.version()).put("deliveryId", state.deliveryId().toString()));
        return state;
    }

    Delivery confirm(SessionIdentity identity, String id, String version, String reference) {
        if (reference == null || reference.isBlank() || reference.strip().length() > 500) {
            throw new PlatformException(400, "INVALID_CONFIRMATION", "请填写接收方确认凭证或可追溯记录");
        }
        String project = identity.projectId();
        var saved = jdbc.query("""
            UPDATE publication_delivery SET state='confirmed',confirmed_by=?,confirmation_reference=?,updated_at=?
            WHERE project_id=? AND publication_id=? AND pub_ver=? AND state IN ('accepted','indeterminate')
            RETURNING *
            """, DELIVERY, identity.principal(), reference.strip(), now(), project, id, version);
        if (saved.isEmpty()) {
            var existing = delivery(project, id, version);
            if (existing != null && "confirmed".equals(existing.state()) && reference.strip().equals(existing.confirmationReference())) {
                return existing;
            }
            throw new PlatformException(409, "DELIVERY_NOT_CONFIRMABLE", "只有渠道已接收或已有接收方证明的发送记录可以确认");
        }
        audit.append(project, id, identity.principal(), "publication.delivery.confirm",
            json.createObjectNode().put("version", version).put("reference", reference.strip()));
        return saved.getFirst();
    }

    void cancel(String project, String id, String version) {
        jdbc.update("""
            UPDATE publication_delivery SET state='cancelled',result_code='PUBLICATION_REVOKED',updated_at=?
            WHERE project_id=? AND publication_id=? AND pub_ver=? AND state IN ('queued','failed')
            """, now(), project, id, version);
    }

    Delivery delivery(String project, String id, String version) {
        return jdbc.query("SELECT * FROM publication_delivery WHERE project_id=? AND publication_id=? AND pub_ver=?",
            DELIVERY, project, id, version).stream().findFirst().orElse(null);
    }

    List<Attempt> attempts(String project, String id, String version) {
        return jdbc.query("""
            SELECT attempt,started_at,finished_at,outcome,result_code FROM publication_delivery_attempt
            WHERE project_id=? AND publication_id=? AND pub_ver=? ORDER BY attempt
            """, (row, i) -> new Attempt(row.getInt(1),row.getObject(2, OffsetDateTime.class),
            row.getObject(3, OffsetDateTime.class),row.getString(4),row.getString(5)), project, id, version);
    }

    @Scheduled(fixedDelayString = "${is3.notifications.poll-ms:1000}")
    public void schedule() {
        if (!working.compareAndSet(false,true)) return;
        executor.submit(() -> {
            try {
                processQueue();
            } catch (RuntimeException failure) {
                LOG.error("正式通知队列处理失败，错误类型 {}", failure.getClass().getSimpleName());
            } finally {
                working.set(false);
            }
        });
    }

    void processQueue() {
        transactions.executeWithoutResult(status -> recover());
        for (int index = 0; index < 8; index++) {
            var job = transactions.execute(status -> claim());
            if (job == null) return;
            var outcome = dispatch(job);
            transactions.executeWithoutResult(status -> finish(job, outcome));
        }
    }

    private void recover() {
        var time = now();
        var stale = jdbc.query("""
            UPDATE publication_delivery SET state='indeterminate',lease_until=NULL,result_code='ATTEMPT_INTERRUPTED',updated_at=?
            WHERE state='sending' AND lease_until<=?
            RETURNING project_id,publication_id,pub_ver,attempt
            """, (row, index) -> new AttemptKey(row.getString(1),row.getString(2),row.getString(3),row.getInt(4)), time, time);
        for (var key : stale) {
            finishAttempt(key, new NotificationChannels.Outcome("indeterminate","ATTEMPT_INTERRUPTED"), time);
        }
        jdbc.update("""
            UPDATE publication_delivery d SET state='cancelled',result_code='PUBLICATION_CLOSED',updated_at=?
            FROM publication p,project project
            WHERE (d.project_id,d.publication_id,d.pub_ver)=(p.project_id,p.publication_id,p.version)
              AND project.project_id=p.project_id AND d.state='queued'
              AND (p.approval<>'approved' OR p.expires_at::timestamptz<=? OR project.status<>'active')
            """, time, time);
    }

    private Job claim() {
        var time = now();
        var selected = jdbc.query("""
            SELECT d.project_id,d.publication_id,d.pub_ver,d.delivery_id,d.attempt,d.channel_fingerprint,
                   p.target,p.channel,p.body_json,p.approved_hash
            FROM publication_delivery d JOIN publication p
              ON (d.project_id,d.publication_id,d.pub_ver)=(p.project_id,p.publication_id,p.version)
            JOIN project project ON project.project_id=p.project_id AND project.status='active'
            WHERE d.state='queued' AND p.mode='operational' AND p.approval='approved'
              AND p.approved_by<>p.draft_by AND p.expires_at::timestamptz>?
            ORDER BY d.requested_at,d.delivery_id LIMIT 1 FOR UPDATE OF d SKIP LOCKED
            """, (row, i) -> new Job(new AttemptKey(row.getString(1),row.getString(2),row.getString(3),row.getInt(5)+1),
            row.getObject(4, UUID.class),row.getString(6),row.getString(7),row.getString(8),row.getString(9),row.getString(10)),
            time);
        if (selected.isEmpty()) return null;
        var job = selected.getFirst();
        var key = job.key();
        jdbc.update("""
            UPDATE publication_delivery SET state='sending',attempt=?,lease_until=?,updated_at=?
            WHERE project_id=? AND publication_id=? AND pub_ver=?
            """, key.attempt(),time.plusSeconds(90),time,key.project(),key.id(),key.version());
        jdbc.update("""
            INSERT INTO publication_delivery_attempt(project_id,publication_id,pub_ver,attempt,started_at)
            VALUES (?,?,?,?,?)
            """, key.project(),key.id(),key.version(),key.attempt(),time);
        return job;
    }

    private NotificationChannels.Outcome dispatch(Job job) {
        var key = job.key();
        if (!PublicationService.approvalDigest(job.body(),job.fingerprint()).equals(job.approvedHash())) {
            return new NotificationChannels.Outcome("failed","SIGNED_CONTENT_CHANGED");
        }
        var active = jdbc.queryForObject("""
            SELECT EXISTS (
              SELECT 1 FROM publication p JOIN project j ON j.project_id=p.project_id AND j.status='active'
              WHERE p.project_id=? AND p.publication_id=? AND p.version=? AND p.approval='approved'
                AND p.approved_hash=? AND p.expires_at::timestamptz>? AND p.channel_fingerprint=?
            )
            """, Boolean.class, key.project(),key.id(),key.version(),job.approvedHash(),now(),job.fingerprint());
        if (!Boolean.TRUE.equals(active)) return new NotificationChannels.Outcome("failed","PUBLICATION_CLOSED");
        try {
            var publication = json.readValue(job.body(),Publication.class);
            return channels.send(new NotificationChannels.Message(key.project(),key.id(),key.version(),job.deliveryId(),
                publication.content()),job.target(),job.channel(),job.fingerprint());
        } catch (JsonProcessingException error) {
            return new NotificationChannels.Outcome("failed","SIGNED_CONTENT_INVALID");
        } catch (RuntimeException error) {
            return new NotificationChannels.Outcome("indeterminate","DELIVERY_RESULT_UNCERTAIN");
        }
    }

    private void finish(Job job, NotificationChannels.Outcome outcome) {
        var key = job.key();
        var time = now();
        int changed = jdbc.update("""
            UPDATE publication_delivery SET state=?,lease_until=NULL,result_code=?,updated_at=?
            WHERE project_id=? AND publication_id=? AND pub_ver=? AND state='sending' AND attempt=?
            """, outcome.state(),outcome.resultCode(),time,key.project(),key.id(),key.version(),key.attempt());
        if (changed == 1) finishAttempt(key,outcome,time);
    }

    private void finishAttempt(AttemptKey key, NotificationChannels.Outcome outcome, OffsetDateTime time) {
        jdbc.update("""
            UPDATE publication_delivery_attempt SET finished_at=?,outcome=?,result_code=?
            WHERE project_id=? AND publication_id=? AND pub_ver=? AND attempt=?
            """, time,outcome.state(),outcome.resultCode(),key.project(),key.id(),key.version(),key.attempt());
        audit.append(key.project(),key.id(),"IS3-NOTIFICATION","publication.delivery.result",
            json.createObjectNode().put("version",key.version()).put("attempt",key.attempt())
                .put("state",outcome.state()).put("code",outcome.resultCode()));
    }

    private OffsetDateTime now() { return OffsetDateTime.now(clock.withZone(ZoneOffset.UTC)); }

    @PreDestroy
    void close() { executor.shutdown(); }

    record Delivery(UUID deliveryId, String state, int attempt, OffsetDateTime requestedAt, OffsetDateTime updatedAt,
                    String resultCode, String confirmedBy, String confirmationReference) {}
    record Attempt(int attempt, OffsetDateTime startedAt, OffsetDateTime finishedAt, String outcome, String resultCode) {}
    private record AttemptKey(String project, String id, String version, int attempt) {}
    private record Job(AttemptKey key, UUID deliveryId, String fingerprint, String target, String channel, String body, String approvedHash) {}
}
