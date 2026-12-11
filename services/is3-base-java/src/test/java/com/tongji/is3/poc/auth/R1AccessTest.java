package com.tongji.is3.poc.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.registry.StepTwoDatabase;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.time.Clock;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class R1AccessTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Clock CLOCK = Clock.systemUTC();
    private static final String PROJECT = "PRJ-SHATIN";
    private static final SessionIdentity ADMIN =
        new SessionIdentity(PROJECT, "POC-INTEGRATOR", Set.of("project_admin"), Set.of(), true, Set.of(PROJECT), null, true, false);

    @Test
    void validatesOrganizationHierarchyAndBothRoleConstraints() {
        try (var db = fixture()) {
            var directory = directory(db);
            var parent = db.transaction(() -> directory.createOrganization(
                new AccessDirectory.OrganizationInput(JSON.getNodeFactory().textNode("ORG-ROOT"), "验收部门", null, 45)));
            var child = db.transaction(() -> directory.createOrganization(
                new AccessDirectory.OrganizationInput(JSON.getNodeFactory().textNode(parent.orgId()), "验收子部门", null, null)));
            var move = JSON.createObjectNode().put("parentOrgId", child.orgId()).put("name", parent.name());
            assertCode(() -> db.transaction(() -> directory.updateOrganization(parent.orgId(), move)), "CYCLE_DETECTED");
            assertCode(() -> db.transaction(() -> { directory.deleteOrganization(parent.orgId()); return true; }), "ORG_NOT_EMPTY");

            assertCode(() -> AccessDirectory.validateRoles("human", "operator", List.of("operator", "authorizer")), "SOD_VIOLATION");
            String accountId = createUser(db, parent.orgId(), "operator", List.of("viewer", "operator")).accountId();
            var bad = JSON.createObjectNode().set("projectRoles", JSON.valueToTree(List.of("operator", "authorizer")));
            assertCode(() -> db.transaction(() -> { directory.updateProjectRoles(ADMIN, PROJECT, accountId, bad); return true; }), "SOD_VIOLATION");
            assertThatThrownBy(() -> db.jdbc.update("""
                UPDATE user_account_project SET project_roles_json='["operator","authorizer"]'::jsonb
                WHERE project_id=? AND account_id=?
                """, PROJECT, accountId)).isInstanceOf(DataIntegrityViolationException.class);
            assertThatThrownBy(() -> db.jdbc.update("""
                UPDATE user_account SET allowed_roles_json='["operator","authorizer"]'
                WHERE account_id=?
                """, accountId)).isInstanceOf(DataIntegrityViolationException.class);
            assertThat(db.jdbc.queryForObject("SELECT is_platform_admin FROM user_account WHERE account_id='POC-INTEGRATOR'",
                Boolean.class)).isTrue();
            var demote = JSON.createObjectNode().put("displayName", "管理员").put("defaultRole", "project_admin")
                .put("isPlatformAdmin", false);
            demote.set("allowedRoles", JSON.valueToTree(List.of("project_admin")));
            assertCode(() -> db.transaction(() -> { directory.updateUser(ADMIN, ADMIN.principal(), demote); return true; }),
                "LAST_PLATFORM_ADMIN");
        }
    }

    @Test
    void authenticatesUsingEffectiveProjectRolesAndRevokesOldSessionsAfterPasswordChange() {
        try (var db = fixture()) {
            var directory = directory(db);
            String password = freshPassword();
            String username = "r1-auth-" + UUID.randomUUID();
            var user = db.transaction(() -> directory.createUser(ADMIN, new AccessDirectory.CreateUser(
                username, "验收账号", null, null, "human", "operator", List.of("operator", "viewer"), password, List.of(PROJECT))));
            var auth = new AccountSessions(db.jdbc, JSON, CLOCK, "fixed", "local", "127.0.0.1", "", false, false, "", "");
            var legacy = db.transaction(() -> auth.login(new AccountSessions.LoginRequest("password", username, password, null,
                PROJECT, null), null));
            assertThat(legacy.account().allowedRoles()).containsExactly("operator", "viewer");
            var roles = JSON.createObjectNode().set("projectRoles", JSON.valueToTree(List.of("viewer")));
            db.transaction(() -> { directory.updateProjectRoles(ADMIN, PROJECT, user.accountId(), roles); return true; });
            assertThat(auth.session(legacy.token())).isEmpty();

            var granted = db.transaction(() -> auth.login(new AccountSessions.LoginRequest("password", username, password, null,
                PROJECT, null), null));
            assertThat(granted.account().role()).isEqualTo("viewer");
            assertThat(granted.account().allowedRoles()).containsExactly("viewer");

            String updated = freshPassword();
            var identity = auth.identity(granted.token(), false, null);
            db.transaction(() -> { directory.changePassword(identity, password, updated); return true; });
            assertThat(auth.session(granted.token())).isEmpty();
            assertCode(() -> db.transaction(() -> auth.login(new AccountSessions.LoginRequest("password", username, password,
                null, PROJECT, null), null)), "UNAUTHENTICATED");
            assertThat(db.transaction(() -> auth.login(new AccountSessions.LoginRequest("password", username, updated,
                null, PROJECT, null), null)).account().role()).isEqualTo("viewer");
        }
    }

    @Test
    void issuesChecksAndRevokesScopedTokenAndOnlyReturnsMaskForOidcSecret() {
        try (var db = fixture()) {
            var user = createUser(db, "ORG-ROOT", "viewer", List.of("viewer"));
            var audit = new AuditEventStore(db.jdbc, CLOCK);
            var tokens = new ServiceAccessTokens(db.jdbc, JSON, audit);
            var issued = db.transaction(() -> tokens.issue(ADMIN,
                new ServiceAccessTokens.Issue("验收令牌", user.accountId(), "viewer", List.of(PROJECT), null)));
            assertThat(issued.tokenPrefix()).hasSize(12);
            assertThat(tokens.list()).extracting(ServiceAccessTokens.Token::tokenId).containsExactly(issued.tokenId());
            var identity = db.transaction(() -> tokens.authenticate("Bearer " + issued.plainToken(), PROJECT));
            assertThat(identity.roles()).containsExactly("viewer");
            assertThat(identity.platformAdmin()).isFalse();
            assertThat(tokens.list().getFirst().lastUsedAt()).isNotNull();
            assertCode(() -> db.transaction(() -> tokens.authenticate("Bearer " + issued.plainToken(), "PRJ-OTHER")), "FORBIDDEN_SCOPE");
            db.transaction(() -> { tokens.revoke(ADMIN, issued.tokenId()); return true; });
            assertCode(() -> db.transaction(() -> tokens.authenticate("Bearer " + issued.plainToken(), PROJECT)), "UNAUTHENTICATED");

            var oidc = new OidcConfiguration(db.jdbc, JSON, audit, Base64.getEncoder().encodeToString(new byte[32]));
            String value = UUID.randomUUID().toString();
            var saved = db.transaction(() -> oidc.save(ADMIN, new OidcConfiguration.Input(true, "验收身份源",
                "https://example.test", "r1-test", value, "openid profile", "groups", "viewer", false)));
            assertThat(saved.hasClientSecret()).isTrue();
            assertThat(saved.clientSecretMask()).isEqualTo("****" + value.substring(value.length() - 4));
            assertThat(db.jdbc.queryForObject("SELECT client_secret_enc FROM sso_oidc_config", String.class)).startsWith("v1:").doesNotContain(value);
            db.transaction(() -> oidc.save(ADMIN, new OidcConfiguration.Input(false, "验收身份源", "https://example.test",
                "r1-test", "", "openid", "groups", "viewer", false)));
            assertThat(oidc.get().clientSecretMask()).isEqualTo(saved.clientSecretMask());
        }
    }

    @Test
    void promotesAnExistingPilotAdministratorOnlyDuringAnExplicitUpgrade() {
        try (var db = fixture()) {
            String oldPassword = freshPassword();
            String newPassword = freshPassword();
            db.jdbc.update("UPDATE user_account SET password_hash=? WHERE account_id=?", PasswordHash.encode(oldPassword), ADMIN.principal());
            var pilot = new AccountSessions(db.jdbc, JSON, CLOCK, "fixed", "sandbox", "", oldPassword, false, false, "", "");
            var previous = db.transaction(() -> pilot.login(
                new AccountSessions.LoginRequest("password", "admin", oldPassword, null, PROJECT, null), null));
            var fresh = new ProductionBootstrap(db.jdbc, "admin", newPassword, false);
            assertThatThrownBy(() -> db.transaction(() -> { fresh.run(null); return true; }))
                .isInstanceOf(IllegalStateException.class).hasMessage("正式管理员登录名已被占用");

            var upgrade = new ProductionBootstrap(db.jdbc, "admin", newPassword, true);
            db.transaction(() -> { upgrade.run(null); return true; });
            var formal = new AccountSessions(db.jdbc, JSON, CLOCK, "fixed", "production", "", "", false, false, "", "");
            assertThat(formal.session(previous.token())).isEmpty();
            assertCode(() -> db.transaction(() -> formal.login(
                new AccountSessions.LoginRequest("password", "admin", oldPassword, null, PROJECT, null), null)), "UNAUTHENTICATED");
            var current = db.transaction(() -> formal.login(
                new AccountSessions.LoginRequest("password", "admin", newPassword, null, "PRJ-WORKSPACE", null), null));
            assertThat(current.account().accountId()).isEqualTo(ADMIN.principal());
            assertThat(current.account().projectIds()).contains(PROJECT, "PRJ-WORKSPACE");
            assertThat(current.account().isPlatformAdmin()).isTrue();
        }
    }

    private static AccessDirectory directory(StepTwoDatabase db) {
        return new AccessDirectory(db.jdbc, JSON, new AuditEventStore(db.jdbc, CLOCK));
    }

    private static AccessDirectory.User createUser(StepTwoDatabase db, String org, String defaultRole, List<String> roles) {
        return db.transaction(() -> directory(db).createUser(ADMIN, new AccessDirectory.CreateUser(
            "r1-" + UUID.randomUUID(), "R1 验收用户", null, org, "human", defaultRole, roles, freshPassword(), List.of(PROJECT))));
    }

    private static String freshPassword() {
        return "R1" + UUID.randomUUID();
    }

    private static StepTwoDatabase fixture() {
        var db = new StepTwoDatabase();
        try {
            db.jdbc.update("INSERT INTO project(project_id,name) VALUES (?,?)", PROJECT, "沙田");
            new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V7__account_auth.sql"),
                new ClassPathResource("db/migration/V9__account_login_alias.sql"),
                new ClassPathResource("db/migration/V10__user_creation_and_admin_duty.sql"),
                new ClassPathResource("db/migration/V13__project_setup_publication.sql")).execute(db.manager.getDataSource());
            db.transaction(() -> {
                new ResourceDatabasePopulator(new ClassPathResource("db/migration/V19__consolidate_platform_roles.sql"))
                    .execute(db.manager.getDataSource());
                return true;
            });
            StepTwoDatabase.applyR1Access(db.jdbc);
            return db;
        } catch (RuntimeException failure) {
            db.close();
            throw failure;
        }
    }

    private static void assertCode(Runnable action, String expected) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(PlatformException.class,
            failure -> assertThat(failure.code()).isEqualTo(expected));
    }
}
