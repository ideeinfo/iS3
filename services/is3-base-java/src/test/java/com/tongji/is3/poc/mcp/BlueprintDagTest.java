package com.tongji.is3.poc.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.IdempotencyAspect;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.CommitBlueprintRequest;
import com.tongji.is3.poc.generated.model.DryRunBlueprint200Response;
import com.tongji.is3.poc.generated.model.TwinBlueprint;
import com.tongji.is3.poc.iot.IotPythonClient;
import com.tongji.is3.poc.iot.TwinIotUnifyService;
import com.tongji.is3.poc.queue.WorkQueueLeaseWorker;
import com.tongji.is3.poc.registry.RegistryService;
import com.tongji.is3.poc.registry.StepTwoDatabase;
import com.tongji.is3.poc.scene.SceneConfigurationStore;
import com.tongji.is3.poc.twin.TwinGroupService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataIntegrityViolationException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BlueprintDagTest {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-25T04:00:00Z"), ZoneOffset.UTC);
    private static final SessionIdentity AGENT = actor("pilot", "config_assistant");
    private static final SessionIdentity HUMAN = actor("reviewer", "iot_engineer");

    @TempDir
    Path assets;

    @Test
    void confirmsOnlyServerPreviewThenCommitsRealBranchesAndDraft() throws Exception {
        try (var db = new StepTwoDatabase()) {
            var compiler = prepare(db);
            var draft = blueprint();
            var preview = db.transaction(() -> compiler.dryRun(AGENT, draft));
            assertThat(preview.state()).isEqualTo(DryRunBlueprint200Response.StateEnum.DRY_RUN_PASSED);
            assertThat(preview.matchedModelObjects()).isOne();
            var graph = preview.resourceGraph();
            assertThat(graph.nodes()).anyMatch(n -> n.resource().kind().equals("asset") && n.sha256() != null && n.sha256().length()==64);
            var sourceEdge = graph.edges().stream().filter(e -> e.relation().equals("source")).findFirst().orElseThrow();
            assertThat(sourceEdge.target().kind()).isEqualTo("model");
            assertThat(graph.edges()).anyMatch(e -> e.source().equals(sourceEdge.target()) && e.target().kind().equals("twinGroup"));
            var reversed = new com.tongji.is3.poc.generated.model.BlueprintResourceDependency(sourceEdge.target(),sourceEdge.source(),"source");
            var cyclic = new com.tongji.is3.poc.generated.model.BlueprintResourceGraph(graph.projectId(),graph.nodes(),List.of(sourceEdge,reversed));
            assertThatThrownBy(() -> BlueprintResources.validate(cyclic)).isInstanceOf(PlatformException.class).hasMessageContaining("循环");
            var missing = new com.tongji.is3.poc.generated.model.BlueprintResourceGraph(graph.projectId(),List.of(),List.of(sourceEdge));
            assertThatThrownBy(() -> BlueprintResources.validate(missing)).isInstanceOf(PlatformException.class).hasMessageContaining("未登记");
            assertThat(preview.pendingConfirmations()).contains("草案提请复核：核对入口标注");
            assertNoBusinessWrites(db);

            var independent = db.transaction(() -> compiler.dryRun(HUMAN, draft));
            assertThat(independent).usingRecursiveComparison().ignoringFields("reviewAction").isEqualTo(preview);
            assertThat(preview.reviewAction().allowed()).isFalse();
            assertThat(independent.reviewAction().allowed()).isTrue();
            assertThat(db.jdbc.queryForObject("SELECT created_by FROM twin_blueprint", String.class)).isEqualTo("pilot");
            assertThatThrownBy(() -> db.transaction(() -> compiler.dryRun(actor("other", "config_assistant"), draft)))
                .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.code()).isEqualTo("FORBIDDEN_SCOPE"));
            assertNoBusinessWrites(db);

            var confirmation = new CommitBlueprintRequest(draft.version(), preview.pendingConfirmations());
            assertThatThrownBy(() -> db.transaction(() -> compiler.commit(AGENT, draft.blueprintId(), confirmation)))
                .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.code()).isEqualTo("FORBIDDEN_SCOPE"));
            assertThatThrownBy(() -> db.transaction(
                () -> compiler.commit(actor("pilot", "project_admin"), draft.blueprintId(), confirmation)))
                .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.code()).isEqualTo("FORBIDDEN_SCOPE"));
            assertThatThrownBy(() -> db.transaction(() -> compiler.commit(HUMAN, draft.blueprintId(),
                new CommitBlueprintRequest("1", List.of("客户端声称已批准"))))).isInstanceOf(PlatformException.class);
            assertNoBusinessWrites(db);

            var result = db.transaction(() -> compiler.commit(HUMAN, draft.blueprintId(), confirmation));
            assertThat(result.resourceGraph()).isEqualTo(graph);
            assertThat(result.parallelBranches()).containsExactly("data:published", "model:published", "iot:online",
                "twin:published");
            assertThat(result.sceneId()).isEqualTo("SC-NORTH");
            assertThat(db.jdbc.queryForMap("SELECT created_by, approved_by, state FROM twin_blueprint"))
                .containsEntry("created_by", "pilot").containsEntry("approved_by", "reviewer")
                .containsEntry("state", "committed");
            assertThat(db.jdbc.queryForObject("SELECT state FROM config_version WHERE kind='scene'", String.class)).isEqualTo("draft");
            assertThat(db.jdbc.queryForObject("SELECT state FROM iot_task", String.class)).isEqualTo("online");
            assertThat(db.jdbc.queryForObject("SELECT state FROM twin_group", String.class)).isEqualTo("published");
            assertThat(db.jdbc.queryForObject("SELECT state FROM model_job", String.class)).isEqualTo("published");
            assertThatThrownBy(() -> db.transaction(() -> compiler.commit(HUMAN, draft.blueprintId(), confirmation)))
                .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.code()).isEqualTo("VERSION_CONFLICT"));
        }
    }

    @Test
    void blocksMissingObjectsAndInvalidatesOldDependencyVersions() throws Exception {
        try (var db = new StepTwoDatabase()) {
            var compiler = prepare(db);
            var draft = blueprint();
            db.jdbc.update("DELETE FROM facility WHERE object_id='PT-01'");
            var blocked = db.transaction(() -> compiler.dryRun(AGENT, draft));
            assertThat(blocked.state()).isEqualTo(DryRunBlueprint200Response.StateEnum.BLOCKED);
            assertThat(blocked.pendingConfirmations()).contains("不能提交：场景对象尚未登记：PT-01");
            db.jdbc.update("INSERT INTO facility VALUES ('TJ-DEMO','PT-01','point','北入口水深点')");
            var preview = db.transaction(() -> compiler.dryRun(AGENT, draft));
            assertThat(preview.state()).isEqualTo(DryRunBlueprint200Response.StateEnum.DRY_RUN_PASSED);
            db.jdbc.update("INSERT INTO meta_dict VALUES ('TJ-DEMO','mon_water_depth','2','timeseries','新版','{}','published')");
            assertThatThrownBy(() -> db.transaction(() -> compiler.commit(HUMAN, draft.blueprintId(),
                new CommitBlueprintRequest("1", preview.pendingConfirmations()))))
                .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.code()).isEqualTo("VERSION_CONFLICT"));
            assertNoBusinessWrites(db);
        }
    }

    @Test
    void rejectsInvalidSceneDefinitionsAtPreviewAndSave() throws Exception {
        try (var db = new StepTwoDatabase()) {
            var compiler = prepare(db);
            for (String field : List.of("colorRamp", "breaksM", "view", "layers")) {
                var data = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.valueToTree(blueprint());
                data.put("blueprintId", "BAD-" + field);
                var scene = (com.fasterxml.jackson.databind.node.ObjectNode) data.get("sceneDraft");
                String rule = switch (field) {
                    case "colorRamp" -> { scene.putArray(field); yield "SCENE_COLOR_COUNT"; }
                    case "breaksM" -> {
                        scene.putArray(field).add(2).add(1);
                        scene.putArray("colorRamp").add("#000").add("#888").add("#fff");
                        yield "SCENE_BREAK_ORDER";
                    }
                    case "view" -> {
                        ((com.fasterxml.jackson.databind.node.ObjectNode) scene.get(field)).put("fovDeg", 180);
                        yield "SCENE_VIEW";
                    }
                    default -> { scene.putArray("layers").add("L").add("L"); yield "SCENE_LAYER_DUPLICATE"; }
                };
                var draft = JSON.treeToValue(data, TwinBlueprint.class);
                var result = db.transaction(() -> compiler.dryRun(AGENT, draft));
                assertThat(result.state()).isEqualTo(DryRunBlueprint200Response.StateEnum.BLOCKED);
                assertThat(result.pendingConfirmations()).anyMatch(note -> note.contains("sceneDraft.") && note.contains(rule));
                assertThatThrownBy(() -> SceneConfigurationStore.validateDefinition(draft.sceneDraft()))
                    .isInstanceOf(PlatformException.class).hasMessageContaining(rule);
            }
            assertNoBusinessWrites(db);
        }
    }

    @Test
    void aLateDraftPersistenceFailureRollsBackEveryBranch() throws Exception {
        try (var db = new StepTwoDatabase()) {
            var compiler = prepare(db);
            var draft = blueprint();
            var preview = db.transaction(() -> compiler.dryRun(AGENT, draft));
            db.jdbc.execute("ALTER TABLE config_version ADD CHECK (config_id <> 'SC-NORTH')");
            assertThatThrownBy(() -> db.transaction(() -> compiler.commit(HUMAN, draft.blueprintId(),
                new CommitBlueprintRequest("1", preview.pendingConfirmations()))))
                .isInstanceOf(DataIntegrityViolationException.class);
            assertNoBusinessWrites(db);
            assertThat(db.jdbc.queryForObject("SELECT state FROM twin_blueprint", String.class)).isEqualTo("dryRunPassed");
        }
    }

    @Test
    void parallelCommandKeysSerializeApprovalWithoutLockUpgradeDeadlock() throws Exception {
        try (var db = new StepTwoDatabase()) {
            var compiler = prepare(db);
            var command = new IdempotencyAspect(db.jdbc, JSON, db.manager);
            var draftA = blueprintVariant("BP-A");
            var draftB = blueprintVariant("BP-B");
            var previewA = db.transaction(() -> compiler.dryRun(AGENT, draftA));
            var previewB = db.transaction(() -> compiler.dryRun(AGENT, draftB));
            var claimed = new CountDownLatch(2);
            try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
                var a = workers.submit(() -> commandResult(command, compiler, draftA, previewA, claimed));
                var b = workers.submit(() -> commandResult(command, compiler, draftB, previewB, claimed));
                assertThat(List.of(a.get(8, TimeUnit.SECONDS), b.get(8, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("201", "VERSION_CONFLICT");
            }
            assertThat(db.jdbc.queryForObject("SELECT count(*) FROM command_log", Integer.class)).isOne();
            assertThat(db.jdbc.queryForObject("SELECT count(*) FROM twin_blueprint WHERE state = 'committed'",
                Integer.class)).isOne();
        }
    }

    private static String commandResult(IdempotencyAspect aspect, BlueprintCompiler compiler, TwinBlueprint draft,
                                        DryRunBlueprint200Response preview, CountDownLatch claimed) throws Exception {
        String key = draft.blueprintId();
        var command = new CommitBlueprintRequest("1", preview.pendingConfirmations());
        var commandKey = new IdempotencyAspect.CommandKey("TJ-DEMO", HUMAN.principal(), "commitBlueprint", key,
            "/poc/v1/blueprints/" + key + "/commit");
        try {
            return Integer.toString(aspect.execute(commandKey, JSON.writeValueAsBytes(command), () -> {
                claimed.countDown();
                try {
                    if (!claimed.await(4, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Both commands must hold the foreign-key lock before approval");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                var result = compiler.commit(HUMAN, key, command);
                return new IdempotencyAspect.Outcome(201, JSON.valueToTree(result), key);
            }).status());
        } catch (PlatformException error) {
            return error.code();
        }
    }

    private static TwinBlueprint blueprintVariant(String id) throws Exception {
        var data = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.valueToTree(blueprint());
        data.put("blueprintId", id);
        ((com.fasterxml.jackson.databind.node.ArrayNode) data.path("dictionaries")).add(JSON.readTree("""
            {"dictCode":"scene_labels","version":"1","kind":"general","label":"场景标注",
             "fields":[{"code":"label","name":"标注","dataType":"string","tag":"attr"}]}
            """));
        return JSON.treeToValue(data, TwinBlueprint.class);
    }

    private BlueprintCompiler prepare(StepTwoDatabase db) throws Exception {
        db.jdbc.update("INSERT INTO project VALUES ('TJ-DEMO','训练')");
        db.jdbc.update("INSERT INTO facility VALUES ('TJ-DEMO','ENT-01','entrance','北入口'), ('TJ-DEMO','PT-01','point','水尺')");
        db.jdbc.update("INSERT INTO meta_dict VALUES ('TJ-DEMO','facility_entrance','1','general','入口','{}','published')");
        var fixture = blueprint().dictionaries().getFirst();
        db.jdbc.update("INSERT INTO meta_dict VALUES ('TJ-DEMO','mon_water_depth','1','timeseries','水深',?,'published')",
            JSON.writeValueAsString(fixture));
        db.jdbc.update("INSERT INTO iot_product VALUES ('TJ-DEMO','WATER','1','mon_water_depth','1','{}')");
        byte[] model = JSON.writeValueAsBytes(JSON.readTree("""
            {"asset":{"version":"2.0"},"nodes":[{"extras":{"objectId":"ENT-01"}}]}
            """));
        Files.write(assets.resolve("display.gltf"), model);
        String checksum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(model));
        db.jdbc.update("""
            INSERT INTO asset_version VALUES
            ('TJ-DEMO','DISPLAY','1','model/gltf+json',?,?,'sample:display.gltf','sandbox')
            """, model.length, checksum);
        var data = new DataServiceAdapter(db.jdbc, assets.toString(), "sandbox", "", "", "us-east-1");
        var audit = new AuditEventStore(db.jdbc, CLOCK);
        var registry = new RegistryService(db.jdbc, JSON, CLOCK, audit);
        var twins = new TwinGroupService(db.jdbc, JSON, data, registry,
            new WorkQueueLeaseWorker(db.jdbc, db.manager, CLOCK, 3), audit);
        return new BlueprintCompiler(db.jdbc, JSON, new BlueprintEvidence(db.jdbc, JSON, data), registry, twins,
            new TwinIotUnifyService(db.jdbc, JSON, new IotPythonClient("http://127.0.0.1:28382"), CLOCK,
                org.mockito.Mockito.mock(com.tongji.is3.poc.iot.PointPlacementVerifier.class),
                new com.tongji.is3.poc.common.AuditEventStore(db.jdbc, CLOCK),
                org.mockito.Mockito.mock(com.tongji.is3.poc.iot.MonitoringAlerts.class)),
            new SceneConfigurationStore(db.jdbc, JSON, data), audit);
    }

    private static void assertNoBusinessWrites(StepTwoDatabase db) {
        assertThat(db.jdbc.queryForObject("""
            SELECT (SELECT count(*) FROM model_job) + (SELECT count(*) FROM iot_task)
            + (SELECT count(*) FROM twin_group) + (SELECT count(*) FROM config_version)
            + (SELECT count(*) FROM work_queue)
            """, Integer.class)).isZero();
    }

    private static SessionIdentity actor(String principal, String role) {
        return new SessionIdentity("TJ-DEMO", principal, Set.of(role), Set.of(), true);
    }

    private static TwinBlueprint blueprint() throws Exception {
        return JSON.readValue("""
            {"blueprintId":"BP-NORTH","version":"1","intentSummary":"北入口",
             "mcpSources":["is3_config_mcp"],"needsHumanConfirm":["核对入口标注"],
             "dictionaries":[{"dictCode":"mon_water_depth","version":"1","kind":"timeseries","label":"水深","fields":[
               {"code":"device","name":"设备","dataType":"string","tag":"ts_identity"},
               {"code":"time","name":"时刻","dataType":"timestamp","tag":"ts_time"},
               {"code":"depth","name":"水深","dataType":"double","tag":"ts_field","unit":"mm"}
             ]}],
             "modelJobs":[{"jobId":"MDL-NORTH","modelId":"DISPLAY","version":"1","layerRole":"interactive",
               "sourceFormat":"gltf","sourceAsset":{"assetId":"DISPLAY","version":"1"},"engineMode":"builtin",
               "spatialTransform":{"crs":"ENU","originLonLat":[114.1917,22.3819]}}],
             "iotTasks":[{"taskCode":"TASK-NORTH","productId":"WATER","productVersion":"1","targetDictCode":"mon_water_depth",
               "protocol":"mqtt","endpoint":{"host":"mosquitto-mqtt","port":1883,"topic":"is3/north"},"desiredState":"online"}],
             "twinGroups":[{"groupId":"G-NORTH","templateCode":"TPL-ENT","label":"北入口孪生","modelId":"DISPLAY",
               "mainDictCode":"facility_entrance","mainDictVersion":"1","filter":{"kind":"entrance"},
               "subBindings":[{"subName":"净水深","subType":"mon_water_depth","category":"telemetry"}]}],
             "sceneDraft":{"sceneId":"SC-NORTH","version":"1","model":{"assetId":"DISPLAY","version":"1"},
               "gridVersion":"G-W1","layers":["model","observations"],"breaksM":[0.1],"colorRamp":["#DBEFF5","#174D79"],
               "noData":-9999,"rawUnit":"m","timeField":"simulationTime","objectId":"ENT-01","scopeObjectIds":["ENT-01"],
               "view":{"crs":"ENU","eye":[1,2,3],"target":[0,0,0],"fovDeg":45},
               "layerBindings":[{"layerId":"model","mode":"originalModel","asset":{"assetId":"DISPLAY","version":"1"}},
                                {"layerId":"observations","mode":"pointSeries","pointId":"PT-01"}],"engineMode":"builtin"}}
            """, TwinBlueprint.class);
    }
}
