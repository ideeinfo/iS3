package com.tongji.is3.poc.scene;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.generated.model.SceneVersionEntry;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.LayerBinding;
import com.tongji.is3.poc.generated.model.SaveScene201Response;
import com.tongji.is3.poc.generated.model.Scene;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;

@Component
public class SceneConfigurationStore {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final DataServiceAdapter data;

    public SceneConfigurationStore(JdbcTemplate jdbc, ObjectMapper json, DataServiceAdapter data) {
        this.jdbc = jdbc;
        this.json = json;
        this.data = data;
    }

    public SaveScene201Response save(SessionIdentity session, String pathSceneId, Scene scene) {
        validateDefinition(scene);
        requireSceneScope(session, scene);
        if (!pathSceneId.equals(scene.sceneId())) {
            throw invalid("路径与场景编号不一致", "sceneId");
        }
        validateReferences(scene, session);
        try {
            jdbc.update("""
                INSERT INTO config_version (project_id, config_id, version, kind, state, config_json)
                VALUES (?,?,?,'scene','draft',?)
                """, session.projectId(), pathSceneId, scene.version(), encode(scene));
        } catch (DuplicateKeyException duplicate) {
            throw new PlatformException(409, "VERSION_CONFLICT", "场景版本已存在，请使用新的版本号");
        }
        return new SaveScene201Response(scene.version(), SaveScene201Response.StateEnum.DRAFT);
    }

    public List<SceneVersionEntry> listVersions(SessionIdentity identity, String sceneId) {
        record Version(String state, Scene scene, Long publicationSequence) {}
        var rows = jdbc.query("""
            SELECT state,config_json,publication_seq FROM config_version WHERE project_id=? AND kind='scene'
              AND (state='published' OR (state='draft' AND ?))
              AND (?::text IS NULL OR config_id=?) ORDER BY config_id,version
            """, (row, ignored) -> new Version(row.getString(1), decode(row.getString(2)), row.getObject(3, Long.class)),
            identity.projectId(), identity.roles().contains("project_admin"), sceneId, sceneId);
        return rows.stream().filter(row -> identity.allObjects()
                || referencedObjects(row.scene()).stream().allMatch(identity.objectIds()::contains))
            .map(row -> new SceneVersionEntry(row.scene().sceneId(), row.scene().version(), row.state(),
                row.scene().sceneMode() == null ? null : row.scene().sceneMode().getValue(), row.publicationSequence())).toList();
    }

    public Scene loadPublishedOrEditDraft(SessionIdentity session, String sceneId, String version) {
        return requireVisible(session, require(session, sceneId, version, false));
    }

