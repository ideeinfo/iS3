package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.PrepareOfflineRequest;
import com.tongji.is3.poc.generated.model.Sync;
import com.tongji.is3.poc.generated.model.TwinBlueprint;
import com.tongji.is3.poc.offline.SyncBatchService;
import jakarta.validation.Validator;
import com.tongji.is3.poc.generated.model.SetupIssue;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

final class SetupWorkflowValidation {
    private SetupWorkflowValidation() {}

    static void check(JsonNode doc, List<SetupIssue> issues, ObjectMapper json, Validator validator) {
        JsonNode workflows = doc.path("workflows");
        if (workflows.isMissingNode()) return;
        if (!workflows.isObject()) {
            issues.add(new SetupIssue("workflows", "请提供工作流配置对象"));
            return;
        }
        if (workflows.has("duty")) checkDuty(doc, workflows.get("duty"), issues, json, validator);
        if (workflows.has("offline")) checkOffline(workflows.path("offline"), issues, json, validator);
        if (workflows.has("blueprint")) {
            typed(workflows.get("blueprint"), TwinBlueprint.class, "workflows.blueprint", issues, json, validator);
        }
    }

    private static void checkDuty(JsonNode doc, JsonNode workflow, List<SetupIssue> issues, ObjectMapper json, Validator validator) {
        if (typed(workflow, com.tongji.is3.poc.generated.model.DutyWorkflow.class, "workflows.duty", issues, json, validator) == null) return;
        String prefix = "workflows.duty.";
        JsonNode triage = workflow.path("triage");
        if (triage.isObject()) {
            boolean registered = false;
            for (JsonNode run : doc.path("runs")) {
                registered |= triage.path("runId").equals(run.path("body").path("runId")) && triage.path("resultId").equals(run.path("result"));
            }
            if (!registered) issues.add(new SetupIssue(prefix+"triage.resultId", "研判成果必须属于登记的运行"));
            try { java.time.ZoneId.of(triage.path("timeZone").asText()); }
            catch (java.time.DateTimeException invalid) { issues.add(new SetupIssue(prefix+"triage.timeZone", "时区无效")); }
            var index = triage.path("index");
            if (index.has("row") != index.has("col") || index.has("node") && index.has("row"))
                issues.add(new SetupIssue(prefix+"triage.index", "请按成果索引配置行列、节点或对象"));
            var section = triage.path("section");
            if (section.isObject() && (!"m".equals(triage.path("unit").asText()) || section.path("sillM").asDouble() < section.path("groundM").asDouble()))
                issues.add(new SetupIssue(prefix+"triage.section", "断面须采用米制水深，门槛应不低于地面"));
        }
        var publication = workflow.path("publication");
        if (publication.isObject() && !"sandbox".equals(publication.path("mode").asText()))
            issues.add(new SetupIssue(prefix+"publication.mode", "演练签发只接受模拟终端"));
        if (workflow.has("delivered") && !"delivered".equals(workflow.path("delivered").path("stage").asText()))
            issues.add(new SetupIssue(prefix+"delivered.stage", "送达回执阶段须为 delivered"));
        if (workflow.has("displayed")) {
            String stage = "display".equals(publication.path("channel").asText()) ? "displayed" : "broadcast";
            if (!stage.equals(workflow.path("displayed").path("stage").asText()) || !workflow.path("displayed").has("evidenceRef"))
                issues.add(new SetupIssue(prefix+"displayed", "实显或播报回执须与终端渠道一致并引用凭证"));
        }
        var routeIds = new HashSet<String>();
        for (JsonNode route : workflow.path("routes"))
            if (!routeIds.add(route.path("id").asText()))
                issues.add(new SetupIssue(prefix+"routes", "路线编号重复"));
        var planIds = new HashSet<List<String>>();
        for (JsonNode plan : workflow.path("referencePlans")) {
            if (!planIds.add(List.of(plan.path("planId").asText(), plan.path("version").asText())) ||
                !OffsetDateTime.parse(plan.path("validFrom").asText()).isBefore(OffsetDateTime.parse(plan.path("validUntil").asText())))
                issues.add(new SetupIssue(prefix+"referencePlans", "预案版本重复或有效期无效"));
        }
    }

