package com.tongji.is3.poc.duty;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.adapter.DataServiceAdapter.Asset;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.IdempotencyAspect;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.AssetRef;
import com.tongji.is3.poc.generated.model.Publication;
import com.tongji.is3.poc.generated.model.PublicationDetails;
import com.tongji.is3.poc.generated.model.PubState;
import com.tongji.is3.poc.generated.model.Receipt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.List;
import com.tongji.is3.poc.registry.ProjectSetupRegistry;
import java.util.Objects;

@Service
public class PublicationService {
    private static final String SYNTHETIC_RECEIPT = "IS3-SIM-ACCEPTED";
    private final ProjectSetupRegistry setups;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final DataServiceAdapter data;
    private final AuditEventStore audit;
    private final Clock clock;
    private final EmergencyCases cases;
    private final NotificationChannels channels;
    private final NotificationOutbox outbox;
    private final boolean sandbox;

    public PublicationService(JdbcTemplate jdbc, ObjectMapper json, DataServiceAdapter data,
                              AuditEventStore audit, ProjectSetupRegistry setups, Clock clock, EmergencyCases cases,
                              NotificationChannels channels, NotificationOutbox outbox, @Value("${is3.mode:local}") String mode) {
        this.setups = setups;
        this.jdbc = jdbc;
        this.json = json;
        this.data = data;
        this.audit = audit;
        this.clock = clock;
        this.cases = cases;
        this.channels = channels;
        this.outbox = outbox;
        this.sandbox = "sandbox".equals(mode);
    }

    @Transactional
    public PubState draft(SessionIdentity session, Publication input, Instant now) {
        String project = session.projectId();
        session.requireObject(project, input.objectId());
        now = businessTime(input, now);
        requireUnexpired(input, now);
        String fingerprint = null;
        if (input.mode() == Publication.ModeEnum.SANDBOX) {
            requireSandbox();
            requireRoute(project, input);
        } else {
            var event = cases.requireEvent(session,input.eventId(),"operational");
            if (!event.objectId().equals(input.objectId())) throw invalid("正式通知须关联同一对象的正式事件");
            if (input.content().isBlank() || input.content().length() > 6000 || !identifier(input.publicationId())
                || !identifier(input.version())) throw invalid("请填写有效的指令编号、版本和正文，正文最多六千字");
            fingerprint = channels.fingerprint(project,input.target(),input.channel().getValue());
        }
        Boolean event = jdbc.queryForObject("""
            WITH RECURSIVE scope(object_id) AS (
                SELECT CAST(? AS TEXT)
                UNION
                SELECT relation.parent_id FROM object_relation relation
                JOIN scope ON relation.child_id=scope.object_id
                WHERE relation.project_id=? AND relation.valid_to IS NULL
            )
            SELECT EXISTS (
                SELECT 1 FROM event_record event JOIN scope USING (object_id)
                WHERE event.project_id=? AND event.event_id=? AND NOT EXISTS (
                    SELECT 1 FROM emergency_event e WHERE e.project_id=event.project_id AND e.event_id=event.event_id
                         AND e.mode<>'sandbox' AND ?='sandbox'
                )
            )
            """, Boolean.class, input.objectId(), project, project, input.eventId(),input.mode().getValue());
        if (!Boolean.TRUE.equals(event)) {
            throw invalid("预警指令的事件与设施不一致");
        }
        lock(project, input.publicationId());
        try {
            jdbc.update("""
                INSERT INTO publication (project_id, publication_id, version, event_id, draft_by, target, channel,
                  expires_at, body_json, mode, approval, channel_fingerprint)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'draft', ?)
                """, project, input.publicationId(), input.version(), input.eventId(), session.principal(), input.target(),
                input.channel().getValue(), input.expiresAt().toInstant().toString(), encode(input), input.mode().getValue(), fingerprint);
        } catch (DuplicateKeyException exception) {
            throw conflict("预警指令版本已存在，请创建新版本");
        }
        return state(project, find(session, input.publicationId(), input.version()), now);
    }