    Scene requireVisible(SessionIdentity session, Stored stored) {
        if ("draft".equals(stored.state()) && !session.roles().contains("project_admin")) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "场景草稿尚未向查看角色发布");
        }
        return stored.scene();
    }

    Stored require(SessionIdentity session, String sceneId, String version, boolean writeLock) {
        String query = """
            SELECT state,config_json FROM config_version WHERE project_id=? AND config_id=? AND version=? AND kind='scene'
            """ + (writeLock ? " FOR UPDATE" : "");
        Stored stored = jdbc.query(query, (row, ignored) -> new Stored(row.getString(1), decode(row.getString(2))),
            session.projectId(), sceneId, version).stream().findFirst()
            .orElseThrow(() -> new PlatformException(404, "NOT_FOUND", "当前项目没有该场景版本"));
        requireSceneScope(session, stored.scene());
        if ("retired".equals(stored.state())) {
            throw new PlatformException(404, "NOT_FOUND", "该场景版本已停用");
        }
        return stored;
    }

    void markPublished(SessionIdentity session, Scene scene) {
        if (jdbc.update("""
            UPDATE config_version SET state='published' WHERE project_id=? AND config_id=? AND version=?
            AND kind='scene' AND state='draft'
            """, session.projectId(), scene.sceneId(), scene.version()) != 1) {
            throw new PlatformException(409, "VERSION_CONFLICT", "该版本已发布或已停用");
        }
        if (scene.sceneMode() == Scene.SceneModeEnum.SPATIAL_LAYERS) {
            jdbc.update("""
                UPDATE config_version SET publication_seq=nextval('spatial_scene_publication_seq')
                WHERE project_id=? AND config_id=? AND version=? AND kind='scene'
                """, session.projectId(), scene.sceneId(), scene.version());
        }
    }

    public void requireSceneScope(SessionIdentity identity, Scene scene) {
        referencedObjects(scene).forEach(object -> identity.requireObject(identity.projectId(), object));
    }

    private static java.util.Set<String> referencedObjects(Scene scene) {
        var objects = new HashSet<>(scene.scopeObjectIds());
        objects.add(scene.objectId());
        for (LayerBinding layer : scene.layerBindings()) {
            if (layer != null && layer.mode() == LayerBinding.ModeEnum.POINT_SERIES && layer.pointId() != null) {
                objects.add(layer.pointId());
            }
        }
        return objects;
    }

    static String engine(Scene scene) {
        return scene.engineMode() == null ? "builtin" : scene.engineMode().getValue();
    }

    void validateReferences(Scene scene, SessionIdentity identity) {
        if (!exists(identity.projectId(), scene.objectId())
            || scene.scopeObjectIds().stream().anyMatch(object -> !exists(identity.projectId(), object))) {
            throw invalid("场景范围须包含主对象，且对象须已登记", "scopeObjectIds");
        }
        data.requireAsset(identity, scene.model().assetId(), scene.model().version());
        if (scene.spatialLayers() != null) {
            for (var sp : scene.spatialLayers()) {
                data.requireAsset(identity, sp.asset().assetId(), sp.asset().version());
            }
        }
        for (LayerBinding layer : scene.layerBindings()) {
            if (layer.mode() == LayerBinding.ModeEnum.ORIGINAL_MODEL) {
                data.requireAsset(identity, layer.asset().assetId(), layer.asset().version());
            }
            if (layer.mode() == LayerBinding.ModeEnum.POINT_SERIES && !exists(identity.projectId(), layer.pointId())) {
                throw invalid("时序图层需要已登记的测点", "layerBindings");
            }
        }
    }

    public static void validateDefinition(Scene scene) {
        if (scene.view().eye().size() != 3 || scene.view().target().size() != 3
            || scene.view().eye().stream().anyMatch(java.util.Objects::isNull)
            || scene.view().target().stream().anyMatch(java.util.Objects::isNull)
            || scene.view().fovDeg().signum() <= 0 || scene.view().fovDeg().compareTo(BigDecimal.valueOf(180)) >= 0) {
            throw invalid("[SCENE_VIEW] 请填写三维视点，并设置大于 0、小于 180 度的视场角", "view");
        }
        if ("suitgp".equals(engine(scene)) != (scene.suitgp() != null)) {
            throw invalid("[SCENE_ENGINE] 请按引擎类型设置工程引用", "engineMode", "suitgp");
        }
        if (scene.breaksM().stream().anyMatch(java.util.Objects::isNull)
            || scene.colorRamp().size() != scene.breaksM().size() + 1) {
            throw invalid("[SCENE_COLOR_COUNT] 请为每个区间填写一种色标，色标数量应比阈值多一", "breaksM", "colorRamp");
        }
        for (int i = 1; i < scene.breaksM().size(); i++) {
            if (scene.breaksM().get(i - 1).compareTo(scene.breaksM().get(i)) >= 0) {
                throw invalid("[SCENE_BREAK_ORDER] 请按严格递增顺序填写阈值", "breaksM");
            }
        }

        if (!scene.scopeObjectIds().contains(scene.objectId())) {
            throw invalid("[SCENE_SCOPE] 请将主对象加入场景范围", "scopeObjectIds");
        }
        var declared = new HashSet<>(scene.layers());
        if (declared.size() != scene.layers().size()) {
            throw invalid("[SCENE_LAYER_DUPLICATE] 请为每个图层使用唯一编号", "layers");
        }
        if (scene.sceneMode() == Scene.SceneModeEnum.SPATIAL_LAYERS) {
            if (scene.spatialLayers() == null || scene.spatialLayers().isEmpty()) {
                throw invalid("[SCENE_SPATIAL_LAYERS] 纯空间场景至少需要配置一个空间图层", "spatialLayers");
            }
            var layerIds = new HashSet<String>();
            for (int i = 0; i < scene.spatialLayers().size(); i++) {
                var sp = scene.spatialLayers().get(i);
                String path = "spatialLayers[" + i + "]";
                if (sp == null || !layerIds.add(sp.layerId())) {
                    throw invalid("[SCENE_SPATIAL_LAYER_DUP] 空间图层编号重复", path + ".layerId");
                }
                if (sp.bounds() != null && sp.bounds().size() == 4) {
                    double west = sp.bounds().get(0).doubleValue();
                    double south = sp.bounds().get(1).doubleValue();
                    double east = sp.bounds().get(2).doubleValue();
                    double north = sp.bounds().get(3).doubleValue();
                    if (!(west >= -180 && east <= 180 && south >= -90 && north <= 90 && west < east && south < north)) {
                        throw invalid("[SCENE_SPATIAL_BOUNDS] 图层地理范围无效", path + ".bounds");
                    }
                }
            }
        }
        var bound = new HashSet<String>();
        for (int i = 0; i < scene.layerBindings().size(); i++) {
            LayerBinding layer = scene.layerBindings().get(i);
            String path = "layerBindings[" + i + "]";
            if (layer == null || !declared.contains(layer.layerId()) || !bound.add(layer.layerId())) {
                throw invalid("[SCENE_LAYER_REFERENCE] 请关联唯一的已声明图层", path + ".layerId");
            }
            switch (layer.mode()) {
                case ORIGINAL_MODEL -> {
                    if (layer.asset() == null) {
                        throw invalid("[SCENE_MODEL_ASSET] 请选择原始模型资产版本", path + ".asset");
                    }
                }
                case GROUND_RASTER, NODE_VALUES -> {
                    if (layer.resultId() == null || !scene.gridVersion().equals(layer.gridVersion())) {
                        throw invalid("[SCENE_RESULT_GRID] 请指定成果并使用相同的网格版本", path + ".gridVersion");
                    }
                }
                case POINT_SERIES -> {
                    if (layer.pointId() == null) {
                        throw invalid("[SCENE_POINT] 请选择测点", path + ".pointId");
                    }
                }
            }
        }
    }

    private boolean exists(String project, String object) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM facility WHERE project_id=? AND object_id=?)",
            Boolean.class, project, object));
    }

    private String encode(Scene scene) {
        try {
            return json.writeValueAsString(scene);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot encode scene configuration", failure);
        }
    }

    private Scene decode(String jsonScene) {
        try {
            return json.readValue(jsonScene, Scene.class);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot decode scene configuration", failure);
        }
    }

    static PlatformException invalid(String message, String... fields) {
        return new PlatformException(422, "INVALID_REQUEST", message, List.of(fields));
    }

    record Stored(String state, Scene scene) {}
}
