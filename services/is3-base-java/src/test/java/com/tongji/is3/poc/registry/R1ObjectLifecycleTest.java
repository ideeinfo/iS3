package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class R1ObjectLifecycleTest {
    @Test
    void preventsCyclesAndListsBlockingReferencesBeforeReversibleDeactivation() {
        try (var db = new StepTwoDatabase()) {
            var json = new ObjectMapper();
            var clock = Clock.systemUTC();
            var audit = new AuditEventStore(db.jdbc, clock);
            var registry = new RegistryService(db.jdbc, json, clock, audit);
            var lifecycle = new ObjectLifecycle(db.jdbc, registry, json, clock, audit);
            var admin = new SessionIdentity("PRJ-R1", "actor", Set.of("project_admin"), Set.of(), true);
            db.jdbc.update("INSERT INTO project(project_id,name) VALUES ('PRJ-R1','R1')");
            var parent = db.transaction(() -> lifecycle.create(admin, json.createObjectNode().put("name", "上级").put("kind", "area")));
            var child = db.transaction(() -> lifecycle.create(admin,
                json.createObjectNode().put("name", "下属").put("kind", "facility").put("parentId", parent.objectId())));
            assertThatThrownBy(() -> db.transaction(() -> lifecycle.update(admin, parent.objectId(),
                json.createObjectNode().put("name", "环路").put("parentId", child.objectId()))))
                .isInstanceOfSatisfying(PlatformException.class, error -> {
                    assertThat(error.status().value()).isEqualTo(400);
                    assertThat(error.code()).isEqualTo("CYCLE_DETECTED");
                });
            assertThatThrownBy(() -> db.transaction(() -> {
                lifecycle.archive(admin, parent.objectId(), true);
                return true;
            })).isInstanceOfSatisfying(PlatformException.class, error -> {
                assertThat(error.status().value()).isEqualTo(409);
                assertThat(error.code()).isEqualTo("REFERENCED_OBJECT");
                assertThat(error.details().get("references")).isEqualTo(List.of(
                    new ObjectLifecycle.Reference("child", child.objectId(), child.name())));
            });
            db.transaction(() -> { lifecycle.archive(admin, child.objectId(), false); return true; });
            assertThat(registry.listObjects(admin, null)).extracting(row -> row.objectId()).containsExactly(parent.objectId());
            assertThat(db.transaction(() -> lifecycle.restore(admin, child.objectId())).parentId()).isEqualTo(parent.objectId());
        }
    }
}
