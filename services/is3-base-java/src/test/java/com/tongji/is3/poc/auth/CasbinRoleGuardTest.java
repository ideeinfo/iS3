package com.tongji.is3.poc.auth;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.tongji.is3.poc.common.DemoClockProvider;
import com.tongji.is3.poc.common.HttpCommandExecutor;
import com.tongji.is3.poc.common.PlatformErrorAdvice;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.duty.PublicationController;
import com.tongji.is3.poc.duty.PublicationService;
import com.tongji.is3.poc.generated.model.PublicationDetails;
import com.tongji.is3.poc.generated.model.Receipt;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jackson.JsonMixinModule;
import org.springframework.boot.jackson.JsonMixinModuleEntries;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.io.IOException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringJUnitWebConfig(CasbinRoleGuardTest.WebFixture.class)
class CasbinRoleGuardTest {
    private static final String ASSET_URL = "/poc/v1/open/assets";
    private static final String PUBLICATION_DETAIL_URL = "/poc/v1/publications/PUB-01/versions/1/details";
    private static final Clock REAL_TIME = Clock.fixed(Instant.parse("2026-11-25T06:00:00Z"), ZoneOffset.UTC);
    private static final String TEST_KEY = ephemeralKey();
    private static final Duration SESSION_LIFETIME = Duration.ofMinutes(10);

    @Autowired WebApplicationContext context;
    @Autowired SessionTokens tokens;
    @Autowired CasbinRoleGuard roleGuard;
    private MockMvc mvc;

    @BeforeEach
    void createMvc() {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
    }

    @Test
    void openAssetsRequiresValidBearerAndRejectsExpiredTokensUsingTheRealClock() throws Exception {
        mvc.perform(get(ASSET_URL).param("assetId", "W15"))
            .andExpect(status().isUnauthorized())
            .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"))
            .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        String untrusted = authorization(new SessionTokens(ephemeralKey(), REAL_TIME), identity("project_admin"));
        mvc.perform(get(ASSET_URL).param("assetId", "W15").header(HttpHeaders.AUTHORIZATION, untrusted))
            .andExpect(status().isUnauthorized());

        String expired = authorization(new SessionTokens(TEST_KEY, Clock.offset(REAL_TIME, Duration.ofHours(-2))),
            identity("project_admin"));
        mvc.perform(get(ASSET_URL).param("assetId", "W15").header(HttpHeaders.AUTHORIZATION, expired)
                .header("X-Demo-Clock", "2026-11-25T04:01:00Z"))
            .andExpect(status().isUnauthorized());
        String valid = authorization(tokens, identity("project_admin"));
        mvc.perform(get(ASSET_URL).param("assetId", "W15").header(HttpHeaders.AUTHORIZATION, valid, untrusted))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void enforcesIntegratorRoleAndProjectObjectScope() throws Exception {
        mvc.perform(get(ASSET_URL).param("assetId", "W15")
                .header(HttpHeaders.AUTHORIZATION, authorization(tokens, identity("viewer")))
                .header("X-Role", "project_admin"))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("FORBIDDEN_SCOPE"))
            .andExpect(jsonPath("$.retryable").value(false));

        String integrator = authorization(tokens, identity("project_admin"));
        mvc.perform(get(ASSET_URL).param("assetId", "W15").header(HttpHeaders.AUTHORIZATION, integrator)
                .header("X-Project-Id", "another-project").header("X-Demo-Clock", "2100-01-01T00:00:00Z"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.project").value("P01"))
            .andExpect(jsonPath("$.principal").value("operator"));

        mvc.perform(get(ASSET_URL).param("assetId", "W16").header(HttpHeaders.AUTHORIZATION, integrator))
            .andExpect(status().isForbidden());
        var outsideProject = new SessionIdentity("P02", "operator", Set.of("project_admin"), Set.of(), true);
        mvc.perform(get(ASSET_URL).param("assetId", "W15")
                .header(HttpHeaders.AUTHORIZATION, authorization(tokens, outsideProject)))
            .andExpect(status().isForbidden());
    }

    @Test
    void agentCanPreviewAndCannotCombineHumanGrants() throws Exception {
        assertThatThrownBy(() -> identity("config_assistant", "project_admin")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> identity("adapter", "viewer")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> identity("operator", "authorizer")).isInstanceOf(IllegalArgumentException.class);
        String assistant = authorization(tokens, identity("config_assistant"));
        mvc.perform(post("/poc/v1/blueprints/dry-run").header(HttpHeaders.AUTHORIZATION, assistant))
            .andExpect(status().isOk());
        mvc.perform(post("/poc/v1/iot/twin-bindings:unify").header(HttpHeaders.AUTHORIZATION, assistant))
            .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN_SCOPE"));
        mvc.perform(post("/poc/v1/blueprints/B01/commit").header(HttpHeaders.AUTHORIZATION, assistant))
            .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN_SCOPE"));
        mvc.perform(post("/poc/v1/iot/twin-bindings:unify")
                .header(HttpHeaders.AUTHORIZATION, authorization(tokens, identity("iot_engineer"))))
            .andExpect(status().isOk());
    }

    @Test
    void rejectsMappedMethodsThatAreOutsideThePlatformContract() throws Exception {
        mvc.perform(get("/poc/v1/unspecified").header(HttpHeaders.AUTHORIZATION, authorization(tokens, identity("project_admin"))))
            .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN_SCOPE"));
    }

    @Test
    void publicationDetailRequiresDrafterOrAuthorizerRoleAndDisallowsCaching() throws Exception {
        mvc.perform(get(PUBLICATION_DETAIL_URL)).andExpect(status().isUnauthorized());
        for (String role : List.of("viewer", "worker", "adapter", "project_admin")) {
            mvc.perform(get(PUBLICATION_DETAIL_URL).header(HttpHeaders.AUTHORIZATION, authorization(tokens, identity(role))))
                .andExpect(status().isForbidden());
        }
        for (String role : List.of("operator", "authorizer")) {
            mvc.perform(get(PUBLICATION_DETAIL_URL).header(HttpHeaders.AUTHORIZATION, authorization(tokens, identity(role))))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));
        }
    }

