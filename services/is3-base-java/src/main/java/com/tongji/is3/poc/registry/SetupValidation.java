package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.databind.JsonNode;
import com.tongji.is3.poc.generated.model.SetupIssue;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;

final class SetupValidation {
    private SetupValidation() {}

    static List<String> capabilities(JsonNode doc) {
        var enabled = new LinkedHashSet<String>();
        if (doc.path("profile").isObject()) enabled.add("scene");
        if (doc.path("runs").isArray() && !doc.path("runs").isEmpty()) enabled.add("analysis");
        for (String key : List.of("iot", "flood", "comparison", "twin")) {
            if (doc.path(key).isObject()) enabled.add(key);
        }
        for (String name : List.of("offline", "blueprint", "duty")) {
            if (doc.path("workflows").path(name).isObject()) enabled.add(name);
        }
        doc.path("capabilities").fields().forEachRemaining(entry -> {
            if (entry.getValue().asBoolean()) enabled.add(entry.getKey());
            else enabled.remove(entry.getKey());
        });
        return List.copyOf(enabled);
    }

    static boolean validCaseLabel(String value) {
        return value != null && value.length() <= 80 && value.codePoints().anyMatch(c ->
            !Character.isWhitespace(c) && !Character.isSpaceChar(c) && c != 0xfeff);
    }

