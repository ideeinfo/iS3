package com.tongji.is3.poc.iot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.SavePointLocation;
import com.tongji.is3.poc.generated.model.UnifyIotTwinBindingRequest;
import com.tongji.is3.poc.registry.ProjectSetupRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class PointPlacementVerifierTest {
    @TempDir Path files;
    private final ObjectMapper json = new ObjectMapper();
    private final ProjectSetupRegistry registry = mock(ProjectSetupRegistry.class);
    private final DataServiceAdapter assets = mock(DataServiceAdapter.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-16T00:15:00Z"), ZoneOffset.UTC);
    private final SessionIdentity operator = new SessionIdentity("DELTA", "mapper", Set.of("iot_engineer"), Set.of(), true);
    private PointPlacementVerifier verifier;
    private ObjectNode request;
    private ObjectNode coord;
    private ObjectNode placement;

    @BeforeEach
    void initialize() throws Exception {
        var setup = json.readTree("""
            {"schemaVersion":2,"capabilities":{"iot":true},"profile":{"modelLayers":[
            {"id":"motor-room","assetId":"EQUIPMENT","version":"7"}]},
            "geography":{"scene":{"assetId":"GROUND","version":"4"}}}
            """);
        when(registry.lockPlacementSetup("DELTA", "commissioned")).thenReturn(setup);
        register("EQUIPMENT", "7", """
            {"asset":{"version":"2.0"},"nodes":[{"name":"Housing","extras":{"objectId":"MOTOR-22"}}]}
            """);
        register("GROUND", "4", """
            {"projectId":"DELTA","bounds":[0,0,10,10],"crs":"EPSG:4326",
             "sources":{"verticalDatum":"Bench A"},"grid":{"rows":2,"cols":2,"heights":[1,2,3,4]}}
            """);
        verifier = new PointPlacementVerifier(registry, assets, json, jdbc, clock);
        request = (ObjectNode) json.readTree(Path.of("../../samples/requests/unifyIotTwinBinding.json").toFile());
        request.put("pointId","PROBE-42").put("bimElementId","EQUIPMENT@7/node:0");
        coord = (ObjectNode) request.get("markerCoord");
        coord.put("crs","EQUIPMENT:v7/XYZ").put("e",1).put("n",2).put("u",3);
        placement = coord.putObject("placement");
        placement.put("method","model-surface").put("layerId","motor-room").put("unit","m")
            .put("verticalDatum","model-local").put("configurationVersion","commissioned");
        placement.putObject("asset").put("assetId","EQUIPMENT").put("version","7");
    }

    private void register(String id, String version, String content) throws Exception {
        Path blob = Files.writeString(files.resolve(id), content);
        var asset = mock(DataServiceAdapter.Asset.class);
        var verified = mock(DataServiceAdapter.VerifiedAsset.class);
        when(assets.requireAsset(operator, id, version)).thenReturn(asset);
        when(assets.verify(asset)).thenReturn(verified);
        when(verified.path()).thenReturn(blob);
    }

    private void check() throws Exception {
        verifier.check(operator, json.treeToValue(request, UnifyIotTwinBindingRequest.class));
    }

    private SavePointLocation saveInput(String element) throws Exception {
        var input = json.createObjectNode().put("expectedRevision", 0).put("bimElementId", element);
        input.set("coordinate", coord);
        return json.treeToValue(input, SavePointLocation.class);
    }

    @Test
    void usesTheActualNativeNodeInTheRegisteredLayer() throws Exception {
        check();
        verify(registry).lockPlacementSetup("DELTA", "commissioned");
        request.put("bimElementId","MOTOR-22");
        check();
        request.put("bimElementId","EQUIPMENT@7/node:9");
        assertThatThrownBy(this::check).isInstanceOf(PlatformException.class).hasMessageContaining("构件");
        request.put("bimElementId","MOTOR-22");
        ((ObjectNode) placement.get("asset")).put("version","1");
        assertThatThrownBy(this::check).isInstanceOf(PlatformException.class).hasMessageContaining("登记");
    }

    @Test
    void checksMapBoundsElevationAndDatumAgainstTheProjectGrid() throws Exception {
        placement.put("method","gis-surface").put("layerId","GROUND").put("verticalDatum","Bench A");
        placement.set("modelReference",placement.get("asset").deepCopy());
        placement.putObject("asset").put("assetId","GROUND").put("version","4");
        coord.put("crs","EPSG:4326").put("e",8).put("n",1).put("u",4);
        check();
        coord.put("u",3);
        assertThatThrownBy(this::check).isInstanceOf(PlatformException.class).hasMessageContaining("高程");
        coord.put("e",21);
        assertThatThrownBy(this::check).isInstanceOf(PlatformException.class).hasMessageContaining("范围");
        coord.put("e",8).put("u",4);
        placement.put("verticalDatum","other");
        assertThatThrownBy(this::check).isInstanceOf(PlatformException.class).hasMessageContaining("基准");
    }

    @Test
    void usesTheFacilityModelOnlyForPointsInThatFacility() throws Exception {
        var setup = (ObjectNode) registry.lockPlacementSetup("DELTA", "commissioned");
        ((ObjectNode) setup.path("profile")).putObject("surveyedFacility").put("id","PUMP-ROOM")
            .putObject("model").put("assetId","TUNNEL").put("version","2");
        register("TUNNEL", "2", """
            {"asset":{"version":"2.0"},"nodes":[{"name":"Floor"}]}
            """);
        var now = clock.instant().atOffset(ZoneOffset.UTC);
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<org.springframework.jdbc.core.RowMapper<String>>any(),
            eq("PROBE-42"), eq("PROBE-42"), eq("DELTA"), eq(now), eq(now))).thenReturn(List.of("PUMP-ZONE-NW", "PUMP-ROOM"));
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<org.springframework.jdbc.core.RowMapper<String>>any(),
            eq("PROBE-OUTSIDE"), eq("PROBE-OUTSIDE"), eq("DELTA"), eq(now), eq(now))).thenReturn(List.of("AREA-01"));
        assertThatThrownBy(this::check).isInstanceOf(PlatformException.class).hasMessageContaining("测点所属设施");

        placement.put("layerId","facility:PUMP-ROOM").putObject("asset").put("assetId","TUNNEL").put("version","2");
        coord.put("crs","TUNNEL:v2/XYZ");
        var input = saveInput("TUNNEL@2/node:0");
        verifier.check(operator, "PROBE-42", input);
        assertThatThrownBy(() -> verifier.check(operator, "PROBE-OUTSIDE", input))
            .isInstanceOf(PlatformException.class).hasMessageContaining("不属于");

        placement.put("layerId","facility:OTHER-ROOM");
        var wrongLayer = saveInput("TUNNEL@2/node:0");
        assertThatThrownBy(() -> verifier.check(operator,"PROBE-42",wrongLayer))
            .isInstanceOf(PlatformException.class).hasMessageContaining("测点所属设施");
    }

    @Test
    void explicitFacilityVersionControlsPlacementWhileTheSurveyVersionStaysPinned() throws Exception {
        var setup = (ObjectNode) registry.lockPlacementSetup("DELTA", "commissioned");
        var profile = (ObjectNode) setup.path("profile");
        profile.putObject("surveyedFacility").put("id", "PUMP-ROOM")
            .putObject("model").put("assetId", "TUNNEL").put("version", "2");
        profile.putArray("facilityPlacementModels").addObject().put("facilityId", "PUMP-ROOM")
            .putObject("model").put("assetId", "TUNNEL").put("version", "3");
        register("TUNNEL", "3", """
            {"asset":{"version":"2.0"},"nodes":[{"name":"Floor"}]}
            """);
        var now = clock.instant().atOffset(ZoneOffset.UTC);
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<org.springframework.jdbc.core.RowMapper<String>>any(),
            eq("PROBE-42"), eq("PROBE-42"), eq("DELTA"), eq(now), eq(now))).thenReturn(List.of("PUMP-ZONE-NW", "PUMP-ROOM"));
        placement.put("layerId", "facility:PUMP-ROOM").putObject("asset").put("assetId", "TUNNEL").put("version", "2");
        coord.put("crs", "TUNNEL:v2/XYZ");
        assertThatThrownBy(() -> verifier.check(operator, "PROBE-42", saveInput("TUNNEL@2/node:0")))
            .isInstanceOf(PlatformException.class).hasMessageContaining("测点所属设施");

        ((ObjectNode) placement.path("asset")).put("version", "3");
        coord.put("crs", "TUNNEL:v3/XYZ");
        verifier.check(operator, "PROBE-42", saveInput("TUNNEL@3/node:0"));
        assertThat(profile.at("/surveyedFacility/model/version").asText()).isEqualTo("2");
    }

    @Test
    void anInventoryEntryDoesNotDeclareTheMapForAnOlderRevision() throws Exception {
        when(registry.lockPlacementSetup("DELTA", "commissioned")).thenReturn(json.readTree("""
            {"schemaVersion":1,"profile":{"modelLayers":[{"id":"motor-room","assetId":"EQUIPMENT","version":"7"}]},
             "referencedAssets":[{"assetId":"GIS-SCENE","version":"1"}]}
            """));
        register("GIS-SCENE", "1", """
            {"projectId":"DELTA","bounds":[0,0,10,10],"crs":"EPSG:4326",
             "sources":{"verticalDatum":"Bench A"},"grid":{"rows":2,"cols":2,"heights":[1,2,3,4]}}
            """);
        placement.put("method","gis-surface").put("layerId","GIS-SCENE").put("verticalDatum","Bench A");
        placement.set("modelReference",placement.get("asset").deepCopy());
        placement.putObject("asset").put("assetId","GIS-SCENE").put("version","1");
        coord.put("crs","EPSG:4326").put("e",8).put("n",1).put("u",4);
        assertThatThrownBy(this::check).isInstanceOf(PlatformException.class).hasMessageContaining("地图未在当前工程修订中登记");
    }

    @Test
    void indexesAsciiFbxNativeIdsAndNames() throws Exception {
        Path fbx = Files.writeString(files.resolve("assembly.fbx"),
            "; FBX 7.4.0 project fixture\nObjects: {\n  Model: 431, \"Model::Bearing 22\", \"Mesh\" {\n  }\n}");
        assertThat(new ModelElementIndex(json).read(fbx)).contains("node:431","Bearing 22");
    }
}
