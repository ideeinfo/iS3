package com.tongji.is3.poc.analysis;

import com.tongji.is3.poc.registry.SetupFixtures;
import com.tongji.is3.poc.registry.ProjectSetupRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.DemoClockProvider;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.AssetRef;
import com.tongji.is3.poc.generated.model.Event;
import com.tongji.is3.poc.generated.model.Manifest;
import com.tongji.is3.poc.generated.model.PlanMatches;
import com.tongji.is3.poc.generated.model.PlanQuery;
import com.tongji.is3.poc.generated.model.RunRequest;
import com.tongji.is3.poc.generated.model.RunState;
import com.tongji.is3.poc.generated.model.Sample;
import com.tongji.is3.poc.generated.model.Service;
import com.tongji.is3.poc.queue.WorkQueueLeaseWorker;
import com.tongji.is3.poc.registry.OfficialProjects;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@EnabledIfEnvironmentVariable(named = "IS3_TEST_JDBC_URL", matches = ".+")
class RunLifecycleTest {
    private static final String PROJECT = "TJ-DEMO";
    private static final OffsetDateTime FRAME_0815 = OffsetDateTime.parse("2026-11-16T08:15:00+08:00");
    private static final OffsetDateTime FRAME_0830 = OffsetDateTime.parse("2026-11-16T08:30:00+08:00");

