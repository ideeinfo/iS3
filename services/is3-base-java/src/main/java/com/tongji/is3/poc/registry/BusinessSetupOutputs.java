package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.BusinessSetupRequest;
import com.tongji.is3.poc.generated.model.FileMeta;
import com.tongji.is3.poc.generated.model.Manifest;
import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** 仅接受业务模板生成的结构化数据。成果清单中的字节数和摘要取自实际存储记录。 */
final class BusinessSetupOutputs {
    private BusinessSetupOutputs() {}

    static void store(SessionIdentity actor, BusinessSetupRequest input, DataServiceAdapter assets, ObjectMapper json) {
        if (!Set.of("bridge.1", "energy.1").contains(input.setup().version())) throw invalid();
        JsonNode config = json.valueToTree(input.setup()._configuration());
        Map<String, ObjectNode> outputs = new LinkedHashMap<>();
        for (var item : input.outputs()) {
            if (item.document() == null || !item.assetId().matches(
                "(CRACK-OBS|CAMPUS-INTENSITY|NODE-MAP|NODE-[12]|METER-DAY|MAN-(BRIDGE-CRACK|BRIDGE-FEM(-2)?|CAMPUS-ENERGY))-[a-f0-9]{16}"))
                throw invalid();
            if (outputs.putIfAbsent(item.assetId(), json.valueToTree(item.document())) != null) throw invalid();
        }
        var manifests = new HashMap<String,JsonNode>();
        for (var plan : config.path("runs")) {
            var body = plan.path("body");
            String key = body.path("inputs").path(0).path("assetId").asText();
            if (!"FILE-REPLAY".equals(body.path("serviceId").asText()) || !key.startsWith("MAN-")
                || !outputs.containsKey(key) || manifests.putIfAbsent(key, plan) != null) throw invalid();
        }
        if (manifests.isEmpty() || manifests.size() != outputs.keySet().stream().filter(k -> k.startsWith("MAN-")).count())
            throw invalid();
        var fields = new HashMap<String,FileMeta>();
        try {
            for (var part : outputs.entrySet()) {
                if (manifests.containsKey(part.getKey())) continue;
                var stored = save(actor, assets, json, part.getKey(), part.getValue(), "application/json");
                fields.put(part.getKey(), stored);
            }
            for (var item : manifests.entrySet()) {
                var manifest = outputs.get(item.getKey());
                var run = item.getValue().path("body");
                if (!manifest.path("resultId").asText().equals(item.getValue().path("result").asText())
                    || !manifest.path("objectId").asText().equals(run.path("objectId").asText())
                    || !manifest.path("files").isArray() || manifest.path("files").isEmpty()) throw invalid();
                manifest.put("taskId", "FILE-" + run.path("runId").asText());
                for (var frame : manifest.path("files")) {
                    var file = fields.get(frame.path("file").path("assetId").asText());
                    if (file == null || !(frame instanceof ObjectNode row)) throw invalid();
                    row.set("file", json.valueToTree(file));
                }
                var checked = json.treeToValue(manifest, Manifest.class);
                if (checked.index() == null || checked.indexKind() == null || checked.files().stream().anyMatch(f -> f.simulationTime() == null))
                    throw invalid();
                save(actor, assets, json, item.getKey(), manifest, "application/vnd.is3.result-manifest+json");
            }
        } catch (IOException | IllegalArgumentException malformed) {
            throw invalid();
        }
    }

    private static FileMeta save(SessionIdentity actor, DataServiceAdapter assets, ObjectMapper json,
                                  String id, ObjectNode data, String type) throws IOException {
        byte[] bytes = json.writeValueAsBytes(data);
        if (bytes.length > 4 * 1024 * 1024) throw invalid();
        var stored = assets.uploadBytes(actor, id, "1", bytes, type, "project", id + ".json");
        if (!type.equals(stored.mediaType())) throw invalid();
        return new FileMeta(id, "1", bytes.length, stored.sha256(), type);
    }

    private static PlatformException invalid() {
        return new PlatformException(422, "INVALID_BUSINESS_SETUP", "请核对业务表、期次、运行对象与派生成果引用");
    }
}
