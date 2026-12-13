package com.tongji.is3.poc.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.registry.StepTwoDatabase;
import com.tongji.is3.poc.scene.SceneConfigurationStore;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AssistantScenesTest {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private static final SessionIdentity EDITOR = new SessionIdentity("P", "editor", Set.of("project_admin"), Set.of(), true);
    private static final String QUESTION = "请根据已发布的场景，列出查看沙田北入口积水深度需要核对的对象、图层和数据";

    @Test
    void detectsSceneQuestionsWithoutChangingPointOrPlanQueries() {
        assertThat(AssistantScenes.relevant(QUESTION)).isTrue();
        assertThat(AssistantScenes.relevant("Which layers belong to the published scene?")).isTrue();
        assertThat(AssistantScenes.relevant("查询北入口水尺最新值")).isFalse();
        assertThat(AssistantScenes.relevant("检索疏散预案")).isFalse();
    }

    @Test
    void readsPublishedScopeWithProjectAndObjectNamesButNoDraftOrForeignScene() {
        try (var db = new StepTwoDatabase()) {
            var scenes = seed(db);
            var visible = scenes.published(EDITOR, "ENT-01");
            assertThat(visible).hasSize(1);
            var evidence = visible.getFirst().facts();
            assertThat(evidence.sourceLine(false)).contains("沙田", "北入口-01", "SC-W", "ENT-01");
            assertThat(evidence.layers()).contains("observations", "depthRaster");
            assertThat(evidence.bindings()).extracting(AssistantScenes.Binding::source).contains("PT-01", "R-W");
            assertThat(JSON.valueToTree(evidence).toString()).doesNotContain("eye", "target", "SC-HIDDEN", "SC-DRAFT");
            assertThat(scenes.published(EDITOR, "NS23")).isEmpty();
            assertThat(scenes.published(new SessionIdentity("P", "reader", Set.of("viewer"), Set.of("ENT-01"), false), null)).isEmpty();
            var reader = new SessionIdentity("P", "reader", Set.of("viewer"), Set.of("ENT-01", "PT-01"), false);
            assertThat(scenes.published(reader, null)).hasSize(1);
            assertThatThrownBy(() -> scenes.published(reader, "NS23")).isInstanceOf(PlatformException.class);
        }
    }

    @Test
    void onlyAuthorizedDraftUsesEvidenceAndRetainsActualScene() {
        try (var db = new StepTwoDatabase()) {
            var model = mock(AiModelTransport.class);
            var service = new AssistantBlueprints(db.jdbc, JSON, null, seed(db), model);
            var reader = new SessionIdentity("P", "reader", Set.of("viewer"), Set.of(), true);
            assertThatThrownBy(() -> service.generate(reader, null, QUESTION, null, false))
                .isInstanceOfSatisfying(PlatformException.class, e -> assertThat(e.code()).isEqualTo("FORBIDDEN_SCOPE"));
            assertThatThrownBy(() -> service.generate(EDITOR, null, QUESTION, "NS23", false))
                .isInstanceOfSatisfying(PlatformException.class, e -> assertThat(e.code()).isEqualTo("AI_PUBLISHED_SCENE_REQUIRED"));
            verifyNoInteractions(model);
            when(model.decide(any(), any(), any(), eq(700))).thenAnswer(call -> {
                ArrayNode messages = call.getArgument(1);
                String prompt = messages.get(1).path("content").asText();
                assertThat(prompt).contains(QUESTION, "北入口-01", "PT-01", "R-W").doesNotContain("SC-HIDDEN", "SC-DRAFT");
                return JSON.createObjectNode().put("content", """
                    {"sceneId":"SC-W","version":"1","summary":"核对北入口水深","reviewNotes":[]}
                    """);
            });
            var generated = service.generate(EDITOR, null, QUESTION, null, false);
            assertThat(generated.source().sceneId()).isEqualTo("SC-W");
            assertThat(generated.draft().sceneDraft().sceneId()).startsWith("SC-AI-");
            assertThat(db.jdbc.queryForObject("SELECT count(*) FROM config_version", Integer.class)).isEqualTo(3);
        }
    }

    private AssistantScenes seed(StepTwoDatabase db) {
        db.jdbc.update("INSERT INTO project(project_id,name) VALUES ('P','香港沙田'), ('OTHER','其他工程')");
        db.jdbc.update("INSERT INTO facility(project_id,object_id,kind,label) VALUES ('P','ENT-01','object','北入口-01')");
        String scene = """
            {"sceneId":"SC-W","version":"1","model":{"assetId":"MODEL","version":"1"},
             "gridVersion":"G-W1","layers":["depthRaster","observations"],"breaksM":[0.1],"colorRamp":["#DBEFF5","#174D79"],
             "noData":-9999,"rawUnit":"m","timeField":"simulationTime","objectId":"ENT-01","scopeObjectIds":["ENT-01"],
             "view":{"crs":"ENU","eye":[1,2,3],"target":[0,0,0],"fovDeg":45},
             "layerBindings":[{"layerId":"depthRaster","mode":"groundRaster","resultId":"R-W","gridVersion":"G-W1"},
                              {"layerId":"observations","mode":"pointSeries","pointId":"PT-01"}],"engineMode":"builtin"}
            """;
        db.jdbc.update("""
            INSERT INTO config_version(project_id,config_id,version,kind,state,config_json) VALUES
              ('P','SC-W','1','scene','published',?),('P','SC-DRAFT','1','scene','draft',?),
              ('OTHER','SC-HIDDEN','1','scene','published',?)
            """, scene, scene.replace("SC-W", "SC-DRAFT"), scene.replace("SC-W", "SC-HIDDEN"));
        return new AssistantScenes(new SceneConfigurationStore(db.jdbc, JSON, null), db.jdbc, JSON);
    }
}
