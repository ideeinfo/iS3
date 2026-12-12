package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.SetupChange;
import com.tongji.is3.poc.generated.model.SetupDraftRequest;
import com.tongji.is3.poc.generated.model.SetupIssue;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;

class ProjectSetupRegistryTest {
    private final ObjectMapper json=new ObjectMapper().findAndRegisterModules();
    private final SessionIdentity actor=new SessionIdentity("PUMP-DEMO","engineer",Set.of("project_admin", "viewer"),Set.of(),true);
    private final Map<String,Object> base=Map.of("schemaVersion",2,"profile",Map.of("caseId","lift",
        "studioMode","composite-model-studio","registration",Map.of(),"homePreview",Map.of(),"modelLayers",List.of(),"colorRules",List.of()),
        "runs",List.of(),"capabilities",Map.of("scene",true));

    @Test void reportsLayerPointAndRuleChangesWithoutDependingOnJsonPropertyOrder() throws Exception {
        var before = json.readTree("""
            {"profile":{"modelLayers":[{"id":"A","version":"1"}]},"iot":{"points":{"S":{"x":1},"T":{}},
              "rules":[{"operator":">","threshold":0.004,"alarmLevel":"High"}]}}
            """);
        var after = json.readTree("""
            {"profile":{"modelLayers":[{"version":"1","id":"A"},{"id":"B"}]},"iot":{"points":{"S":{"x":2}},
              "rules":[{"operator":">","threshold":0.005,"alarmLevel":"High"}]}}
            """);
        assertThat(SetupDifferences.compare(before, after)).extracting(d -> d.group()+"/"+d.id()+"/"+d.action())
            .containsExactly("layers/model/B/added","points/S/changed","points/T/removed","rules/iot/High/changed");
    }

    @Test void reportsFacilityReplayPointChangesInPreflight() throws Exception {
        var before = json.readTree("""
            {"profile":{"surveyedFacility":{"id":"TUNNEL"}}}
            """);
        var after = json.readTree("""
            {"profile":{"surveyedFacility":{"id":"TUNNEL","replayBindings":[
              {"zoneId":"north","pointId":"P-NORTH","deviceId":"SIM-METER","channelCode":"depth"}
            ]}}}
            """);
        assertThat(SetupDifferences.compare(before, after)).extracting(d -> d.group()+"/"+d.id()+"/"+d.action())
            .containsExactly("points/facility/TUNNEL/north/added");
    }

