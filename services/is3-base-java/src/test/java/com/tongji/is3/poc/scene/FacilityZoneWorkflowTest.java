package com.tongji.is3.poc.scene;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.contract.PreviewImportRequest;
import com.tongji.is3.poc.generated.model.AssetRef;
import com.tongji.is3.poc.generated.model.CommitImportRequest;
import com.tongji.is3.poc.generated.model.FacilityZoneMappingEntry;
import com.tongji.is3.poc.generated.model.ObjectRow;
import com.tongji.is3.poc.generated.model.PublishFacilityZoneMappingsRequest;
import com.tongji.is3.poc.generated.model.SaveFacilityZoneProfileRequest;
import com.tongji.is3.poc.registry.FacilityZoneService;
import com.tongji.is3.poc.registry.ProjectSetupRegistry;
import com.tongji.is3.poc.registry.RegistryService;
import com.tongji.is3.poc.registry.StepTwoDatabase;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FacilityZoneWorkflowTest {
    private static final ObjectMapper JSON = JsonMapper.builder().findAndAddModules().build();
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-10T06:00:00Z"), ZoneOffset.UTC);
    private static final String PROJECT = "PRJ-ZONE-TEST";
    private static final SessionIdentity ADMIN = new SessionIdentity(PROJECT, "lin.data", Set.of("project_admin"), Set.of(), true);
    private static final SessionIdentity VIEWER = new SessionIdentity(PROJECT, "lu.viewer", Set.of("viewer"), Set.of(), true);

    @Test
    void registersZoneObjectsPersistsProfilesAndPublishesReplayMapping() throws Exception {
        try (var db = new StepTwoDatabase()) {
            db.jdbc.update("INSERT INTO project VALUES (?, 'Zone Test')", PROJECT);
            db.jdbc.update("INSERT INTO facility VALUES (?, 'AREA-01', 'area', '片区-01')", PROJECT);
            db.jdbc.update("INSERT INTO facility VALUES (?, 'NS23', 'facility', '大涌桥路行人隧道')", PROJECT);
            db.jdbc.update("INSERT INTO object_relation VALUES (?, 'NS23', 'AREA-01', '2026-01-01T00:00:00.000000Z', NULL)", PROJECT);
            db.jdbc.update("INSERT INTO asset_version VALUES (?, 'SHATIN-NS23-REPLAY', '1', 'application/json', 128, ?, 'upload:replay', 'project', 'replay.json')",
                PROJECT, "a".repeat(64));

            var audit = new AuditEventStore(db.jdbc, CLOCK);
            var registry = new RegistryService(db.jdbc, JSON, CLOCK, audit);
            var assets = mock(DataServiceAdapter.class);
            when(assets.requireAsset(any(), any(), any())).thenReturn(mock(DataServiceAdapter.Asset.class));
            var zones = new FacilityZoneService(db.jdbc, assets, JSON, CLOCK, audit);

            // 1. Register 3 zone objects under NS23 via P05 import flow
            var rows = List.of(
                new ObjectRow(1, "NS23-ZONE-NW", "NS23", ObjectRow.KindEnum.ZONE, "NS23 西北段分区"),
                new ObjectRow(2, "NS23-ZONE-MID", "NS23", ObjectRow.KindEnum.ZONE, "NS23 中段分区"),
                new ObjectRow(3, "NS23-ZONE-SE", "NS23", ObjectRow.KindEnum.ZONE, "NS23 东南段分区"),
                new ObjectRow(4, "PT-NS23-SIM-NW", "NS23-ZONE-NW", ObjectRow.KindEnum.POINT, "NS23 西北段模拟水深")
            );
            var preview = db.transaction(() -> registry.preview(ADMIN, new PreviewImportRequest(rows, null, null)));
            db.transaction(() -> registry.commit(ADMIN, preview.previewId(), new CommitImportRequest(List.of(1, 2, 3, 4), null)));

            var listed = zones.listZones(ADMIN, "NS23");
            assertThat(listed).hasSize(3);
            assertThat(listed).extracting("objectId").containsExactlyInAnyOrder("NS23-ZONE-MID", "NS23-ZONE-NW", "NS23-ZONE-SE");
            assertThat(zones.findAncestorFacility(PROJECT, "PT-NS23-SIM-NW")).isEqualTo("NS23");

            // 2. Save spatial boundary profile for NS23-ZONE-NW
            var saveReq = new SaveFacilityZoneProfileRequest(
                "facility-local-ENU", "HKPD", SaveFacilityZoneProfileRequest.BoundarySourceEnum.SIMULATION,
                new AssetRef("SHATIN-NS23-REPLAY", "1"), "NW", 70.712,
                Map.of("type", "Polygon", "ring", List.of(List.of(-15.9, 10.7), List.of(-2.9, 6.4), List.of(-6.6, 2.2))),
                0L
            );
            var saved = db.transaction(() -> zones.saveProfile(ADMIN, "NS23-ZONE-NW", saveReq));
            assertThat(saved.revision()).isEqualTo(1L);
            assertThat(saved.boundarySource().getValue()).isEqualTo("simulation");
            assertThat(saved.facilityId()).isEqualTo("NS23");

            // Optimistic locking conflict & non-zone object rejection
            assertThatThrownBy(() -> db.transaction(() -> zones.saveProfile(ADMIN, "NS23-ZONE-NW", saveReq)))
                .isInstanceOfSatisfying(PlatformException.class, e -> assertThat(e.status().value()).isEqualTo(409));
            assertThatThrownBy(() -> db.transaction(() -> zones.saveProfile(ADMIN, "NS23", saveReq)))
                .isInstanceOfSatisfying(PlatformException.class, e -> assertThat(e.status().value()).isEqualTo(422));
            assertThatThrownBy(() -> db.transaction(() -> zones.saveProfile(VIEWER, "NS23-ZONE-NW", saveReq)))
                .isInstanceOfSatisfying(PlatformException.class, e -> assertThat(e.status().value()).isEqualTo(403));

            // 3. Publish result mapping in P16
            var setupDoc = JSON.readTree("""
                {"profile":{"surveyedFacility":{"id":"NS23","model":{"assetId":"SHATIN-NS23-GLB","version":"1"},
                  "replay":{"assetId":"SHATIN-NS23-REPLAY","version":"1"}}}}
                """);
            var replayDoc = JSON.readTree("""
                {"kind":"scenario-simulation","unit":"m","zones":[
                  {"id":"NW","zh":"西北段","en":"Northwest","ring":[[0,0],[1,0],[0,1]]},
                  {"id":"MID","zh":"中段","en":"Middle","ring":[[1,0],[2,0],[1,1]]},
                  {"id":"SE","zh":"东南段","en":"Southeast","ring":[[2,0],[3,0],[2,1]]}]}
                """);
            var setups = mock(ProjectSetupRegistry.class);
            when(setups.effectiveDocument(PROJECT)).thenReturn(setupDoc);
            when(setups.lockEffectiveRevision(PROJECT)).thenReturn(new ProjectSetupRegistry.EffectiveRevision("v1", setupDoc));
            when(setups.requireFacilityReplay(any(), any())).thenReturn(replayDoc);

            var mapper = new FacilityZoneMappingService(db.jdbc, JSON, setups, zones, CLOCK, audit);
            var initialState = mapper.read(ADMIN);
            assertThat(initialState.revision()).isZero();
            assertThat(initialState.mappings().getFirst().zoneObjectId()).isEqualTo("NS23-ZONE-NW");

            var publishReq = new PublishFacilityZoneMappingsRequest(
                "NS23", new AssetRef("SHATIN-NS23-REPLAY", "1"), 0L, "NS23 首次分区对象迁移",
                List.of(
                    new FacilityZoneMappingEntry("NW", "NS23-ZONE-NW"),
                    new FacilityZoneMappingEntry("MID", "NS23-ZONE-MID"),
                    new FacilityZoneMappingEntry("SE", "NS23-ZONE-SE")
                )
            );
            var published = db.transaction(() -> mapper.publish(ADMIN, publishReq));
            assertThat(published.revision()).isEqualTo(1L);
            assertThat(published.mappings()).extracting("zoneObjectId")
                .containsExactly("NS23-ZONE-NW", "NS23-ZONE-MID", "NS23-ZONE-SE");

            // Invalid source zone & invalid target zone & viewer 403 & conflict 409
            var wrongSource = new PublishFacilityZoneMappingsRequest("NS23", new AssetRef("SHATIN-NS23-REPLAY", "1"), 1L, null,
                List.of(new FacilityZoneMappingEntry("BAD", "NS23-ZONE-NW")));
            assertThatThrownBy(() -> db.transaction(() -> mapper.publish(ADMIN, wrongSource)))
                .isInstanceOfSatisfying(PlatformException.class, e -> assertThat(e.status().value()).isEqualTo(422));

            var wrongTarget = new PublishFacilityZoneMappingsRequest("NS23", new AssetRef("SHATIN-NS23-REPLAY", "1"), 1L, null,
                List.of(new FacilityZoneMappingEntry("NW", "AREA-01")));
            assertThatThrownBy(() -> db.transaction(() -> mapper.publish(ADMIN, wrongTarget)))
                .isInstanceOfSatisfying(PlatformException.class, e -> assertThat(e.status().value()).isEqualTo(422));

            assertThatThrownBy(() -> db.transaction(() -> mapper.publish(VIEWER, publishReq)))
                .isInstanceOfSatisfying(PlatformException.class, e -> assertThat(e.status().value()).isEqualTo(403));

            assertThatThrownBy(() -> db.transaction(() -> mapper.publish(ADMIN, publishReq)))
                .isInstanceOfSatisfying(PlatformException.class, e -> assertThat(e.status().value()).isEqualTo(409));

            // Keep unused UUID import check clean
            assertThat(UUID.randomUUID()).isNotNull();
        }
    }
}
