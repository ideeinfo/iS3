package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.FloodFacilityReplayRow;
import com.tongji.is3.poc.generated.model.FloodFacilitySources;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

final class FacilityReplayTable {
    private FacilityReplayTable() {}

    record Replay(ObjectNode document, int zoneCount, int frameCount) {}
    private record Zone(String zh, String en, BigDecimal area, List<List<BigDecimal>> ring) {}
    private record Frame(String time, BigDecimal inflow, BigDecimal drained, Map<String, FloodFacilityReplayRow> zones) {}

    static Replay prepare(ObjectMapper json, FloodFacilitySources facility, String datum) {
        var zones = new LinkedHashMap<String, Zone>();
        var frames = new TreeMap<Instant, Frame>();
        for (var row : facility.rows()) {
            String zoneId = row.zoneId();
            var zone = new Zone(row.zoneZh(), row.zoneEn(), row.areaM2(), row.zoneRing());
            Zone previous = zones.putIfAbsent(zoneId, zone);
            if (previous != null && !previous.equals(zone))
                throw invalid("分区 " + zoneId + " 的名称、面积或边界在各时次须保持一致");
            if (!validRing(row.zoneRing(), 3))
                throw invalid("分区 " + zoneId + " 的局部坐标边界无效");
            boolean wet = row.wetAreaM2().signum() > 0;
            if (row.wetAreaM2().compareTo(row.areaM2().add(new BigDecimal("0.001"))) > 0
                || wet && (!validRing(row.wetRing(), 3) || row.depthM().signum() == 0)
                || !wet && (!row.wetRing().isEmpty() || row.volumeM3().signum() > 0 || row.depthM().signum() > 0)) {
                throw invalid("分区 " + zoneId + " 的水面面积、坐标或体积不一致");
            }
            var time = row.simulationTime();
            Frame frame = frames.computeIfAbsent(time.toInstant(), key -> new Frame(
                DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(time), row.inflowM3(), row.drainedM3(), new LinkedHashMap<>()));
            if (row.inflowM3().compareTo(frame.inflow()) != 0 || row.drainedM3().compareTo(frame.drained()) != 0)
                throw invalid("同一时次的设施总入流量和总排水量须一致");
            if (frame.zones().putIfAbsent(zoneId, row) != null)
                throw invalid("模拟时次和分区编号重复");
        }
        if (zones.isEmpty() || zones.size() > 48 || frames.isEmpty() || frames.size() > 96
            || frames.values().stream().anyMatch(frame -> frame.zones().size() != zones.size())) {
            throw invalid("每个模拟时次须包含相同的一组分区，最多 48 个分区和 96 个时次");
        }

        var doc = json.createObjectNode().put("schemaVersion", 1).put("kind", "scenario-simulation")
            .put("unit", "m").put("coordinateSystem", "facility-local-ENU").put("verticalDatum", datum)
            .put("referenceHeightM", facility.heightM()).put("objectId", facility.facilityId());
        doc.set("modelRef", json.valueToTree(facility.model()));
        var zoneList = doc.putArray("zones");
        zones.forEach((id, zone) -> zoneList.addObject().put("id", id).put("zh", zone.zh()).put("en", zone.en())
            .put("areaM2", zone.area()).set("ring", json.valueToTree(zone.ring())));
        var frameList = doc.putArray("frames");
        for (Frame frame : frames.values()) {
            var readings = frameList.addObject().put("time", frame.time()).put("inflowM3", frame.inflow())
                .put("drainedM3", frame.drained()).putArray("zones");
            for (String id : zones.keySet()) {
                var row = frame.zones().get(id);
                readings.addObject().put("zoneId", id).put("depthM", row.depthM()).put("volumeM3", row.volumeM3())
                    .put("wetAreaM2", row.wetAreaM2()).set("wetRing", json.valueToTree(row.wetRing()));
            }
        }
        return new Replay(doc, zones.size(), frames.size());
    }

    private static boolean validRing(List<List<BigDecimal>> ring, int minimum) {
        if (!(ring.size() >= minimum && ring.size() <= 128
            && ring.stream().allMatch(pair -> pair.size() == 2 && pair.stream().allMatch(value ->
                value != null && Double.isFinite(value.doubleValue()) && Math.abs(value.doubleValue()) <= 100000))
            && ring.stream().distinct().count() >= minimum)) return false;
        int n = ring.size();
        if (ring.getFirst().equals(ring.getLast())) n--;
        double area = 0;
        for (int i = 0; i < n; i++) {
            var a = ring.get(i);
            var b = ring.get((i + 1) % n);
            double x = a.get(0).doubleValue(), y = a.get(1).doubleValue();
            double u = b.get(0).doubleValue(), v = b.get(1).doubleValue();
            if (x == u && y == v) return false;
            area += x * v - y * u;
            for (int k = i + 2; k < n; k++) {
                if (i == 0 && k == n - 1) continue;
                var c = ring.get(k);
                var d = ring.get((k + 1) % n);
                if (java.awt.geom.Line2D.linesIntersect(x, y, u, v, c.get(0).doubleValue(), c.get(1).doubleValue(),
                    d.get(0).doubleValue(), d.get(1).doubleValue())) return false;
            }
        }
        return Math.abs(area) > 1e-8;
    }

    private static PlatformException invalid(String message) {
        return new PlatformException(422, "INVALID_FLOOD_SCENE_SOURCE", message, List.of("site.facility.rows"));
    }
}
