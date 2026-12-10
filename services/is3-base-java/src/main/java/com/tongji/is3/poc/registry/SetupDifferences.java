package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.tongji.is3.poc.generated.model.SetupDifference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;

final class SetupDifferences {
    private record Entries(Map<String,JsonNode> layers, Map<String,JsonNode> points, Map<String,JsonNode> rules) {}

    static List<SetupDifference> compare(JsonNode current, JsonNode proposed) {
        var before = entries(current);
        var after = entries(proposed);
        var result = new ArrayList<SetupDifference>();
        append(result, SetupDifference.GroupEnum.LAYERS, before.layers(), after.layers());
        append(result, SetupDifference.GroupEnum.POINTS, before.points(), after.points());
        append(result, SetupDifference.GroupEnum.RULES, before.rules(), after.rules());
        return result;
    }

    private static void append(List<SetupDifference> result, SetupDifference.GroupEnum group,
                               Map<String,JsonNode> before, Map<String,JsonNode> after) {
        var ids = new TreeSet<>(before.keySet());
        ids.addAll(after.keySet());
        for (var id : ids) {
            if (Objects.equals(before.get(id), after.get(id))) continue;
            var action = !before.containsKey(id) ? SetupDifference.ActionEnum.ADDED
                : !after.containsKey(id) ? SetupDifference.ActionEnum.REMOVED : SetupDifference.ActionEnum.CHANGED;
            result.add(new SetupDifference(group, id, action));
        }
    }

    private static Entries entries(JsonNode doc) {
        var entries = new Entries(new TreeMap<>(), new TreeMap<>(), new TreeMap<>());
        var profile = doc.path("profile");
        for (var layer : profile.path("modelLayers")) entries.layers().put("model/" + layer.path("id").asText(), layer);
        for (var link : profile.path("facilityPlacementModels")) {
            entries.layers().put("facility-model/" + link.path("facilityId").asText(), link.path("model"));
        }
        var geo = doc.path("geography");
        if (geo.hasNonNull("extent")) entries.layers().put("GIS/extent", geo.get("extent"));
        for (var key : List.of("image","scene","globe")) {
            if (geo.hasNonNull(key)) entries.layers().put("GIS/" + key, geo.get(key));
        }
        for (var source : geo.path("sources")) entries.layers().put("GIS/source/" + source.path("assetId").asText(), source);
        var iot = doc.path("iot");
        iot.path("points").fields().forEachRemaining(entry -> entries.points().put(entry.getKey(), entry.getValue()));
        var facility = profile.path("surveyedFacility");
        for (var link : facility.path("replayBindings")) {
            entries.points().put("facility/" + facility.path("id").asText() + "/" + link.path("zoneId").asText(), link);
        }
        rules(entries.rules(), "scene", profile.path("colorRules"));
        rules(entries.rules(), "iot", iot.path("rules"));
        for (var channel : iot.path("channels")) rules(entries.rules(), "channel/" + channel.path("channel").asText(), channel.path("rules"));
        var primary = profile.path("resultBinding");
        rules(entries.rules(), "result/" + primary.path("resultId").asText(), primary.path("colorRules"));
        for (var result : profile.path("resultBindings")) {
            rules(entries.rules(), "result/" + result.path("resultId").asText(), result.path("colorRules"));
        }
        return entries;
    }

    private static void rules(Map<String,JsonNode> out, String scope, JsonNode list) {
        var counts = new HashMap<String,Integer>();
        int order = 0;
        for (var rule : list) {
            String id = scope + "/" + rule.path("alarmLevel").asText(rule.path("op").asText());
            int occurrence = counts.merge(id, 1, Integer::sum);
            // Overlapping thresholds use the first match, so moving a rule is a material change.
            out.put(occurrence == 1 ? id : id + "#" + occurrence,
                JsonNodeFactory.instance.arrayNode().add(order++).add(rule));
        }
    }
}
