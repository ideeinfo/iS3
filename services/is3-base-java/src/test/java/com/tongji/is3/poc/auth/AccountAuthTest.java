package com.tongji.is3.poc.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.tongji.is3.poc.common.PlatformErrorAdvice;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.registry.StepTwoDatabase;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringJUnitWebConfig(AccountAuthTest.WebFixture.class)
@EnabledIfEnvironmentVariable(named = "IS3_TEST_JDBC_URL", matches = ".+")
@DirtiesContext
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AccountAuthTest {
    private static final String LOGIN = "/poc/v1/auth/login";
    private static final String ME = "/poc/v1/auth/me";
    private static final String LOGOUT = "/poc/v1/auth/logout";
    private static final String OBJECTS = "/poc/v1/objects";
    private static final String CHANNELS = "/poc/v1/iot/device-channels";
    private static final String DEVICES = "/poc/v1/iot/devices";
    private static final String REPLAYS = "/poc/v1/iot/telemetry-replays";
    private static final String INTEGRATOR = "wd.zhang@tongji.edu.cn";
    private static final String VIEWER = "lu.viewer@is3.test";
    private static final String ASSISTANT = "he.assistant@is3.test";
    private static final String PASSWORD = randomValue();
    private static final String SSO_KEY = randomValue();
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-25T06:00:00Z"), ZoneOffset.UTC);
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    @Autowired WebApplicationContext context;
    @Autowired AccountSessions sessions;
    @Autowired StepTwoDatabase db;
    private MockMvc mvc;

    @BeforeAll
    void initialize() {
        sessions.run(null);
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
    }

    @Test
    void authenticatesTheBrowserStoresAHashAndRevokesOnLogout() throws Exception {
        mvc.perform(get(ME)).andExpect(status().isUnauthorized()).andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.details.testAccounts.length()").value(5))
            .andExpect(jsonPath("$.details.testAccounts[0].password").doesNotExist())
            .andExpect(jsonPath("$.details.ssoEnabled").value(true));
        mvc.perform(get(OBJECTS)).andExpect(status().isUnauthorized());
        login(Map.of("mode", "password", "username", INTEGRATOR, "password", randomValue()))
            .andExpect(status().isUnauthorized());
        Cookie cookie = issue(login(password(INTEGRATOR)).andExpect(jsonPath("$.displayName").value("张卫东"))
            .andExpect(jsonPath("$.siteMode").value("vehicle")));
        String passwordHash = db.jdbc.queryForObject("SELECT password_hash FROM user_account WHERE username=?",
            String.class, INTEGRATOR);
        assertThat(passwordHash).startsWith("pbkdf2-sha256$");
        assertThat(passwordHash.contains(PASSWORD)).isFalse();
        assertThat(db.jdbc.queryForObject("SELECT count(*) FROM auth_session WHERE token_hash=?", Integer.class,
            cookie.getValue())).isZero();

        mvc.perform(get(ME).cookie(cookie)).andExpect(status().isOk())
            .andExpect(jsonPath("$.role").value("project_admin"));
        mvc.perform(get(OBJECTS).cookie(cookie)).andExpect(status().isOk());
        mvc.perform(post(LOGOUT).cookie(cookie).header("Sec-Fetch-Site", "cross-site"))
            .andExpect(status().isForbidden());
        mvc.perform(get(ME).cookie(cookie)).andExpect(status().isOk());
        mvc.perform(post(LOGOUT).cookie(cookie)).andExpect(status().isNoContent())
            .andExpect(header().string(HttpHeaders.SET_COOKIE, org.hamcrest.Matchers.containsString("Max-Age=0")));
        mvc.perform(get(ME).cookie(cookie)).andExpect(status().isUnauthorized());
        mvc.perform(get(OBJECTS).cookie(cookie)).andExpect(status().isUnauthorized());
        mvc.perform(post(LOGOUT).cookie(cookie)).andExpect(status().isNoContent());
    }

    @Test
    void allowsPublicDeviceSetupUnderTheCurrentRoleAndRestrictsReportReplayToLan() throws Exception {
        String publicPeer = "203.0.113.21";
        mvc.perform(get(CHANNELS).header("X-Real-IP", publicPeer)).andExpect(status().isUnauthorized());
        Cookie engineer = issue(mvc.perform(post(LOGIN).secure(true).header("X-Real-IP", publicPeer)
                .contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(password("iot"))))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.role").value("iot_engineer"))
            .andExpect(jsonPath("$.iotDirectoryAvailable").value(true))
            .andExpect(jsonPath("$.telemetryReplayAvailable").value(false)));
        mvc.perform(get(CHANNELS).cookie(engineer).header("X-Real-IP", publicPeer)).andExpect(status().isOk());
        mvc.perform(post(DEVICES).cookie(engineer).header("X-Real-IP", publicPeer)).andExpect(status().isOk());
        mvc.perform(post(REPLAYS).cookie(engineer).header("X-Real-IP", publicPeer)).andExpect(status().isForbidden());
        mvc.perform(get(ME).cookie(engineer).header("X-Real-IP", "192.168.2.50")).andExpect(status().isOk())
            .andExpect(jsonPath("$.telemetryReplayAvailable").value(true));
        mvc.perform(post(REPLAYS).cookie(engineer).header("X-Real-IP", "192.168.2.50")).andExpect(status().isOk());

        Cookie viewer = issue(login(password(VIEWER)).andExpect(status().isOk()));
        mvc.perform(get(CHANNELS).cookie(viewer).header("X-Real-IP", publicPeer)).andExpect(status().isOk());
        mvc.perform(post(DEVICES).cookie(viewer).header("X-Real-IP", publicPeer)).andExpect(status().isForbidden());
    }

    @Test
    void shortUsernamesReuseTheExistingAccountsAndRoles() throws Exception {
        for (var profile : Map.of(" data ", "project_admin", "IOT", "iot_engineer", "research", "operator").entrySet()) {
            Cookie cookie = issue(login(password(profile.getKey()))
                .andExpect(jsonPath("$.role").value(profile.getValue())));
            mvc.perform(post(LOGOUT).cookie(cookie)).andExpect(status().isNoContent());
        }
        Cookie admin = issue(login(password("admin"))
            .andExpect(jsonPath("$.accountId").value("POC-INTEGRATOR"))
            .andExpect(jsonPath("$.username").value(INTEGRATOR))
            .andExpect(jsonPath("$.role").value("project_admin")));
        login(Map.of("mode", "context", "role", "authorizer"), admin).andExpect(status().isForbidden());
        Cookie adminDuty = issue(login(Map.of("mode", "context", "role", "operator"), admin)
            .andExpect(jsonPath("$.role").value("operator")));
        mvc.perform(post(LOGOUT).cookie(adminDuty)).andExpect(status().isNoContent());
    }

    @Test
    void anInactiveOriginalUsernameCannotFallThroughToAnotherAccountsAlias() throws Exception {
        try {
            db.jdbc.update("""
                INSERT INTO user_account
                  (account_id, username, display_name, org_unit, default_role, allowed_roles_json, status)
                VALUES ('AUTH-ALIAS-CONFLICT', 'viewer', '同名账号', '测试组', 'viewer', '["viewer"]', 'disabled')
                """);
            login(password("viewer")).andExpect(status().isUnauthorized());
            login(password("VIEWER")).andExpect(status().isUnauthorized());
            Cookie original = issue(login(password(VIEWER)).andExpect(jsonPath("$.accountId").value("POC-VIEWER")));
            mvc.perform(post(LOGOUT).cookie(original)).andExpect(status().isNoContent());
        } finally {
            db.jdbc.update("DELETE FROM user_account WHERE account_id=?", "AUTH-ALIAS-CONFLICT");
        }
    }

    @Test
    void rotatesContextAndKeepsRoleAndProjectChecksOnTheServer() throws Exception {
        Cookie original = issue(login(password(INTEGRATOR)));
        mvc.perform(get(OBJECTS).cookie(original).param("projectId", "PRJ-BRIDGE"))
            .andExpect(status().isForbidden());
        login(Map.of("mode", "context", "role", "authorizer"), original).andExpect(status().isForbidden());

        Cookie rotated = issue(login(Map.of("mode", "context", "role", "viewer", "projectId", "PRJ-BRIDGE"), original)
            .andExpect(jsonPath("$.role").value("viewer")).andExpect(jsonPath("$.projectId").value("PRJ-BRIDGE")));
        login(Map.of("mode", "context", "projectId", "PRJ-SIPING"), original).andExpect(status().isUnauthorized());
        mvc.perform(get(ME).cookie(original)).andExpect(status().isUnauthorized());
        mvc.perform(get(OBJECTS).cookie(rotated).param("projectId", "PRJ-BRIDGE")).andExpect(status().isOk());
        mvc.perform(get(OBJECTS).cookie(rotated).header(AccountSessions.CONTEXT_HEADER, "POC-INTEGRATOR:PRJ-SHATIN:project_admin"))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("STALE_CONTEXT"));
        mvc.perform(get(OBJECTS).cookie(rotated).header(AccountSessions.CONTEXT_HEADER, "POC-INTEGRATOR:PRJ-BRIDGE:project_admin"))
            .andExpect(status().isConflict());
        mvc.perform(get(OBJECTS).cookie(rotated).header(AccountSessions.CONTEXT_HEADER, "POC-INTEGRATOR:PRJ-BRIDGE:viewer"))
            .andExpect(status().isOk());

        Cookie viewer = issue(login(password(VIEWER)));
        db.jdbc.update("DELETE FROM user_account_project WHERE account_id=? AND project_id=?", "POC-VIEWER",
            "PRJ-BRIDGE");
        login(Map.of("mode", "context", "projectId", "PRJ-BRIDGE"), viewer).andExpect(status().isForbidden());
        mvc.perform(get(ME).cookie(viewer)).andExpect(status().isOk()).andExpect(jsonPath("$.projectIds.length()").value(2));
    }

    @Test
    void permitsOnlyOneConcurrentRotationOfTheSameSession() throws Exception {
        Cookie original = issue(login(password(INTEGRATOR)));
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> login(Map.of("mode", "context", "projectId", "PRJ-BRIDGE"), original)
                .andReturn().getResponse().getStatus());
            var second = executor.submit(() -> login(Map.of("mode", "context", "projectId", "PRJ-SIPING"), original)
                .andReturn().getResponse().getStatus());
            assertThat(java.util.List.of(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS)))
                .containsExactlyInAnyOrder(200, 401);
        }
    }

    @Test
    void serviceAndAgentAccountsHaveNoBrowserCredentials() throws Exception {
        for (String username : java.util.List.of(ASSISTANT, "wu.worker@is3.test", "zheng.adapter@is3.test")) {
            login(password(username)).andExpect(status().isUnauthorized());
        }
        Cookie admin = issue(login(password(INTEGRATOR)));
        mvc.perform(get(ME).cookie(admin))
            .andExpect(jsonPath("$.allowedRoles.length()").value(4));
        for (String role : java.util.List.of("adapter", "worker", "config_assistant", "authorizer")) {
            login(Map.of("mode", "context", "role", role), admin).andExpect(status().isForbidden());
        }
        assertThat(db.jdbc.queryForList("SELECT principal_type FROM user_account WHERE password_hash IS NULL ORDER BY 1",
            String.class)).contains("agent", "service");
    }

    @Test
    void simulatedSsoProofExpiresAndIsConsumedOnlyOnce() throws Exception {
        String proof = proof(CLOCK.instant().plusSeconds(60), randomValue());
        Cookie session = issue(login(Map.of("mode", "sso", "ssoProof", proof)).andExpect(jsonPath("$.username").value(VIEWER)));
        mvc.perform(get(ME).cookie(session)).andExpect(status().isOk());
        login(Map.of("mode", "sso", "ssoProof", proof)).andExpect(status().isUnauthorized());
        login(Map.of("mode", "sso", "ssoProof", proof(CLOCK.instant().minusSeconds(1), randomValue())))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void operationalModeIgnoresFixtureCredentialsAndHidesFixtureHints() {
        var production = new AccountSessions(db.jdbc, JSON, CLOCK, "fixed", "operational", "", PASSWORD, true, true,
            SSO_KEY, VIEWER);
        var hints = production.hints();
        assertThat(hints.testAccounts()).isEmpty();
        assertThat(hints.ssoEnabled()).isFalse();
    }

    @Test
    void shortDemoPasswordsRequireLocalModeAndALoopbackBind() {
        String localPassword = randomValue().substring(0, 6);
        assertThatThrownBy(() ->
            new AccountSessions(db.jdbc, JSON, CLOCK, "fixed", "sandbox", "127.0.0.1", localPassword,
                false, false, "", ""))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() ->
            new AccountSessions(db.jdbc, JSON, CLOCK, "fixed", "local", "0.0.0.0", localPassword,
                true, false, "", ""))
            .isInstanceOf(IllegalArgumentException.class);

        try (var isolated = seededAccountDatabase()) {
            var local = new AccountSessions(isolated.jdbc, JSON, CLOCK, "fixed", "local", "127.0.0.1",
                localPassword, false, false, "", "");
            local.run(null);
            var admin = local.login(new AccountSessions.LoginRequest("password", "admin", localPassword,
                null, "PRJ-SHATIN", null), null);
            var data = local.login(new AccountSessions.LoginRequest("password", "data", localPassword,
                null, "PRJ-SHATIN", null), null);
            assertThat(admin.account().role()).isEqualTo("project_admin");
            assertThat(data.account().role()).isEqualTo("project_admin");
            local.logout(admin.token());
            local.logout(data.token());
        }
    }

    @Test
    void fixedSandboxCanRotateExistingTestAccountsToTheConfiguredShortPassword() {
        String shortPassword = randomValue().substring(0, 6);
        assertThatThrownBy(() ->
            new AccountSessions(db.jdbc, JSON, CLOCK, "vehicle", "sandbox", "", shortPassword, true, false, "", ""))
            .isInstanceOf(IllegalArgumentException.class);

        try (var isolated = seededAccountDatabase()) {
            var initial = new AccountSessions(isolated.jdbc, JSON, CLOCK, "fixed", "sandbox", "",
                PASSWORD, false, false, "", "");
            initial.run(null);
            var previous = initial.login(new AccountSessions.LoginRequest("password", "admin", PASSWORD,
                null, "PRJ-SHATIN", null), null);

            var updated = new AccountSessions(isolated.jdbc, JSON, CLOCK, "fixed", "sandbox", "",
                shortPassword, true, false, "", "");
            updated.run(null);
            assertThat(isolated.jdbc.queryForObject("SELECT count(*) FROM auth_session", Integer.class)).isZero();
            assertThatThrownBy(() -> updated.login(new AccountSessions.LoginRequest("password", "admin", PASSWORD,
                null, "PRJ-SHATIN", null), null)).isInstanceOf(PlatformException.class);

            var current = updated.login(new AccountSessions.LoginRequest("password", "admin", shortPassword,
                null, "PRJ-SHATIN", null), null);
            assertThat(current.account().role()).isEqualTo(previous.account().role());
            assertThat(updated.hints().testAccounts()).isEmpty();
        }
    }

    private ResultActions login(Map<String, String> request, Cookie... cookies) throws Exception {
        var builder = post(LOGIN).contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsBytes(request))
            .secure(true).header(HttpHeaders.HOST, "workbench.is3.test").header(HttpHeaders.ORIGIN, "https://workbench.is3.test");
        if (cookies.length > 0) {
            builder.cookie(cookies);
        }
        return mvc.perform(builder);
    }

    private static Cookie issue(ResultActions result) throws Exception {
        Cookie cookie = result.andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andReturn().getResponse().getCookie(AccountSessionCookies.NAME);
        assertThat(cookie).isNotNull();
        assertThat(cookie.isHttpOnly()).isTrue();
        assertThat(cookie.getSecure()).isTrue();
        assertThat(cookie.getAttribute("SameSite")).isEqualTo("Lax");
        assertThat(cookie.getPath()).isEqualTo("/poc/v1");
        return cookie;
    }

    private static Map<String, String> password(String username) {
        return Map.of("mode", "password", "username", username, "password", PASSWORD);
    }

    private static String proof(Instant expiry, String nonce) throws Exception {
        String payload = expiry.getEpochSecond() + "." + nonce;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SSO_KEY.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] signature = mac.doFinal(("is3-mock-sso\n" + VIEWER + "\n" + payload).getBytes(StandardCharsets.UTF_8));
        return payload + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(signature);
    }

    private static String randomValue() {
        byte[] value = new byte[32];
        new SecureRandom().nextBytes(value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    private static StepTwoDatabase seededAccountDatabase() {
        var db = new StepTwoDatabase();
        try {
            db.jdbc.update("INSERT INTO project VALUES ('PRJ-SHATIN','沙田'), ('PRJ-BRIDGE','桥梁'), ('PRJ-SIPING','四平路')");
            new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V7__account_auth.sql"),
                new ClassPathResource("db/migration/V9__account_login_alias.sql"),
                new ClassPathResource("db/migration/V10__user_creation_and_admin_duty.sql"),
                new ClassPathResource("db/migration/V13__project_setup_publication.sql"))
                .execute(db.manager.getDataSource());
            db.transaction(() -> {
                new ResourceDatabasePopulator(new ClassPathResource("db/migration/V19__consolidate_platform_roles.sql"))
                    .execute(db.manager.getDataSource());
                return true;
            });
            StepTwoDatabase.applyR1Access(db.jdbc);
            return db;
        } catch (RuntimeException exception) {
            db.close();
            throw exception;
        }
    }

    @Configuration(proxyBeanMethods = false)
    @org.springframework.web.servlet.config.annotation.EnableWebMvc
    @EnableTransactionManagement(proxyTargetClass = true)
    @Import({PlatformAuthMvcConfiguration.class, PlatformErrorAdvice.class, AccountAuthController.class, Endpoints.class})
    static class WebFixture {
        @Bean(destroyMethod = "close")
        StepTwoDatabase database() {
            return seededAccountDatabase();
        }

        @Bean
        org.springframework.transaction.PlatformTransactionManager transactionManager(StepTwoDatabase db) {
            return db.manager;
        }

        @Bean
        AccountSessions accountSessions(StepTwoDatabase db) {
            return new AccountSessions(db.jdbc, JSON, CLOCK, "vehicle", "test", "", PASSWORD, false, true, SSO_KEY, VIEWER);
        }

        @Bean
        AccountSessionCookies accountSessionCookies() {
            return new AccountSessionCookies("test", false);
        }

        @Bean
        SessionTokens sessionTokens() {
            return new SessionTokens(Base64.getEncoder().encodeToString(new SecureRandom().generateSeed(32)), CLOCK);
        }

        @Bean
        CasbinRoleGuard roleGuard() throws IOException {
            return new CasbinRoleGuard(JSON, "/poc/v1");
        }
    }

    @RestController
    static class Endpoints {
        @GetMapping(OBJECTS)
        Map<String, String> listObjects(HttpServletRequest request, @RequestParam(required = false) String projectId) {
            var identity = SessionIdentity.require(request);
            if (projectId != null) {
                identity.requireProject(projectId);
            }
            return Map.of("projectId", identity.projectId());
        }

        @PostMapping("/poc/v1/blueprints/dry-run")
        void dryRunBlueprint() {}

        @PostMapping("/poc/v1/blueprints/{blueprintId}/commit")
        void commitBlueprint() {}

        @PostMapping("/poc/v1/iot/twin-bindings:unify")
        void unifyIotTwinBinding() {}

        @GetMapping(CHANNELS)
        void listDeviceChannels() {}

        @PostMapping(DEVICES)
        void registerDevice() {}

        @PostMapping(REPLAYS)
        void replayTelemetry() {}
    }
}
