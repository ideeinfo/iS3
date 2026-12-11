package com.tongji.is3.poc.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.common.PlatformException;
import org.casbin.jcasbin.main.SyncedEnforcer;
import org.casbin.jcasbin.model.Model;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Component
public final class CasbinRoleGuard {
    static final String API_PREFIX = "/poc/v1";
    private static final Set<String> READ_METHODS = Set.of("GET", "HEAD");
    private static final String MODEL = """
        [request_definition]
        r = role, operation
        [policy_definition]
        p = role, operation
        [policy_effect]
        e = some(where (p.eft == allow))
        [matchers]
        m = r.role == p.role && r.operation == p.operation
        """;

    private final SyncedEnforcer casbin = new SyncedEnforcer(Model.newModelFromString(MODEL));
    private final Map<String, Route> routes;

    public CasbinRoleGuard(ObjectMapper json, @Value("${openapi.iS3.base-path:/poc/v1}") String springBasePath)
        throws IOException {
        try (var stream = new ClassPathResource("platform.openapi.json").getInputStream()) {
            JsonNode contract = json.readTree(stream);
            if (!API_PREFIX.equals(contract.at("/servers/0/url").asText()) || !API_PREFIX.equals(springBasePath)) {
                throw new IllegalStateException("The platform API base path must match " + API_PREFIX);
            }
            routes = loadPolicy(contract.path("paths"));
        }
    }

    private Map<String, Route> loadPolicy(JsonNode paths) {
        Map<String, Route> loadedRoutes = new HashMap<>();
        paths.fields().forEachRemaining(path -> path.getValue().fields().forEachRemaining(operation -> {
            JsonNode node = operation.getValue();
            if (!node.has("operationId")) {
                return;
            }
            String id = node.path("operationId").asText();
            JsonNode roles = node.path("x-roles");
            if (id.isBlank() || !roles.isArray() || roles.isEmpty()) {
                throw new IllegalStateException("Operation is missing an ID or roles: " + path.getKey());
            }
            Route route = new Route(operation.getKey().toUpperCase(Locale.ROOT), API_PREFIX + path.getKey(),
                node.path("x-lan-only").asBoolean(), node.path("x-platform-admin").asText(),
                node.path("x-browser-only").asBoolean());
            if (loadedRoutes.putIfAbsent(id, route) != null) {
                throw new IllegalStateException("Duplicate operation: " + id);
            }
            for (JsonNode role : roles) {
                if (!role.isTextual() || !SessionIdentity.PLATFORM_ROLES.contains(role.asText())) {
                    throw new IllegalStateException("Unknown platform role on " + id);
                }
                casbin.addPolicy(role.asText(), id);
            }
        }));
        if (loadedRoutes.isEmpty()) {
            throw new IllegalStateException("The platform authorization contract is empty");
        }
        return Map.copyOf(loadedRoutes);
    }

    public void requireAllowed(SessionIdentity identity, String operationId) {
        Route route = routes.get(operationId);
        if (route == null) {
            throw forbidden();
        }
        if (identity.serviceToken() && (route.browserOnly() || !route.platformAdmin().isEmpty()
            || "createProject".equals(operationId) || "grantProjectMember".equals(operationId)
            || "revokeProjectMember".equals(operationId) || "recordReceipt".equals(operationId))) {
            throw forbidden();
        }
        if ("required".equals(route.platformAdmin())) {
            if (!identity.platformAdmin()) throw forbidden();
            return;
        }
        if ("allowed".equals(route.platformAdmin()) && identity.platformAdmin()) return;
        if (identity.principalType() == SessionIdentity.PrincipalType.AGENT
            && !READ_METHODS.contains(route.method()) && !"dryRunBlueprint".equals(operationId)) {
            throw forbidden();
        }
        if (!hasAllowedRole(identity.roles(), operationId)) {
            throw forbidden();
        }
    }

    boolean hasAllowedRole(Set<String> roles, String operationId) {
        return roles.stream().anyMatch(role -> casbin.enforce(role, operationId));
    }

    void requireNetwork(String operationId, jakarta.servlet.http.HttpServletRequest request) {
        Route route = routes.get(operationId);
        if (route != null && route.lanOnly() && !InternalClientNetwork.isInternal(request)) {
            throw forbidden();
        }
    }

    void requireHttpAllowed(SessionIdentity identity, String operationId, String method, String path) {
        Route route = routes.get(operationId);
        if (route == null || !route.method().equals(method) || !route.path().equals(path)) {
            throw forbidden();
        }
        requireAllowed(identity, operationId);
    }

    private static PlatformException forbidden() {
        return new PlatformException(403, "FORBIDDEN_SCOPE", "The session cannot perform this operation");
    }

    private record Route(String method, String path, boolean lanOnly, String platformAdmin, boolean browserOnly) {}
}