    @Transactional
    public PubState approve(SessionIdentity session, String id, String version, Instant now) {
        lock(session.projectId(), id);
        PublicationRow row = find(session, id, version);
        now = businessTime(row.body(), now);
        if (row.body().mode() == Publication.ModeEnum.SANDBOX) requireSandbox();
        else requireChannel(session.projectId(), row);
        if (session.principal().equals(row.drafter())) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "草拟人不能批准自己的预警指令");
        }
        requireUnexpired(row.body(), now);
        if (!"draft".equals(row.approval())) {
            throw conflict("只有待审版本可以批准");
        }
        String digest = approvalDigest(row.originalJson(), row.channelFingerprint());
        jdbc.update("""
            UPDATE publication SET approval='approved', approved_by=?, approved_at=?, approved_hash=?
            WHERE project_id=? AND publication_id=? AND version=?
            """, session.principal(), now.toString(), digest, session.projectId(), id, version);
        audit.append(session.projectId(), id, session.principal(), "publicationApproved",
            json.createObjectNode().put("version", version).put("approvedHash", digest)
                .put("mode", row.body().mode().getValue()).put("businessTime", now.toString()));
        return state(session.projectId(), find(session, id, version), now);
    }

    @Transactional
    public PubState dispatch(SessionIdentity session, String id, String version, Instant now) {
        requireSandbox();
        String project = session.projectId();
        lock(project, id);
        PublicationRow row = find(session, id, version);
        requireMode(row, Publication.ModeEnum.SANDBOX);
        if ("revoked".equals(row.approval())) {
            throw conflict("预警指令已撤回，无法分发");
        }
        requireUnexpired(row.body(), now);
        requireApproved(row);
        requireRoute(project, row.body());
        if (now.isBefore(row.approvedAt())) {
            throw invalid("分发时间早于预警指令批准时间");
        }
        if (receiptFor(project, row, SYNTHETIC_RECEIPT) == null) {
            insertReceipt(project, row, SYNTHETIC_RECEIPT, "accepted", now, null);
        }
        return state(project, row, now);
    }

    @Transactional
    public PubState receipt(SessionIdentity session, String id, Receipt receipt, Instant now) {
        requireSandbox();
        String project = session.projectId();
        lock(project, id);
        PublicationRow row = find(session, id, null);
        requireMode(row, Publication.ModeEnum.SANDBOX);
        requireApproved(row);
        if (SYNTHETIC_RECEIPT.equals(receipt.receiptId()) || receiptFor(project, row, SYNTHETIC_RECEIPT) == null) {
            throw invalid("请先在沙箱终端分发该版本");
        }
        Instant occurred = receipt.occurredAt().toInstant();
        if (occurred.isBefore(row.approvedAt()) || !occurred.isBefore(row.body().expiresAt().toInstant())) {
            throw invalid("终端反馈时间不在该版本的有效期内");
        }
        String stage = receipt.stage().getValue();
        AssetRef evidence = receipt.evidenceRef();
        boolean terminalProof = "displayed".equals(stage) || "broadcast".equals(stage);
        if (terminalProof != (evidence != null)) {
            throw invalid("只有实际显示或播报反馈可以附带证明，且必须附带对应证明");
        }
        ReceiptRow previous = receiptFor(project, row, receipt.receiptId());
        if (previous != null) {
            if (!previous.stage().equals(stage) || !previous.occurred().equals(occurred)
                || !Objects.equals(previous.evidence(), evidence)) {
                throw conflict("同一终端反馈编号已用于其他内容");
            }
            return state(project, row, now);
        }
        if (terminalProof) {
            requireProof(project, row, evidence, occurred, stage);
        }
        insertReceipt(project, row, receipt.receiptId(), stage, occurred, evidence);
        return state(project, row, now);
    }

    @Transactional
    public PubState revoke(SessionIdentity session, String id, String version, String reason, Instant now) {
        if (reason.isBlank()) {
            throw invalid("请填写撤回原因");
        }
        String project = session.projectId();
        lock(project, id);
        PublicationRow row = find(session, id, version);
        now = businessTime(row.body(), now);
        if (row.body().mode() == Publication.ModeEnum.SANDBOX) requireSandbox();
        else requireDrafterOrAuthorizer(session, row);
        if (!"revoked".equals(row.approval())) {
            jdbc.update("""
                UPDATE publication SET approval='revoked', revoked_by=?, revoked_at=?
                WHERE project_id=? AND publication_id=? AND version=?
                """, session.principal(), now.toString(), project, id, version);
            if (row.body().mode() == Publication.ModeEnum.OPERATIONAL) outbox.cancel(project, id, version);
            audit.append(project, id, session.principal(), "publicationRevoked",
                json.createObjectNode().put("version", version).put("reason", reason)
                    .put("mode", row.body().mode().getValue()).put("businessTime", now.toString()));
        }
        return state(project, find(session, id, version), now);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PubState get(SessionIdentity session, String id, Instant now) {
        return state(session.projectId(), find(session, id, null), now);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PublicationDetails details(SessionIdentity session, String id, String version, Instant now) {
        Objects.requireNonNull(version, "version");
        boolean authorizer = session.roles().contains("authorizer");
        if (!authorizer && !session.roles().contains("operator")) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "当前岗位不能查看签发详情");
        }
        String project = session.projectId();
        PublicationRow row = find(session, id, version);
        if (!authorizer && !row.drafter().equals(session.principal())) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "只有原草拟人或授权岗可查看该版本详情");
        }
        verifyStoredApproval(row);
        OffsetDateTime approvedAt = row.approvedAt() == null ? null : row.approvedAt().atOffset(ZoneOffset.UTC);
        return new PublicationDetails(state(project, row, now), row.body(), row.drafter(), row.approvedBy(), approvedAt,
            receipts(project, row.body()));
    }

    void requireScope(SessionIdentity session, String id, String version) {
        find(session, id, version);
    }

    List<PubState> forEvent(SessionIdentity session, String eventId, String mode, Instant now) {
        cases.requireEvent(session, eventId, mode);
        return jdbc.query("""
            SELECT publication_id,version FROM publication WHERE project_id=? AND event_id=? AND mode=?
            ORDER BY expires_at::timestamptz DESC,publication_id,version LIMIT 100
            """, (result, index) -> new PublicationRef(result.getString(1),result.getString(2)),
            session.projectId(),eventId,mode).stream().map(ref -> state(session.projectId(),
            find(session,ref.id(),ref.version()),now)).toList();
    }

    @Transactional
    public NotificationOutbox.Delivery dispatchOperational(SessionIdentity session, String id, String version) {
        String project = session.projectId();
        lock(project,id);
        var row = find(session,id,version);
        requireMode(row, Publication.ModeEnum.OPERATIONAL);
        requireDrafterOrAuthorizer(session, row);
        requireApproved(row);
        requireUnexpired(row.body(),clock.instant());
        requireChannel(project,row);
        return outbox.enqueue(session,row.body(),row.channelFingerprint());
    }

    @Transactional
    public PubState dispatchExercise(SessionIdentity session, String id, String version, Instant now) {
        var row = find(session,id,version);
        requireMode(row, Publication.ModeEnum.SANDBOX);
        requireDrafterOrAuthorizer(session, row);
        cases.requireEvent(session,row.body().eventId(),"sandbox");
        return dispatch(session,id,version,now);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public OperationalReceipt operationalReceipt(SessionIdentity session, String id, String version) {
        var row = find(session,id,version);
        requireMode(row, Publication.ModeEnum.OPERATIONAL);
        requireDrafterOrAuthorizer(session,row);
        verifyStoredApproval(row);
        return new OperationalReceipt(outbox.delivery(session.projectId(),id,version),
            outbox.attempts(session.projectId(),id,version));
    }

    @Transactional
    public NotificationOutbox.Delivery confirmOperational(SessionIdentity session, String id, String version, String reference) {
        lock(session.projectId(),id);
        var row = find(session,id,version);
        requireMode(row, Publication.ModeEnum.OPERATIONAL);
        requireDrafterOrAuthorizer(session,row);
        verifyStoredApproval(row);
        return outbox.confirm(session,id,version,reference);
    }

    private PublicationRow find(SessionIdentity session, String id, String version) {
        String sql = """
            SELECT draft_by, approved_by, approved_at, approved_hash, body_json, approval, channel_fingerprint,
                CASE WHEN body_json::jsonb->>'mode' IS DISTINCT FROM mode
                     THEN jsonb_set(body_json::jsonb, '{mode}', to_jsonb(mode))::text
                     ELSE body_json END AS current_body_json
            FROM publication
            WHERE project_id=? AND publication_id=?
            """ + (version != null ? " AND version=?" : """
             ORDER BY (version ~ '^[0-9]+$') DESC,
                CASE WHEN version ~ '^[0-9]+$' THEN length(ltrim(version, '0')) ELSE NULL END DESC NULLS LAST,
                version DESC LIMIT 1
            """);
        Object[] args = version == null ? new Object[]{session.projectId(), id} : new Object[]{session.projectId(), id, version};
        var found = jdbc.query(sql, (result, index) -> new PublicationRow(decode(result.getString("current_body_json"), Publication.class),
            result.getString("body_json"), result.getString("draft_by"), result.getString("approved_by"),
            instant(result.getString("approved_at")), result.getString("approved_hash"), result.getString("approval"),
            result.getString("channel_fingerprint")), args);
        if (found.isEmpty()) {
            throw new PlatformException(404, "NOT_FOUND", "找不到本项目中该预警指令版本");
        }
        PublicationRow row = found.getFirst();
        session.requireObject(session.projectId(), row.body().objectId());
        return row;
    }

    private PubState state(String project, PublicationRow row, Instant now) {
        var input = row.body();
        now = businessTime(input, now);
        String status = row.approval();
        if (("approved".equals(status) || "draft".equals(status)) && !input.expiresAt().toInstant().isAfter(now)) {
            status = "expired";
        }
        String delivery = input.mode() == Publication.ModeEnum.OPERATIONAL
            ? operationalState(project,input) : jdbc.query("""
            SELECT stage FROM terminal_receipt WHERE project_id=? AND publication_id=? AND pub_ver=? AND target=?
            ORDER BY CASE WHEN stage IN ('displayed','broadcast') THEN 0 ELSE 1 END, occurred_at::timestamptz DESC
            LIMIT 1
            """, (result, index) -> result.getString(1), project, input.publicationId(), input.version(), input.target()).stream()
            .map(stage -> switch (stage) {
                case "displayed", "broadcast" -> "evidenced";
                case "failed" -> "failed";
                default -> "awaitingEvidence";
            }).findFirst().orElse("pending");
        return new PubState(input.publicationId(), input.version(), PubState.ApprovalEnum.fromValue(status),
            PubState.DeliveryEnum.fromValue(delivery), PubState.ModeEnum.fromValue(input.mode().getValue()));
    }

    private String operationalState(String project, Publication publication) {
        var delivery = outbox.delivery(project,publication.publicationId(),publication.version());
        if (delivery == null) return "pending";
        return switch (delivery.state()) {
            case "confirmed" -> "evidenced";
            case "accepted", "indeterminate", "sending" -> "awaitingEvidence";
            case "failed", "cancelled" -> "failed";
            default -> "pending";
        };
    }

    private ReceiptRow receiptFor(String project, PublicationRow row, String id) {
        var input = row.body();
        return jdbc.query("""
            SELECT stage, occurred_at, evidence_id, evidence_ver FROM terminal_receipt
            WHERE project_id=? AND publication_id=? AND pub_ver=? AND target=? AND receipt_id=?
            """, (result, index) -> new ReceiptRow(result.getString("stage"), instant(result.getString("occurred_at")),
                evidenceRef(result)), project, input.publicationId(), input.version(), input.target(), id)
            .stream().findFirst().orElse(null);
    }

    private List<Receipt> receipts(String project, Publication publication) {
        return jdbc.query("""
            SELECT receipt_id, stage, occurred_at, evidence_id, evidence_ver FROM terminal_receipt
            WHERE project_id=? AND publication_id=? AND pub_ver=? AND target=?
            ORDER BY occurred_at::timestamptz, CASE WHEN stage='accepted' THEN 0 ELSE 1 END, receipt_id COLLATE "C"
            """, (result, index) -> new Receipt(result.getString("receipt_id"), Receipt.StageEnum.fromValue(result.getString("stage")),
                instant(result.getString("occurred_at")).atOffset(ZoneOffset.UTC), evidenceRef(result)),
            project, publication.publicationId(), publication.version(), publication.target());
    }

    private static AssetRef evidenceRef(ResultSet result) throws SQLException {
        String id = result.getString("evidence_id");
        return id == null ? null : new AssetRef(id, result.getString("evidence_ver"));
    }

    private void insertReceipt(String project, PublicationRow row, String id, String stage, Instant occurred, AssetRef evidence) {
        var input = row.body();
        jdbc.update("""
            INSERT INTO terminal_receipt (project_id, publication_id, pub_ver, receipt_id, target, stage, occurred_at,
              evidence_id, evidence_ver) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """, project, input.publicationId(), input.version(), id, input.target(), stage, occurred.toString(),
            evidence == null ? null : evidence.assetId(), evidence == null ? null : evidence.version());
    }

    private void requireProof(String project, PublicationRow row, AssetRef ref, Instant occurred, String stage) {
        var input = row.body();
        String expectedStage = "display".equals(input.channel().getValue()) ? "displayed" : "broadcast";
        if (!expectedStage.equals(stage)) {
            throw invalid("终端证明与本版指令的渠道不匹配");
        }
        JsonNode declaredProof = setups.effectiveDocument(project).path("workflows").path("duty").path("displayed").path("evidenceRef");
        boolean declared = ref.assetId().equals(declaredProof.path("assetId").asText()) && ref.version().equals(declaredProof.path("version").asText());
        // Imported project assets can attest only the exact evidence version designated by the published exercise.
        Asset asset = jdbc.query("""
            SELECT asset_id, version, media_type, byte_size, sha256, storage_key, scope FROM asset_version
            WHERE project_id=? AND asset_id=? AND version=? AND (scope='sandbox' OR (scope='project' AND ?)) AND media_type='application/json'
            """, (result, index) -> new Asset(result.getString(1), result.getString(2), result.getString(3),
            result.getLong(4), result.getString(5), result.getString(6), result.getString(7)), project, ref.assetId(), ref.version(), declared)
            .stream().findFirst().orElseThrow(() -> invalid("找不到本项目中该版本的沙箱终端证明"));
        try (var verified = data.verify(asset)) {
            JsonNode proof = json.readTree(verified.path().toFile());
            if (proof == null || !proof.isObject() || !"sandbox".equals(proof.path("mode").asText())
                || !input.target().equals(proof.path("target").asText())
                || !input.publicationId().equals(proof.path("publicationId").asText())
                || !input.version().equals(proof.path("version").asText()) || !stage.equals(proof.path("stage").asText())
                || !occurred.equals(instant(proof.path("observedAt").asText()))) {
                throw invalid("终端证明与指令版本、目标或反馈时间不一致");
            }
        } catch (IOException | DateTimeParseException error) {
            throw invalid("终端证明不是有效的模拟记录");
        }
    }

    private void lock(String project, String publication) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", result -> null,
            "is3:publication:" + project.length() + ":" + project + publication);
    }

    private void requireSandbox() {
        if (!sandbox) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "仅沙箱环境可操作模拟终端指令");
        }
    }

    private void requireRoute(String project, Publication input) {
        if ("IS3-EXERCISE".equals(input.target()) && input.channel() == Publication.ChannelEnum.DISPLAY
            && Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM emergency_event WHERE project_id=? AND event_id=? AND mode='sandbox')
                """, Boolean.class, project, input.eventId()))) return;
        JsonNode doc = setups.effectiveDocument(project);
        JsonNode route = doc.path("workflows").path("duty").path("publication");
        if (!doc.path("capabilities").path("duty").asBoolean(true) || input.mode() != Publication.ModeEnum.SANDBOX
            || !"sandbox".equals(route.path("mode").asText()) || !input.target().equals(route.path("target").asText())
            || !input.channel().getValue().equals(route.path("channel").asText())) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "目标或渠道未经模拟授权");
        }
    }

    private void requireChannel(String project, PublicationRow row) {
        String current = channels.fingerprint(project,row.body().target(),row.body().channel().getValue());
        if (!current.equals(row.channelFingerprint())) throw new PlatformException(409, "CHANNEL_CHANGED",
            "正式渠道配置已变更，请按当前渠道创建新的审批版本");
    }

    private Instant businessTime(Publication input, Instant sandboxTime) {
        return input.mode() == Publication.ModeEnum.OPERATIONAL ? clock.instant() : sandboxTime;
    }

    private static boolean identifier(String id) { return id != null && id.matches("[A-Za-z0-9][A-Za-z0-9._~-]{0,127}"); }

    private static void requireMode(PublicationRow row, Publication.ModeEnum mode) {
        if (row.body().mode() != mode) throw new PlatformException(403,"PUBLICATION_MODE_MISMATCH","发布模式与操作不一致");
    }

    private static void requireDrafterOrAuthorizer(SessionIdentity session, PublicationRow row) {
        if (!session.roles().contains("authorizer") && !row.drafter().equals(session.principal())) {
            throw new PlatformException(403,"FORBIDDEN_SCOPE","只有原草拟人或授权岗可访问该版本");
        }
    }

    private static void requireUnexpired(Publication input, Instant now) {
        if (!input.expiresAt().toInstant().isAfter(now)) {
            throw new PlatformException(422, "EXPIRED", "预警指令已超过有效期");
        }
    }

    private static void requireApproved(PublicationRow row) {
        if (!"approved".equals(row.approval()) || row.approvedAt() == null) {
            throw conflict("预警指令尚未获准或已撤回");
        }
        requireApprovalHash(row);
    }

    private static void verifyStoredApproval(PublicationRow row) {
        if (row.approvedBy() == null && row.approvedAt() == null && row.approvedHash() == null
            && !"approved".equals(row.approval())) {
            return;
        }
        if (row.approvedBy() == null || row.approvedBy().isBlank() || row.approvedBy().equals(row.drafter())
            || row.approvedAt() == null) {
            throw conflict("保存的批准记录不完整或不符合独立授权要求");
        }
        requireApprovalHash(row);
    }

    private static void requireApprovalHash(PublicationRow row) {
        String digest;
        try {
            digest = approvalDigest(row.originalJson(), row.channelFingerprint());
        } catch (PlatformException error) {
            throw conflict("预警指令与批准摘要不一致");
        }
        if (!digest.equals(row.approvedHash())) {
            throw conflict("预警指令与批准摘要不一致");
        }
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Cannot persist publication", error);
        }
    }

    private <T> T decode(String value, Class<T> type) {
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Invalid persisted publication", error);
        }
    }

    private static Instant instant(String timestamp) {
        return timestamp == null ? null : OffsetDateTime.parse(timestamp).toInstant();
    }

    private static String hash(String body) {
        return IdempotencyAspect.canonicalBodySha256(body.getBytes(StandardCharsets.UTF_8));
    }

    static String approvalDigest(String body, String fingerprint) {
        return fingerprint == null ? hash(body) :
            hash("{\"publication\":" + body + ",\"channelFingerprint\":\"" + fingerprint + "\"}");
    }

    private static PlatformException invalid(String message) {
        return new PlatformException(422, "INVALID_PUBLICATION", message);
    }

    private static PlatformException conflict(String message) {
        return new PlatformException(409, "VERSION_CONFLICT", message);
    }

    private record PublicationRow(Publication body, String originalJson, String drafter, String approvedBy,
                                  Instant approvedAt, String approvedHash, String approval, String channelFingerprint) {}
    private record PublicationRef(String id, String version) {}
    private record ReceiptRow(String stage, Instant occurred, AssetRef evidence) {}
    record OperationalReceipt(NotificationOutbox.Delivery delivery, List<NotificationOutbox.Attempt> attempts) {}
}
