package com.tongji.is3.poc.mcp;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.is3.poc.analysis.PlanSearchService;
import com.tongji.is3.poc.analysis.RunOrchestrator;
import com.tongji.is3.poc.auth.CasbinRoleGuard;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.auth.SessionTokens;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.PlanQuery;
import com.tongji.is3.poc.generated.model.PreviewTelemetryRequest;
import com.tongji.is3.poc.generated.model.TwinBlueprint;
import com.tongji.is3.poc.generated.model.UnifyIotTwinBindingRequest;
import com.tongji.is3.poc.iot.TwinIotUnifyService;
import com.tongji.is3.poc.registry.RegistryService;
import com.tongji.is3.poc.registry.RegistryObjectKind;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpStatelessServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.ServerCapabilities;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Validator;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;

@Configuration(proxyBeanMethods = false)
class InternalMcpGateway {
    private static final String SESSION = InternalMcpGateway.class.getName() + ".session";
    private final ObjectMapper json;
    private final JacksonMcpJsonMapper protocolJson;
    private final Validator validator;
    private final CasbinRoleGuard guard;
    private final McpCatalog catalog;
    private final RegistryService registry;
    private final BlueprintCompiler blueprints;
    private final TwinIotUnifyService iot;
    private final RunOrchestrator runs;
    private final PlanSearchService plans;

    InternalMcpGateway(ObjectMapper json, Validator validator, CasbinRoleGuard guard, McpCatalog catalog,
                       RegistryService registry, BlueprintCompiler blueprints, TwinIotUnifyService iot,
                       RunOrchestrator runs, PlanSearchService plans) {
        this.json = json;
        this.protocolJson = new JacksonMcpJsonMapper(json.copy().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .setSerializationInclusion(JsonInclude.Include.NON_NULL));
        this.validator = validator;
        this.guard = guard;
        this.catalog = catalog;
        this.registry = registry;
        this.blueprints = blueprints;
        this.iot = iot;
        this.runs = runs;
        this.plans = plans;
    }

    @Bean
    FilterRegistrationBean<Filter> internalMcpBearerFilter(SessionTokens tokens) {
        Filter authorize = (request, response, chain) -> {
            var http = (HttpServletRequest) request;
            var result = (HttpServletResponse) response;
            try {
                if (http.getHeader(HttpHeaders.ORIGIN) != null) {
                    throw new PlatformException(403, "FORBIDDEN_SCOPE", "内部 MCP 只接受服务端客户端");
                }
                var headers = Collections.list(http.getHeaders(HttpHeaders.AUTHORIZATION));
                SessionIdentity identity = tokens.authenticate(headers.size() == 1 ? headers.getFirst() : null);
                request.setAttribute(SESSION, identity);
            } catch (PlatformException error) {
                result.setStatus(error.status().value());
                result.setContentType(MediaType.APPLICATION_JSON_VALUE);
                if (error.status().value() == 401) {
                    result.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
                }
                json.writeValue(result.getOutputStream(), toolError(error));
                return;
            }
            chain.doFilter(request, response);
        };
        var filter = new FilterRegistrationBean<>(authorize);
        filter.setName("internalMcpBearerFilter");
        filter.addUrlPatterns(McpCatalog.ROOT, McpCatalog.ROOT + "/*");
        filter.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return filter;
    }

    @Bean
    ServletRegistrationBean<HttpServletStatelessServerTransport> mcpRootServlet() {
        return register("is3-mcp-root", McpCatalog.ROOT, baseTools());
    }

    @Bean
    ServletRegistrationBean<HttpServletStatelessServerTransport> mcpBaseServlet() {
        return register("is3-base-mcp", McpCatalog.BASE, baseTools());
    }

    @Bean
    ServletRegistrationBean<HttpServletStatelessServerTransport> mcpIotServlet() {
        return register("iot-twin-unified-mcp", McpCatalog.IOT, List.of(
            tool("previewTelemetry", "预览报文和单位换算，仅保存预检记录",
                catalog.schemaForPost("/iot/previews"), (identity, args) -> {
                    guard.requireAllowed(identity, "previewTelemetry");
                    return iot.preview(identity, typed(args, PreviewTelemetryRequest.class));
                }),
            tool("draftTwinIotBinding", "校验设备与构件关联草稿，不写入采集配置",
                catalog.schemaForPost("/iot/twin-bindings:unify"), (identity, args) -> {
                    if (!identity.roles().contains("config_assistant")) {
                        guard.requireAllowed(identity, "unifyIotTwinBinding");
                    }
                    var draft = typed(args, UnifyIotTwinBindingRequest.class);
                    identity.requireObject(identity.projectId(), draft.pointId());
                    if (registry.listObjects(identity, null).stream().noneMatch(
                        object -> draft.pointId().equals(object.objectId()) && RegistryObjectKind.isPoint(object.kind()))) {
                        throw new PlatformException(422, "MISSING_INPUT", "关联草稿需要已登记的测点");
                    }
                    return Map.of("status", "draft", "binding", draft);
                })));
    }

