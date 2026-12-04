package com.tongji.is3.poc.mcp;

import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.*;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

final class BlueprintResources {
    private final JdbcTemplate jdbc;
    private final DataServiceAdapter assets;
    private final SessionIdentity session;
    private final Map<BlueprintResourceKey, BlueprintResourceNode> nodes = new LinkedHashMap<>();
    private final LinkedHashSet<BlueprintResourceDependency> edges = new LinkedHashSet<>();

    BlueprintResources(JdbcTemplate jdbc, DataServiceAdapter assets, SessionIdentity session) {
        this.jdbc = jdbc;
        this.assets = assets;
        this.session = session;
    }

    BlueprintResourceGraph compile(TwinBlueprint draft) {
        var plannedModels = new HashMap<String, BlueprintResourceKey>();
        for (var dictionary : draft.dictionaries()) {
            node("dictionary", dictionary.dictCode(), dictionary.version(), "planned", null);
        }
        for (var job : draft.modelJobs()) {
            var model = node("model", job.modelId(), job.version(), "planned", null);
            plannedModels.put(job.modelId(), model);
            if (job.sourceAsset() != null) edge(asset(job.sourceAsset()), model, "source");
        }
        for (var task : draft.iotTasks()) {
            var target = node("iotTask", task.taskCode(), null, "planned", null);
            var versions = jdbc.queryForList("""
                SELECT dict_ver FROM iot_product WHERE project_id=? AND product_id=? AND version=? AND dict_code=?
                """, String.class, session.projectId(), task.productId(), task.productVersion(), task.targetDictCode());
            var product = node("product", task.productId(), task.productVersion(), versions.isEmpty() ? "missing" : "registered", null);
            edge(product, target, "configuration");
            if (!versions.isEmpty()) edge(dictionary(task.targetDictCode(), versions.getFirst()), product, "configuration");
        }
        for (var group : draft.twinGroups()) {
            var target = node("twinGroup", group.groupId(), null, "planned", null);
            edge(dictionary(group.mainDictCode(), group.mainDictVersion()), target, "configuration");
            var model = plannedModels.get(group.modelId());
            if (model == null || (group.modelVersion() != null && !group.modelVersion().equals(model.version()))) {
                var versions = jdbc.queryForList("""
                    SELECT version FROM config_version WHERE project_id=? AND kind='model' AND config_id=?
                    AND state='published' AND (?::text IS NULL OR version=?) ORDER BY publication_seq DESC LIMIT 1
                    """, String.class, session.projectId(), "model:" + group.modelId(), group.modelVersion(), group.modelVersion());
                model = node("model", group.modelId(), versions.isEmpty() ? group.modelVersion() : versions.getFirst(),
                    versions.isEmpty() ? "missing" : "registered", null);
            }
            edge(model, target, "configuration");
            for (var sub : group.subBindings()) {
                if ("simulation".equals(sub.category().getValue())) edge(result(sub.subType()), target, "configuration");
            }
        }
        var scene = draft.sceneDraft();
        var target = node("scene", scene.sceneId(), scene.version(), "planned", null);
        if (scene.model() != null) edge(asset(scene.model()), target, "configuration");
        for (var layer : scene.layerBindings()) {
            if (layer.asset() != null) edge(asset(layer.asset()), target, "configuration");
            if (layer.resultId() != null) edge(result(layer.resultId()), target, "configuration");
            if (layer.pointId() != null) {
                session.requireObject(session.projectId(), layer.pointId());
                boolean exists = !jdbc.queryForList("SELECT 1 FROM facility WHERE project_id=? AND object_id=?",
                    Integer.class, session.projectId(), layer.pointId()).isEmpty();
                edge(node("point", layer.pointId(), null, exists ? "registered" : "missing", null), target, "observation");
            }
        }
        var graph = new BlueprintResourceGraph(session.projectId(), List.copyOf(nodes.values()), List.copyOf(edges));
        validate(graph);
        return graph;
    }

    private BlueprintResourceKey dictionary(String id, String version) {
        var key = new BlueprintResourceKey("dictionary", id, version);
        if (nodes.containsKey(key)) return key;
        boolean exists = !jdbc.queryForList("SELECT 1 FROM meta_dict WHERE project_id=? AND dict_code=? AND version=? AND state='published'",
            Integer.class, session.projectId(), id, version).isEmpty();
        return node("dictionary", id, version, exists ? "registered" : "missing", null);
    }

    private BlueprintResourceKey result(String id) {
        var rows = jdbc.queryForList("SELECT object_id,grid_ver FROM result_record WHERE project_id=? AND result_id=?",
            session.projectId(), id);
        if (rows.isEmpty()) return node("result", id, null, "deferred", null);
        session.requireObject(session.projectId(), (String) rows.getFirst().get("object_id"));
        return node("result", id, (String) rows.getFirst().get("grid_ver"), "registered", null);
    }

    private BlueprintResourceKey asset(AssetRef ref) {
        var key = new BlueprintResourceKey("asset", ref.assetId(), ref.version());
        if (nodes.containsKey(key)) return key;
        try {
            var registered = assets.requireAsset(session, ref.assetId(), ref.version());
            return node("asset", ref.assetId(), ref.version(), "registered", registered.sha256());
        } catch (PlatformException failure) {
            if (failure.status().value() != 404) throw failure;
            return node("asset", ref.assetId(), ref.version(), "missing", null);
        }
    }

    private BlueprintResourceKey node(String kind, String id, String version, String state, String digest) {
        var key = new BlueprintResourceKey(kind, id, version);
        nodes.putIfAbsent(key, new BlueprintResourceNode(key, state, digest));
        return key;
    }

    private void edge(BlueprintResourceKey source, BlueprintResourceKey target, String relation) {
        edges.add(new BlueprintResourceDependency(source, target, relation));
    }

    static void validate(BlueprintResourceGraph graph) {
        var incoming = new LinkedHashMap<BlueprintResourceKey, Integer>();
        var children = new HashMap<BlueprintResourceKey, java.util.List<BlueprintResourceKey>>();
        graph.nodes().forEach(node -> incoming.put(node.resource(), 0));
        for (var edge : graph.edges()) {
            if (!incoming.containsKey(edge.source()) || !incoming.containsKey(edge.target())) {
                throw new PlatformException(422, "INVALID_REQUEST", "依赖的前置资源或目标未登记");
            }
            incoming.merge(edge.target(), 1, Integer::sum);
            children.computeIfAbsent(edge.source(), ignored -> new java.util.ArrayList<>()).add(edge.target());
        }
        var ready = new ArrayDeque<BlueprintResourceKey>();
        incoming.forEach((key, count) -> { if (count == 0) ready.add(key); });
        int visited = 0;
        while (!ready.isEmpty()) {
            visited++;
            for (var next : children.getOrDefault(ready.remove(), List.of())) {
                if (incoming.merge(next, -1, Integer::sum) == 0) ready.add(next);
            }
        }
        if (visited != incoming.size()) throw new PlatformException(422, "INVALID_REQUEST", "资源引用包含循环");
    }
}
