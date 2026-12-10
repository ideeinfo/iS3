package com.tongji.is3.poc.analysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.Service;
import com.tongji.is3.poc.generated.model.SetupIssue;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class AnalysisCatalog {
    public static final String REPLAY = "FILE-REPLAY";
    public static final String REPLAY_VERSION = "1";
    private record Key(String id, String version) {}
    private static final Map<Key,Service> INSTALLED = installed();

    private AnalysisCatalog() {}
    private static Map<Key,Service> installed() {
        try (var stream=AnalysisCatalog.class.getResourceAsStream("/analysis-services.json")) {
            var rows=new ObjectMapper().readValue(stream,Service[].class);
            var entries=new LinkedHashMap<Key,Service>();
            for (var row : rows) {
                if (entries.put(new Key(row.serviceId(),row.serviceVersion()), row)!=null)
                    throw new IllegalStateException("Duplicate adapter version");
            }
            return Map.copyOf(entries);
        } catch (IOException e) { throw new IllegalStateException("Cannot load installed analysis adapters",e); }
    }

    private static Key key(JsonNode node) {
        return new Key(node.path("serviceId").asText(),node.path("serviceVersion").asText());
    }
    public static List<SetupIssue> issues(JsonNode document) {
        var issues=new ArrayList<SetupIssue>();
        JsonNode services=document.path("services");
        if (!services.isMissingNode() && !services.isArray()) {
            issues.add(new SetupIssue("services","服务目录须为数组"));
            return issues;
        }
        var declared=new java.util.HashSet<Key>();
        for (int i=0;i<services.size();i++) {
            JsonNode service=services.get(i);
            Key key=key(service);
            if (!INSTALLED.containsKey(key) || !declared.add(key))
                issues.add(new SetupIssue("services["+i+"]","服务版本未安装或重复"));
            for (String language : List.of("nameZh", "nameEn")) {
                var name = service.path(language);
                if (!name.isMissingNode() && (!name.isTextual() || name.asText().isBlank()
                        || name.asText().length() > 200 || name.asText().codePoints().anyMatch(Character::isISOControl))) {
                    issues.add(new SetupIssue("services[" + i + "]." + language, "请输入有效的服务名称，最多 200 个字符"));
                }
            }
        }
        var runs=document.path("runs");
        for (int i=0;i<runs.size();i++) {
            Key key=key(runs.get(i).path("body"));
            if (!INSTALLED.containsKey(key) || (services.isArray() && !declared.contains(key)))
                issues.add(new SetupIssue("runs["+i+"].body.serviceId","运行引用了未声明或未安装的服务版本"));
        }
        return issues;
    }

    public static List<Service> resolve(JsonNode document) {
        if (!document.path("capabilities").path("analysis").asBoolean(true)) return List.of();
        var chosen=new LinkedHashMap<Key,Service>();
        JsonNode declarations=document.path("services");
        boolean explicit=declarations.isArray();
        for (var entry : explicit ? declarations : document.path("runs")) {
            Key key=key(explicit?entry:entry.path("body"));
            Service adapter=INSTALLED.get(key);
            if (SpatialAnalysis.SERVICE.equals(key.id()) && document.path("spatialRegions").isEmpty()) continue;
            if (adapter!=null) chosen.putIfAbsent(key, explicit ? configuredName(adapter, entry) : adapter);
        }
        if (document.path("spatialRegions").isArray() && !document.path("spatialRegions").isEmpty()) {
            var key = new Key(SpatialAnalysis.SERVICE, SpatialAnalysis.SERVICE_VERSION);
            chosen.putIfAbsent(key, INSTALLED.get(key));
        }
        return List.copyOf(chosen.values());
    }

    private static Service configuredName(Service adapter, JsonNode declaration) {
        String zh = declaration.path("nameZh").asText(adapter.nameZh());
        String en = declaration.path("nameEn").asText(adapter.nameEn());
        Service.RuntimeStatusEnum status = adapter.runtimeStatus() != null
            ? adapter.runtimeStatus()
            : Service.RuntimeStatusEnum.READY;
        return new Service(adapter.serviceId(), adapter.serviceVersion(), adapter.mode(), adapter.kind(),
            adapter.requiredInputs(), adapter.offline(), zh, en, status,
            adapter.outputTargetTable(), adapter.pluginContract());
    }

    static Service require(List<Service> choices, String id, String version) {
        return choices.stream().filter(row -> row.serviceId().equals(id) && row.serviceVersion().equals(version))
            .findFirst().orElseThrow(() -> new PlatformException(422,"MISSING_INPUT","本工程未启用该服务版本",List.of("serviceVersion")));
    }
}
