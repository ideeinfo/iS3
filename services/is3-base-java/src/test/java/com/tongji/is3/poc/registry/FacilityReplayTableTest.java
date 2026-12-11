package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.FloodFacilitySources;
import com.tongji.is3.poc.generated.model.FloodSceneSources;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Set;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FacilityReplayTableTest {
    private final ObjectMapper json = JsonMapper.builder().findAndAddModules().build();

    @Test
    void producesTheOriginalNs23TimelineFromTabularRows() throws Exception {
        var replay = FacilityReplayTable.prepare(json, facility(input()), "HKPD");
        assertThat(replay.zoneCount()).isEqualTo(3);
        assertThat(replay.frameCount()).isEqualTo(10);
        var peakTime = Instant.parse("2026-11-16T00:50:00Z");
        var peak = StreamSupport.stream(replay.document().path("frames").spliterator(), false)
            .filter(frame -> OffsetDateTime.parse(frame.path("time").asText()).toInstant().equals(peakTime))
            .findFirst().orElseThrow();
        assertThat(peak.at("/zones/0/depthM").asDouble()).isEqualTo(.3762);
        assertThat(StreamSupport.stream(peak.path("zones").spliterator(), false)
            .mapToDouble(zone -> zone.path("volumeM3").asDouble()).sum()).isCloseTo(31.7894, org.assertj.core.data.Offset.offset(.000001));
        assertThat(replay.document().at("/modelRef/assetId").asText()).isEqualTo("TUNNEL-GLB");
        assertThat(replay.document().path("verticalDatum").asText()).isEqualTo("HKPD");
    }

    @Test
    void rejectsAnIncompleteOrDuplicateTimeAndZone() throws Exception {
        var caseData = input();
        var rows = caseData.putArray("rows");
        rows.addAll(input().withArray("rows"));
        var first = rows.remove(0);
        assertThatThrownBy(() -> FacilityReplayTable.prepare(json, facility(caseData), "HKPD"))
            .isInstanceOf(PlatformException.class).hasMessageContaining("相同的一组分区");
        rows.add(first).add(first);
        assertThatThrownBy(() -> FacilityReplayTable.prepare(json, facility(caseData), "HKPD"))
            .isInstanceOf(PlatformException.class).hasMessageContaining("重复");
    }

    @Test
    void resolvesTheRegisteredFacilityLabelDuringSpatialPreflight() throws Exception {
        try (var db = new StepTwoDatabase()) {
            db.jdbc.update("INSERT INTO project(project_id,name) VALUES (?,?)", "SHATIN-SURVEY", "沙田测绘");
            db.jdbc.update("INSERT INTO facility(project_id,object_id,kind,label) VALUES (?,?,?,?)",
                "SHATIN-SURVEY", "NS23", "facility", "大涌桥路行人隧道");
            var actor = new SessionIdentity("SHATIN-SURVEY", "engineer", Set.of("project_admin"), Set.of(), true);
            var assets = new DataServiceAdapter(db.jdbc, "../../samples/files", "sandbox", "", "", "us-east-1");
            assets.uploadBytes(actor, "SURVEY-TERRAIN", "1", """
                {"projectId":"SHATIN-SURVEY","crs":"EPSG:4326","verticalDatum":"HKPD",
                 "columns":2,"rows":2,"bounds":[114.18,22.37,114.20,22.39],"heightsCm":"6APoA+gD6AM=",
                 "geoidOffsetM":0,"ellipsoidRangeM":[10,10],"sourceAsset":{"assetId":"DEM","version":"1"}}
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8), "application/json", "project", "survey-terrain.json");
            assets.uploadBytes(actor, "SURVEY-PHOTO", "1", new byte[]{1}, "image/webp", "project", "survey.webp");
            for (String id : Set.of("SURVEY-BUILDINGS", "TUNNEL-GLB"))
                assets.uploadBytes(actor, id, "1", new byte[]{2}, "model/gltf-binary", "project", "source.glb");
            var sources = json.readValue("""
                {"survey":{"terrain":{"assetId":"SURVEY-TERRAIN","version":"1"},
                           "image":{"assetId":"SURVEY-PHOTO","version":"1"},
                           "buildings":{"assetId":"SURVEY-BUILDINGS","version":"1"},
                           "buildingCount":715,"modelOriginHeightM":12,"credit":"香港地政总署"}}
                """, ObjectNode.class);
            sources.set("facility", input());
            var prepared = new FloodSiteSetup(db.jdbc, json, assets)
                .prepare(actor, json.treeToValue(sources, FloodSceneSources.class));
            assertThat(prepared.facility().name()).isEqualTo("大涌桥路行人隧道");
            assertThat(prepared.report().facilityFrameCount()).isEqualTo(10);
        }
    }

    @Test
    void projectsSurveyBoundsToLocalMetresAtTheProjectOrigin() throws Exception {
        var degrees = json.readTree("[114.1819671,22.3728456,114.2014382,22.3909536]");
        double[] local = FloodSiteSetup.localBounds(degrees, 114.1917, 22.3819);
        assertThat(local[0]).isBetween(-1010d, -990d);
        assertThat(local[1]).isBetween(-1010d, -990d);
        assertThat(local[2]).isBetween(990d, 1010d);
        assertThat(local[3]).isBetween(990d, 1010d);
    }

    private FloodFacilitySources facility(ObjectNode input) throws Exception {
        return json.treeToValue(input, FloodFacilitySources.class);
    }

    private ObjectNode input() throws Exception {
        var original = json.readTree(Path.of("../../samples/files/case-spatial/shatin/ns23/replay.json").toFile());
        var input = json.createObjectNode().put("facilityId", "NS23").put("longitude", 114.194)
            .put("latitude", 22.38).put("heightM", 3.214).put("nameEn", "NS23 Subway");
        input.putObject("model").put("assetId", "TUNNEL-GLB").put("version", "1");
        var rows = input.putArray("rows");
        for (var frame : original.path("frames")) {
            for (var reading : frame.path("zones")) {
                var zone = StreamSupport.stream(original.path("zones").spliterator(), false)
                    .filter(item -> item.path("id").equals(reading.path("zoneId"))).findFirst().orElseThrow();
                var row = rows.addObject();
                row.set("simulationTime", frame.path("time"));
                row.set("zoneId", zone.path("id"));
                row.set("zoneZh", zone.path("zh"));
                row.set("zoneEn", zone.path("en"));
                row.set("areaM2", zone.path("areaM2"));
                row.set("zoneRing", zone.path("ring"));
                row.set("depthM", reading.path("depthM"));
                row.set("volumeM3", reading.path("volumeM3"));
                row.set("wetAreaM2", reading.path("wetAreaM2"));
                row.set("wetRing", reading.path("wetRing"));
                row.set("inflowM3", frame.path("inflowM3"));
                row.set("drainedM3", frame.path("drainedM3"));
            }
        }
        return input;
    }
}
