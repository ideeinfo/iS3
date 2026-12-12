package com.tongji.is3.poc.scene;

import com.tongji.is3.poc.registry.SetupFixtures;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.analysis.AnalysisResultStore;
import com.tongji.is3.poc.analysis.ProfessionalAdapter;
import com.tongji.is3.poc.analysis.RunOrchestrator;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.DisplayCheckResult;
import com.tongji.is3.poc.generated.model.Event;
import com.tongji.is3.poc.generated.model.Manifest;
import com.tongji.is3.poc.generated.model.PublishScene200Response;
import com.tongji.is3.poc.generated.model.PublishSceneRequest;
import com.tongji.is3.poc.generated.model.RunRequest;
import com.tongji.is3.poc.generated.model.RunState;
import com.tongji.is3.poc.generated.model.Scene;
import com.tongji.is3.poc.generated.model.SetupChange;
import com.tongji.is3.poc.generated.model.SuitgpSessionRequest;
import com.tongji.is3.poc.generated.model.VerifyDisplayRequest;
import com.tongji.is3.poc.queue.WorkQueueLeaseWorker;
import com.tongji.is3.poc.registry.ProjectSetupRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@EnabledIfEnvironmentVariable(named = "IS3_TEST_JDBC_URL", matches = ".+")
class SceneVerifyTest {
    private static final String PROJECT = "TJ-DEMO";
    private static final String SCENE = "SC-W";
    private static final String RUN = "R-W01";
    private final Path samples = Path.of("../../samples").toAbsolutePath().normalize();
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final Clock clock = Clock.systemUTC();
    private final SessionIdentity editor = new SessionIdentity(PROJECT, "scene-editor", Set.of("project_admin", "viewer"), Set.of(), true);
    private final SessionIdentity reader = new SessionIdentity(PROJECT, "reviewer", Set.of("viewer"), Set.of(), true);
    private JdbcTemplate admin;
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private SceneConfigurationStore store;
    private SceneDisplayVerification verification;
    private ProjectSetupRegistry registry;
    private AnalysisResultStore results;
    private String schema;

