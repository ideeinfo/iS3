package com.tongji.is3.poc.auth;

import com.tongji.is3.poc.common.PlatformException;
import jakarta.servlet.http.HttpServletRequest;

import java.util.Set;

public record SessionIdentity(
    String projectId,
    String principal,
    Set<String> roles,
    Set<String> objectIds,
    boolean allObjects,
    Set<String> projectIds,
    GatewayScope gateway,
    boolean platformAdmin,
    boolean serviceToken
) {
    static final Set<String> HUMAN_ROLES = Set.of("project_admin", "iot_engineer", "operator", "authorizer", "viewer");
    static final Set<String> PLATFORM_ROLES = Set.of(
        "project_admin", "iot_engineer", "operator", "authorizer", "viewer", "adapter", "worker", "config_assistant");
    static final String REQUEST_ATTRIBUTE = SessionIdentity.class.getName();

    public SessionIdentity {
        if (projectId == null || projectId.isBlank() || principal == null || principal.isBlank()) {
            throw new IllegalArgumentException("Project and principal are required");
        }
        roles = Set.copyOf(roles);
        if (roles.isEmpty() || !PLATFORM_ROLES.containsAll(roles)) {
            throw new IllegalArgumentException("A session must contain known platform roles");
        }
        if ((!HUMAN_ROLES.containsAll(roles) && roles.size() != 1)
            || (roles.contains("operator") && roles.contains("authorizer"))) {
            throw new IllegalArgumentException("System principals and independent signers require separate identities");
        }
        if (gateway != null && !roles.equals(Set.of("adapter"))) {
            throw new IllegalArgumentException("Gateway scope requires an adapter principal");
        }
        objectIds = Set.copyOf(objectIds);
        if (objectIds.stream().anyMatch(String::isBlank)) {
            throw new IllegalArgumentException("Object IDs cannot be blank");
        }
        projectIds = Set.copyOf(projectIds);
        if (!projectIds.contains(projectId) || projectIds.stream().anyMatch(String::isBlank)) {
            throw new IllegalArgumentException("The current project must belong to the session scope");
        }
    }

    public SessionIdentity(String projectId, String principal, Set<String> roles, Set<String> objectIds,
                           boolean allObjects, Set<String> projectIds, GatewayScope gateway) {
        this(projectId, principal, roles, objectIds, allObjects, projectIds, gateway, false, false);
    }

    public SessionIdentity(String projectId, String principal, Set<String> roles, Set<String> objectIds,
                           boolean allObjects, Set<String> projectIds) {
        this(projectId, principal, roles, objectIds, allObjects, projectIds, null);
    }

    public record GatewayScope(String siteId, String gatewayId) {
        public GatewayScope {
            if (siteId == null || siteId.isBlank() || gatewayId == null || gatewayId.isBlank()) {
                throw new IllegalArgumentException("A gateway scope requires a site and gateway");
            }
        }
    }

    public SessionIdentity(String projectId, String principal, Set<String> roles, Set<String> objectIds,
                           boolean allObjects) {
        this(projectId, principal, roles, objectIds, allObjects, projectId == null ? Set.of() : Set.of(projectId));
    }

    public SessionIdentity(String projectId, String principal, Set<String> roles) {
        this(projectId, principal, roles, Set.of(), false);
    }

    public PrincipalType principalType() {
        if (roles.contains("config_assistant")) return PrincipalType.AGENT;
        if (serviceToken || roles.contains("adapter") || roles.contains("worker")) return PrincipalType.SERVICE;
        return PrincipalType.HUMAN;
    }

    public enum PrincipalType { HUMAN, SERVICE, AGENT }

    public static SessionIdentity require(HttpServletRequest request) {
        if (request.getAttribute(REQUEST_ATTRIBUTE) instanceof SessionIdentity identity) {
            return identity;
        }
        throw new PlatformException(401, "UNAUTHENTICATED", "A valid session is required");
    }

    public void requireProject(String resourceProjectId) {
        if (!projectId.equals(resourceProjectId)) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "The resource is outside the session's project");
        }
    }

    public void requireObject(String resourceProjectId, String objectId) {
        requireProject(resourceProjectId);
        if (objectId == null || objectId.isBlank() || !(allObjects || objectIds.contains(objectId))) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "The object is outside the session's scope");
        }
    }
}