    @Bean
    ServletRegistrationBean<HttpServletStatelessServerTransport> mcpDutyServlet() {
        return register("is3-duty-mcp", McpCatalog.DUTY, List.of(planTool()));
    }

    @Bean
    ServletRegistrationBean<HttpServletStatelessServerTransport> mcpProfessionalServlet() {
        return register("pro-algo-graph-mcp", McpCatalog.PRO, List.of(
            tool("listServices", "列出当前平台已登记的专业服务", emptySchema(), (identity, args) -> {
                guard.requireAllowed(identity, "listServices");
                return runs.listServices(identity.projectId());
            }),
            planTool()));
    }

    private List<SyncToolSpecification> baseTools() {
        ObjectNode objectScope = emptySchema();
        objectScope.putObject("properties").putObject("parentId").put("type", "string").put("minLength", 1);
        return List.of(
            tool("listObjects", "查看会话授权范围内的对象", objectScope, (identity, args) -> {
                if (!identity.roles().contains("config_assistant")) {
                    guard.requireAllowed(identity, "listObjects");
                }
                return registry.listObjects(identity, typed(args, ParentScope.class).parentId());
            }),
            tool("dryRunBlueprint", "核对蓝图及其依赖，只写入预检结果",
                catalog.schemaForPost("/blueprints/dry-run"), (identity, args) -> {
                    guard.requireAllowed(identity, "dryRunBlueprint");
                    return blueprints.dryRun(identity, typed(args, TwinBlueprint.class));
                }));
    }

    private SyncToolSpecification planTool() {
        return tool("searchPlans", "按事件和对象查找预案并记录依据",
            catalog.schemaForPost("/plans/search"), (identity, args) -> {
                guard.requireAllowed(identity, "searchPlans");
                return plans.search(identity, typed(args, PlanQuery.class), null);
            });
    }

    private ServletRegistrationBean<HttpServletStatelessServerTransport> register(String name, String path,
                                                                                 List<SyncToolSpecification> tools) {
        var transport = HttpServletStatelessServerTransport.builder()
            .jsonMapper(protocolJson)
            .messageEndpoint(path)
            .maxRequestSize(1024 * 1024)
            .contextExtractor(request -> {
                Object session = request.getAttribute(SESSION);
                return session == null ? McpTransportContext.EMPTY : McpTransportContext.create(Map.of(SESSION, session));
            }).build();
        McpServer.sync(transport).jsonMapper(protocolJson).serverInfo(name, "0.2.0")
            .capabilities(ServerCapabilities.builder().tools(false).build())
            .requestTimeout(Duration.ofSeconds(20)).tools(tools).build();
        var servlet = new ServletRegistrationBean<>(transport, path);
        servlet.setName(name);
        servlet.setLoadOnStartup(1);
        return servlet;
    }

    private SyncToolSpecification tool(String name, String description, ObjectNode schema, ToolAction action) {
        return SyncToolSpecification.builder()
            .tool(Tool.builder().name(name).description(description)
                .inputSchema(protocolJson, schema.toString()).build())
            .callHandler((context, request) -> {
                try {
                    if (!(context.get(SESSION) instanceof SessionIdentity identity)) {
                        throw new PlatformException(401, "UNAUTHENTICATED", "需要有效会话");
                    }
                    Map<String, Object> arguments = request.arguments() == null ? Map.of() : request.arguments();
                    Object value = action.execute(identity, arguments);
                    Object body = value instanceof List<?> list ? Map.of("items", list) : value;
                    return result(json.valueToTree(body), false);
                } catch (PlatformException error) {
                    return result(toolError(error), true);
                } catch (IllegalArgumentException malformed) {
                    return result(toolError(new PlatformException(422, "INVALID_REQUEST", "MCP 工具输入无效")), true);
                }
            }).build();
    }

    private <T> T typed(Map<String, Object> input, Class<T> type) {
        T result = json.convertValue(input, type);
        var invalid = validator.validate(result);
        if (!invalid.isEmpty()) {
            throw new PlatformException(422, "INVALID_REQUEST", "MCP 工具输入未通过契约校验",
                invalid.stream().map(item -> item.getPropertyPath().toString()).distinct().sorted().toList());
        }
        return result;
    }

    private ObjectNode emptySchema() {
        return json.createObjectNode().put("type", "object").put("additionalProperties", false);
    }

    private ObjectNode toolError(PlatformException failure) {
        return json.createObjectNode().put("code", failure.code()).put("message", failure.getMessage())
            .put("status", failure.status().value())
            .set("fields", json.valueToTree(failure.fields()));
    }

    private static CallToolResult result(ObjectNode body, boolean failed) {
        return CallToolResult.builder().structuredContent(body).addTextContent(body.toString()).isError(failed).build();
    }

    @FunctionalInterface
    private interface ToolAction {
        Object execute(SessionIdentity identity, Map<String, Object> arguments);
    }

    private record ParentScope(@jakarta.validation.constraints.Size(min = 1) String parentId) {}
}