    @TempDir Path sampleFiles;
    private final Path samples = Path.of("../../samples").toAbsolutePath().normalize();
    private final SessionIdentity researcher = new SessionIdentity(PROJECT, "case-runner", Set.of("operator", "viewer"),
        Set.of(), true);
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-11-25T06:00:00Z"));
    private final Clock clock = new Clock() {
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now.get(), zone); }
        @Override public Instant instant() { return now.get(); }
    };
    private JdbcTemplate admin;
    private JdbcTemplate jdbc;
    private DataSourceTransactionManager transactionManager;
    private TransactionTemplate tx;
    private String schema;
    private ProjectSetupRegistry setups;
    private AnalysisResultStore results;
    private ProfessionalAdapter pro;
    private RunOrchestrator runs;

    @BeforeEach
    void bootstrap() throws Exception {
        assumeTrue(Files.isRegularFile(samples.resolve("assets.json")), "Requires the development case datasets");
        admin = new JdbcTemplate(source());
        schema = "is3_analysis_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + schema);
        var dataSource = source();
        dataSource.setSchema(schema);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V1__core_schema.sql"),
            new ClassPathResource("db/migration/V3__command_replay_and_utc_leases.sql"),
            new ClassPathResource("db/migration/V4__analysis_offer_and_event_source.sql"),
            new ClassPathResource("db/migration/V7__account_auth.sql"),
            new ClassPathResource("db/migration/V8__sandbox_publication_channel.sql"),
            new ClassPathResource("db/migration/V10__user_creation_and_admin_duty.sql"),
            new ClassPathResource("db/migration/V13__project_setup_publication.sql"),
            new ClassPathResource("db/migration/V14__asset_filename.sql"),
            new ClassPathResource("db/migration/V20_1__project_setup_draft.sql"),
            new ClassPathResource("db/migration/V24__project_configuration_domains.sql")).execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        com.tongji.is3.poc.registry.StepTwoDatabase.applyPublicationMigration(jdbc);
        transactionManager = new DataSourceTransactionManager(dataSource);
        tx = new TransactionTemplate(transactionManager);
        jdbc.update("INSERT INTO project VALUES (?,?)", PROJECT, "沙田案例验证");
        for (String object : List.of("AREA-01", "ENT-01", "SPAN-01", "BRG-01", "C01", "C04", "AREA-SPL",
            "SPL_088", "SPL_092", "SPL_093", "SPL_094")) {
            jdbc.update("INSERT INTO facility VALUES (?,?,?,?)", PROJECT, object, "object", object);
        }
        jdbc.update("INSERT INTO object_relation VALUES (?,?,?,'2026-11-16T00:00:00Z',NULL)", PROJECT, "ENT-01", "AREA-01");
        for (String building : List.of("SPL_088", "SPL_092", "SPL_093", "SPL_094")) {
            jdbc.update("INSERT INTO object_relation VALUES (?,?,?,'2026-11-16T00:00:00Z',NULL)", PROJECT, building, "AREA-SPL");
        }
        for (String crack : List.of("C01", "C04")) {
            jdbc.update("INSERT INTO object_relation VALUES (?,?,?,'2026-11-16T00:00:00Z',NULL)", PROJECT, crack, "BRG-01");
        }
        for (var file : json.readTree(samples.resolve("assets.json").toFile())) {
            String basename = file.get("file").asText();
            Files.copy(samples.resolve("files").resolve(basename), sampleFiles.resolve(basename));
            jdbc.update("INSERT INTO asset_version VALUES (?,?,?,?,?,?,?,'sandbox')", PROJECT, file.get("assetId").asText(),
                file.get("version").asText(), file.get("mediaType").asText(), file.get("byteSize").asLong(),
                file.get("sha256").asText(), "sample:" + basename);
        }
        com.tongji.is3.poc.registry.StepTwoDatabase.applyR1Lifecycle(jdbc);
        var data = new DataServiceAdapter(jdbc, sampleFiles.toString(), "sandbox", "", "", "us-east-1");
        results = new AnalysisResultStore(jdbc, json, data);
        setups = SetupFixtures.registry(jdbc,data,json,clock);
        SetupFixtures.install(jdbc,data,json,PROJECT,"shatin","bridge","siping","replay");
        SetupFixtures.install(jdbc,data,json,OfficialProjects.SHATIN.id(),"shatin");
        SetupFixtures.install(jdbc,data,json,OfficialProjects.BRIDGE.id(),"bridge");
        SetupFixtures.install(jdbc,data,json,OfficialProjects.SIPING.id(),"siping");
        pro = mock(ProfessionalAdapter.class);
        runs = newOrchestrator(pro);
        runs.createEvent(researcher, input("createEvent", Event.class));
        jdbc.update("""
            INSERT INTO event_record (project_id,event_id,object_id,source_time,summary,source)
            SELECT project_id, 'E-B01', 'BRG-01', source_time, '桥梁结构监测', source
            FROM event_record WHERE project_id=? AND event_id='E-W01'
            """, PROJECT);
    }

    @AfterEach
    void cleanup() {
        if (schema != null) {
            admin.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @Test
    void waitsForProviderRestartBeforeTheLastSubmissionAttempt() throws Exception {
        RunRequest request = input("createRun", RunRequest.class);
        String key = scopedKey("provider-restart");
        when(pro.find(PROJECT, key))
            .thenThrow(new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "专业服务暂时不可用"))
            .thenThrow(new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "专业服务正在重新启动"))
            .thenReturn(Optional.of(status("provider-restart", "W01", "accepted")));
        when(pro.status(PROJECT, "W01")).thenReturn(status("provider-restart", "W01", "accepted"));

        assertThat(create("provider-restart", request).compute()).isEqualTo(RunState.ComputeEnum.SUBMITTING);
        runs.process();
        now.updateAndGet(instant -> instant.plusSeconds(2));
        runs.process();
        assertThat(runs.getRun(researcher, "R-W01").compute()).isEqualTo(RunState.ComputeEnum.UNCERTAIN);

        now.updateAndGet(instant -> instant.plusSeconds(5));
        runs.process();
        verify(pro, times(2)).find(PROJECT, key);
        assertThat(runs.getRun(researcher, "R-W01").compute()).isEqualTo(RunState.ComputeEnum.UNCERTAIN);

        now.updateAndGet(instant -> instant.plusSeconds(11));
        runs.process();
        verify(pro, times(3)).find(PROJECT, key);
        assertThat(runs.getRun(researcher, "R-W01").compute()).isEqualTo(RunState.ComputeEnum.ACCEPTED);
        assertThat(runs.replayRun(researcher, "R-W01").timeline()).filteredOn(entry -> "analysis.accepted".equals(entry.action()))
            .hasSize(1);
    }

    @Test
    void recoversOriginalTaskAndRejectsTamperedFrameBeforePersistingReplay() throws Exception {
        RunRequest request = input("createRun", RunRequest.class);
        Manifest manifest = manifest("example-manifest.json");
        when(pro.find(PROJECT, scopedKey("W01-v1"))).thenReturn(Optional.empty(), Optional.of(status("W01-v1", "W01", "accepted")));
        when(pro.submit(eq(PROJECT), eq(scopedKey("W01-v1")), eq(request), anyList(), argThat(ctx -> ctx != null && ctx.projectId().equals(PROJECT) && ctx.serviceId().equals(request.serviceId()))))
            .thenThrow(new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "模拟专业受理响应丢失"));
        when(pro.status(PROJECT, "W01")).thenReturn(status("W01-v1", "W01", "accepted"), status("W01-v1", "W01", "running"),
            status("W01-v1", "W01", "succeeded"));
        when(pro.results(PROJECT, "W01")).thenReturn(List.of(manifest));

        assertThat(create("W01-v1", request).compute()).isEqualTo(RunState.ComputeEnum.SUBMITTING);
        runs.process();
        assertThat(runs.getRun(researcher, "R-W01").compute()).isEqualTo(RunState.ComputeEnum.UNCERTAIN);
        now.updateAndGet(instant -> instant.plusSeconds(2));
        runs.process();
        assertThat(runs.getRun(researcher, "R-W01").compute()).isEqualTo(RunState.ComputeEnum.ACCEPTED);
        runs.process();
        assertThat(runs.getRun(researcher, "R-W01").compute()).isEqualTo(RunState.ComputeEnum.RUNNING);
        runs.process();
        verify(pro, times(1)).submit(eq(PROJECT), eq(scopedKey("W01-v1")), eq(request), anyList(), argThat(ctx -> ctx != null && ctx.projectId().equals(PROJECT) && ctx.serviceId().equals(request.serviceId())));
        assertThat(runs.getRun(researcher, "R-W01").compute()).isEqualTo(RunState.ComputeEnum.SUCCEEDED);

        Path corrupted = sampleFiles.resolve("depth-0830.asc");
        byte[] bytes = Files.readAllBytes(corrupted);
        bytes[bytes.length - 2] ^= 1;
        Files.write(corrupted, bytes);
        assertThat(collect("R-W01", "RES-W01").ingest()).isEqualTo(RunState.IngestEnum.FAILED);
        assertThat(runs.getRun(researcher, "R-W01").compute()).isEqualTo(RunState.ComputeEnum.SUCCEEDED);
        assertThatThrownBy(() -> results.manifest(researcher, "RES-W01")).isInstanceOf(PlatformException.class);

        Files.copy(samples.resolve("files/depth-0830.asc"), corrupted, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        var recovered = collect("R-W01", "RES-W01");
        assertThat(recovered.ingest()).isEqualTo(RunState.IngestEnum.READY);
        assertThat(recovered.display()).isEqualTo(RunState.DisplayEnum.PENDING);
        assertThat(results.sample(researcher, "RES-W01", FRAME_0815, "ENT-01", "G-W1", 284, 381, null).displayValue())
            .isEqualByComparingTo("0.140");
        assertThat(results.sample(researcher, "RES-W01", FRAME_0830, "ENT-01", "G-W1", 284, 381, null).displayValue())
            .isEqualByComparingTo("0.310");
        var masked = results.sample(researcher, "RES-W01", FRAME_0830, "ENT-01", "G-W1", 1, 1, null);
        assertThat(masked.quality()).isEqualTo(Sample.QualityEnum.NO_DATA);
        assertThat(masked.displayValue()).isNull();
        var dry = results.sample(researcher, "RES-W01", FRAME_0830, "ENT-01", "G-W1", 284, 1, null);
        assertThat(dry.quality()).isEqualTo(Sample.QualityEnum.VALID);
        assertThat(dry.displayValue()).isEqualByComparingTo("0.000");

        var restarted = newOrchestrator(mock(ProfessionalAdapter.class));
        var replay = restarted.replayRun(researcher, "R-W01");
        assertThat(replay.run()).isEqualTo(request);
        assertThat(replay.state()).isEqualTo(recovered);
        assertThat(replay.manifestIds()).containsExactly("RES-W01");
        assertThat(replay.timeline()).extracting(step -> step.action()).contains("analysis.uncertain", "analysis.ingestFailed", "analysis.ingestReady");
    }

    @Test
    void secondaryMissingInputsStayInNeedsInputAndBridgeUsesDownwardMillimeters() throws Exception {
        mockCompleted("W01-v1", "W01", "demo.1", "example-manifest.json");
        create("W01-v1", input("createRun", RunRequest.class));
        RunState missing = create("S01-v1", input("secondary-missing", RunRequest.class));
        assertThat(missing.compute()).isEqualTo(RunState.ComputeEnum.NEEDS_INPUT);
        assertThat(missing.missing()).containsExactly("BOUND", "ROOM");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM work_queue WHERE business_ref='R-S01'", Integer.class)).isZero();

        mockCompleted("B01-v1", "B01", "demo.1", "manifest-bridge.json");
        create("B01-v1", input("bridge", RunRequest.class));
        runs.process();
        runs.process();
        assertThat(collect("R-B01", "RES-B01").ingest()).isEqualTo(RunState.IngestEnum.READY);
        assertThat(results.sample(researcher, "RES-B01", FRAME_0815, "SPAN-01", "G-B1", null, null, 128).displayValue())
            .isEqualByComparingTo("2.00");
        assertThat(results.sample(researcher, "RES-B01", FRAME_0830, "SPAN-01", "G-B1", null, null, 128).displayValue())
            .isEqualByComparingTo("3.20");
    }

    @Test
    void restoresRunPagesLineageAndSnapshotsInsideTheAuthorizedScope() throws Exception {
        create("root", input("createRun", RunRequest.class));
        create("child", input("secondary-missing", RunRequest.class));
        create("bridge", input("bridge", RunRequest.class));
        var first = runs.listRuns(researcher, null, 1, "R-");
        assertThat(first.items()).hasSize(1);
        var rest = runs.listRuns(researcher, first.nextCursor(), 20, "R-");
        assertThat(rest.nextCursor()).isNull();
        assertThat(rest.items()).hasSize(2);
        var child = runs.listRuns(researcher, null, 10, "R-S01").items().getFirst();
        assertThat(child.request().parentRunId()).isEqualTo("R-W01");
        assertThat(child.state().missing()).contains("BOUND");
        var bridge = runs.listRuns(new SessionIdentity(PROJECT, "viewer", Set.of("viewer"), Set.of("BRG-01", "SPAN-01"), false),
            null, 20, "").items();
        assertThat(bridge).singleElement().satisfies(entry -> {
            assertThat(entry.event().eventId()).isEqualTo("E-B01");
            assertThat(entry.inputFiles()).isNotEmpty();
        });
        assertThat(runs.listRuns(new SessionIdentity("other", "viewer", Set.of("viewer"), Set.of(), true),
            null, 20, "").items()).isEmpty();
    }

    @Test
    void restrictsFixtureCatalogAndRunSubmissionToTheActiveProject() throws Exception {
        String shatinId = OfficialProjects.SHATIN.id();
        String bridgeId = OfficialProjects.BRIDGE.id();
        String sipingId = OfficialProjects.SIPING.id();
        assertThat(runs.listServices(shatinId)).extracting(Service::serviceId)
            .containsExactly("A04-M-01", "A04-S-01");
        assertThat(runs.listServices(bridgeId)).extracting(Service::serviceId)
            .containsExactly("STRUCT-DEMO", "ALGO-BRIDGE-CRACK");
        assertThat(runs.listServices(sipingId)).extracting(Service::serviceId)
            .containsExactly("ALGO-BLDG-ENERGY");

        var shatin = officialSession(OfficialProjects.SHATIN, "AREA-01");
        var bridge = officialSession(OfficialProjects.BRIDGE, "SPAN-01");
        RunRequest flood = input("createRun", RunRequest.class);
        RunRequest structure = input("bridge", RunRequest.class);
        assertThatThrownBy(() -> runs.createRun(bridge, "same-request", new RunRequest(
            flood.runId(), structure.eventId(), flood.serviceId(), flood.serviceVersion(), structure.objectId(),
            flood.scenarioStart(), flood.snapshotId(), flood.inputs(), null, null, null)))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.code()).isEqualTo("MISSING_INPUT"));

        assertThat(tx.execute(ignored -> runs.createRun(shatin, "same-request", flood)).compute())
            .isEqualTo(RunState.ComputeEnum.NEEDS_INPUT);
        assertThat(tx.execute(ignored -> runs.createRun(bridge, "same-request", structure)).compute())
            .isEqualTo(RunState.ComputeEnum.NEEDS_INPUT);
        assertThat(jdbc.queryForList("""
            SELECT DISTINCT snapshot_json::jsonb->>'requestKey' FROM business_run WHERE project_id IN (?,?)
            """, String.class, shatinId, bridgeId)).hasSize(2);
        assertThatThrownBy(() -> runs.getRun(bridge, flood.runId()))
            .isInstanceOf(PlatformException.class);
    }

    @Test
    void replaysRegisteredFramesWithoutCallingProfessionalAdapter() throws Exception {
        byte[] manifestBytes = Files.readAllBytes(samples.resolve("example-manifest.json"));
        Files.write(sampleFiles.resolve("registered-manifest.json"), manifestBytes);
        String rawDigest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(manifestBytes));
        jdbc.update("INSERT INTO asset_version VALUES (?,?,?,?,?,?,?,'sandbox')",
            PROJECT, "MANIFEST-LOCAL", "2", "application/vnd.is3.result-manifest+json", manifestBytes.length,
            rawDigest, "sample:registered-manifest.json");
        RunRequest run = new RunRequest("RUN-LOCAL", "E-W01", AnalysisCatalog.REPLAY, AnalysisCatalog.REPLAY_VERSION,
            "AREA-01", FRAME_0815, "SNAP-LOCAL", List.of(new AssetRef("MANIFEST-LOCAL", "2")), null, null, null);
        assertThat(create("local-replay", run).compute()).isEqualTo(RunState.ComputeEnum.SUCCEEDED);
        assertThat(collect(run.runId(), "RES-W01").resultIds()).containsExactly("RES-W01");
        assertThat(results.manifest(researcher, "RES-W01").taskId()).isEqualTo("FILE-RUN-LOCAL");
        assertThat(results.sample(researcher, "RES-W01", FRAME_0830, "ENT-01", "G-W1", 284, 381, null).displayValue())
            .isEqualByComparingTo("0.310");
        verifyNoInteractions(pro);

        var unconfigured = officialSession(OfficialProjects.SHATIN, "AREA-01");
        assertThatThrownBy(() -> runs.createRun(unconfigured,"undeclared-replay",run)).isInstanceOf(PlatformException.class);
        var otherProject = new SessionIdentity("REPLAY-ONLY",researcher.principal(),researcher.roles(),Set.of(),true);
        var scopedData = new DataServiceAdapter(jdbc,sampleFiles.toString(),"sandbox","","","us-east-1");
        SetupFixtures.install(jdbc,scopedData,json,otherProject.projectId(),"replay");
        jdbc.update("INSERT INTO facility VALUES (?, 'AREA-01','area','其他项目区域')",otherProject.projectId());
        runs.createEvent(otherProject,input("createEvent",Event.class));
        RunState missing = tx.execute(ignored -> runs.createRun(otherProject, "local-replay", run));
        assertThat(missing.compute()).isEqualTo(RunState.ComputeEnum.NEEDS_INPUT);
        assertThat(missing.missing()).containsExactly("MANIFEST-LOCAL");
    }

    @Test
    void queriesRealAgeGraphAndPersistsTimedPlanEvidence() throws Exception {
        assumeTrue(Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM pg_extension WHERE extname='age')",
            Boolean.class)), "This test requires real Apache AGE on the PostgreSQL test database");
        String graph = "age_test_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("SELECT ag_catalog.create_graph('" + graph + "')");
        try {
            var shatin = officialSession(OfficialProjects.SHATIN, "ENT-01");
            var service = new PlanSearchService(jdbc, json, transactionManager, runs, results,
                new DemoClockProvider(clock, "sandbox", ""), setups,
                new com.tongji.is3.poc.registry.OfficialHistory(jdbc, "sandbox", false), graph);
            PlanQuery query = input("searchPlans", PlanQuery.class);
            query = new PlanQuery(query.eventId(), query.objectId(), query.hazard(), query.asOf(), null);
            var match = service.search(shatin, query, null);
            assertThat(match.status()).isEqualTo(PlanMatches.StatusEnum.MATCHED);
            assertThat(match.items()).singleElement().satisfies(item -> assertThat(item.planId()).isEqualTo("PLAN-TRAIN-01"));
            assertThat(jdbc.queryForObject("SELECT count(*) FROM plan_evidence", Integer.class)).isEqualTo(1);
            assertThat(service.search(shatin, query, "2026-11-16T10:00:00+08:00").status())
                .isEqualTo(PlanMatches.StatusEnum.EXPIRED);
            var unrelated = new SessionIdentity(shatin.projectId(),"different-scope", Set.of("operator"),Set.of("disjoint"),false);
            assertThat(service.listPlans(unrelated)).isEmpty();
            assertThat(service.listPlans(shatin)).extracting(plan -> plan.planId()).contains("PLAN-TRAIN-01");
            var unmatched = new PlanQuery(query.eventId(), query.objectId(), "其他灾害", query.asOf(), null);
            assertThat(service.search(shatin, unmatched, null).status()).isEqualTo(PlanMatches.StatusEnum.NO_MATCH);
        } finally {
            admin.execute("SELECT ag_catalog.drop_graph('" + graph + "', true)");
        }
    }

    @Test
    void sharesPollWindowAcrossProjectsAndRecoversExpiredLease() throws Exception {
        var first = officialSession(OfficialProjects.SHATIN, "AREA-01");
        var second = officialSession(OfficialProjects.BRIDGE, "SPAN-01");
        var flood = input("createRun", RunRequest.class);
        var bridge = input("bridge", RunRequest.class);
        tx.execute(ignored -> runs.createRun(first,"poll-a",flood));
        tx.execute(ignored -> runs.createRun(second,"poll-b",bridge));
        for (var identity : List.of(first,second)) {
            jdbc.update("""
                INSERT INTO business_run SELECT (jsonb_populate_record(NULL::business_run,
                    to_jsonb(b) || jsonb_build_object('run_id','poll-' || n,'compute','running','next_poll_at',now()))).*
                FROM business_run b CROSS JOIN generate_series(1,?) n WHERE b.project_id=? AND b.run_id=?
                """, identity==first ? 27 : 5, identity.projectId(),identity==first ? flood.runId() : bridge.runId());
        }
        var wave = runs.claimDueRuns();
        assertThat(wave).hasSize(25);
        assertThat(wave.stream().filter(c -> c.run().project().equals(second.projectId()))).hasSize(5);
        assertThat(runs.claimDueRuns()).hasSize(7);
        assertThat(runs.claimDueRuns()).isEmpty();
        var old = wave.getFirst();
        jdbc.update("UPDATE business_run SET next_poll_at=now() WHERE project_id=? AND run_id=?",old.run().project(),old.run().runId());
        assertThat(runs.claimDueRuns()).singleElement().satisfies(next -> {
            assertThat(next.run().runId()).isEqualTo(old.run().runId());
            assertThat(next.until()).isAfter(old.until());
        });
    }

    private SessionIdentity officialSession(OfficialProjects project, String objectId) throws Exception {
        jdbc.update("INSERT INTO project (project_id,name) VALUES (?,?) ON CONFLICT (project_id) DO NOTHING", project.id(), project.id());
        jdbc.update("INSERT INTO facility VALUES (?,?,'object',?)", project.id(), objectId, objectId);
        jdbc.update("""
            INSERT INTO event_record
            SELECT ?,event_id,?,source_time,summary,source FROM event_record WHERE project_id=? AND event_id=?
            """, project.id(), objectId, PROJECT, project == OfficialProjects.BRIDGE ? "E-B01" : "E-W01");
        return new SessionIdentity(project.id(), researcher.principal(), researcher.roles(), Set.of(), true);
    }

    private RunState create(String key, RunRequest request) {
        return tx.execute(ignored -> runs.createRun(researcher, key, request));
    }

    private RunState collect(String runId, String resultId) {
        return tx.execute(ignored -> runs.collectResult(researcher, runId, resultId));
    }

    private RunOrchestrator newOrchestrator(ProfessionalAdapter adapter) {
        return new RunOrchestrator(jdbc, json, new WorkQueueLeaseWorker(jdbc, transactionManager, clock, 3),
            new AuditEventStore(jdbc, clock), results, adapter, setups, "fixed", null, null);
    }

    private String scopedKey(String key) throws Exception {
        return com.tongji.is3.poc.common.IdempotencyAspect.canonicalBodySha256(json.writeValueAsBytes(List.of(PROJECT,researcher.principal(),key)));
    }

    private void mockCompleted(String key, String task, String version, String manifest) throws Exception {
        when(pro.find(PROJECT, scopedKey(key))).thenReturn(Optional.of(new ProfessionalAdapter.TaskStatus(scopedKey(key), task, "succeeded", FRAME_0830, version)));
        when(pro.results(PROJECT, task)).thenReturn(List.of(manifest(manifest)));
    }

    private ProfessionalAdapter.TaskStatus status(String key, String task, String state) throws Exception {
        return new ProfessionalAdapter.TaskStatus(scopedKey(key), task, state, FRAME_0830, "demo.1");
    }

    private <T> T input(String name, Class<T> type) throws Exception {
        return json.readValue(samples.resolve("requests/" + name + ".json").toFile(), type);
    }

    private Manifest manifest(String filename) throws Exception {
        return json.readValue(samples.resolve(filename).toFile(), Manifest.class);
    }

    private static DriverManagerDataSource source() {
        return new DriverManagerDataSource(System.getenv("IS3_TEST_JDBC_URL"), System.getenv("IS3_TEST_DB_USER"),
            System.getenv("IS3_TEST_DB_PASSWORD"));
    }
}
