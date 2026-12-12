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
    private static void assertLockTimeout(Throwable failure) {
        var cause = org.springframework.core.NestedExceptionUtils.getMostSpecificCause(failure);
        assertThat(cause).isInstanceOfSatisfying(java.sql.SQLException.class,
            sql -> assertThat(sql.getSQLState()).isEqualTo("55P03"));
    }

    @Test
    void serializesArchiveAndBackgroundWritesInEitherOrder() throws Exception {
        try (var db = new StepTwoDatabase()) {
            String migration = new org.springframework.core.io.ClassPathResource(
                "db/migration/V32__project_write_guard.sql").getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            db.jdbc.execute(migration.substring(0, migration.indexOf("DO $$")));
            db.jdbc.execute("""
                CREATE TRIGGER project_active_before_write BEFORE INSERT OR UPDATE OR DELETE ON facility
                FOR EACH ROW EXECUTE FUNCTION guard_active_project()
                """);
            db.jdbc.update("INSERT INTO project(project_id,name) VALUES ('PRJ-GUARD','归档并发')");
            String archive = "UPDATE project SET status='archived',archived_at=now() WHERE project_id='PRJ-GUARD'";
            String insert = "INSERT INTO facility(project_id,object_id,kind,label) VALUES ('PRJ-GUARD',?,'area','区域')";
            try (var connection = db.jdbc.getDataSource().getConnection(); var writer = connection.prepareStatement(insert);
                 var command = connection.createStatement()) {
                connection.setAutoCommit(false);
                writer.setString(1, "AREA-01");
                writer.executeUpdate();
                assertThatThrownBy(() -> db.transaction(() -> {
                    db.jdbc.execute("SET LOCAL lock_timeout='300ms'");
                    return db.jdbc.update(archive);
                })).satisfies(R1ObjectLifecycleTest::assertLockTimeout);
                connection.commit();
                command.executeUpdate(archive);
                assertThatThrownBy(() -> db.transaction(() -> {
                    db.jdbc.execute("SET LOCAL lock_timeout='300ms'");
                    return db.jdbc.update(insert, "AREA-02");
                })).satisfies(R1ObjectLifecycleTest::assertLockTimeout);
                connection.commit();
                assertThatThrownBy(() -> db.jdbc.update(insert, "AREA-02"))
                    .hasStackTraceContaining("工程已归档");
                db.jdbc.update("UPDATE project SET status='active',archived_at=NULL WHERE project_id='PRJ-GUARD'");
                assertThat(db.jdbc.update(insert, "AREA-02")).isOne();
            }
        }
    }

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
            db.jdbc.update("UPDATE project SET status='archived', archived_at=now() WHERE project_id='PRJ-R1'");
            assertThatThrownBy(() -> db.transaction(() -> lifecycle.create(admin,
                json.createObjectNode().put("kind","area").put("name","归档后写入"))))
                .isInstanceOfSatisfying(PlatformException.class, e -> assertThat(e.code()).isEqualTo("PROJECT_ARCHIVED"));
            db.jdbc.update("UPDATE project SET status='active', archived_at=NULL WHERE project_id='PRJ-R1'");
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
