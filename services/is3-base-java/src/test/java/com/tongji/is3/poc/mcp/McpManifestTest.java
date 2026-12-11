package com.tongji.is3.poc.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.auth.CasbinRoleGuard;
import com.tongji.is3.poc.auth.PlatformAuthMvcConfiguration;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.auth.SessionTokens;
import com.tongji.is3.poc.common.HttpCommandExecutor;
import com.tongji.is3.poc.common.PlatformErrorAdvice;
import com.tongji.is3.poc.generated.model.ListedObject;
import com.tongji.is3.poc.registry.RegistryService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Validation;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;

import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class McpManifestTest {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    @Test
    void documentsAllPartiesAndCarriesResolvableContractSchemas() throws Exception {
        var catalog = new McpCatalog(JSON, "");
        var manifest = JSON.valueToTree(catalog.manifest());
        assertThat(manifest.path("protocolVersion").asText()).isEqualTo("2025-03-26");
        assertThat(manifest.path("writeGuardrail").asText()).isEqualTo("draft_and_dry_run_only_for_config_assistant");
        var owners = new java.util.HashSet<String>();
        manifest.path("servers").forEach(server -> owners.add(server.path("ownerParty").asText()));
        assertThat(owners).containsExactlyInAnyOrder("ours", "chengjian", "tongyan");
        assertThat(catalog.schemaForPost("/blueprints/dry-run").path("$defs").path("Scene").required("required").isArray()).isTrue();
        assertThat(catalog.schemaForPost("/blueprints/dry-run").toString())
            .contains("#/$defs/MetaDictionary").doesNotContain("#/components/schemas");
    }

    @Test
    void theSameAssistantMayReadRestManifestButCannotCommitThroughRest() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-11-25T04:00:00Z"), ZoneOffset.UTC);
        var tokens = new SessionTokens(Base64.getEncoder().encodeToString(new byte[32]), clock);
        var identity = new SessionIdentity("TJ-DEMO", "config-test", Set.of("config_assistant"), Set.of(), true);
        String token = "Bearer " + tokens.issue(identity, Duration.ofMinutes(5));
        var registry = new ExposedInterceptors();
        new PlatformAuthMvcConfiguration(tokens, new CasbinRoleGuard(JSON, "/poc/v1")).addInterceptors(registry);
        var mvc = MockMvcBuilders.standaloneSetup(new McpManifestController(requestProxy(), new McpCatalog(JSON, ""),
                mock(BlueprintCompiler.class), mock(HttpCommandExecutor.class)))
            .addInterceptors(registry.handlers()).setControllerAdvice(new PlatformErrorAdvice()).build();
        mvc.perform(get("/poc/v1/mcp/manifest").header("Authorization", token))
            .andExpect(status().isOk()).andExpect(jsonPath("$.writeGuardrail")
                .value("draft_and_dry_run_only_for_config_assistant"));
        mvc.perform(post("/poc/v1/blueprints/BP-NORTH/commit").header("Authorization", token)
                .header("Idempotency-Key", "not-allowed").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":\"1\",\"resolvedConfirmations\":[]}"))
            .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN_SCOPE"));
    }

    @Test
    void officialServletSupportsStreamableHttpAndHasNoCommitTool() throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-11-25T04:00:00Z"), ZoneOffset.UTC);
        var tokens = new SessionTokens(Base64.getEncoder().encodeToString(new byte[32]), clock);
        var assistant = new SessionIdentity("TJ-DEMO", "config-test", Set.of("config_assistant"), Set.of("ENT-01"), false);
        String token = tokens.issue(assistant, Duration.ofMinutes(5));
        var scopedObjects = mock(RegistryService.class);
        when(scopedObjects.listObjects(assistant, null))
            .thenReturn(List.of(new ListedObject("ENT-01", null, "entrance", "北入口", null, java.util.Map.of(), null)));
        try (var validation = Validation.buildDefaultValidatorFactory()) {
            var gateway = new InternalMcpGateway(JSON, validation.getValidator(), new CasbinRoleGuard(JSON, "/poc/v1"),
                new McpCatalog(JSON, ""), scopedObjects, mock(BlueprintCompiler.class), null, null, null);
            var server = new TomcatServletWebServerFactory(0);
            server.setAddress(InetAddress.getByName("127.0.0.1"));
            var web = server.getWebServer(gateway.internalMcpBearerFilter(tokens), gateway.mcpBaseServlet());
            web.start();
            try (var client = HttpClient.newHttpClient()) {
                String endpoint = "http://127.0.0.1:" + web.getPort() + McpCatalog.BASE;
                String handshake = """
                    {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26",
                     "capabilities":{},"clientInfo":{"name":"is3-test","version":"0.2.0"}}}
                    """;
                var anonymous = send(client, endpoint, handshake, null, false);
                assertThat(anonymous.statusCode()).isEqualTo(401);
                assertThat(anonymous.headers().firstValue("WWW-Authenticate")).contains("Bearer");
                assertThat(send(client, endpoint, handshake, token, true).statusCode()).isEqualTo(403);
                var initialized = send(client, endpoint, handshake, token, false);
                assertThat(initialized.statusCode()).isEqualTo(200);
                assertThat(parse(initialized).at("/result/serverInfo/name").asText()).isEqualTo("is3-base-mcp");

                var list = send(client, endpoint, """
                    {"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}
                    """, token, false);
                assertThat(list.statusCode()).isEqualTo(200);
                var names = new java.util.ArrayList<String>();
                parse(list).at("/result/tools").forEach(tool -> names.add(tool.path("name").asText()));
                assertThat(names).containsExactlyInAnyOrder("listObjects", "dryRunBlueprint");
                var call = send(client, endpoint, """
                    {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"listObjects","arguments":{}}}
                    """, token, false);
                assertThat(call.statusCode()).isEqualTo(200);
                assertThat(parse(call).at("/result/structuredContent/items/0/objectId").asText()).isEqualTo("ENT-01");
                verify(scopedObjects).listObjects(assistant, null);
                var forbidden = send(client, endpoint, """
                    {"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"commitBlueprint","arguments":{}}}
                    """, token, false);
                JsonNode response = parse(forbidden);
                assertThat(response.has("error") || response.at("/result/isError").asBoolean()).isTrue();
            } finally {
                web.stop();
                web.destroy();
            }
        }
    }

    private static HttpResponse<String> send(HttpClient client, String url, String payload, String token,
                                              boolean origin) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(8))
            .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", "2025-03-26");
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        if (origin) {
            request.header("Origin", "https://untrusted.invalid");
        }
        return client.send(request.POST(HttpRequest.BodyPublishers.ofString(payload)).build(),
            HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode parse(HttpResponse<String> response) throws Exception {
        return JSON.readTree(response.body());
    }

    private static HttpServletRequest requestProxy() {
        return (HttpServletRequest) Proxy.newProxyInstance(HttpServletRequest.class.getClassLoader(),
            new Class<?>[]{HttpServletRequest.class}, (proxy, method, args) -> method.invoke(
                ((ServletRequestAttributes) RequestContextHolder.currentRequestAttributes()).getRequest(), args));
    }

    private static final class ExposedInterceptors extends InterceptorRegistry {
        HandlerInterceptor[] handlers() {
            return getInterceptors().stream().map(HandlerInterceptor.class::cast).toArray(HandlerInterceptor[]::new);
        }
    }
}
