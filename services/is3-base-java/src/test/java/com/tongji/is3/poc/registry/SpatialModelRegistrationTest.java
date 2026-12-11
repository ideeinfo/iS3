package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.SpatialAnchor;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;

class SpatialModelRegistrationTest {
    private final JsonMapper json = JsonMapper.builder().findAndAddModules().build();
    private final SessionIdentity admin = new SessionIdentity("PRJ-POSE", "engineer", Set.of("project_admin"), Set.of(), true);

    @Test
    void savesColumnMajorTransformForTheExactAssetVersionAndRejectsStaleWrites() throws Exception {
        try (var db = new StepTwoDatabase()) {
            db.jdbc.update("INSERT INTO project(project_id,name) VALUES (?,?)", admin.projectId(), "结构试验");
            var clock = Clock.systemUTC();
            var audit = new AuditEventStore(db.jdbc, clock);
            var registry = new RegistryService(db.jdbc, json, clock, audit);
            var store = new DataServiceAdapter(db.jdbc, "/samples/files", "sandbox", "", "", "us-east-1");
            var registration = new SpatialModelRegistration(db.jdbc, registry, store, json, audit);
            var asset = new ByteArrayResource("{\"asset\":{\"version\":\"2.0\"}}".getBytes(StandardCharsets.UTF_8));
            store.uploadAsset(admin, "BUILDING", "2", asset, "model/gltf+json", "project", "building.gltf");
            store.uploadAsset(admin, "BUILDING", "3", asset, "model/gltf+json", "project", "building.gltf");
            var anchor = json.readValue("""
                {"longitude":0,"latitude":0,"heightM":20,"geoidOffsetM":5,
                 "headingDeg":90,"pitchDeg":0,"rollDeg":0,"scale":2,"verticalDatum":"试验高程"}
                """, SpatialAnchor.class);
            var change = new SpatialModelRegistration.Change(0L, anchor);
            var saved = db.transaction(() -> registration.save(admin, "BUILDING", "2", change));
            assertThat(saved.revision()).isEqualTo(1);
            assertThat(saved.matrix()).hasSize(16);
            assertThat(saved.matrix().get(2)).isCloseTo(-2.0, offset(1e-12));
            assertThat(saved.matrix().get(12)).isCloseTo(6_378_162.0, offset(1e-8));
            assertThat(registration.get(admin, "BUILDING", "2").anchor()).isEqualTo(anchor);
            assertThatThrownBy(() -> registration.get(admin, "BUILDING", "3"))
                .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.code()).isEqualTo("REGISTRATION_NOT_FOUND"));
            assertThatThrownBy(() -> db.transaction(() -> registration.save(admin, "BUILDING", "2", change)))
                .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.code()).isEqualTo("VERSION_CONFLICT"));
        }
    }
}
