package com.tongji.is3.poc.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.generated.model.LayerBinding;
import com.tongji.is3.poc.generated.model.Scene;
import com.tongji.is3.poc.generated.model.SceneVersionEntry;
import com.tongji.is3.poc.scene.SceneConfigurationStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Component
class AssistantScenes {
    private static final Pattern SCENE_TOPIC = Pattern.compile("场景|图层|\\b(?:scenes?|layers?)\\b", Pattern.CASE_INSENSITIVE);
    private final SceneConfigurationStore store;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    AssistantScenes(SceneConfigurationStore store, JdbcTemplate jdbc, ObjectMapper json) {
        this.store = store;
        this.jdbc = jdbc;
        this.json = json;
    }

    static boolean relevant(String question) {
        return SCENE_TOPIC.matcher(question).find();
    }

    // 对话与起草共享可见范围。原始场景只留在服务端，模型只接收核对所需的字段。
    List<Candidate> published(SessionIdentity actor, String objectId) {
        if (objectId != null) actor.requireObject(actor.projectId(), objectId);
        var visible = store.listVersions(actor, null).stream()
            .filter(entry -> "published".equals(entry.state()))
            .sorted(Comparator.comparing(SceneVersionEntry::publicationSequence, Comparator.nullsLast(Comparator.reverseOrder())))
            .limit(10).map(entry -> store.loadPublishedOrEditDraft(actor, entry.sceneId(), entry.version()))
            .filter(scene -> objectId == null || objectId.equals(scene.objectId()) || scene.scopeObjectIds().contains(objectId))
            .toList();
        if (visible.isEmpty()) return List.of();
        String project = jdbc.queryForObject("SELECT name FROM project WHERE project_id=?", String.class, actor.projectId());
        var ids = visible.stream().flatMap(scene -> scene.scopeObjectIds().stream()).distinct().toList();
        var labels = new LinkedHashMap<String, String>();
        jdbc.query("""
            SELECT object_id, label FROM facility WHERE project_id=? AND archived_at IS NULL
              AND object_id IN (SELECT jsonb_array_elements_text(?::jsonb))
            """, row -> { labels.put(row.getString(1), row.getString(2)); }, actor.projectId(), json.valueToTree(ids).toString());
        return visible.stream().map(scene -> {
            var objects = new LinkedHashMap<String, String>();
            scene.scopeObjectIds().forEach(id -> objects.put(id, labels.getOrDefault(id, id)));
            var bindings = scene.layerBindings().stream().map(Binding::from).toList();
            var facts = new Facts(project, scene.sceneId(), scene.version(), objects, scene.layers(), bindings);
            return new Candidate(scene, facts);
        }).toList();
    }

    record Candidate(Scene scene, Facts facts) {}

    record Binding(String layerId, String mode, String source) {
        static Binding from(LayerBinding layer) {
            String source = switch (layer.mode()) {
                case POINT_SERIES -> layer.pointId();
                case NODE_VALUES, GROUND_RASTER -> layer.resultId();
                case ORIGINAL_MODEL -> layer.asset() == null ? null : layer.asset().assetId() + " / " + layer.asset().version();
            };
            return new Binding(layer.layerId(), layer.mode().getValue(), source);
        }
    }

    record Facts(String project, String sceneId, String version, Map<String, String> objects,
                 List<String> layers, List<Binding> bindings) {
        String sourceLine(boolean english) {
            var names = objects.entrySet().stream().limit(8)
                .map(e -> e.getValue().equals(e.getKey()) ? e.getKey() : e.getValue() + " (" + e.getKey() + ")")
                .collect(Collectors.joining(english ? ", " : "、"));
            return (english ? "Published scene " : "已发布场景 ") + sceneId + (english ? " · v" : " · 版本 ") + version
                + " · " + project + "\n" + (english ? "Objects: " : "场景对象　") + names + (objects.size() > 8 ? "…" : "");
        }
    }
}