    @Test
    void publicationDetailOmissionMatchesOptionalContractProperties() {
        var module = new JsonMixinModule();
        module.registerEntries(JsonMixinModuleEntries.scan(context, List.of("com.tongji.is3.poc.duty")),
            context.getClassLoader());
        var mapper = JsonMapper.builder().addModule(module).build();
        var details = new PublicationDetails(null, null, "drafter", null, null,
            List.of(new Receipt("ACK-01", Receipt.StageEnum.DELIVERED, null, null)));
        var json = mapper.valueToTree(details);
        assertThat(json.has("approvedBy")).isFalse();
        assertThat(json.has("approvedAt")).isFalse();
        assertThat(json.path("receipts").path(0).has("evidenceRef")).isFalse();
    }

    @Test
    void recognizesFiveHumanRolesAndThreeSystemRoles() {
        var examples = Map.ofEntries(
            Map.entry("project_admin", "commitImport"), Map.entry("iot_engineer", "previewTelemetry"),
            Map.entry("operator", "draftPublication"),
            Map.entry("authorizer", "approvePublication"),
            Map.entry("viewer", "getRun"), Map.entry("worker", "dispatchSimulated"),
            Map.entry("adapter", "ingestObservation"),
            Map.entry("config_assistant", "dryRunBlueprint"));
        examples.forEach((role, operation) -> roleGuard.requireAllowed(identity(role), operation));
        for (String forbidden : List.of("upsertIotTask", "activateBindings", "unifyIotTwinBinding", "replayTelemetry")) {
            assertThatThrownBy(() -> roleGuard.requireAllowed(identity("project_admin"), forbidden))
                .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(403));
        }
        roleGuard.requireAllowed(identity("iot_engineer"), "replayTelemetry");
        assertThatThrownBy(() -> roleGuard.requireAllowed(identity("iot_engineer"), "ingestObservation"))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(403));
        var disabled = new SessionTokens("", REAL_TIME);
        assertThatThrownBy(() -> disabled.authenticate(authorization(tokens, identity("project_admin"))))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(401));
    }

    private static String authorization(SessionTokens issuer, SessionIdentity identity) {
        return "Bearer " + issuer.issue(identity, SESSION_LIFETIME);
    }

    private static SessionIdentity identity(String... roles) {
        return new SessionIdentity("P01", "operator", Set.of(roles), Set.of("W15"), false);
    }

    private static String ephemeralKey() {
        var key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import({PlatformAuthMvcConfiguration.class, PlatformErrorAdvice.class, Endpoints.class, PublicationController.class})
    static class WebFixture {
        @Bean
        SessionTokens sessionTokens() {
            return new SessionTokens(TEST_KEY, REAL_TIME);
        }

        @Bean
        CasbinRoleGuard roleGuard() throws IOException {
            return new CasbinRoleGuard(JsonMapper.builder().build(), "/poc/v1");
        }

        @Bean
        PublicationService publications() {
            return mock(PublicationService.class);
        }

        @Bean
        HttpCommandExecutor commands() {
            return mock(HttpCommandExecutor.class);
        }

        @Bean
        DemoClockProvider clock() {
            return new DemoClockProvider(REAL_TIME, "sandbox", "");
        }
    }

    @RestController
    static class Endpoints {
        @GetMapping(ASSET_URL)
        Map<String, String> openAssets(HttpServletRequest request, @RequestParam("assetId") String assetId) {
            SessionIdentity session = SessionIdentity.require(request);
            session.requireObject("P01", assetId);
            return Map.of("project", session.projectId(), "principal", session.principal());
        }

        @PostMapping("/poc/v1/blueprints/dry-run")
        void dryRunBlueprint() {}

        @PostMapping("/poc/v1/blueprints/{blueprintId}/commit")
        void commitBlueprint() {}

        @PostMapping("/poc/v1/iot/twin-bindings:unify")
        void unifyIotTwinBinding() {}

        @GetMapping("/poc/v1/unspecified")
        void unspecified() {}
    }
}