    @BeforeEach
    void seedVerifiedAnalysisResult() throws Exception {
        assumeTrue(Files.isRegularFile(samples.resolve("example-manifest.json")), "Requires the original development samples");
        admin = new JdbcTemplate(source());
        schema = "is3_scene_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + schema);
        var dataSource = source();
        dataSource.setSchema(schema);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V1__core_schema.sql"),
            new ClassPathResource("db/migration/V3__command_replay_and_utc_leases.sql"),
            new ClassPathResource("db/migration/V4__analysis_offer_and_event_source.sql"),
            new ClassPathResource("db/migration/V8__sandbox_publication_channel.sql"),
            new ClassPathResource("db/migration/V13__project_setup_publication.sql"),
            new ClassPathResource("db/migration/V14__asset_filename.sql"),
            new ClassPathResource("db/migration/V20_1__project_setup_draft.sql"),
            new ClassPathResource("db/migration/V31__draft_revision_and_summary.sql"),
            new ClassPathResource("db/migration/V24__project_configuration_domains.sql")).execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        com.tongji.is3.poc.registry.StepTwoDatabase.applyPublicationMigration(jdbc);
        var transactionManager = new DataSourceTransactionManager(dataSource);
        tx = new TransactionTemplate(transactionManager);
        jdbc.update("INSERT INTO project VALUES (?,?)", PROJECT, "沙田场景验证");
        for (String object : List.of("AREA-01", "ENT-01", "PT-01")) {
            jdbc.update("INSERT INTO facility VALUES (?,?,?,?)", PROJECT, object, "object", object);
        }
        jdbc.update("INSERT INTO object_relation VALUES (?,?,?,'2026-11-16T00:00:00Z',NULL)", PROJECT, "ENT-01", "AREA-01");
        for (var file : json.readTree(samples.resolve("assets.json").toFile())) {
            jdbc.update("INSERT INTO asset_version VALUES (?,?,?,?,?,?,?,'sandbox')", PROJECT, file.get("assetId").asText(),
                file.get("version").asText(), file.get("mediaType").asText(), file.get("byteSize").asLong(),
                file.get("sha256").asText(), "sample:" + file.get("file").asText());
        }
        com.tongji.is3.poc.registry.StepTwoDatabase.applyR1Lifecycle(jdbc);
        var data = new DataServiceAdapter(jdbc, samples.resolve("files").toString(), "sandbox", "", "", "us-east-1");
        SetupFixtures.install(jdbc,data,json,PROJECT,"shatin");
        results = new AnalysisResultStore(jdbc, json, data);
        registry = SetupFixtures.registry(jdbc, data, json, clock);
        var pro = mock(ProfessionalAdapter.class);
        String key = com.tongji.is3.poc.common.IdempotencyAspect.canonicalBodySha256(json.writeValueAsBytes(List.of(PROJECT,editor.principal(),"S-W01")));
        var outcome = new ProfessionalAdapter.TaskStatus(key, "W01", "succeeded", OffsetDateTime.now(clock), "demo.1");
        when(pro.find(PROJECT,key)).thenReturn(Optional.of(outcome));
        var manifest = json.readValue(samples.resolve("example-manifest.json").toFile(), Manifest.class);
        when(pro.results(PROJECT, "W01")).thenReturn(List.of(manifest));
        var queue = new WorkQueueLeaseWorker(jdbc, transactionManager, clock, 3);
        var audit = new AuditEventStore(jdbc, clock);
        var runs = new RunOrchestrator(jdbc, json, queue, audit, results, pro, registry, "fixed", null, null);
        var event = input("createEvent", Event.class);
        var run = input("createRun", RunRequest.class);
        tx.executeWithoutResult(ignored -> {
            runs.createEvent(editor, event);
            runs.createRun(editor, "S-W01", run);
        });
        runs.process();
        assertThat(tx.execute(ignored -> runs.collectResult(editor, RUN, manifest.resultId())).ingest())
            .isEqualTo(RunState.IngestEnum.READY);
        store = new SceneConfigurationStore(jdbc, json, data);
        verification = new SceneDisplayVerification(jdbc, json, store, runs, results, registry, audit, "fixed");
    }

    @AfterEach
    void cleanup() {
        if (schema != null) {
            admin.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @Test
    void northEntranceRequiresBothAnchoredFramesAndReleasesOnlyCheckedVersion() throws Exception {
        save("saveScene");
        assertThatThrownBy(() -> store.loadPublishedOrEditDraft(reader, SCENE, "1")).isInstanceOfSatisfying(PlatformException.class,
            error -> assertThat(error.status().value()).isEqualTo(403));
        assertBlocked("1");
        var oneFrame = request();
        ((ArrayNode) oneFrame.get("samples")).remove(1);
        assertThat(verify(oneFrame).runState().display()).isEqualTo(RunState.DisplayEnum.PENDING);
        assertBlocked("1");

        var secondPoint = request();
        ((ObjectNode) secondPoint.at("/samples/1")).put("col", 380).put("displayValue", 0.313);
        assertThat(verify(secondPoint).outcome()).isEqualTo(DisplayCheckResult.OutcomeEnum.VERIFIED);
        assertBlocked("1");

        var checked = verify(request());
        assertThat(checked.outcome()).isEqualTo(DisplayCheckResult.OutcomeEnum.VERIFIED);
        assertThat(checked.runState().display()).isEqualTo(RunState.DisplayEnum.READY);

        Scene next = json.treeToValue(json.valueToTree(input("saveScene", Scene.class)).<ObjectNode>deepCopy().put("version", "2"), Scene.class);
        tx.execute(ignored -> store.save(editor, SCENE, next));
        assertBlocked("2");
        assertThat(publish("1").state()).isEqualTo(PublishScene200Response.StateEnum.PUBLISHED);
        assertThat(store.loadPublishedOrEditDraft(reader, SCENE, "1").objectId()).isEqualTo("ENT-01");
    }

    @Test
    void maskedDryAndAdjacentCellsUseTheirOwnExactValues() throws Exception {
        save("saveScene");
        var checks = request();
        var samples = (ArrayNode) checks.get("samples");
        samples.add(sample(samples, 284, 380, 0.313));
        samples.add(sample(samples, 283, 381, 0.312));
        samples.add(sample(samples, 1, 1, null));
        samples.add(sample(samples, 284, 1, 0.0));
        assertThat(verify(checks).runState().display()).isEqualTo(RunState.DisplayEnum.READY);
        String evidence = jdbc.queryForObject("SELECT sample_json FROM scene_check", String.class);
        assertThat(json.readTree(evidence).at("/readings/4/quality").asText()).isEqualTo("noData");
        assertThat(json.readTree(evidence).at("/readings/5/quality").asText()).isEqualTo("valid");

        ((ObjectNode) samples.get(4)).put("displayValue", 0);
        var mismatch = verify(checks);
        assertThat(mismatch.outcome()).isEqualTo(DisplayCheckResult.OutcomeEnum.MISMATCH);
        assertThat(mismatch.runState().display()).isEqualTo(RunState.DisplayEnum.UNMAPPED);
        assertBlocked("1");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_event WHERE action='analysis.displayCheck'", Integer.class))
            .isEqualTo(2);
    }

    @Test
    void configuredOvernightFramesRequireOneAnchorAndCurrentRevision() throws Exception {
        String checkObject = "CHK-17";
        String sceneId = "STATION-CHECK";
        String resultId = "OVERNIGHT-DEPTH";
        List<String> times = List.of("2028-03-10T23:52:00+08:00", "2028-03-10T23:59:00+08:00", "2028-03-11T00:13:00+08:00");
        jdbc.update("INSERT INTO facility VALUES (?,?,?,?)", PROJECT, checkObject, "object", checkObject);
        var manifest = (ObjectNode) json.readTree(samples.resolve("example-manifest.json").toFile());
        manifest.put("resultId", resultId).put("objectId", checkObject);
        var frames = (ArrayNode) manifest.path("files");
        frames.add(frames.get(0).deepCopy());
        for (int index = 0; index < times.size(); index++) {
            ((ObjectNode) frames.get(index)).put("simulationTime", times.get(index));
        }
        var offer = json.treeToValue(manifest, Manifest.class);
        tx.executeWithoutResult(ignored -> results.persistOffers(PROJECT, RUN, List.of(offer)));

        var plannedScene = (ObjectNode) json.readTree(samples.resolve("requests/saveScene.json").toFile());
        plannedScene.put("sceneId", sceneId).put("objectId", checkObject);
        plannedScene.putArray("scopeObjectIds").add(checkObject);
        plannedScene.path("layerBindings").forEach(layer -> {
            if (layer.hasNonNull("resultId")) ((ObjectNode) layer).put("resultId", resultId);
        });
        ((ObjectNode) plannedScene.path("view")).putArray("target").add(265).add(-295).add(3.2);
        var declared = json.createObjectNode().put("schemaVersion", 2);
        var profile = declared.putObject("profile").put("caseId", "overnight-station").put("studioMode", "cesium-flood-gate");
        profile.putObject("registration");
        profile.putObject("homePreview");
        profile.putArray("modelLayers");
        profile.putArray("colorRules");
        declared.putArray("runs");
        var flood = declared.putObject("flood").put("resultId", resultId);
        flood.set("scene", plannedScene);
        flood.set("times", json.valueToTree(times));
        flood.putObject("sampleCell").put("row", 284).put("col", 380);
        var policy = flood.putObject("replay").put("thresholdM", .30).put("initialIndex", 0).put("timeZone", "Asia/Shanghai");
        policy.putArray("leadMinutes");
        var publisher = new SessionIdentity(PROJECT, "integrator", Set.of("project_admin"), Set.of(), true);
        publishConfiguration(publisher, 1L, "night.1", declared);
        Scene scene = json.treeToValue(plannedScene, Scene.class);
        tx.execute(ignored -> store.save(editor, sceneId, scene));

        var checks = request().put("sceneId", sceneId).put("resultId", resultId);
        var submitted = checks.putArray("samples");
        for (int index = 0; index < times.size(); index++) {
            submitted.addObject().put("objectId", checkObject).put("row", 284).put("col", 380)
                .put("simulationTime", times.get(index)).put("displayValue", index == 1 ? .313 : .144).put("unit", "m");
        }
        var missing = checks.deepCopy();
        ((ArrayNode) missing.get("samples")).remove(2);
        assertThat(verify(missing).runState().display()).isEqualTo(RunState.DisplayEnum.PENDING);
        var otherCell = checks.deepCopy();
        ((ObjectNode) otherCell.at("/samples/2")).put("col", 381).put("displayValue", .14);
        assertThat(verify(otherCell).runState().display()).isEqualTo(RunState.DisplayEnum.PENDING);
        assertThat(verify(checks).runState().display()).isEqualTo(RunState.DisplayEnum.READY);

        profile.put("caseId", "renamed-station");
        publishConfiguration(publisher, 2L, "night.2", declared);
        var publication = new PublishSceneRequest(resultId, checkObject);
        assertThatThrownBy(() -> tx.execute(ignored -> verification.publish(editor, sceneId, "1", publication)))
            .isInstanceOfSatisfying(PlatformException.class, failure -> assertThat(failure.code()).isEqualTo("VERSION_CONFLICT"));
        assertThat(verify(checks).runState().display()).isEqualTo(RunState.DisplayEnum.READY);
        assertThat(tx.execute(ignored -> verification.publish(editor, sceneId, "1", publication)).state())
            .isEqualTo(PublishScene200Response.StateEnum.PUBLISHED);

        ((ArrayNode) flood.path("times")).add("2028-03-11T00:27:00+08:00");
        publishConfiguration(publisher, 3L, "night.3", declared);
        assertThatThrownBy(() -> verify(checks)).isInstanceOfSatisfying(PlatformException.class,
            failure -> assertThat(failure.code()).isEqualTo("MISSING_INPUT"));

        flood.putArray("times").add(times.get(0));
        publishConfiguration(publisher, 4L, "night.single", declared);
        var single = checks.deepCopy();
        single.putArray("samples").add(submitted.get(0));
        assertThat(verify(single).runState().display()).isEqualTo(RunState.DisplayEnum.READY);
    }

    private void publishConfiguration(SessionIdentity publisher, long generation, String version, ObjectNode configuration) {
        var change = new SetupChange(generation, version, json.convertValue(configuration, new TypeReference<Map<String, Object>>() {}));
        assertThat(registry.preview(publisher, change).issues()).isEmpty();
        tx.execute(ignored -> registry.publish(publisher, change));
    }

    @Test
    void wrongSiteEngineProjectAndGridCannotReuseFixedVerification() throws Exception {
        save("saveScene");
        assertThatThrownBy(() -> verify(request().put("site", "vehicle"))).isInstanceOfSatisfying(PlatformException.class,
            error -> assertThat(error.status().value()).isEqualTo(422));
        assertThatThrownBy(() -> verify(request().put("engineMode", "suitgp"))).isInstanceOf(PlatformException.class);
        assertThatThrownBy(() -> verify(request().put("gridVersion", "G-W2"))).isInstanceOfSatisfying(PlatformException.class,
            error -> assertThat(error.code()).isEqualTo("GRID_MISMATCH"));
        var mismatchedTime = request();
        ((ObjectNode) mismatchedTime.at("/samples/1")).put("simulationTime", "2026-11-16T08:31:00+08:00").putNull("displayValue");
        assertThat(verify(mismatchedTime).outcome()).isEqualTo(DisplayCheckResult.OutcomeEnum.UNMAPPED);
        assertBlocked("1");

        var outsider = new SessionIdentity("OTHER", "reviewer", Set.of("viewer"), Set.of(), true);
        assertThatThrownBy(() -> store.loadPublishedOrEditDraft(outsider, SCENE, "1")).isInstanceOfSatisfying(PlatformException.class,
            error -> assertThat(error.status().value()).isEqualTo(404));
        var scoped = new SessionIdentity(PROJECT, "reviewer", Set.of("viewer"), Set.of("ENT-01"), false);
        assertThatThrownBy(() -> store.loadPublishedOrEditDraft(scoped, SCENE, "1")).isInstanceOfSatisfying(PlatformException.class,
            error -> assertThat(error.status().value()).isEqualTo(403));
    }

    @Test
    void suitgpWithoutAuthorizedIssuerReturnsUnavailableAndRejectsWrongProjectFirst() throws Exception {
        save("saveSceneSuitgp");
        var notInstalled = new StaticListableBeanFactory().getBeanProvider(SuitgpSessionService.AuthorizedIssuer.class);
        var sessions = new SuitgpSessionService(store, notInstalled, clock);
        SuitgpSessionRequest request = input("issueSuitgpToken", SuitgpSessionRequest.class);
        assertThatThrownBy(() -> sessions.issue(editor, request)).isInstanceOfSatisfying(PlatformException.class,
            error -> assertThat(error.status().value()).isEqualTo(503));
        var wrong = new SuitgpSessionRequest(request.sceneId(), request.sceneVersion(), "UNAPPROVED-PROJECT", false);
        assertThatThrownBy(() -> sessions.issue(editor, wrong)).isInstanceOfSatisfying(PlatformException.class,
            error -> assertThat(error.status().value()).isEqualTo(403));
    }

    private static ObjectNode sample(ArrayNode samples, int row, int col, Double value) {
        ObjectNode check = ((ObjectNode) samples.get(1)).deepCopy().put("row", row).put("col", col);
        return value == null ? check.putNull("displayValue") : check.put("displayValue", value);
    }

    private void save(String name) throws Exception {
        Scene scene = input(name, Scene.class);
        tx.execute(ignored -> store.save(editor, scene.sceneId(), scene));
    }

    private ObjectNode request() throws Exception {
        return (ObjectNode) json.readTree(samples.resolve("requests/verifyDisplay.json").toFile());
    }

    private DisplayCheckResult verify(ObjectNode body) throws Exception {
        VerifyDisplayRequest request = json.treeToValue(body, VerifyDisplayRequest.class);
        return tx.execute(ignored -> verification.verify(editor, RUN, request));
    }

    private PublishScene200Response publish(String version) throws Exception {
        PublishSceneRequest request = input("publishScene", PublishSceneRequest.class);
        return tx.execute(ignored -> verification.publish(editor, SCENE, version, request));
    }

    private void assertBlocked(String version) {
        assertThatThrownBy(() -> publish(version)).isInstanceOfSatisfying(PlatformException.class,
            error -> assertThat(error.code()).isEqualTo("MISSING_INPUT"));
    }

    private <T> T input(String name, Class<T> type) throws Exception {
        return json.readValue(samples.resolve("requests/" + name + ".json").toFile(), type);
    }

    private static DriverManagerDataSource source() {
        return new DriverManagerDataSource(System.getenv("IS3_TEST_JDBC_URL"), System.getenv("IS3_TEST_DB_USER"),
            System.getenv("IS3_TEST_DB_PASSWORD"));
    }
}