    private static <T> T typed(JsonNode node, Class<T> type, String prefix, List<SetupIssue> issues,
                               ObjectMapper json, Validator validator) {
        if (!node.isObject()) {
            issues.add(new SetupIssue(prefix, "请提供配置对象"));
            return null;
        }
        try {
            T item = json.treeToValue(node, type);
            var violations = validator.validate(item);
            violations.forEach(error -> issues.add(new SetupIssue(prefix + "." + error.getPropertyPath(), error.getMessage())));
            return violations.isEmpty() ? item : null;
        } catch (JsonProcessingException invalid) {
            StringBuilder path = new StringBuilder(prefix);
            if (invalid instanceof JsonMappingException mapping) {
                for (var field : mapping.getPath()) {
                    if (field.getFieldName() != null) path.append('.').append(field.getFieldName());
                    else if (field.getIndex() >= 0) path.append('[').append(field.getIndex()).append(']');
                }
            }
            issues.add(new SetupIssue(path.toString(), "字段缺失或不符合接口定义的类型"));
            return null;
        }
    }

    private static boolean text(JsonNode object, String field) {
        return object.path(field).isTextual() && !object.path(field).textValue().isBlank();
    }

    private static void checkOffline(JsonNode offline, List<SetupIssue> issues, ObjectMapper json, Validator validator) {
        JsonNode permit = offline.path("prepare"), transfer = offline.path("transfer");
        String base = "workflows.offline.";
        for (String name : List.of("scope", "assetRefs", "allowedServices")) {
            if (!permit.path(name).isArray() || permit.path(name).isEmpty())
                issues.add(new SetupIssue(base + "prepare." + name, "须声明可携出的对象、资产和服务"));
        }
        try { OffsetDateTime.parse(permit.path("validUntil").asText()); }
        catch (DateTimeParseException e) { issues.add(new SetupIssue(base + "prepare.validUntil", "请填写带时区的许可截止时刻")); }
        if (!text(permit, "originNode") || !permit.path("originNode").equals(transfer.path("originNode")))
            issues.add(new SetupIssue(base + "transfer.originNode", "回传节点必须与离线许可一致"));
        for (String field : List.of("batchId", "runId", "snapshotId", "objectId", "eventId", "serviceId", "serviceVersion")) {
            if (!text(transfer, field)) issues.add(new SetupIssue(base + "transfer." + field, "请填写回传标识"));
        }
        String object = transfer.path("objectId").asText();
        if (!strings(permit.path("scope")).contains(object) || !object.equals(transfer.path("resultManifest").path("objectId").asText()))
            issues.add(new SetupIssue(base + "transfer.objectId", "成果对象必须在许可范围内，并与回传对象一致"));
        String service = transfer.path("serviceId").asText() + "@" + transfer.path("serviceVersion").asText();
        if (!strings(permit.path("allowedServices")).contains(service))
            issues.add(new SetupIssue(base + "prepare.allowedServices", "离线许可缺少回传所用的服务版本"));
        JsonNode manifest = transfer.path("resultManifest");
        if (!text(manifest, "resultId") || !text(manifest, "gridVersion") || !manifest.path("files").isArray() || manifest.path("files").isEmpty())
            issues.add(new SetupIssue(base + "transfer.resultManifest", "请提供成果、网格版本和版本化源帧"));
        var packet = typed(permit, PrepareOfflineRequest.class, base + "prepare", issues, json, validator);
        var batch = typed(transfer, Sync.class, base + "transfer", issues, json, validator);
        if (packet != null && batch != null) {
            try { SyncBatchService.validateManifest(batch, packet.assetRefs()); }
            catch (PlatformException invalid) { issues.add(new SetupIssue(base + "transfer.files", invalid.getMessage())); }
        }
        JsonNode sample = offline.path("sample");
        boolean ok = switch (manifest.path("indexKind").asText()) {
            case "node" -> nonnegativeInteger(sample.path("node"));
            case "raster" -> nonnegativeInteger(sample.path("gridPoint").path("row")) && nonnegativeInteger(sample.path("gridPoint").path("col"));
            case "curve", "twin_metric" -> text(sample, "objectId");
            default -> false;
        };
        if (!ok) issues.add(new SetupIssue(base + "sample", "查询位置必须与成果声明的索引方式相符"));
    }

    private static boolean nonnegativeInteger(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= 0;
    }

    private static Set<String> strings(JsonNode values) {
        Set<String> result = new HashSet<>();
        values.forEach(value -> result.add(value.asText()));
        return result;
    }
}