    @Test void facilityPlacementRequiresAnExactModelVersionAndRegisteredProjectFacility() throws Exception {
        try (var db = new StepTwoDatabase()) {
            var registry = prepare(db);
            var data = new DataServiceAdapter(db.jdbc, "../../samples/files", "sandbox", "", "", "us-east-1");
            db.jdbc.update("INSERT INTO facility(project_id,object_id,kind,label) VALUES (?,?,?,?),(?,?,?,?)",
                actor.projectId(), "PUMP-ROOM", "facility", "Pump room", actor.projectId(), "ENTRANCE", "entrance", "Entrance");
            var gltf = new org.springframework.core.io.ByteArrayResource("""
                {"asset":{"version":"2.0"},"nodes":[{"name":"Floor"}]}
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            data.uploadAsset(actor, "PUMP-MODEL", "2", gltf, "application/octet-stream", "project", "floor.gltf");
            data.uploadAsset(actor, "NOT-MODEL", "2", gltf, "application/json", "project", "data.json");
            var doc = (com.fasterxml.jackson.databind.node.ObjectNode) json.valueToTree(base);
            var profile = (com.fasterxml.jackson.databind.node.ObjectNode) doc.path("profile");
            var links = profile.putArray("facilityPlacementModels");
            var link = links.addObject().put("facilityId", "PUMP-ROOM");
            var model = link.putObject("model").put("assetId", "PUMP-MODEL").put("version", "2");
            var request = new SetupChange(0L, "placement", json.convertValue(doc, new com.fasterxml.jackson.core.type.TypeReference<>() {}));
            assertThat(registry.preview(actor, request).changes()).extracting(change -> change.id())
                .containsExactly("facility-model/PUMP-ROOM");
            assertThat(db.transaction(() -> registry.publish(actor, request)).currentVersion()).isEqualTo("placement");

            link.put("facilityId", "ENTRANCE");
            model.put("assetId", "NOT-MODEL");
            var wrongKind = new SetupChange(1L, "invalid", json.convertValue(doc, new com.fasterxml.jackson.core.type.TypeReference<>() {}));
            assertThat(registry.preview(actor, wrongKind).issues()).extracting(SetupIssue::field)
                .containsExactly("profile.facilityPlacementModels[0].facilityId", "profile.facilityPlacementModels[0].model");
            model.put("version", "404");
            links.add(link.deepCopy());
            assertThat(SetupValidation.check(doc, (id, version) -> !"404".equals(version))).extracting(SetupIssue::field)
                .contains("profile.facilityPlacementModels[0].model", "profile.facilityPlacementModels[1].facilityId");
        }
    }

    @Test void channelAndMetricErrorsIdentifyTheFieldBeforePublication() {
        var doc = json.valueToTree(base).deepCopy();
        var root = (com.fasterxml.jackson.databind.node.ObjectNode) doc;
        root.set("iot", json.valueToTree(Map.of("channels", List.of(
            Map.of("channel","liquid","productId","unit","productVersion","3","rules",List.of()),
            Map.of("channel","liquid","productId","unit","productVersion","3","rules",List.of())),
            "points",Map.of("new-probe",Map.of("channel","unknown")))));
        ((com.fasterxml.jackson.databind.node.ObjectNode)root.path("profile")).set("resultBindings", json.valueToTree(List.of(
            Map.of("resultId","level","unit","m","metricLabelZh","液位","metricLabelEn","Level","decimals",40,"objects",List.of()))));
        assertThat(SetupValidation.check(root,(id,ver) -> true)).extracting(SetupIssue::field)
            .contains("iot.channels[1].channel","iot.points.new-probe.channel","profile.resultBindings[0].decimals","profile.resultBindings[0].objects");
    }

    @Test void invalidReferencesKeepTheCurrentVersionAndHistorySupportsRollback() {
        try (var db=new StepTwoDatabase()) {
            var registry=prepare(db);
            var tx=new TransactionTemplate(db.manager);
            assertThat(registry.state(actor).currentVersion()).isNull();
            var created=tx.execute(s->registry.publish(actor,new SetupChange(0L,"one",base)));
            assertThat(created.generation()).isEqualTo(1L);
            var broken=new LinkedHashMap<>(base);
            broken.put("referencedAssets",List.of(Map.of("assetId","unregistered","version","42")));
            var change=new SetupChange(1L,"two",broken);
            assertThat(registry.preview(actor,change).issues()).extracting(SetupIssue::field).contains("referencedAssets[0]");
            assertThatThrownBy(()->tx.execute(s->registry.publish(actor,change))).isInstanceOf(PlatformException.class);
            assertThat(registry.state(actor).currentVersion()).isEqualTo("one");
            var patched=new LinkedHashMap<>(base); patched.put("capabilities",Map.of("scene",false));
            var next=tx.execute(s->registry.publish(actor,new SetupChange(1L,"two",patched)));
            assertThat(next.capabilities()).doesNotContain("scene");
            assertThat(tx.execute(s->registry.publish(actor,new SetupChange(1L,"two",patched))).generation()).isEqualTo(2);
            assertThatThrownBy(()->tx.execute(s->registry.publish(actor,new SetupChange(2L,"two",base)))).isInstanceOf(PlatformException.class);
            var restored=tx.execute(s->registry.publish(actor,new SetupChange(2L,"one",null)));
            assertThat(restored.history()).hasSize(3);
            assertThat(restored.capabilities()).contains("scene");
            var assistant=new SessionIdentity(actor.projectId(),"assistant",Set.of("config_assistant"),Set.of(),true);
            assertThat(registry.state(assistant).canReadDocument()).isFalse();
            assertThat(registry.state(assistant).history()).isEmpty();
        }
    }
    @Test void previewAndReactivationRequireTheDeclaredFacilityAnchor() throws Exception {
        try (var db = new StepTwoDatabase()) {
            var registry = prepare(db);
            var tx = new TransactionTemplate(db.manager);
            tx.execute(s -> registry.publish(actor, new SetupChange(0L, "current", base)));
            var assets = new DataServiceAdapter(db.jdbc, "../../samples/files", "sandbox", "", "", "us-east-1");
            for (int schema : List.of(1, 2)) {
                var doc = (com.fasterxml.jackson.databind.node.ObjectNode) json.valueToTree(base);
                doc.put("schemaVersion", schema);
                var profile = (com.fasterxml.jackson.databind.node.ObjectNode) doc.path("profile");
                profile.putObject("surveyedFacility").put("longitude",7).put("latitude",46).put("heightHKPD",310);
                var version = "archived-" + schema;
                assets.uploadAsset(actor, "PROJECT-SETUP", version, new org.springframework.core.io.ByteArrayResource(
                    json.writeValueAsBytes(doc)), "application/json", "project");
                var change = new SetupChange(1L, version, null);
                assertThat(registry.preview(actor, change).issues()).extracting(SetupIssue::field)
                    .containsExactly("profile.surveyedFacility.anchor");
                assertThatThrownBy(() -> tx.execute(s -> registry.publish(actor, change)))
                    .isInstanceOfSatisfying(PlatformException.class, e -> assertThat(e.fields()).contains("profile.surveyedFacility.anchor"));
            }
            var active = registry.state(actor);
            assertThat(active.currentVersion()).isEqualTo("current");
            assertThat(active.generation()).isEqualTo(1);
        }
    }

    @Test void registrationChecksValidateCoordinatesAndExactAssetVersion() {
        var document = json.valueToTree(base);
        var registration = (com.fasterxml.jackson.databind.node.ObjectNode) document.at("/profile/registration");
        registration.put("primaryAssetId","LIFT-MODEL").put("primaryVersion","revised.7");
        var points = registration.putArray("checkPoints");
        var first = points.addObject().put("id","CONTROL-N7").put("toleranceM",0.07);
        first.putArray("target").add(610).add(315).add(7.35);
        first.putArray("before").add(611).add(315.25).add(7.10);
        first.putArray("after").add(610.01).add(315.01).add(7.36);
        var registered = (java.util.function.BiPredicate<String,String>)
            (id,version) -> "LIFT-MODEL".equals(id) && "revised.7".equals(version);
        assertThat(SetupValidation.check(document,registered)).isEmpty();

        registration.put("primaryVersion","unregistered");
        var invalid = points.addObject().put("id","CONTROL-N7").put("toleranceM",0);
        invalid.putArray("target").add(3).add(4);
        invalid.putArray("before").add(3).add(4).add("unknown");
        invalid.putArray("after").add(3).add(4).add(0);
        assertThat(SetupValidation.check(document,registered)).extracting(SetupIssue::field)
            .containsExactlyInAnyOrder("profile.registration.primaryVersion", "profile.registration.checkPoints[1].id",
                "profile.registration.checkPoints[1].target", "profile.registration.checkPoints[1].before",
                "profile.registration.checkPoints[1].toleranceM");
    }

    @Test void primaryRegistrationUsesAnExactDeclaredLayerVersion() {
        var document = json.valueToTree(base);
        var registration = (com.fasterxml.jackson.databind.node.ObjectNode) document.at("/profile/registration");
        registration.put("primaryAssetId", "ASSEMBLY");
        var layers = (com.fasterxml.jackson.databind.node.ArrayNode) document.at("/profile/modelLayers");
        layers.addObject().put("assetId", "ASSEMBLY").put("version", "r7");
        assertThat(SetupValidation.check(document, (id, version) -> "ASSEMBLY".equals(id) && "r7".equals(version))).isEmpty();
        layers.addObject().put("assetId", "ASSEMBLY").put("version", "r9");
        assertThat(SetupValidation.check(document, (id, version) -> true)).extracting(SetupIssue::field)
            .containsExactly("profile.registration.primaryVersion");
        registration.put("primaryVersion", "r7");
        layers.addObject().put("assetId", "OLD-MODEL");
        assertThat(SetupValidation.check(document, (id, version) -> true)).extracting(SetupIssue::field)
            .containsExactly("profile.modelLayers[2].version");
    }

    @Test void geographyValidationUsesExactReferencesAndFiniteCoordinates() throws Exception {
        var doc = (com.fasterxml.jackson.databind.node.ObjectNode) json.valueToTree(base);
        doc.set("geography", json.readTree("""
            {"scene":{"assetId":"SURVEY","version":"7"},"image":{"assetId":"ORTHO","version":"4"},
             "attribution":{"labelZh":"测绘资料","labelEn":"Survey data","url":"https://survey.example.org/map"},
             "region":{"imagery":[{"asset":{"assetId":"VALLEY","version":"r8"},"bounds":[7,46,8,47],
                                   "minimumLevel":6,"credit":"Valley survey"}]}}
            """));
        var facility = ((com.fasterxml.jackson.databind.node.ObjectNode) doc.path("profile"))
            .putObject("surveyedFacility").putObject("anchor");
        facility.put("longitude", 7.2).put("latitude", 46.3).put("heightM", 313).put("verticalDatum", "VALLEY-Z");
        assertThat(SetupValidation.check(doc, (id, version) -> true)).isEmpty();
        facility.put("latitude", 113).put("heightM", "313");
        ((com.fasterxml.jackson.databind.node.ObjectNode)doc.at("/geography/region/imagery/0"))
            .putArray("bounds").add(8).add(46).add(7).add(47);
        assertThat(SetupValidation.check(doc, (id, version) -> !id.equals("VALLEY"))).extracting(SetupIssue::field)
            .containsExactlyInAnyOrder("profile.surveyedFacility.anchor.latitude", "profile.surveyedFacility.anchor.heightM",
                "geography.region.imagery[0].asset", "geography.region.imagery[0].bounds");
    }

    @Test void historicalInputsNeedTheirExplicitCoordinatesVersionsAndReplayBeforePublication() throws Exception {
        var doc = (com.fasterxml.jackson.databind.node.ObjectNode) json.valueToTree(base);
        doc.put("schemaVersion", 1);
        var profile = (com.fasterxml.jackson.databind.node.ObjectNode) doc.path("profile");
        ((com.fasterxml.jackson.databind.node.ObjectNode) profile.path("homePreview")).put("timeSeriesAssetId", "VALUES");
        profile.putObject("surveyedFacility").put("longitude", 7).put("latitude", 46).put("heightHKPD", 310);
        doc.set("flood", json.readTree("""
            {"times":["2028-09-14T23:59:40+02:00"]}
            """));
        assertThat(SetupValidation.check(doc, (id, version) -> true)).extracting(SetupIssue::field)
            .containsExactlyInAnyOrder("profile.surveyedFacility.anchor", "profile.homePreview.timeSeriesAsset", "flood.replay");
    }

    @Test void explicitTerrainMustMatchBothTheRegisteredGridAndTheFacilityDatum() throws Exception {
        try (var db = new StepTwoDatabase()) {
            var registry = prepare(db);
            var data = new DataServiceAdapter(db.jdbc, "../../samples/files", "sandbox", "", "", "us-east-1");
            var documents = Map.of(
                "SURVEY", """
                    {"projectId":"PUMP-DEMO","crs":"EPSG:2056","sources":{"verticalDatum":"VALLEY-Z"}}
                    """,
                "ORTHO", "{}",
                "HEIGHTS", """
                    {"crs":"EPSG:4326","verticalDatum":"VALLEY-Z","bounds":[7,46,8,47],
                     "columns":2,"rows":2,"heightsM":"AAABAAIAAwA="}
                    """);
            documents.forEach((id, bytes) -> data.uploadAsset(actor, id, "7",
                new org.springframework.core.io.ByteArrayResource(bytes.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                "application/json", "project"));
            var doc = (com.fasterxml.jackson.databind.node.ObjectNode) json.valueToTree(base);
            doc.set("geography", json.readTree("""
                {"scene":{"assetId":"SURVEY","version":"7"},"image":{"assetId":"ORTHO","version":"7"},
                 "region":{"imagery":[],"terrain":{"asset":{"assetId":"HEIGHTS","version":"7"},
                          "verticalDatum":"VALLEY-Z","credit":"Valley survey"}}}
                """));
            var facility = ((com.fasterxml.jackson.databind.node.ObjectNode) doc.path("profile"))
                .putObject("surveyedFacility").putObject("anchor");
            facility.put("longitude", 7.2).put("latitude", 46.3).put("heightM", 313).put("verticalDatum", "VALLEY-Z");
            Map<String,Object> source = json.convertValue(doc, new com.fasterxml.jackson.core.type.TypeReference<>() {});
            assertThat(registry.preview(actor, new SetupChange(0L, "source", source)).valid()).isTrue();
            var terrain = (com.fasterxml.jackson.databind.node.ObjectNode) doc.at("/geography/region/terrain");
            terrain.put("verticalDatum", "OTHER-Z");
            Map<String,Object> incorrect = json.convertValue(doc, new com.fasterxml.jackson.core.type.TypeReference<>() {});
            assertThat(registry.preview(actor, new SetupChange(0L, "bad", incorrect)).issues()).extracting(SetupIssue::field)
                .containsExactlyInAnyOrder("profile.surveyedFacility.anchor.verticalDatum", "geography.region.terrain.verticalDatum");
            assertThat(registry.state(actor).currentVersion()).isNull();
        }
    }
    @Test void associatedDataAndSamplingValidateActualReferences() throws Exception {
        var document = (com.fasterxml.jackson.databind.node.ObjectNode)json.valueToTree(base);
        document.set("registry", json.readTree("""
            {"importSample":{"assetId":"SHIFT-REGISTRY","version":"r4"}}
            """));
        document.set("objectDatasets", json.readTree("""
            [{"id":"shift-output","labelZh":"班次读数","labelEn":"Shift readings",
              "asset":{"assetId":"SHIFT-VALUES","version":"r3"},"rowsField":"readings","objectField":"station",
              "columns":[{"field":"velocity","labelZh":"振速","labelEn":"Velocity","unit":"mm/s","decimals":2}]}]
            """));
        document.set("iot", json.readTree("""
            {"trial":{"template":{"templateId":"SHIFT-TEST","version":"r2","field":"velocity",
              "sourceUnit":"cm/s","targetUnit":"mm/s","factor":10,"offset":0.2,"timeField":"sampledAt"},
             "bindings":[{"deviceId":"DRIVE-9","channel":"v","pointId":"MON-A7"}],
             "messages":[{"deviceId":"DRIVE-9","channel":"v","sampledAt":"2028-09-14T23:59:40+08:00","seq":7,
               "payload":{"velocity":3.2}}]}}
            """));
        assertThat(SetupValidation.check(document, (id,ver) ->
            ("SHIFT-REGISTRY".equals(id) && "r4".equals(ver)) || ("SHIFT-VALUES".equals(id) && "r3".equals(ver)))).isEmpty();
        var column = (com.fasterxml.jackson.databind.node.ObjectNode)document.at("/objectDatasets/0/columns/0");
        column.put("decimals", 13);
        var frame = (com.fasterxml.jackson.databind.node.ObjectNode)document.at("/iot/trial/messages/0");
        frame.put("sampledAt","2028-09-14").put("channel","different");
        assertThat(SetupValidation.check(document, (id,ver) -> false)).extracting(SetupIssue::field)
            .containsExactlyInAnyOrder("registry.importSample", "objectDatasets[0].asset", "objectDatasets[0].columns[0].decimals",
                "iot.trial.messages[0]", "iot.trial.messages[0].sampledAt");
    }

    @Test void offlinePreviewChecksTheSameManifestAsTransfer() throws Exception {
        var source = example("bridge");
        var transfer = (com.fasterxml.jackson.databind.node.ObjectNode)source.at("/workflows/offline/transfer");
        try (var factory = jakarta.validation.Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            var problems = new ArrayList<SetupIssue>();
            SetupWorkflowValidation.check(source, problems, json, validator);
            assertThat(problems).isEmpty();
            // An index may travel as its own file instead of arriving in the prepared package.
            var file = ((com.fasterxml.jackson.databind.node.ObjectNode)transfer.at("/files/0")).deepCopy();
            file.put("assetId", "MESH-B");
            transfer.withArray("files").add(file);
            transfer.withArray("assetRefs").add(transfer.at("/resultManifest/index/mappingAsset").deepCopy());
            SetupWorkflowValidation.check(source, problems, json, validator);
            assertThat(problems).isEmpty();
            file.put("sha256", "invalid");
            ((com.fasterxml.jackson.databind.node.ObjectNode)source.at("/workflows/offline/sample")).put("node",-1);
            SetupWorkflowValidation.check(source, problems, json, validator);
            assertThat(problems).extracting(SetupIssue::field)
                .contains("workflows.offline.transfer.files[1].sha256","workflows.offline.sample");
        }
    }

    @Test void blueprintProjectionRequiresProjectScopeAndOnlyReturnsItsNotes() throws Exception {
        try (var db = new StepTwoDatabase()) {
            var registry = prepare(db);
            var doc = example("shatin");
            var notes = (com.fasterxml.jackson.databind.node.ObjectNode)doc.at("/workflows/blueprintNotesEn");
            notes.put("extra","outside the draft");
            var data = new DataServiceAdapter(db.jdbc,"../../samples/files","sandbox","","","us-east-1");
            data.uploadAsset(actor,"PROJECT-SETUP","1",new org.springframework.core.io.ByteArrayResource(json.writeValueAsBytes(doc)),
                "application/json","project");
            ProjectSetupRegistry.adoptSeed(db.jdbc,actor.projectId());
            assertThat(db.transaction(registry::importActiveSnapshots)).isEqualTo(1);
            var allowed = registry.state(new SessionIdentity(actor.projectId(),"author",Set.of("config_assistant"),Set.of(),true));
            assertThat(allowed.canReadDocument()).isFalse();
            assertThat(allowed.blueprintDraft().blueprintId()).isEqualTo(doc.at("/workflows/blueprint/blueprintId").asText());
            assertThat(allowed.blueprintNotesEn()).hasSize(allowed.blueprintDraft().needsHumanConfirm().size()).doesNotContainKey("extra");
            var scoped = registry.state(new SessionIdentity(actor.projectId(),"scoped",Set.of("config_assistant"),Set.of("place"),false));
            assertThat(scoped.blueprintDraft()).isNull();
            assertThat(scoped.blueprintNotesEn()).isEmpty();
            ((com.fasterxml.jackson.databind.node.ObjectNode)doc.at("/workflows/blueprint")).put("modelJobs","wrong type");
            try (var factory = jakarta.validation.Validation.buildDefaultValidatorFactory()) {
                var problems = new ArrayList<SetupIssue>();
                SetupWorkflowValidation.check(doc, problems, json, factory.getValidator());
                assertThat(problems).extracting(SetupIssue::field).contains("workflows.blueprint.modelJobs");
            }
        }
    }

    @Test void importsActiveSnapshotOnceAndReadsDomainRowsWithoutOpeningTheAsset() throws Exception {
        try (var db = new StepTwoDatabase()) {
            var writer = prepare(db);
            var source = json.readTree("""
                {"schemaVersion":2,
                 "profile":{"modelLayers":[{"id":"east"},{"id":"west"}],"colorRules":[],"caseId":"泵站"},
                 "runs":[{"key":"one"},{"key":"two"}],
                 "geography":{"extent":{"bounds":[121,31,122,32]}},
                 "workflows":{"offline":{"description":"离线策略"},"duty":{"description":"值班策略"}}}
                """);
            var data = new DataServiceAdapter(db.jdbc, "../../samples/files", "sandbox", "", "", "us-east-1");
            data.uploadAsset(actor, "PROJECT-SETUP", "1", new org.springframework.core.io.ByteArrayResource(
                json.writeValueAsBytes(source)), "application/json", "project");
            ProjectSetupRegistry.adoptSeed(db.jdbc, actor.projectId());
            var archived = json.readTree("{\"schemaVersion\":1,\"workflows\":{}}");
            data.uploadAsset(actor, "PROJECT-SETUP", "legacy", new org.springframework.core.io.ByteArrayResource(
                json.writeValueAsBytes(archived)), "application/json", "project");
            db.jdbc.update("UPDATE project_setup_head SET generation=2 WHERE project_id=?", actor.projectId());
            db.jdbc.update("UPDATE project_setup_publication SET generation=2 WHERE project_id=?", actor.projectId());
            db.jdbc.update("""
                INSERT INTO project_setup_publication(project_id,generation,asset_id,version,author,published_at)
                VALUES (?,1,'PROJECT-SETUP','legacy','fixture','2026-10-01T00:00:00Z')
                """, actor.projectId());

            assertThat(db.transaction(writer::importActiveSnapshots)).isEqualTo(1);
            assertThat(db.transaction(writer::importActiveSnapshots)).isZero();
            assertThat(db.transaction(writer::importArchivedSnapshots)).isEqualTo(1);
            assertThat(db.jdbc.queryForList("SELECT definition_json->>'id' FROM project_scene_model_layer ORDER BY sort_order", String.class))
                .containsExactly("east", "west");
            assertThat(db.jdbc.queryForList("SELECT workflow_key FROM project_workflow_configuration ORDER BY workflow_key", String.class))
                .containsExactly("duty", "offline");
            var unavailableStore = org.mockito.Mockito.mock(DataServiceAdapter.class);
            var reader = SetupFixtures.registry(db.jdbc, unavailableStore, json, Clock.systemUTC());
            assertThat(reader.effectiveDocument(actor.projectId())).isEqualTo(source);
            var administrator = new SessionIdentity(actor.projectId(), "admin", Set.of("project_admin"), Set.of(), true);
            var legacy = json.<com.fasterxml.jackson.databind.JsonNode>valueToTree(reader.configurationRevision(administrator, "legacy"));
            assertThat(legacy).isEqualTo(archived);
            var scoped = new SessionIdentity(actor.projectId(), "viewer", Set.of("viewer"), Set.of("local"), false);
            assertThatThrownBy(() -> reader.configurationRevision(scoped, "1"))
                .isInstanceOfSatisfying(PlatformException.class, e -> assertThat(e.status().value()).isEqualTo(403));
            var otherProject = new SessionIdentity("OTHER", "viewer", Set.of("viewer"), Set.of(), true);
            assertThatThrownBy(() -> reader.configurationRevision(otherProject, "1"))
                .isInstanceOfSatisfying(PlatformException.class, e -> assertThat(e.status().value()).isEqualTo(404));
            assertThat(db.transaction(reader::importActiveSnapshots)).isZero();
            assertThat(db.transaction(reader::importArchivedSnapshots)).isZero();
            org.mockito.Mockito.verifyNoInteractions(unavailableStore);
        }
    }

    @Test void dutyConfigurationRejectsWrongResultClockAndTerminal() throws Exception {
        var doc = json.readTree(java.nio.file.Path.of("../../samples/files/case-spatial/shatin/project-setup-duty.json").toFile());
        try (var factory = jakarta.validation.Validation.buildDefaultValidatorFactory()) {
            var problems = new ArrayList<SetupIssue>();
            SetupWorkflowValidation.check(doc, problems, json, factory.getValidator());
            assertThat(problems).isEmpty();
            var triage = (com.fasterxml.jackson.databind.node.ObjectNode)doc.at("/workflows/duty/triage");
            triage.put("resultId", "absent").put("timeZone", "INVALID_ZONE");
            ((com.fasterxml.jackson.databind.node.ObjectNode)doc.at("/workflows/duty/publication")).put("mode", "operational");
            SetupWorkflowValidation.check(doc, problems, json, factory.getValidator());
            assertThat(problems).extracting(SetupIssue::field).contains("workflows.duty.triage.resultId",
                "workflows.duty.triage.timeZone", "workflows.duty.publication.mode");
        }
    }

    private com.fasterxml.jackson.databind.JsonNode example(String folder) throws java.io.IOException {
        return json.readTree(java.nio.file.Path.of("../../samples/files/case-spatial",folder,"project-setup-workflows.json").toFile());
    }

    @Test void blankSpatialLayerModeAndExtentValidateWithoutFloodOrLegacyGisAssets() throws Exception {
        var blank = json.readTree("""
            {
              "schemaVersion": 2,
              "capabilities": {"scene": true},
              "geography": {
                "extent": {
                  "mode": "radius",
                  "centerLon": 118.7265,
                  "centerLat": 32.0085,
                  "radiusM": 1200,
                  "bounds": [118.7138, 31.9976, 118.7392, 32.0194],
                  "verticalDatum": "EGM2008",
                  "elevationStatus": "pending",
                  "geoidOffsetM": 11.42
                }
              },
              "profile": {
                "caseId": "utility-corridor",
                "studioMode": "cesium-layer-studio",
                "sceneTitleZh": "南京河西滨江空间场景",
                "sceneTitleEn": "Nanjing Hexi Spatial Scene",
                "cockpitHintZh": "通用图层驱动场景",
                "cockpitHintEn": "Generic layer scene",
                "registration": {"primaryAssetId": "", "labelZh": "模型", "labelEn": "Model", "supportsBuiltinJob": true},
                "modelLayers": [],
                "colorRules": [],
                "homePreview": {"mode": "gis-metrics", "kpiTitleZh": "空间基准", "kpiTitleEn": "Spatial"}
              },
              "runs": []
            }
            """);
        assertThat(SetupValidation.check(blank, (id, ver) -> false)).isEmpty();
        var bad = (com.fasterxml.jackson.databind.node.ObjectNode) blank.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) bad.at("/geography/extent"))
            .put("mode", "polygon")
            .put("radiusM", 10)
            .put("elevationStatus", "unknown");
        ((com.fasterxml.jackson.databind.node.ObjectNode) bad.at("/geography/extent"))
            .putArray("bounds").add(120).add(32).add(118).add(31);
        assertThat(SetupValidation.check(bad, (id, ver) -> false)).extracting(SetupIssue::field)
            .contains("geography.extent.mode", "geography.extent.bounds", "geography.extent.radiusM", "geography.extent.elevationStatus");
    }

    @Test void businessSetupCreatesVerifiedManifestAndPreservesDraft() throws Exception {
        try (var db = new StepTwoDatabase()) {
            var registry = prepare(db);
            var draft = db.transaction(() -> registry.saveDraft(actor, new SetupDraftRequest(0L, "spatial.1", base), 0L));
            var input = json.readValue(java.nio.file.Path.of("../../samples/requests/publishBusinessSetup.json").toFile(),
                com.tongji.is3.poc.generated.model.BusinessSetupRequest.class);
            var viewer = new SessionIdentity(actor.projectId(), "reader", Set.of("viewer"), Set.of(), true);
            assertThatThrownBy(() -> db.transaction(() -> registry.publishBusiness(viewer,input)))
                .isInstanceOfSatisfying(PlatformException.class, e -> assertThat(e.status().value()).isEqualTo(403));
            assertThat(db.transaction(() -> registry.publishBusiness(actor,input)).generation()).isEqualTo(1);
            var data = new DataServiceAdapter(db.jdbc,"../../samples/files","sandbox","","","us-east-1");
            var result = data.requireAsset(actor, input.outputs().getFirst().assetId(), "1");
            try (var asset = data.verify(data.requireAsset(actor, input.outputs().getLast().assetId(), "1"))) {
                var manifest = json.readTree(asset.path().toFile());
                assertThat(manifest.at("/files/0/file/sha256").asText()).isEqualTo(result.sha256());
                assertThat(manifest.path("taskId").asText()).isEqualTo("FILE-ENERGY");
            }
            assertThat(registry.getDraft(actor).draftRevision()).isEqualTo(draft.draftRevision());
            assertThatThrownBy(() -> db.transaction(() -> registry.publishBusiness(actor,input)))
                .isInstanceOfSatisfying(PlatformException.class,e -> assertThat(e.status().value()).isEqualTo(409));
        }
    }

    @Test void generatedPublicationPreservesIndependentSpatialDraftAndChecksGeneration() throws Exception {
        try (var db = new StepTwoDatabase()) {
            var registry = prepare(db);
            var draft = db.transaction(() -> registry.saveDraft(actor, new SetupDraftRequest(0L, "spatial.1", base), 0L));
            var change = new SetupChange(0L, "flood.1", base);
            assertThatThrownBy(() -> db.transaction(() -> registry.publish(actor, change, 0L)))
                .isInstanceOfSatisfying(PlatformException.class, e -> assertThat(e.code()).isEqualTo("DRAFT_CONFLICT"));
            assertThat(db.transaction(() -> registry.publishGenerated(actor, change)).generation()).isEqualTo(1L);
            var retained = registry.getDraft(actor);
            assertThat(retained.draftRevision()).isEqualTo(draft.draftRevision());
            assertThat(retained._configuration()).isEqualTo(draft._configuration());
            assertThat(retained.stale()).isTrue();
            assertThatThrownBy(() -> db.transaction(() -> registry.publishGenerated(actor, new SetupChange(0L, "flood.2", base))))
                .isInstanceOfSatisfying(PlatformException.class, e -> assertThat(e.code()).isEqualTo("VERSION_CONFLICT"));
        }
    }

    @Test void concurrentEditsNeverDiscardAnotherRevision() throws Exception {
        try (var db = new StepTwoDatabase()) {
            var registry = prepare(db);
            var other = new SessionIdentity(actor.projectId(), "second-admin", actor.roles(), Set.of(), true);
            var first = new SetupDraftRequest(0L, "a.1", base);
            var second = new SetupDraftRequest(0L, "b.1", base);
            var a = db.transaction(() -> registry.saveDraft(actor, first, 0L));
            assertThatThrownBy(() -> db.transaction(() -> registry.saveDraft(other, second, 0L)))
                .isInstanceOfSatisfying(PlatformException.class, e -> assertThat(e.code()).isEqualTo("DRAFT_CONFLICT"));
            var b = db.transaction(() -> registry.saveDraft(other, second, a.draftRevision()));
            assertThat(b.draftRevision()).isGreaterThan(a.draftRevision());
            assertThatThrownBy(() -> db.transaction(() -> registry.deleteDraft(actor, a.draftRevision())))
                .isInstanceOf(PlatformException.class);
            assertThatThrownBy(() -> db.transaction(() -> registry.publish(actor,
                new SetupChange(0L, "a.1", base), a.draftRevision()))).isInstanceOf(PlatformException.class);
            assertThat(registry.getDraft(other).revisionVersion()).isEqualTo("b.1");
            db.transaction(() -> registry.deleteDraft(other, b.draftRevision()));
            var c = db.transaction(() -> registry.saveDraft(actor, first, 0L));
            assertThat(c.draftRevision()).isGreaterThan(b.draftRevision());
        }
    }

    @Test void serverDraftPersistsDetectsStaleGenerationAndClearsOnPublish() throws Exception {
        try (var db = new StepTwoDatabase()) {
            var registry = prepare(db);
            assertThat(registry.getDraft(actor).hasDraft()).isFalse();
            var saved = registry.saveDraft(actor, new SetupDraftRequest(0L, "spatial.1", base), 0L);
            assertThat(saved.hasDraft()).isTrue();
            assertThat(saved.stale()).isFalse();
            assertThat(saved.revisionVersion()).isEqualTo("spatial.1");
            assertThat(saved.baseGeneration()).isEqualTo(0L);

            var withExtent = new java.util.LinkedHashMap<String, Object>(base);
            withExtent.put("geography", Map.of("extent", Map.of(
                "mode", "radius",
                "centerLon", 118.7265,
                "centerLat", 32.0085,
                "radiusM", 1200,
                "bounds", List.of(118.7138, 31.9976, 118.7392, 32.0194),
                "verticalDatum", "EGM2008",
                "elevationStatus", "pending"
            )));
            var preview = registry.preview(actor, new SetupChange(0L, "spatial.1", withExtent));
            assertThat(preview.valid()).isTrue();
            assertThat(preview.changes()).extracting(com.tongji.is3.poc.generated.model.SetupDifference::id)
                .contains("GIS/extent");

            registry.publish(actor, new SetupChange(0L, "spatial.1", withExtent), saved.draftRevision());
            assertThat(registry.getDraft(actor).hasDraft()).isFalse();

            var staleDraft = registry.saveDraft(actor, new SetupDraftRequest(0L, "spatial.2", base), 0L);
            assertThat(staleDraft.hasDraft()).isTrue();
            assertThat(staleDraft.stale()).isTrue();
            assertThat(staleDraft.currentGeneration()).isEqualTo(1L);

            var cleared = registry.deleteDraft(actor, staleDraft.draftRevision());
            assertThat(cleared.hasDraft()).isFalse();
            assertThat(cleared.stale()).isFalse();
        }
    }

    @Test void staleConcurrentDraftCannotReplaceAnotherPublication() throws Exception {
        try (var db=new StepTwoDatabase();var executor=Executors.newFixedThreadPool(2)) {
            var registry=prepare(db);var tx=new TransactionTemplate(db.manager);
            var latch=new CountDownLatch(1);
            List<Future<Integer>> calls=new ArrayList<>();
            for (var version:List.of("a","b")) calls.add(executor.submit(()->{
                latch.await();
                try { tx.execute(s->registry.publish(actor,new SetupChange(0L,version,base))); return 200; }
                catch (PlatformException problem) {return problem.status().value();}
            }));
            latch.countDown();
            assertThat(List.of(calls.get(0).get(8,TimeUnit.SECONDS),calls.get(1).get(8,TimeUnit.SECONDS))).containsExactlyInAnyOrder(200,409);
            assertThat(registry.state(actor).generation()).isEqualTo(1);
        }
    }
    private ProjectSetupRegistry prepare(StepTwoDatabase db) {
        db.jdbc.update("INSERT INTO project (project_id,name) VALUES (?,?)",actor.projectId(),"泵站试验");
        new ResourceDatabasePopulator(
            new ClassPathResource("db/migration/V13__project_setup_publication.sql"),
            new ClassPathResource("db/migration/V20_1__project_setup_draft.sql")
        ).execute(db.manager.getDataSource());
        var data=new DataServiceAdapter(db.jdbc,"../../samples/files","sandbox","","","us-east-1");
        return SetupFixtures.registry(db.jdbc,data,json,Clock.systemUTC());
    }
}