    static List<SetupIssue> check(JsonNode doc, BiPredicate<String,String> hasAsset) {
        var issues = new ArrayList<SetupIssue>();
        if (!doc.isObject() || !doc.path("schemaVersion").isIntegralNumber()
            || !Set.of(1,2).contains(doc.path("schemaVersion").intValue())) {
            issues.add(new SetupIssue("schemaVersion", "支持的工程配置结构版本为 1 和 2"));
            return issues;
        }
        JsonNode profile = doc.path("profile");
        for (String key : List.of("registration", "homePreview")) {
            if (!profile.path(key).isObject()) issues.add(new SetupIssue("profile."+key, "缺少配置对象"));
        }
        for (String key : List.of("modelLayers", "colorRules")) {
            if (!profile.path(key).isArray()) issues.add(new SetupIssue("profile."+key, "需要数组"));
        }
        checkRegistration(profile, hasAsset, issues);
        checkFacilityPlacementModels(profile.path("facilityPlacementModels"), issues);
        JsonNode hazards = doc.path("workflows").path("duty").path("hazards");
        if (!hazards.isMissingNode()) {
            try { new HazardVocabulary(hazards); }
            catch (IllegalArgumentException error) { issues.add(new SetupIssue("workflows.duty.hazards", error.getMessage())); }
        }
        if (!validCaseLabel(profile.path("caseId").textValue()))
            issues.add(new SetupIssue("profile.caseId", "请填写 1 至 80 个字符的业务标签"));
        if (!Set.of("cesium-flood-gate", "composite-model-studio", "cesium-layer-studio").contains(profile.path("studioMode").asText())) {
            issues.add(new SetupIssue("profile.studioMode", "请选择已安装的场景渲染器"));
        }
        JsonNode flags = doc.path("capabilities");
        if (!flags.isMissingNode() && !flags.isObject()) issues.add(new SetupIssue("capabilities", "需要能力名称与布尔开关"));
        flags.fields().forEachRemaining(e -> {
            if (e.getKey().isBlank() || !e.getValue().isBoolean())
                issues.add(new SetupIssue("capabilities."+e.getKey(), "能力开关须为布尔值"));
        });
        JsonNode facility = profile.path("surveyedFacility");
        if (!facility.isMissingNode()) {
            String field = "profile.surveyedFacility";
            if (facility.path("anchor").isObject()) {
                JsonNode anchor = facility.path("anchor");
                coordinate(anchor, field + ".anchor", "longitude", 180, issues);
                coordinate(anchor, field + ".anchor", "latitude", 90, issues);
                if (!finite(anchor.path("heightM"))) issues.add(new SetupIssue(field + ".anchor.heightM", "请登记米制高程"));
                if (!text(anchor.path("verticalDatum")))
                    issues.add(new SetupIssue(field + ".anchor.verticalDatum", "请登记设施高程基准"));
            } else {
                issues.add(new SetupIssue(field + ".anchor", "请登记设施锚点的经纬度、高程和基准"));
            }
        }
        checkGeography(doc.path("geography"), issues);
        for (String field : List.of("decimals", "sourceDecimals")) {
            var digits = doc.path("comparison").path(field);
            if (!digits.isMissingNode() && (!digits.isIntegralNumber() || !digits.canConvertToInt()
                    || digits.asInt() < 0 || digits.asInt() > 12)) {
                issues.add(new SetupIssue("comparison." + field, "显示精度为 0 至 12 位"));
            }
        }
        var comparisonZone = doc.path("comparison").path("timeZone");
        if (!comparisonZone.isMissingNode()) {
            try { java.time.ZoneId.of(comparisonZone.asText()); }
            catch (java.time.DateTimeException error) {
                issues.add(new SetupIssue("comparison.timeZone", "请登记有效时区"));
            }
        }
        var home = profile.path("homePreview");
        if ((home.has("timeSeriesAsset") || home.has("timeSeriesAssetId")) && !assetRef(home.path("timeSeriesAsset")))
            issues.add(new SetupIssue("profile.homePreview.timeSeriesAsset", "请选择时序资产及版本"));
        JsonNode flood = doc.path("flood");
        if (profile.path("studioMode").asText().equals("cesium-flood-gate") && !flood.isObject()) {
            issues.add(new SetupIssue("flood", "该渲染器需要洪水场景配置"));
        }
        if (flood.isObject()) {
            JsonNode policy = flood.path("replay");
            if (!policy.isObject()) issues.add(new SetupIssue("flood.replay", "需要声明回放策略"));
            else {
                var threshold = policy.path("thresholdM");
                if (!finite(threshold) || threshold.doubleValue() < 0)
                    issues.add(new SetupIssue("flood.replay.thresholdM", "请输入非负水深阈值"));
                var initial = policy.path("initialIndex");
                if (!initial.isIntegralNumber() || initial.intValue() < 0 || initial.intValue() >= flood.path("times").size())
                    issues.add(new SetupIssue("flood.replay.initialIndex", "请选择有效源帧"));
                try { java.time.ZoneId.of(policy.path("timeZone").asText()); }
                catch (java.time.DateTimeException e) { issues.add(new SetupIssue("flood.replay.timeZone", "请登记有效时区")); }
                var leads = policy.path("leadMinutes");
                if (!leads.isArray() || !leads.isEmpty() && flood.path("times").size() < 2)
                    issues.add(new SetupIssue("flood.replay.leadMinutes", "外推需要两个源帧及递增分钟数"));
                double previousLead = 0;
                for (JsonNode lead : leads) {
                    if (!finite(lead) || lead.doubleValue() <= previousLead) {
                        issues.add(new SetupIssue("flood.replay.leadMinutes", "分钟数必须为正且严格递增"));
                        break;
                    }
                    previousLead = lead.doubleValue();
                }
            }
            var times = flood.path("times");
            var frames = flood.path("sourceFrames");
            if (!times.isArray() || times.isEmpty()) issues.add(new SetupIssue("flood.times", "至少登记一个时刻"));
            if (!frames.isMissingNode() && (!frames.isArray() || frames.size()!=times.size()))
                issues.add(new SetupIssue("flood.sourceFrames", "源帧数量应与时刻数量相同"));
            java.time.Instant previous = null;
            for (int i=0; i<times.size(); i++) {
                try {
                    var next = OffsetDateTime.parse(times.get(i).asText()).toInstant();
                    if (previous != null && !next.isAfter(previous)) issues.add(new SetupIssue("flood.times["+i+"]", "时刻必须严格递增"));
                    previous = next;
                } catch (DateTimeParseException e) { issues.add(new SetupIssue("flood.times["+i+"]", "请使用带时区的时间")); }
            }
            var cell = flood.path("sampleCell");
            if (!cell.isMissingNode()) {
                for (String axis : List.of("row", "col")) {
                    var index = cell.path(axis);
                    if (!index.isIntegralNumber() || !index.canConvertToInt() || index.intValue() < 1)
                        issues.add(new SetupIssue("flood.sampleCell." + axis, "请登记从 1 开始的网格行列号"));
                }
            }
        }
        checkChannels(doc.path("iot"), issues);
        checkTrial(doc.path("iot").path("trial"), issues);
        checkData(doc, issues);
        checkMetricBindings(profile.path("resultBindings"), issues);
        checkRuns(doc.path("runs"), issues);
        issues.addAll(com.tongji.is3.poc.analysis.AnalysisCatalog.issues(doc));
        checkRefs(doc, "", hasAsset, new HashMap<>(), issues);
        return List.copyOf(issues);
    }

