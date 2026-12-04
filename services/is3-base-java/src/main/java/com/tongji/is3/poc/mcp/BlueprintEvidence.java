package com.tongji.is3.poc.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.scene.SceneConfigurationStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.AssetRef;
import com.tongji.is3.poc.generated.model.MetaDictionary;
import com.tongji.is3.poc.generated.model.ModelJobRequest;
import com.tongji.is3.poc.generated.model.Scene;
import com.tongji.is3.poc.generated.model.TwinBlueprint;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

@Component
class BlueprintEvidence {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final DataServiceAdapter assets;

    BlueprintEvidence(JdbcTemplate jdbc, ObjectMapper json, DataServiceAdapter assets) {
        this.jdbc = jdbc;
        this.json = json;
        this.assets = assets;
    }

    Plan compile(SessionIdentity actor, TwinBlueprint draft, boolean concurrent) {
        String project = actor.projectId();
        Branch data;
        Branch model;
        Branch iot;
        if (concurrent) {
            try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
                var dataTask = workers.submit(() -> checkData(project, draft));
                var modelTask = workers.submit(() -> checkModels(actor, draft));
                var iotTask = workers.submit(() -> checkIot(project, draft));
                data = get(dataTask);
                model = get(modelTask);
                iot = get(iotTask);
            }
        } else {
            data = checkData(project, draft);
            model = checkModels(actor, draft);
            iot = checkIot(project, draft);
        }
        Branch scene = checkScene(actor, draft.sceneDraft());
        var problem = new LinkedHashSet<String>();
        var suggestions = new LinkedHashSet<String>();
        var stamps = new ArrayList<String>();
        for (Branch branch : List.of(data, model, iot, scene)) {
            stamps.addAll(branch.stamps());
            problem.addAll(branch.blockers());
            suggestions.addAll(branch.confirmations());
        }
        draft.needsHumanConfirm().stream().filter(value -> value != null && !value.isBlank())
            .forEach(suggestion -> suggestions.add("草案提请复核：" + suggestion));
        if (draft.sceneDraft().engineMode() == Scene.EngineModeEnum.SUITGP) {
            suggestions.add("SUITGP 配置仅保存为场景草稿，正式工程核对由授权人员执行");
        }
        return new Plan(stamps, List.copyOf(problem), List.copyOf(suggestions), model.matchedObjects(),
            new BlueprintResources(jdbc, assets, actor).compile(draft));
    }

    private Branch checkData(String project, TwinBlueprint draft) {
        var branch = new Scan();
        var dictVersions = new HashSet<String>();
        var declaredCodes = new HashSet<String>();
        for (MetaDictionary dictionary : draft.dictionaries()) {
            String code = dictionary.dictCode();
            if (!declaredCodes.add(code)) {
                branch.blockers.add("蓝图重复定义字典：" + code);
            }
            List<String> versions = records("""
                SELECT to_jsonb(d)::text FROM meta_dict d
                WHERE project_id = ? AND dict_code = ? ORDER BY version
                """, project, code);
            branch.stamp("dict:" + code, versions);
            var existing = versions.stream().map(this::tree)
                .filter(value -> dictionary.version().equals(value.path("version").asText())).findFirst();
            if (existing.isPresent() && !compatible(existing.orElseThrow(), dictionary)) {
                branch.blockers.add("已有字典版本内容不同：" + code + " / " + dictionary.version());
            }
            if (!validDictionary(dictionary)) {
                branch.blockers.add("字典字段或时序标记无效：" + code);
            }
            dictVersions.add(code + "/" + dictionary.version());
        }
        var groups = new HashSet<String>();
        draft.twinGroups().forEach(group -> {
            if (!groups.add(group.groupId())) {
                branch.blockers.add("蓝图重复定义孪生组：" + group.groupId());
            }
            List<String> existingGroup = records("""
                SELECT to_jsonb(g)::text FROM twin_group g WHERE project_id = ? AND group_id = ?
                """, project, group.groupId());
            branch.stamp("twin:" + group.groupId(), existingGroup);
            if (!existingGroup.isEmpty()) {
                branch.blockers.add("孪生组标识已占用：" + group.groupId());
            }
            if (!dictVersions.contains(group.mainDictCode() + "/" + group.mainDictVersion())) {
                List<String> versions = records("""
                    SELECT to_jsonb(d)::text FROM meta_dict d WHERE project_id = ? AND dict_code = ? ORDER BY version
                    """, project, group.mainDictCode());
                branch.stamp("mainDict:" + group.mainDictCode(), versions);
                if (versions.stream().map(this::tree).noneMatch(value ->
                    group.mainDictVersion().equals(value.path("version").asText())
                        && "published".equals(value.path("state").asText()))) {
                    branch.blockers.add("孪生组需要已发布主表字典：" + group.mainDictCode() + " / " + group.mainDictVersion());
                }
            }
        });
        return branch.result();
    }

    private Branch checkModels(SessionIdentity actor, TwinBlueprint draft) {
        var branch = new Scan();
        String project = actor.projectId();
        var runnable = new HashSet<ModelVersion>();
        var uniqueModels = new HashSet<String>();
        var matched = new HashSet<String>();
        var uniqueJobs = new HashSet<String>();
        for (ModelJobRequest job : draft.modelJobs()) {
            if (!uniqueModels.add(job.modelId()) || !uniqueJobs.add(job.jobId())) {
                branch.blockers.add("蓝图重复定义模型或任务：" + job.modelId());
            }
            List<String> previous = modelVersions(project, job.modelId());
            branch.stamp("model:" + job.modelId(), previous);
            List<String> occupied = records("""
                SELECT to_jsonb(j)::text FROM model_job j WHERE project_id = ? AND job_id = ?
                """, project, job.jobId());
            branch.stamp("modelJob:" + job.jobId(), occupied);
            if (previous.stream().map(this::tree).anyMatch(value -> job.version().equals(value.path("version").asText()))
                || !occupied.isEmpty()) {
                branch.blockers.add("模型任务或模型版本已被占用：" + job.jobId());
            }
            if (job.engineMode() == ModelJobRequest.EngineModeEnum.SUITGP
                && (job.suitgpProjectId() == null || job.suitgpProjectId().isBlank())) {
                branch.blockers.add("SUITGP 模型任务缺少工程标识：" + job.jobId());
            }
            if (job.sourceAsset() == null && job.engineMode() == ModelJobRequest.EngineModeEnum.BUILTIN) {
                branch.blockers.add("内置模型任务缺少原始资产：" + job.jobId());
            }
            if (job.sourceAsset() != null) {
                DataServiceAdapter.Asset asset = checkAsset(actor, job.sourceAsset(), branch);
                if (asset != null) {
                    try (var verified = assets.verify(asset)) {
                        if (job.engineMode() == ModelJobRequest.EngineModeEnum.BUILTIN
                            && "gltf".equals(job.sourceFormat().getValue())) {
                            matched.addAll(modelObjects(verified.path()));
                            runnable.add(new ModelVersion(job.modelId(), job.version()));
                        } else {
                            branch.confirmations.add("模型 " + job.modelId() + " 仍需执行格式转换或外部工程核对");
                        }
                    } catch (IOException error) {
                        branch.blockers.add("不能读取原始模型：" + job.modelId());
                    } catch (PlatformException error) {
                        if ("ASSET_INTEGRITY_MISMATCH".equals(error.code())) {
                            branch.blockers.add("原始模型摘要校验失败：" + job.modelId());
                        } else {
                            throw error;
                        }
                    }
                }
            }
        }
        draft.twinGroups().forEach(group -> {
            List<String> versions = modelVersions(project, group.modelId());
            branch.stamp("twinModel:" + group.modelId(), versions);
            boolean planned = runnable.stream().anyMatch(key -> key.id().equals(group.modelId())
                && (group.modelVersion() == null || group.modelVersion().equals(key.version())));
            if (!planned && versions.stream().map(this::tree).noneMatch(version ->
                "published".equals(version.path("state").asText())
                    && (group.modelVersion() == null || group.modelVersion().equals(version.path("version").asText())))) {
                branch.blockers.add("孪生组模型尚未就绪：" + group.modelId());
            }
        });
        if (matched.isEmpty() && draft.sceneDraft().model() != null) {
            DataServiceAdapter.Asset reference = checkAsset(actor, draft.sceneDraft().model(), branch);
            if (reference != null && "model/gltf+json".equals(reference.mediaType())) {
                try (var verified = assets.verify(reference)) {
                    matched.addAll(modelObjects(verified.path()));
                } catch (IOException error) {
                    branch.blockers.add("场景原始模型格式无法解析：" + reference.id());
                }
            }
        }
        var sceneObjects = new HashSet<>(draft.sceneDraft().scopeObjectIds());
        sceneObjects.add(draft.sceneDraft().objectId());
        matched.retainAll(sceneObjects);
        branch.matched = matched.size();
        return branch.result();
    }

    private Branch checkIot(String project, TwinBlueprint draft) {
        var branch = new Scan();
        var tasks = new HashSet<String>();
        draft.iotTasks().forEach(task -> {
            if (!tasks.add(task.taskCode())) {
                branch.blockers.add("蓝图重复定义采集任务：" + task.taskCode());
            }
            List<String> products = records("""
                SELECT to_jsonb(p)::text FROM iot_product p
                WHERE project_id = ? AND product_id = ? ORDER BY version
                """, project, task.productId());
            branch.stamp("iotProduct:" + task.productId(), products);
            if (products.stream().map(this::tree).noneMatch(product ->
                task.productVersion().equals(product.path("version").asText())
                    && task.targetDictCode().equals(product.path("dict_code").asText()))) {
                branch.blockers.add("产品版本或目标字典不存在：" + task.productId());
            }
            List<String> previous = records("""
                SELECT to_jsonb(t)::text FROM iot_task t WHERE project_id = ? AND task_code = ?
                """, project, task.taskCode());
            branch.stamp("iotTask:" + task.taskCode(), previous);
            if (!previous.isEmpty()) {
                branch.confirmations.add("更新已有采集任务：" + task.taskCode());
            }
            if (task.endpoint().port() > 65535) {
                branch.blockers.add("采集端口超出范围：" + task.taskCode());
            }
        });
        return branch.result();
    }

    private Branch checkScene(SessionIdentity actor, Scene scene) {
        String project = actor.projectId();
        var branch = new Scan();
        try {
            SceneConfigurationStore.validateDefinition(scene);
        } catch (PlatformException failure) {
            branch.blockers.add("sceneDraft." + String.join(", sceneDraft.", failure.fields()) + " · " + failure.getMessage());
            return branch.result();
        }
        var reach = new LinkedHashSet<>(scene.scopeObjectIds());
        reach.add(scene.objectId());
        scene.layerBindings().stream().filter(binding -> binding.pointId() != null)
            .forEach(binding -> reach.add(binding.pointId()));
        for (String id : reach) {
            actor.requireObject(project, id);
            List<String> object = records("SELECT to_jsonb(f)::text FROM facility f WHERE project_id = ? AND object_id = ?",
                project, id);
            branch.stamp("sceneObject:" + id, object);
            if (object.isEmpty()) {
                branch.blockers.add("场景对象尚未登记：" + id);
            }
        }
        checkAsset(actor, scene.model(), branch);
        List<String> version = records("""
            SELECT to_jsonb(c)::text FROM config_version c WHERE project_id = ? AND config_id = ? AND version = ?
            """, project, scene.sceneId(), scene.version());
        branch.stamp("sceneVersion:" + scene.sceneId(), version);
        if (!version.isEmpty()) {
            branch.blockers.add("场景版本已存在：" + scene.sceneId());
        }
        scene.layerBindings().forEach(binding -> {
            if (binding.asset() != null) {
                checkAsset(actor, binding.asset(), branch);
            }
            if (binding.resultId() != null) {
                List<String> result = records("""
                    SELECT to_jsonb(r)::text FROM result_record r WHERE project_id = ? AND result_id = ?
                    """, project, binding.resultId());
                branch.stamp("sceneResult:" + binding.resultId(), result);
                if (result.isEmpty()) {
                    branch.confirmations.add("成果 " + binding.resultId() + " 尚未出具，先保留场景草稿关系");
                }
            }
        });
        return branch.result();
    }

    boolean dictionaryExists(String project, String code, String version) {
        return !records("""
            SELECT schema_json FROM meta_dict WHERE project_id = ? AND dict_code = ? AND version = ? AND state = 'published'
            """, project, code, version).isEmpty();
    }

    private DataServiceAdapter.Asset checkAsset(SessionIdentity actor, AssetRef reference, Scan branch) {
        try {
            var asset = assets.requireAsset(actor, reference.assetId(), reference.version());
            branch.stamp("asset:" + asset.id() + "/" + asset.version(),
                List.of(asset.sha256() + ":" + asset.bytes() + ":" + asset.storageKey()));
            return asset;
        } catch (PlatformException failure) {
            if (failure.status().value() == 404) {
                branch.blockers.add("资产版本尚未登记：" + reference.assetId() + " / " + reference.version());
                return null;
            }
            throw failure;
        }
    }

    private List<String> modelVersions(String project, String model) {
        return records("""
            SELECT to_jsonb(c)::text FROM config_version c WHERE project_id = ? AND config_id = ?
            ORDER BY version
            """, project, "model:" + model);
    }

    private List<String> records(String sql, Object... args) {
        return jdbc.queryForList(sql, String.class, args);
    }

    private Set<String> modelObjects(java.nio.file.Path source) throws IOException {
        try (var stream = Files.newInputStream(source)) {
            JsonNode node = json.readTree(stream);
            if (node == null || !"2.0".equals(node.path("asset").path("version").asText())) {
                throw new IOException("Not a glTF 2.0 model");
            }
            var ids = new HashSet<String>();
            node.path("nodes").forEach(value -> {
                String id = value.path("extras").path("objectId").asText();
                if (!id.isBlank()) {
                    ids.add(id);
                }
            });
            return ids;
        }
    }

    private boolean compatible(JsonNode prior, MetaDictionary proposed) {
        try {
            return "published".equals(prior.path("state").asText())
                && proposed.equals(json.readValue(prior.path("schema_json").asText(), MetaDictionary.class));
        } catch (IOException error) {
            return false;
        }
    }

    private static boolean validDictionary(MetaDictionary dictionary) {
        var codes = new HashSet<String>();
        if (dictionary.fields().isEmpty() || dictionary.fields().stream().anyMatch(value -> !codes.add(value.code()))) {
            return false;
        }
        if (dictionary.kind() != MetaDictionary.KindEnum.TIMESERIES) {
            return true;
        }
        var tagged = dictionary.fields().stream().filter(field -> field.tag() != null).toList();
        return tagged.stream().filter(field -> "ts_time".equals(field.tag().getValue())).count() == 1
            && tagged.stream().anyMatch(field -> "ts_time".equals(field.tag().getValue())
                && "timestamp".equals(field.dataType().getValue()))
            && tagged.stream().anyMatch(field -> "ts_identity".equals(field.tag().getValue()))
            && tagged.stream().anyMatch(field -> "ts_field".equals(field.tag().getValue()));
    }

    private JsonNode tree(String source) {
        try {
            return json.readTree(source);
        } catch (IOException error) {
            throw new IllegalStateException("Could not read blueprint evidence", error);
        }
    }

    private static Branch get(Future<Branch> future) {
        try {
            return future.get();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "蓝图预检已中断");
        } catch (ExecutionException exception) {
            if (exception.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("Blueprint evidence check failed", exception.getCause());
        }
    }

    record Plan(List<String> stamps, List<String> blockers, List<String> confirmations, int matchedObjects,
                com.tongji.is3.poc.generated.model.BlueprintResourceGraph resourceGraph) {
        boolean matches(Plan earlier) {
            return stamps.equals(earlier.stamps) && blockers.equals(earlier.blockers)
                && confirmations.equals(earlier.confirmations) && matchedObjects == earlier.matchedObjects
                && (earlier.resourceGraph == null || resourceGraph.equals(earlier.resourceGraph));
        }
    }

    private record ModelVersion(String id, String version) {}

    private record Branch(List<String> stamps, List<String> blockers, List<String> confirmations, int matchedObjects) {}

    private static final class Scan {
        private final List<String> stamps = new ArrayList<>();
        private final List<String> blockers = new ArrayList<>();
        private final List<String> confirmations = new ArrayList<>();
        private int matched;

        private void stamp(String key, List<String> evidence) {
            stamps.add(key + "=" + String.join("\n", evidence));
        }

        private Branch result() {
            return new Branch(stamps, blockers, confirmations, matched);
        }
    }
}
