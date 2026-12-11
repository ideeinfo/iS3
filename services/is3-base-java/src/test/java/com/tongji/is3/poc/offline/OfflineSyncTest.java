package com.tongji.is3.poc.offline;

import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.analysis.AnalysisResultStore;
import com.tongji.is3.poc.analysis.RunOrchestrator;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.PrepareOfflineRequest;
import com.tongji.is3.poc.generated.model.Sync;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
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
class OfflineSyncTest {
    private static final Path SAMPLES = Path.of("..", "..", "samples");
    private static final Instant NOW = Instant.parse("2026-11-16T00:35:00Z");
    private static final Instant EXPIRED = Instant.parse("2026-11-16T02:01:00Z");
    private final JsonMapper json = JsonMapper.builder().findAndAddModules()
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).build();
    private final SessionIdentity field = new SessionIdentity("TJ-DEMO", "vehicle-operator", Set.of("operator"), Set.of(), true);
    private final SessionIdentity vehicle = new SessionIdentity("TJ-DEMO", "vehicle-reader", Set.of("viewer"), Set.of("SPAN-01"), false);
    private JdbcTemplate admin;
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private DataServiceAdapter assets;
    private OfflineFileStore store;
    private OfflinePackageService packages;
    private SyncBatchService batches;
    private AnalysisResultStore results;
    private String schema;

    @BeforeEach
    void prepareDatabase() throws Exception {
        admin = new JdbcTemplate(dataSource());
        schema = "offline_test_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + schema);
        var source = dataSource();
        source.setSchema(schema);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V1__core_schema.sql"),
            new ClassPathResource("db/migration/V3__command_replay_and_utc_leases.sql"),
            new ClassPathResource("db/migration/V5__offline_packages_and_files.sql"),
            new ClassPathResource("db/migration/V4__analysis_offer_and_event_source.sql"),
            new ClassPathResource("db/migration/V8__sandbox_publication_channel.sql"),
            new ClassPathResource("db/migration/V13__project_setup_publication.sql"),
            new ClassPathResource("db/migration/V14__asset_filename.sql"),
            new ClassPathResource("db/migration/V20_1__project_setup_draft.sql"),
            new ClassPathResource("db/migration/V24__project_configuration_domains.sql")).execute(source);
        jdbc = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        com.tongji.is3.poc.registry.StepTwoDatabase.applyR1Lifecycle(jdbc);
        assets = new DataServiceAdapter(jdbc, SAMPLES.resolve("files").toString(), "sandbox", "", "", "us-east-1");
        store = new OfflineFileStore(jdbc, assets, "", "", "us-east-1");
        results = new AnalysisResultStore(jdbc, json, assets);
        var audit = new AuditEventStore(jdbc, Clock.fixed(Instant.parse("2026-11-25T06:00:01Z"), ZoneOffset.UTC));
        var catalog = new RunOrchestrator(jdbc, json, null, audit, results, null, com.tongji.is3.poc.registry.SetupFixtures.registry(jdbc,assets,json,Clock.systemUTC()), "fixed", null, null);
        packages = new OfflinePackageService(jdbc, json, assets, catalog);
        batches = new SyncBatchService(jdbc, json, packages, store, results, audit, "sandbox");
        jdbc.update("INSERT INTO project VALUES ('TJ-DEMO','模拟项目'), ('P02','其他项目')");
        com.tongji.is3.poc.registry.SetupFixtures.install(jdbc,assets,json,"TJ-DEMO","bridge");
        jdbc.update("INSERT INTO facility VALUES ('TJ-DEMO','SPAN-01','component','中跨梁段'), ('TJ-DEMO','ENT-01','entrance','北入口')");
        jdbc.update("INSERT INTO event_record VALUES ('TJ-DEMO','E-W01','ENT-01',?,'模拟')", NOW.toString());
        jdbc.update("INSERT INTO event_record VALUES ('TJ-DEMO','E-B01','SPAN-01',?,'桥梁位移观测')", NOW.toString());
        for (var item : json.readTree(SAMPLES.resolve("assets.json").toFile())) {
            String id = item.get("assetId").asText();
            if (Set.of("DISPLAY", "MESH-B", "BRIDGE").contains(id)) {
                jdbc.update("INSERT INTO asset_version VALUES ('TJ-DEMO',?,?,?,?,?,?,'sandbox')", id, item.get("version").asText(),
                    item.get("mediaType").asText(), item.get("byteSize").asLong(), item.get("sha256").asText(),
                    "sample:" + item.get("file").asText());
            }
        }
    }

    @AfterEach
    void cleanup() {
        if (store != null) {
            store.closeStore();
        }
        if (assets != null) {
            assets.closeStore();
        }
        if (schema != null) {
            admin.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @Test
    void issuesAndAcceptsBridgeBatchOnlyAfterExactVerification() throws Exception {
        PrepareOfflineRequest preparation = fixture("prepareOffline", PrepareOfflineRequest.class);
        var permit = action(() -> packages.prepare(field, preparation, NOW));
        assertThat(permit.packageId()).isEqualTo("OFF-01");
        assertThat(permit.originNode()).isEqualTo("CAR-01");
        assertThat(permit.assets()).hasSize(3);
        assertThat(permit.scope()).containsExactly("SPAN-01");

        Sync manifest = fixture("syncSelected", Sync.class);
        var waiting = action(() -> batches.begin(field, manifest, NOW));
        assertThat(waiting.state().getValue()).isEqualTo("waitingFiles");
        assertThat(waiting.missing()).extracting(item -> item.assetId()).containsExactly("BRIDGE");
        assertThat(countRuns()).isZero();

        byte[] corrupt = Files.readAllBytes(SAMPLES.resolve("files/bridge-values.json"));
        corrupt[0] ^= 1;
        var wrong = new ByteArrayResource(corrupt);
        assertThatThrownBy(() -> action(() -> batches.put(field, "SYNC-01", "BRIDGE", "1", wrong, NOW)))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.code()).isEqualTo("ASSET_INTEGRITY_MISMATCH"));
        assertThat(batches.status(field, "SYNC-01").verifiedFiles()).isZero();
        assertThat(countRuns()).isZero();

        var accepted = action(() -> batches.put(field, "SYNC-01", "BRIDGE", "1", file("bridge-values.json"), NOW));
        assertThat(accepted.state().getValue()).isEqualTo("accepted");
        assertThat(accepted.missing()).isEmpty();
        assertThat(action(() -> batches.begin(field, manifest, EXPIRED)).state().getValue()).isEqualTo("alreadyReceived");
        assertThat(countRuns()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT origin_node FROM business_run WHERE run_id='CAR-R-B01'", String.class)).isEqualTo("CAR-01");
        assertThat(jdbc.queryForObject("SELECT sync_batch_id FROM business_run WHERE run_id='CAR-R-B01'", String.class)).isEqualTo("SYNC-01");

        var frame1 = results.sample(vehicle, "CAR-RES-B01", OffsetDateTime.parse("2026-11-16T08:15:00+08:00"),
            "SPAN-01", "G-B1", null, null, 128);
        var frame2 = results.sample(vehicle, "CAR-RES-B01", OffsetDateTime.parse("2026-11-16T08:30:00+08:00"),
            "SPAN-01", "G-B1", null, null, 128);
        assertThat(frame1.displayValue()).isEqualByComparingTo("2.00");
        assertThat(frame2.displayValue()).isEqualByComparingTo("3.20");
        assertThat(frame2.displayUnit()).isEqualTo("mm");
    }

    @Test
    void enforcesPermitExpiryScopeAndConflictingBatchClaims() throws Exception {
        PrepareOfflineRequest preparation = fixture("prepareOffline", PrepareOfflineRequest.class);
        assertThatThrownBy(() -> action(() -> packages.prepare(field, preparation, EXPIRED)))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.code()).isEqualTo("EXPIRED"));
        action(() -> packages.prepare(field, preparation, NOW));
        Sync manifest = fixture("syncSelected", Sync.class);
        assertThatThrownBy(() -> action(() -> batches.begin(field, manifest, EXPIRED)))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.code()).isEqualTo("EXPIRED"));
        action(() -> batches.begin(field, manifest, NOW));
        var foreign = new SessionIdentity("P02", "vehicle", Set.of("operator"), Set.of(), true);
        assertThatThrownBy(() -> batches.status(foreign, "SYNC-01"))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(404));
        var limited = new SessionIdentity("TJ-DEMO", "vehicle", Set.of("operator"), Set.of("ENT-01"), false);
        assertThatThrownBy(() -> batches.status(limited, "SYNC-01"))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.code()).isEqualTo("FORBIDDEN_SCOPE"));
        ObjectNode mutated = json.valueToTree(manifest);
        mutated.put("snapshotId", "OTHER-SNAPSHOT");
        Sync changed = json.treeToValue(mutated, Sync.class);
        assertThatThrownBy(() -> action(() -> batches.begin(field, changed, NOW)))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(409));
        assertThatThrownBy(() -> action(() -> batches.put(field, "SYNC-01", "BRIDGE", "1", file("bridge-values.json"), EXPIRED)))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.code()).isEqualTo("EXPIRED"));
        assertThat(batches.status(field, "SYNC-01").verifiedFiles()).isZero();
        assertThat(countRuns()).isZero();
    }

    @Test
    void keepsFirstFileStagedUntilTheLastVerifiedFileArrives() throws Exception {
        var preparation = fixture("prepareOffline", PrepareOfflineRequest.class);
        var permit = action(() -> packages.prepare(field, preparation, NOW));
        ObjectNode input = json.valueToTree(fixture("syncSelected", Sync.class));
        var mesh = permit.assets().stream().filter(item -> item.assetId().equals("MESH-B")).findFirst().orElseThrow();
        input.withArray("assetRefs").addObject().put("assetId", "MESH-B").put("version", "1");
        input.withArray("files").add(json.valueToTree(mesh));
        Sync request = json.treeToValue(input, Sync.class);
        assertThat(action(() -> batches.begin(field, request, NOW)).missing()).hasSize(2);

        var staged = action(() -> batches.put(field, "SYNC-01", "BRIDGE", "1", file("bridge-values.json"), NOW));
        assertThat(staged.state().getValue()).isEqualTo("waitingFiles");
        assertThat(staged.verifiedFiles()).isEqualTo(1);
        assertThat(countRuns()).isZero();
        var complete = action(() -> batches.put(field, "SYNC-01", "MESH-B", "1", file("mesh-bridge.json"), NOW));
        assertThat(complete.state().getValue()).isEqualTo("accepted");
        assertThat(complete.verifiedFiles()).isEqualTo(2);
        assertThat(countRuns()).isEqualTo(1);
    }

    private int countRuns() {
        return jdbc.queryForObject("SELECT count(*) FROM business_run WHERE run_id='CAR-R-B01'", Integer.class);
    }

    private static FileSystemResource file(String name) {
        return new FileSystemResource(SAMPLES.resolve("files").resolve(name));
    }

    private <T> T action(Supplier<T> operation) {
        return tx.execute(ignored -> operation.get());
    }

    private <T> T fixture(String name, Class<T> type) throws Exception {
        return json.readValue(SAMPLES.resolve("requests").resolve(name + ".json").toFile(), type);
    }

    private static DriverManagerDataSource dataSource() {
        return new DriverManagerDataSource(System.getenv("IS3_TEST_JDBC_URL"),
            System.getenv("IS3_TEST_DB_USER"), System.getenv("IS3_TEST_DB_PASSWORD"));
    }
}