    private static boolean finite(JsonNode value) {
        return value.isNumber() && Double.isFinite(value.asDouble());
    }

    private static void coordinate(JsonNode container, String field, String key, int limit, List<SetupIssue> issues) {
        var value = container.path(key);
        if (!finite(value) || Math.abs(value.asDouble()) > limit)
            issues.add(new SetupIssue(field + "." + key, "坐标超出有效范围"));
    }

    static boolean geographicBounds(JsonNode bounds) {
        if (!bounds.isArray() || bounds.size() != 4) return false;
        for (JsonNode entry : bounds) if (!finite(entry)) return false;
        double west = bounds.get(0).asDouble(), south = bounds.get(1).asDouble();
        double east = bounds.get(2).asDouble(), north = bounds.get(3).asDouble();
        return west >= -180 && east <= 180 && south >= -90 && north <= 90 && west < east && south < north;
    }

    private static void checkGeography(JsonNode geography, List<SetupIssue> issues) {
        if (geography.isMissingNode()) return;
        boolean hasExtent = geography.has("extent") && !geography.path("extent").isNull();
        boolean hasRegion = geography.has("region") && !geography.path("region").isNull();
        if (hasExtent) {
            checkGeographyExtent(geography.path("extent"), issues);
        }
        for (String key : List.of("scene", "image")) {
            boolean required = !hasExtent && !hasRegion;
            if ((required || geography.has(key)) && !assetRef(geography.path(key)))
                issues.add(new SetupIssue("geography." + key, "请选择地图资产及版本"));
        }
        if (geography.has("globe") && !assetRef(geography.path("globe")))
            issues.add(new SetupIssue("geography.globe", "请选择场景地理资料及版本"));
        var attribution = geography.path("attribution");
        if (!attribution.isMissingNode()) {
            for (String key : List.of("labelZh", "labelEn"))
                if (!text(attribution.path(key))) issues.add(new SetupIssue("geography.attribution." + key, "请登记地理资料署名"));
            if (attribution.has("url")) {
                try {
                    var uri = java.net.URI.create(attribution.path("url").asText());
                    if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null)
                        throw new IllegalArgumentException();
                } catch (IllegalArgumentException invalid) {
                    issues.add(new SetupIssue("geography.attribution.url", "请登记有效的 HTTPS 来源地址"));
                }
            }
        }
        var region = geography.path("region");
        if (region.isMissingNode()) return;
        var imagery = region.path("imagery");
        var terrain = region.path("terrain");
        if (!imagery.isArray() || imagery.isEmpty() && terrain.isMissingNode())
            issues.add(new SetupIssue("geography.region.imagery", "区域需要影像或高程格网"));
        for (int index = 0; index < imagery.size() && imagery.isArray(); index++) {
            String field = "geography.region.imagery[" + index + "]";
            var layer = imagery.get(index);
            if (!assetRef(layer.path("asset"))) issues.add(new SetupIssue(field + ".asset", "请选择影像资产及版本"));
            if (!geographicBounds(layer.path("bounds"))) issues.add(new SetupIssue(field + ".bounds", "请登记有效的 WGS84 影像范围"));
            var level = layer.path("minimumLevel");
            if (!level.isIntegralNumber() || !level.canConvertToInt() || level.intValue() < 0 || level.intValue() > 24)
                issues.add(new SetupIssue(field + ".minimumLevel", "影像显示层级须为 0 至 24 的整数"));
            if (!text(layer.path("credit"))) issues.add(new SetupIssue(field + ".credit", "请登记影像署名"));
        }
        if (terrain.isMissingNode()) return;
        if (!assetRef(terrain.path("asset"))) issues.add(new SetupIssue("geography.region.terrain.asset", "请选择高程资产及版本"));
        if (!text(terrain.path("verticalDatum"))) issues.add(new SetupIssue("geography.region.terrain.verticalDatum", "请登记地形高程基准"));
        if (!text(terrain.path("credit"))) issues.add(new SetupIssue("geography.region.terrain.credit", "请登记地形资料署名"));
    }

    private static void checkGeographyExtent(JsonNode extent, List<SetupIssue> issues) {
        String base = "geography.extent";
        if (!extent.isObject()) {
            issues.add(new SetupIssue(base, "工程空间范围必须是对象"));
            return;
        }
        if (extent.has("mode") && !Set.of("radius", "bounds").contains(extent.path("mode").asText())) {
            issues.add(new SetupIssue(base + ".mode", "空间范围模式须为 radius 或 bounds"));
        }
        if (!geographicBounds(extent.path("bounds"))) {
            issues.add(new SetupIssue(base + ".bounds", "请登记有效的 WGS84 工程范围 [west, south, east, north]"));
        }
        if (extent.has("centerLon")) coordinate(extent, base, "centerLon", 180, issues);
        if (extent.has("centerLat")) coordinate(extent, base, "centerLat", 90, issues);
        if (extent.has("radiusM")) {
            var radius = extent.path("radiusM");
            if (!finite(radius) || radius.asDouble() < 50 || radius.asDouble() > 500000) {
                issues.add(new SetupIssue(base + ".radiusM", "覆盖半径须在 50 至 500000 米之间"));
            }
        }
        if (extent.has("verticalDatum") && !text(extent.path("verticalDatum"))) {
            issues.add(new SetupIssue(base + ".verticalDatum", "请登记有效的高程基准名称"));
        }
        if (extent.has("elevationStatus") && !Set.of("verified", "pending").contains(extent.path("elevationStatus").asText())) {
            issues.add(new SetupIssue(base + ".elevationStatus", "高程基准状态须为 verified 或 pending"));
        }
        if (extent.has("geoidOffsetM") && !extent.path("geoidOffsetM").isNull() && !finite(extent.path("geoidOffsetM"))) {
            issues.add(new SetupIssue(base + ".geoidOffsetM", "大地水准面差距须为有限米制数值"));
        }
    }

    private static void checkRegistration(JsonNode profile, BiPredicate<String,String> hasAsset,
                                          List<SetupIssue> issues) {
        String base = "profile.registration";
        var registration = profile.path("registration");
        String primaryId = registration.path("primaryAssetId").asText("");
        var primaryVersion = registration.path("primaryVersion");
        if (!primaryVersion.isMissingNode()) {
            if (!primaryVersion.isTextual() || primaryVersion.asText().isBlank() || primaryId.isBlank()
                || !hasAsset.test(primaryId, primaryVersion.asText())) {
                issues.add(new SetupIssue(base + ".primaryVersion", "请选择当前工程已登记的模型版本"));
            }
        } else if (!primaryId.isBlank()) {
            var versions = new HashSet<String>();
            for (var layer : profile.path("modelLayers")) {
                if (primaryId.equals(layer.path("assetId").asText()) && text(layer.path("version"))) {
                    versions.add(layer.path("version").asText());
                }
            }
            if (versions.size() != 1) {
                issues.add(new SetupIssue(base + ".primaryVersion", "请选择模型版本或登记唯一对应的模型图层版本"));
            }
        }
        var points = registration.path("checkPoints");
        if (points.isMissingNode()) return;
        if (!points.isArray()) {
            issues.add(new SetupIssue(base + ".checkPoints", "需要核查点数组"));
            return;
        }
        var identifiers = new HashSet<String>();
        for (int i = 0; i < points.size(); i++) {
            var point = points.get(i);
            var path = base + ".checkPoints[" + i + "]";
            var id = point.path("id");
            if (!id.isTextual() || id.asText().isBlank() || !identifiers.add(id.asText().strip())) {
                issues.add(new SetupIssue(path + ".id", "核查点编号必须非空且不重复"));
            }
            for (String key : List.of("target", "before", "after")) {
                var coordinates = point.path(key);
                if (!coordinates.isArray() || coordinates.size() != 3
                    || !finiteNumber(coordinates.path(0)) || !finiteNumber(coordinates.path(1))
                    || !finiteNumber(coordinates.path(2))) {
                    issues.add(new SetupIssue(path + "." + key, "请输入三个有限的米制 ENU 坐标"));
                }
            }
            var tolerance = point.path("toleranceM");
            if (!finiteNumber(tolerance) || tolerance.asDouble() <= 0) {
                issues.add(new SetupIssue(path + ".toleranceM", "请输入大于 0 的米制容差"));
            }
        }
    }

    private static boolean finiteNumber(JsonNode value) {
        return value.isNumber() && Double.isFinite(value.asDouble());
    }

    private static boolean text(JsonNode value) {
        return value.isTextual() && !value.asText().isBlank();
    }

    private static boolean assetRef(JsonNode value) {
        return text(value.path("assetId")) && text(value.path("version"));
    }

    private static void checkFacilityPlacementModels(JsonNode models, List<SetupIssue> issues) {
        if (models.isMissingNode()) return;
        String field = "profile.facilityPlacementModels";
        if (!models.isArray()) {
            issues.add(new SetupIssue(field, "需要设施模型关联数组"));
            return;
        }
        var facilities = new HashSet<String>();
        for (int i = 0; i < models.size(); i++) {
            var entry = models.get(i);
            String path = field + "[" + i + "]";
            var facility = entry.path("facilityId");
            if (!text(facility) || !facilities.add(facility.asText())) {
                issues.add(new SetupIssue(path + ".facilityId", "请选择本工程设施，每个设施只能有一个布点模型"));
            }
            if (!assetRef(entry.path("model"))) {
                issues.add(new SetupIssue(path + ".model", "请选择模型资产及版本"));
            }
        }
    }

    private static void checkData(JsonNode document, List<SetupIssue> issues) {
        var registry = document.path("registry");
        if (!registry.isMissingNode() && !registry.isObject()) {
            issues.add(new SetupIssue("registry", "需要工程台账配置对象"));
        } else {
            if (registry.has("templateId") && !text(registry.path("templateId")))
                issues.add(new SetupIssue("registry.templateId", "请登记有效模板编号"));
            if (registry.has("templateVersion") && (!text(registry.path("templateVersion")) || !text(registry.path("templateId"))))
                issues.add(new SetupIssue("registry.templateVersion", "模板版本须与模板编号同时登记"));
            if (registry.has("importSample") && !assetRef(registry.path("importSample")))
                issues.add(new SetupIssue("registry.importSample", "请登记台账样例资产与版本"));
        }
        var datasets = document.path("objectDatasets");
        if (datasets.isMissingNode()) return;
        if (!datasets.isArray()) {
            issues.add(new SetupIssue("objectDatasets", "需要对象关联数据集数组"));
            return;
        }
        var ids = new HashSet<String>();
        for (int i=0; i<datasets.size(); i++) {
            var dataset = datasets.get(i);
            String base = "objectDatasets["+i+"]";
            if (!text(dataset.path("id")) || !ids.add(dataset.path("id").asText()))
                issues.add(new SetupIssue(base+".id", "数据集编号缺失或重复"));
            if (!assetRef(dataset.path("asset")))
                issues.add(new SetupIssue(base+".asset", "请登记数据资产与版本"));
            for (var field : List.of("labelZh","labelEn","objectField"))
                if (!text(dataset.path(field))) issues.add(new SetupIssue(base+"."+field, "请填写数据集名称和对象关联字段"));
            if (dataset.has("rowsField") && !text(dataset.path("rowsField")))
                issues.add(new SetupIssue(base+".rowsField", "请填写保存数据行的字段"));
            var columns = dataset.path("columns");
            if (!columns.isArray() || columns.isEmpty())
                issues.add(new SetupIssue(base+".columns", "请登记至少一列数据"));
            var fields = new HashSet<String>();
            for (int j=0; j<columns.size(); j++) {
                var column = columns.get(j);
                String path = base+".columns["+j+"]";
                if (!text(column.path("field")) || !fields.add(column.path("field").asText()))
                    issues.add(new SetupIssue(path+".field", "数据列字段缺失或重复"));
                if (!text(column.path("labelZh")) || !text(column.path("labelEn")))
                    issues.add(new SetupIssue(path, "请填写数据列的双语名称"));
                if (column.has("unit") && !text(column.path("unit")))
                    issues.add(new SetupIssue(path+".unit", "请输入有效单位"));
                var decimals = column.path("decimals");
                if (!decimals.isMissingNode() && (!decimals.isIntegralNumber() || !decimals.canConvertToInt()
                    || decimals.asInt()<0 || decimals.asInt()>12))
                    issues.add(new SetupIssue(path+".decimals", "显示精度为 0 至 12 位"));
            }
        }
    }

    private static void checkTrial(JsonNode trial, List<SetupIssue> issues) {
        if (trial.isMissingNode()) return;
        String base = "iot.trial";
        var template = trial.path("template");
        for (var field : List.of("templateId","version","field","sourceUnit","targetUnit"))
            if (!text(template.path(field))) issues.add(new SetupIssue(base+".template."+field, "请填写试采模板字段"));
        if (!finiteNumber(template.path("factor")) || !finiteNumber(template.path("offset")) ||
            !"sampledAt".equals(template.path("timeField").asText()))
            issues.add(new SetupIssue(base+".template", "请登记换算系数、偏置和采集时间字段"));
        var channels = new HashSet<List<String>>();
        var bindings = trial.path("bindings");
        if (!bindings.isArray() || bindings.isEmpty()) {
            issues.add(new SetupIssue(base+".bindings", "至少登记一个试采通道"));
        } else {
            for (int i=0; i<bindings.size(); i++) {
                var binding = bindings.get(i);
                if (!text(binding.path("deviceId")) || !text(binding.path("channel")) || !text(binding.path("pointId")) ||
                    !channels.add(List.of(binding.path("deviceId").asText(), binding.path("channel").asText())))
                    issues.add(new SetupIssue(base+".bindings["+i+"]", "设备、通道和测点必填，设备通道须唯一"));
            }
        }
        var messages = trial.path("messages");
        if (!messages.isArray() || messages.isEmpty()) {
            issues.add(new SetupIssue(base+".messages", "至少登记一条原始报文"));
            return;
        }
        for (int i=0; i<messages.size(); i++) {
            var frame = messages.get(i);
            var path = base+".messages["+i+"]";
            var seq = frame.path("seq");
            if (!channels.contains(List.of(frame.path("deviceId").asText(), frame.path("channel").asText())))
                issues.add(new SetupIssue(path, "报文须使用已登记的试采设备通道"));
            if (!seq.isIntegralNumber() || !seq.canConvertToInt() || seq.asInt()<0 || !frame.path("payload").isObject())
                issues.add(new SetupIssue(path, "请填写非负采集序号和原始载荷"));
            try { OffsetDateTime.parse(frame.path("sampledAt").asText()); }
            catch (DateTimeParseException e) { issues.add(new SetupIssue(path+".sampledAt", "请使用带时区的采集时间")); }
        }
    }

    private static void checkRefs(JsonNode node, String path, BiPredicate<String,String> hasAsset,
                                  Map<List<String>,Boolean> cache, List<SetupIssue> issues) {
        if (node.isArray()) {
            for (int i=0; i<node.size(); i++) checkRefs(node.get(i), path+"["+i+"]", hasAsset, cache, issues);
        } else if (node.isObject()) {
            if (node.has("assetId")) {
                String id=node.path("assetId").asText("");
                String version=node.path("version").asText("");
                if (version.isBlank())
                    issues.add(new SetupIssue(path + ".version", "请选择资产版本"));
                else if (id.isBlank() || !cache.computeIfAbsent(List.of(id,version), k -> hasAsset.test(id, version)))
                    issues.add(new SetupIssue(path, "本工程未登记该资产版本："+id+" @ "+version));
            }
            node.fields().forEachRemaining(e -> checkRefs(e.getValue(), path.isEmpty()?e.getKey():path+"."+e.getKey(), hasAsset, cache, issues));
        }
    }

    private static void checkChannels(JsonNode iot, List<SetupIssue> issues) {
        JsonNode channels = iot.path("channels");
        if (!channels.isMissingNode()) {
            if (!channels.isArray() || channels.isEmpty()) {
                issues.add(new SetupIssue("iot.channels", "需要非空通道数组"));
            } else {
                Set<String> names = new HashSet<>();
                for (int i = 0; i < channels.size(); i++) {
                    JsonNode channel = channels.get(i);
                    String path = "iot.channels[" + i + "]";
                    String name = channel.path("channel").asText();
                    if (name.isBlank() || !names.add(name)) issues.add(new SetupIssue(path + ".channel", "通道编号缺失或重复"));
                    if (channel.path("productId").asText().isBlank() || channel.path("productVersion").asText().isBlank())
                        issues.add(new SetupIssue(path, "请选择设备产品及版本"));
                    JsonNode rules = channel.path("rules");
                    if (!rules.isArray()) issues.add(new SetupIssue(path + ".rules", "需要通道告警规则数组"));
                    for (int j = 0; j < rules.size(); j++) {
                        JsonNode rule = rules.get(j);
                        if (rule == null || !Set.of(">", ">=", "<", "<=").contains(rule.path("operator").asText())
                            || !rule.path("threshold").isNumber() || rule.path("alarmLevel").asText().isBlank()
                            || !rule.path("color").asText().matches("#[0-9a-fA-F]{6}")) {
                            issues.add(new SetupIssue(path + ".rules[" + j + "]", "请填写比较符、数值阈值、等级和颜色"));
                        }
                    }
                }
                iot.path("points").fields().forEachRemaining(point -> {
                    String name = point.getValue().path("channel").asText(iot.path("channel").asText());
                    if (!names.contains(name)) issues.add(new SetupIssue("iot.points." + point.getKey() + ".channel", "测点引用的通道未声明"));
                });
            }
        }
        JsonNode signal = iot.path("signal");
        if (signal.isMissingNode()) return;
        try {
            var from = OffsetDateTime.parse(signal.path("from").asText());
            var to = OffsetDateTime.parse(signal.path("to").asText());
            if (from.isAfter(to)) issues.add(new SetupIssue("iot.signal.to", "结束时间早于起始时间"));
        } catch (DateTimeParseException e) { issues.add(new SetupIssue("iot.signal", "请使用带时区的起止时间")); }
        try { java.time.ZoneId.of(signal.path("timeZone").asText()); }
        catch (java.time.DateTimeException e) { issues.add(new SetupIssue("iot.signal.timeZone", "请登记有效时区")); }
        var step = signal.path("intervalMinutes");
        if (!step.isIntegralNumber() || step.asInt() < 1 || step.asInt() > 1440)
            issues.add(new SetupIssue("iot.signal.intervalMinutes", "请输入 1 至 1440 的整数分钟"));
    }

    private static void checkMetricBindings(JsonNode bindings, List<SetupIssue> issues) {
        if (bindings.isMissingNode()) return;
        if (!bindings.isArray()) { issues.add(new SetupIssue("profile.resultBindings", "需要指标序列数组")); return; }
        var ids = new HashSet<String>();
        for (int i = 0; i < bindings.size(); i++) {
            var row = bindings.get(i);
            String path = "profile.resultBindings[" + i + "]";
            String id = row.path("resultId").asText();
            if (id.isBlank() || !ids.add(id)) issues.add(new SetupIssue(path + ".resultId", "成果编号缺失或重复"));
            for (var field : List.of("unit","metricLabelZh","metricLabelEn"))
                if (row.path(field).asText().isBlank()) issues.add(new SetupIssue(path + "." + field, "请填写单位和双语名称"));
            var digits = row.path("decimals");
            if (!digits.isIntegralNumber() || digits.asInt() < 0 || digits.asInt() > 12) issues.add(new SetupIssue(path + ".decimals", "显示精度为 0 至 12 位"));
            if (row.has("timeZone")) {
                try { java.time.ZoneId.of(row.path("timeZone").asText()); }
                catch (java.time.DateTimeException e) { issues.add(new SetupIssue(path + ".timeZone", "请登记有效时区")); }
            }
            var objects = row.path("objects");
            Set<String> names = new HashSet<>();
            if (!objects.isArray() || objects.isEmpty()) issues.add(new SetupIssue(path + ".objects", "请选择指标对应的对象"));
            for (var obj : objects) {
                String key = obj.path("id").asText();
                if (key.isBlank() || !names.add(key)) issues.add(new SetupIssue(path + ".objects", "对象编号缺失或重复"));
            }
        }
    }

    private static void checkRoles(JsonNode plan, JsonNode body, int index, String field, List<SetupIssue> issues) {
        JsonNode roles = plan.path(field);
        if (roles.isMissingNode()) return;
        String path = "runs[" + index + "]." + field;
        if (!roles.isArray()) { issues.add(new SetupIssue(path, "角色绑定需要数组")); return; }
        var names = new HashSet<String>();
        for (int i = 0; i < roles.size(); i++) {
            var role = roles.get(i);
            String item = path + "[" + i + "]";
            if (role.path("role").asText().isBlank() || !names.add(role.path("role").asText()))
                issues.add(new SetupIssue(item + ".role", "资料角色缺失或重复"));
            String id = role.path("assetId").asText(), version = role.path("version").asText();
            if (id.isBlank() || version.isBlank()) issues.add(new SetupIssue(item, "请选择版本化资料"));
            if (field.equals("inputRoles")) {
                boolean declared = false;
                for (var input : body.path("inputs")) {
                    if (id.equals(input.path("assetId").asText()) && version.equals(input.path("version").asText())) declared = true;
                }
                if (!declared) issues.add(new SetupIssue(item, "资料角色必须引用此次运行的一项输入"));
            }
            if (role.hasNonNull("simulationTime")) {
                try { OffsetDateTime.parse(role.path("simulationTime").asText()); }
                catch (DateTimeParseException e) { issues.add(new SetupIssue(item + ".simulationTime", "请使用带时区的成果时刻")); }
            }
        }
    }

    private static void checkRuns(JsonNode runs, List<SetupIssue> issues) {
        if (!runs.isArray()) { issues.add(new SetupIssue("runs", "请提供运行方案数组")); return; }
        Map<String,Set<String>> graph = new LinkedHashMap<>();
        Map<String,Integer> rows = new HashMap<>();
        for (int i=0; i<runs.size(); i++) {
            JsonNode plan = runs.get(i), body = plan.path("body");
            String id = body.path("runId").asText();
            if (id.isBlank() || graph.containsKey(id)) { issues.add(new SetupIssue("runs["+i+"].body.runId", "运行编号缺失或重复")); continue; }
            for (String key : List.of("serviceId","serviceVersion","objectId"))
                if (body.path(key).asText().isBlank()) issues.add(new SetupIssue("runs["+i+"].body."+key,"缺少执行输入"));
            if (plan.path("event").path("eventId").asText().isBlank() || plan.path("result").asText().isBlank())
                issues.add(new SetupIssue("runs["+i+"]","缺少事件或成果编号"));
            checkRoles(plan, body, i, "inputRoles", issues);
            checkRoles(plan, body, i, "outputRoles", issues);
            Set<String> parents = new LinkedHashSet<>();
            if (!body.path("parentRunId").asText("").isBlank()) parents.add(body.path("parentRunId").asText());
            for (var dep : plan.path("dependsOn")) parents.add(dep.asText());
            graph.put(id, parents); rows.put(id,i);
        }
        Map<String,Integer> remaining = new LinkedHashMap<>();
        Map<String,List<String>> children = new HashMap<>();
        graph.forEach((id,parents) -> {
            remaining.put(id, parents.size());
            for (String parent : parents) {
                if (!graph.containsKey(parent)) issues.add(new SetupIssue("runs["+rows.get(id)+"].dependsOn","引用的上游运行不存在："+parent));
                children.computeIfAbsent(parent, k -> new ArrayList<>()).add(id);
            }
        });
        var ready = new java.util.ArrayDeque<String>();
        remaining.forEach((id,count) -> { if (count==0) ready.add(id); });
        var done = new HashSet<String>();
        while (!ready.isEmpty()) {
            var id = ready.remove(); done.add(id);
            for (String child : children.getOrDefault(id,List.of()))
                if (remaining.compute(child,(k,n) -> n-1)==0) ready.add(child);
        }
        for (String id : graph.keySet()) {
            if (!done.contains(id) && graph.get(id).stream().allMatch(graph::containsKey))
                issues.add(new SetupIssue("runs["+rows.get(id)+"].dependsOn","运行依赖无法排序，请检查循环或缺少的上游节点"));
        }
    }
}
