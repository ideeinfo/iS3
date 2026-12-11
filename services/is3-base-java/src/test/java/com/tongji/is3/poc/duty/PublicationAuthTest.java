package com.tongji.is3.poc.duty;

import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.DemoClockProvider;
import com.tongji.is3.poc.common.IdempotencyAspect;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.AssetRef;
import com.tongji.is3.poc.generated.model.Publication;
import com.tongji.is3.poc.generated.model.Receipt;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledIfEnvironmentVariable(named = "IS3_TEST_JDBC_URL", matches = ".+")
class PublicationAuthTest {
    private static final Path SAMPLES = Path.of("..", "..", "samples");
    private static final Clock SERVER = Clock.fixed(Instant.parse("2026-11-25T06:00:01Z"), ZoneOffset.UTC);
    private static final Instant REVIEW = Instant.parse("2026-11-16T00:35:00Z");
    private static final Instant DISPATCH = Instant.parse("2026-11-16T00:37:00Z");
    private final JsonMapper json = JsonMapper.builder().findAndAddModules()
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).build();
    private final SessionIdentity duty = actor("duty", "operator");
    private final SessionIdentity approver = actor("approver", "authorizer");
    private final SessionIdentity worker = actor("simulator", "worker");
    private final SessionIdentity adapter = actor("terminal", "adapter");
    private JdbcTemplate admin;
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private String schema;
    private PublicationService service;
    private DataServiceAdapter data;
    private Publication source;
    private String proofHash;

    @BeforeEach
    void prepareDatabase() throws Exception {
        admin = new JdbcTemplate(dataSource());
        schema = "publication_test_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + schema);
        var sourceData = dataSource();
        sourceData.setSchema(schema);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V1__core_schema.sql"),
            new ClassPathResource("db/migration/V3__command_replay_and_utc_leases.sql"),
            new ClassPathResource("db/migration/V4__analysis_offer_and_event_source.sql"),
            new ClassPathResource("db/migration/V8__sandbox_publication_channel.sql")).execute(sourceData);
        jdbc = new JdbcTemplate(sourceData);
        tx = new TransactionTemplate(new DataSourceTransactionManager(sourceData));
        com.tongji.is3.poc.registry.StepTwoDatabase.applyR1Lifecycle(jdbc);
        data = new DataServiceAdapter(jdbc, SAMPLES.resolve("files").toString(), "sandbox", "", "", "us-east-1");
        service = service("sandbox");
        source = fixture("draftPublication", Publication.class);
        jdbc.update("INSERT INTO project VALUES ('TJ-DEMO','模拟项目'), ('P02','其他项目')");
        jdbc.update("INSERT INTO facility VALUES ('TJ-DEMO','ENT-01','entrance','北入口')");
        jdbc.update("INSERT INTO event_record VALUES ('TJ-DEMO','E-W01','ENT-01',?,'模拟')", REVIEW.toString());
        var assets = json.readTree(SAMPLES.resolve("assets.json").toFile());
        for (var asset : assets) {
            if ("PROOF".equals(asset.get("assetId").asText())) {
                proofHash = asset.get("sha256").asText();
                jdbc.update("INSERT INTO asset_version VALUES ('TJ-DEMO','PROOF','1','application/json',?,?,'sample:terminal-proof.json','sandbox')",
                    asset.get("byteSize").asLong(), proofHash);
            }
        }
    }

    @AfterEach
    void cleanup() {
        if (data != null) {
            data.closeStore();
        }
        if (schema != null) {
            admin.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @Test
    void separatesApproverVerifiesReceiptEvidenceAndRetainsHistoryAfterRevocation() throws Exception {
        assertThat(action(() -> service.draft(duty, source, REVIEW)).approval().getValue()).isEqualTo("draft");
        assertThatThrownBy(() -> action(() -> service.approve(actor("duty", "authorizer"), "PUB-01", "1", REVIEW)))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(403));
        assertThat(action(() -> service.approve(approver, "PUB-01", "1", REVIEW)).approval().getValue()).isEqualTo("approved");
        assertThat(jdbc.queryForObject("SELECT approved_by FROM publication", String.class)).isEqualTo("approver");
        assertThat(jdbc.queryForObject("SELECT approved_hash FROM publication", String.class)).hasSize(64);
        assertThat(jdbc.queryForObject("SELECT occurred_at FROM audit_event WHERE action='publicationApproved'", OffsetDateTime.class)
            .toInstant()).isEqualTo(SERVER.instant());

        assertThat(action(() -> service.dispatch(worker, "PUB-01", "1", DISPATCH)).delivery().getValue()).isEqualTo("awaitingEvidence");
        Receipt delivered = fixture("recordReceipt", Receipt.class);
        assertThat(action(() -> service.receipt(adapter, "PUB-01", delivered, delivered.occurredAt().toInstant())).delivery().getValue())
            .isEqualTo("awaitingEvidence");
        Receipt proved = fixture("receiptWithEvidence", Receipt.class);
        Receipt noProof = new Receipt(proved.receiptId(), proved.stage(), proved.occurredAt(), null);
        assertThatThrownBy(() -> action(() -> service.receipt(adapter, "PUB-01", noProof, proved.occurredAt().toInstant())))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(422));
        jdbc.update("UPDATE asset_version SET sha256=? WHERE asset_id='PROOF'", "f".repeat(64));
        assertThatThrownBy(() -> action(() -> service.receipt(adapter, "PUB-01", proved, proved.occurredAt().toInstant())))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.code()).isEqualTo("ASSET_INTEGRITY_MISMATCH"));
        assertThat(service.get(duty, "PUB-01", DISPATCH).delivery().getValue()).isEqualTo("awaitingEvidence");
        jdbc.update("UPDATE asset_version SET sha256=? WHERE asset_id='PROOF'", proofHash);
        assertThat(action(() -> service.receipt(adapter, "PUB-01", proved, proved.occurredAt().toInstant())).delivery().getValue())
            .isEqualTo("evidenced");
        assertThat(action(() -> service.revoke(approver, "PUB-01", "1", "暂停模拟", DISPATCH)).approval().getValue())
            .isEqualTo("revoked");
        assertThat(service.get(duty, "PUB-01", DISPATCH).delivery().getValue()).isEqualTo("evidenced");
        assertThatThrownBy(() -> action(() -> service.dispatch(worker, "PUB-01", "1", DISPATCH)))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(409));
    }

    @Test
    void refusesExpiredOrTamperedPublicationAndNeverUsesSandboxHeaderInLocalMode() {
        action(() -> service.draft(duty, source, REVIEW));
        action(() -> service.approve(approver, "PUB-01", "1", REVIEW));
        var sandboxClock = new DemoClockProvider(SERVER, "sandbox", "2026-11-16T08:35:00+08:00");
        var localClock = new DemoClockProvider(SERVER, "local", "2026-11-16T08:35:00+08:00");
        Instant expired = sandboxClock.businessTime("2026-11-16T09:01:00+08:00");
        assertThat(localClock.businessTime("2026-11-16T08:35:00+08:00")).isEqualTo(SERVER.instant());
        assertThat(service.get(duty, "PUB-01", expired).approval().getValue()).isEqualTo("expired");
        assertThatThrownBy(() -> action(() -> service.dispatch(worker, "PUB-01", "1", expired)))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.code()).isEqualTo("EXPIRED"));
        assertThatThrownBy(() -> action(() -> service("local").dispatch(worker, "PUB-01", "1", REVIEW)))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(403));
        jdbc.update("UPDATE publication SET approved_hash=?", "f".repeat(64));
        assertThatThrownBy(() -> action(() -> service.dispatch(worker, "PUB-01", "1", DISPATCH)))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(409));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM terminal_receipt", Integer.class)).isZero();
    }

    @Test
    void draftsForAnEntranceWithinTheEventAreaButNotAnUnrelatedFacility() {
        jdbc.update("""
            INSERT INTO facility (project_id, object_id, kind, label) VALUES
                ('TJ-DEMO','AREA-01','area','受影响区域'),
                ('TJ-DEMO','FAC-001','facility','地下通道'),
                ('TJ-DEMO','FAC-OTHER','facility','其他设施')
            """);
        jdbc.update("UPDATE event_record SET object_id='AREA-01' WHERE event_id='E-W01'");
        jdbc.update("""
            INSERT INTO object_relation (project_id, child_id, parent_id, valid_from, valid_to) VALUES
                ('TJ-DEMO','FAC-001','AREA-01','2026-11-01T00:00:00Z',NULL),
                ('TJ-DEMO','ENT-01','FAC-001','2026-11-01T00:00:00Z',NULL),
                ('TJ-DEMO','FAC-OTHER','AREA-01','2026-11-01T00:00:00Z','2026-11-02T00:00:00Z')
            """);
        var unrelated = new Publication("PUB-OTHER", source.eventId(), "FAC-OTHER", source.version(),
            source.content(), source.target(), source.channel(), source.expiresAt(), source.mode());
        var otherFacilityDuty = new SessionIdentity("TJ-DEMO", "other-duty", Set.of("operator"), Set.of("FAC-OTHER"), false);
        assertThatThrownBy(() -> action(() -> service.draft(otherFacilityDuty, unrelated, REVIEW)))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.code()).isEqualTo("INVALID_PUBLICATION"));
        assertThat(action(() -> service.draft(duty, source, REVIEW)).approval().getValue()).isEqualTo("draft");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM publication", Integer.class)).isEqualTo(1);
    }

    @Test
    void rejectsProjectScopeAndAnUnapprovedEndpoint() {
        var outside = new SessionIdentity("P02", "other", Set.of("operator"), Set.of(), false);
        assertThatThrownBy(() -> action(() -> service.draft(outside, source, REVIEW)))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(403));
        var external = new Publication(source.publicationId(), source.eventId(), source.objectId(), source.version(),
            source.content(), "REAL-TERMINAL", source.channel(), source.expiresAt(), source.mode());
        assertThatThrownBy(() -> action(() -> service.draft(duty, external, REVIEW)))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(403));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM publication", Integer.class)).isZero();
    }

    @Test
    void readsExactVersionsAndPersistsOrderedProofHistoryAfterRevocation() throws Exception {
        action(() -> service.draft(duty, source, REVIEW));
        var draft = service.details(duty, "PUB-01", "1", REVIEW);
        assertThat(draft.publication().content()).isEqualTo(source.content());
        assertThat(draft.draftBy()).isEqualTo("duty");
        assertThat(draft.approvedBy()).isNull();
        assertThat(draft.approvedAt()).isNull();
        assertThat(draft.receipts()).isEmpty();
        assertThat(service.details(approver, "PUB-01", "1", REVIEW)).isEqualTo(draft);

        action(() -> service.approve(approver, "PUB-01", "1", REVIEW));
        action(() -> service.dispatch(worker, "PUB-01", "1", DISPATCH));
        Receipt displayed = fixture("receiptWithEvidence", Receipt.class);
        action(() -> service.receipt(adapter, "PUB-01", displayed, displayed.occurredAt().toInstant()));
        Receipt delivered = fixture("recordReceipt", Receipt.class);
        action(() -> service.receipt(adapter, "PUB-01", delivered, delivered.occurredAt().toInstant()));
        jdbc.update("""
            INSERT INTO terminal_receipt (project_id, publication_id, pub_ver, receipt_id, target, stage, occurred_at)
            VALUES ('TJ-DEMO', 'PUB-01', '1', 'OTHER-TARGET', 'SIM-OTHER', 'accepted', ?)
            """, DISPATCH.toString());

        var newer = new Publication(source.publicationId(), source.eventId(), source.objectId(), "2",
            "替代指令正文", source.target(), source.channel(), source.expiresAt(), source.mode());
        action(() -> service.draft(duty, newer, REVIEW));
        assertThat(service.get(duty, "PUB-01", REVIEW).version()).isEqualTo("2");
        var latestDetails = service.details(duty, "PUB-01", "2", REVIEW);
        assertThat(latestDetails.publication().content()).isEqualTo(newer.content());
        assertThat(latestDetails.receipts()).isEmpty();

        action(() -> service.revoke(approver, "PUB-01", "1", "暂停模拟", DISPATCH));
        var historical = service.details(approver, "PUB-01", "1", DISPATCH);
        assertThat(historical.state().approval().getValue()).isEqualTo("revoked");
        assertThat(historical.state().delivery().getValue()).isEqualTo("evidenced");
        assertThat(historical.publication().content()).isEqualTo(source.content());
        assertThat(historical.approvedBy()).isEqualTo("approver");
        assertThat(historical.approvedAt().toInstant()).isEqualTo(REVIEW);
        assertThat(historical.receipts()).extracting(Receipt::receiptId)
            .containsExactly("IS3-SIM-ACCEPTED", "ACK-01", "ACK-02");
        assertThat(historical.receipts()).extracting(row -> row.occurredAt().toInstant())
            .containsExactly(DISPATCH, delivered.occurredAt().toInstant(), displayed.occurredAt().toInstant());
        assertThat(historical.receipts()).extracting(Receipt::evidenceRef)
            .containsExactly(null, null, new AssetRef("PROOF", "1"));
    }

    @Test
    void restrictsDetailToOriginalDrafterAndAuthorizedObjectInCurrentProject() {
        action(() -> service.draft(duty, source, REVIEW));
        var otherProject = new SessionIdentity("P02", "duty", Set.of("operator"), Set.of("ENT-01"), false);
        var otherObject = new SessionIdentity("TJ-DEMO", "approver", Set.of("authorizer"), Set.of("OTHER"), false);
        for (SessionIdentity forbidden : new SessionIdentity[]{actor("other-duty", "operator"), otherObject, worker, adapter,
            actor("duty", "viewer")}) {
            assertThatThrownBy(() -> service.details(forbidden, "PUB-01", "1", REVIEW))
                .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(403));
        }
        assertThatThrownBy(() -> service.details(otherProject, "PUB-01", "1", REVIEW))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(404));
        assertThatThrownBy(() -> service.details(duty, "PUB-01", "2", REVIEW))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(404));
    }

    @Test
    void checksOriginalSignedJsonAndRejectsTamperedRevokedDetails() {
        action(() -> service.draft(duty, source, REVIEW));
        action(() -> service.approve(approver, "PUB-01", "1", REVIEW));
        action(() -> service.revoke(approver, "PUB-01", "1", "暂停模拟", DISPATCH));
        String body = jdbc.queryForObject("SELECT body_json FROM publication", String.class);
        String legacyBody = body.replace("\"sandbox\"", "\"training\"");
        String legacyHash = IdempotencyAspect.canonicalBodySha256(legacyBody.getBytes(StandardCharsets.UTF_8));
        jdbc.update("UPDATE publication SET body_json=?, approved_hash=?", legacyBody, legacyHash);
        assertThat(service.details(duty, "PUB-01", "1", DISPATCH).publication().mode().getValue()).isEqualTo("sandbox");

        jdbc.update("UPDATE publication SET body_json=?",
            legacyBody.replace(source.content(), "修改后的正文"));
        assertThatThrownBy(() -> service.details(approver, "PUB-01", "1", DISPATCH))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(409));
    }

    private PublicationService service(String mode) {
        var setups = org.mockito.Mockito.mock(com.tongji.is3.poc.registry.ProjectSetupRegistry.class);
        var configured = json.createObjectNode();
        configured.putObject("workflows").putObject("duty").putObject("publication")
            .put("target", "SIM-DISPLAY-01").put("channel", "display").put("mode", "sandbox");
        org.mockito.Mockito.when(setups.effectiveDocument(org.mockito.ArgumentMatchers.anyString())).thenReturn(configured);
        return new PublicationService(jdbc, json, data, new AuditEventStore(jdbc, SERVER), setups, mode);
    }

    private <T> T action(Supplier<T> operation) {
        return tx.execute(ignored -> operation.get());
    }

    private <T> T fixture(String name, Class<T> type) throws Exception {
        return json.readValue(SAMPLES.resolve("requests").resolve(name + ".json").toFile(), type);
    }

    private static SessionIdentity actor(String principal, String role) {
        return new SessionIdentity("TJ-DEMO", principal, Set.of(role), Set.of("ENT-01"), false);
    }

    private static DriverManagerDataSource dataSource() {
        return new DriverManagerDataSource(System.getenv("IS3_TEST_JDBC_URL"),
            System.getenv("IS3_TEST_DB_USER"), System.getenv("IS3_TEST_DB_PASSWORD"));
    }
}
