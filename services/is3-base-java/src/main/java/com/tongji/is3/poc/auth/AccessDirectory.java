package com.tongji.is3.poc.auth;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
class AccessDirectory {
    private static final TypeReference<List<String>> STRINGS = new TypeReference<>() {};
    private static final String ADMIN_LOCK = "is3:access-directory";
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final AuditEventStore audit;

    AccessDirectory(JdbcTemplate jdbc, ObjectMapper json, AuditEventStore audit) {
        this.jdbc = jdbc;
        this.json = json;
        this.audit = audit;
    }

    List<Organization> organizations() {
        return jdbc.query("""
            SELECT o.*, (SELECT count(*) FROM user_account a WHERE a.org_id=o.org_id) AS member_count
            FROM organization_unit o ORDER BY sort_order, org_id
            """, (rs, row) -> new Organization(rs.getString("org_id"), rs.getString("parent_org_id"),
            rs.getString("name"), rs.getString("code"), rs.getInt("sort_order"), rs.getLong("member_count")));
    }

    @Transactional
    public Organization createOrganization(OrganizationInput input) {
        lockDirectory();
        String id = "ORG-" + UUID.randomUUID();
        String parent = optionalId(input.parentOrgId());
        String name = required(input.name(), 160, "name");
        String code = optional(input.code(), 80, "code");
        int order = input.sortOrder() == null ? 0 : input.sortOrder();
        requireOrganization(parent);
        try {
            jdbc.update("""
                INSERT INTO organization_unit(org_id,parent_org_id,name,code,sort_order) VALUES (?,?,?,?,?)
                """, id, parent, name, code, order);
        } catch (DuplicateKeyException duplicate) {
            throw new PlatformException(409, "ORG_CONFLICT", "同级组织名称或组织代码已存在");
        }
        return new Organization(id, parent, name, code, order, 0);
    }

    @Transactional
    public Organization updateOrganization(String id, JsonNode input) {
        lockDirectory();
        Organization existing = organizations().stream().filter(org -> org.orgId().equals(id)).findFirst()
            .orElseThrow(AccessDirectory::missingOrganization);
        String parent = input.has("parentOrgId") ? optionalId(input.get("parentOrgId")) : existing.parentOrgId();
        requireOrganization(parent);
        if (parent != null && Boolean.TRUE.equals(jdbc.queryForObject("""
            WITH RECURSIVE ancestors(org_id,parent_org_id) AS (
                SELECT org_id,parent_org_id FROM organization_unit WHERE org_id=?
                UNION
                SELECT o.org_id,o.parent_org_id FROM organization_unit o JOIN ancestors a ON o.org_id=a.parent_org_id
            ) SELECT EXISTS (SELECT 1 FROM ancestors WHERE org_id=?)
            """, Boolean.class, parent, id))) {
            throw new PlatformException(400, "CYCLE_DETECTED", "上级组织不能是自身或其下属组织");
        }
        String name = required(input.path("name").textValue(), 160, "name");
        if (input.hasNonNull("sortOrder") && !input.get("sortOrder").canConvertToInt()) {
            throw invalid("sortOrder");
        }
        int order = input.path("sortOrder").asInt(existing.sortOrder());
        try {
            jdbc.update("""
                UPDATE organization_unit SET parent_org_id=?,name=?,sort_order=?,updated_at=now() WHERE org_id=?
                """, parent, name, order, id);
        } catch (DuplicateKeyException duplicate) {
            throw new PlatformException(409, "ORG_CONFLICT", "同级组织名称已存在");
        }
        return new Organization(id, parent, name, existing.code(), order, existing.memberCount());
    }

    @Transactional
    public void deleteOrganization(String id) {
        lockDirectory();
        requireOrganization(id);
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM organization_unit WHERE parent_org_id=?)
                OR EXISTS (SELECT 1 FROM user_account WHERE org_id=?)
            """, Boolean.class, id, id))) {
            throw new PlatformException(409, "ORG_NOT_EMPTY", "此组织仍有下属组织或成员");
        }
        jdbc.update("DELETE FROM organization_unit WHERE org_id=?", id);
    }

    List<User> users(String org, String status, String query) {
        if (status != null) requireStatus(status);
        return jdbc.query("""
            WITH RECURSIVE departments(org_id) AS (
                SELECT org_id FROM organization_unit WHERE org_id=?
                UNION
                SELECT o.org_id FROM organization_unit o JOIN departments d ON o.parent_org_id=d.org_id
            )
            SELECT a.account_id,a.username,a.display_name,a.email,a.org_id,
                   COALESCE(o.name,a.org_unit) AS org_name,a.principal_type,a.status,a.is_platform_admin,
                   a.default_role,a.allowed_roles_json,a.last_login_at,
                   (SELECT count(*) FROM user_account_project g WHERE g.account_id=a.account_id) AS project_count
            FROM user_account a LEFT JOIN organization_unit o USING (org_id)
            WHERE (?::text IS NULL OR a.org_id IN (SELECT org_id FROM departments))
              AND (?::text IS NULL OR a.status=?)
              AND position(lower(?) in lower(concat_ws(' ', a.username,a.display_name,a.email))) > 0
            ORDER BY a.username,a.account_id
            """, (rs, row) -> new User(rs.getString("account_id"), rs.getString("username"),
            rs.getString("display_name"), rs.getString("email"), rs.getString("org_id"), rs.getString("org_name"),
            rs.getString("principal_type"), rs.getString("status"), rs.getBoolean("is_platform_admin"),
            rs.getString("default_role"), readRoles(rs.getString("allowed_roles_json")),
            rs.getLong("project_count"), rs.getObject("last_login_at", OffsetDateTime.class)),
            org, org, status, status, query == null ? "" : query.strip());
    }

    @Transactional
    public User createUser(SessionIdentity actor, CreateUser input) {
        String username = required(input.username(), 254, "username");
        String displayName = required(input.displayName(), 160, "displayName");
        String principalType = required(input.principalType(), 16, "principalType");
        List<String> roles = validateRoles(principalType, input.defaultRole(), input.allowedRoles());
        String password = "human".equals(principalType) ? PasswordHash.encodeManaged(input.initialPassword()) : null;
        String account = "USR-" + UUID.randomUUID();
        String email = optional(input.email(), 254, "email");
        String org = optional(input.orgId(), 100, "orgId");
        lockDirectory();
        String orgName = organizationName(org);
        try {
            jdbc.update("""
                INSERT INTO user_account(account_id,username,display_name,org_unit,password_hash,default_role,
                    allowed_roles_json,status,principal_type,org_id,email)
                VALUES (?,?,?,?,?,?,?,'active',?,?,?)
                """, account, username, displayName, orgName, password, input.defaultRole(), encodeRoles(roles),
                principalType, org, email);
        } catch (DuplicateKeyException duplicate) {
            throw new PlatformException(409, "USERNAME_CONFLICT", "登录名已存在");
        }
        List<String> projects = input.projectIds() == null ? List.of() : input.projectIds().stream().distinct().toList();
        for (String project : projects) {
            if (project == null || jdbc.update("""
                INSERT INTO user_account_project(account_id,project_id,updated_by)
                SELECT ?,project_id,? FROM project WHERE project_id=?
                """, account, actor.principal(), project) != 1) {
                throw new PlatformException(404, "PROJECT_NOT_FOUND", "分配的工程不存在");
            }
        }
        record(actor, account, "createAccessUser");
        return new User(account, username, displayName, email, org, orgName, principalType, "active",
            false, input.defaultRole(), roles, projects.size(), null);
    }

    @Transactional
    public void updateUser(SessionIdentity actor, String account, JsonNode input) {
        lockDirectory();
        UserState old = lockUser(account);
        String defaultRole = input.path("defaultRole").textValue();
        List<String> roles = input.path("allowedRoles").isArray()
            ? json.convertValue(input.get("allowedRoles"), STRINGS) : null;
        roles = validateRoles(old.principalType(), defaultRole, roles);
        boolean admin = old.platformAdmin();
        if (input.hasNonNull("isPlatformAdmin")) {
            if (!input.get("isPlatformAdmin").isBoolean()) throw invalid("isPlatformAdmin");
            admin = input.get("isPlatformAdmin").booleanValue();
            if (admin && !"human".equals(old.principalType())) throw invalid("isPlatformAdmin");
        }
        if (old.platformAdmin() && !admin && "active".equals(old.status())) requireAnotherAdmin(account);
        String org = input.has("orgId") ? optionalId(input.get("orgId")) : old.orgId();
        String email = input.has("email") ? optional(input.get("email").textValue(), 254, "email") : old.email();
        String orgName = input.has("orgId") ? organizationName(org) : old.orgUnit();
        jdbc.update("""
            UPDATE user_account SET display_name=?,email=?,org_id=?,org_unit=?,default_role=?,allowed_roles_json=?,
                is_platform_admin=?,updated_at=now() WHERE account_id=?
            """, required(input.path("displayName").textValue(), 160, "displayName"), email, org, orgName,
            defaultRole, encodeRoles(roles), admin, account);
        record(actor, account, "updateAccessUser");
    }

    @Transactional
    public void updateStatus(SessionIdentity actor, String account, String status) {
        requireStatus(status);
        lockDirectory();
        UserState old = lockUser(account);
        if ("disabled".equals(status)) {
            if (actor.principal().equals(account)) {
                throw new PlatformException(400, "SELF_DISABLE", "不能停用当前登录账号");
            }
            if (old.platformAdmin() && "active".equals(old.status())) requireAnotherAdmin(account);
            revokeSessions(account);
            jdbc.update("""
                UPDATE service_access_token SET revoked_at=now(),revoked_by=? WHERE account_id=? AND revoked_at IS NULL
                """, actor.principal(), account);
        }
        jdbc.update("UPDATE user_account SET status=?,updated_at=now() WHERE account_id=?", status, account);
        record(actor, account, "setAccessUserStatus");
    }

    @Transactional
    public void resetPassword(SessionIdentity actor, String account, String password) {
        UserState user = lockUser(account);
        requireHuman(user);
        persistPassword(account, PasswordHash.encodeManaged(password));
        record(actor, account, "resetAccessUserPassword");
    }

    @Transactional
    public void changePassword(SessionIdentity actor, String current, String password) {
        if (actor.principalType() != SessionIdentity.PrincipalType.HUMAN) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "只有人类账号可以修改个人密码");
        }
        UserState user = lockUser(actor.principal());
        requireHuman(user);
        if (!"active".equals(user.status()) || current == null || current.length() > 1024
            || user.passwordHash() == null || !PasswordHash.matches(current, user.passwordHash())) {
            throw new PlatformException(400, "INVALID_CURRENT_PASSWORD", "当前密码错误");
        }
        persistPassword(actor.principal(), PasswordHash.encodeManaged(password));
        record(actor, actor.principal(), "changeOwnPassword");
    }

    @Transactional
    public void updateProjectRoles(SessionIdentity actor, String project, String account, JsonNode input) {
        if (project == null || project.isBlank()) throw invalid("X-Project-Id");
        if (!actor.platformAdmin() && (!actor.projectId().equals(project) || !actor.roles().contains("project_admin"))) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "当前会话无此工程岗位授权权限");
        }
        if (!input.has("projectRoles")) throw invalid("projectRoles");
        UserState user = lockUser(account);
        var value = input.get("projectRoles");
        if (!value.isNull() && !value.isArray()) throw invalid("projectRoles");
        List<String> roles = value.isNull() ? null : json.convertValue(value, STRINGS);
        if (roles != null) {
            validateSeparation(roles);
            if (roles.isEmpty() || !user.roles().containsAll(roles)) throw invalid("projectRoles");
        }
        if (jdbc.update("""
            UPDATE user_account_project SET project_roles_json=CAST(? AS jsonb),updated_at=now(),updated_by=?
            WHERE account_id=? AND project_id=?
            """, roles == null ? null : encodeRoles(roles.stream().distinct().toList()), actor.principal(), account, project) != 1) {
            throw new PlatformException(404, "MEMBER_NOT_FOUND", "账号未加入此工程");
        }
        audit.append(project, account, actor.principal(), "updateProjectMemberRoles",
            json.createObjectNode().set("projectRoles", roles == null ? json.nullNode() : json.valueToTree(roles)));
    }

    private void requireAnotherAdmin(String account) {
        if (!Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM user_account WHERE is_platform_admin AND status='active'
                AND principal_type='human' AND account_id<>?)
            """, Boolean.class, account))) {
            throw new PlatformException(400, "LAST_PLATFORM_ADMIN", "必须保留至少一个启用的平台管理员");
        }
    }

    private void persistPassword(String account, String hash) {
        jdbc.update("UPDATE user_account SET password_hash=?,updated_at=now() WHERE account_id=?", hash, account);
        revokeSessions(account);
    }

    private void revokeSessions(String account) {
        jdbc.update("DELETE FROM auth_session WHERE account_id=?", account);
    }

    private void record(SessionIdentity actor, String businessRef, String action) {
        audit.append(actor.projectId(), businessRef, actor.principal(), action, json.createObjectNode());
    }

    private UserState lockUser(String account) {
        return jdbc.query("""
            SELECT principal_type,status,is_platform_admin,allowed_roles_json,password_hash,org_unit,org_id,email
            FROM user_account WHERE account_id=? FOR UPDATE
            """, (rs, row) -> new UserState(rs.getString(1), rs.getString(2), rs.getBoolean(3),
            readRoles(rs.getString(4)), rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8)), account)
            .stream().findFirst().orElseThrow(() -> new PlatformException(404, "ACCOUNT_NOT_FOUND", "账号不存在"));
    }

    private void lockDirectory() {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rows -> null, ADMIN_LOCK);
    }

    private String organizationName(String org) {
        if (org == null) return "";
        return jdbc.query("SELECT name FROM organization_unit WHERE org_id=?", (rs, row) -> rs.getString(1), org)
            .stream().findFirst().orElseThrow(AccessDirectory::missingOrganization);
    }

    private void requireOrganization(String org) {
        organizationName(org);
    }

    private List<String> readRoles(String value) {
        try {
            return json.readValue(value, STRINGS);
        } catch (JsonProcessingException malformed) {
            throw new IllegalStateException("账号岗位数据格式无效", malformed);
        }
    }

    private String encodeRoles(List<String> roles) {
        return json.valueToTree(roles).toString();
    }

    static List<String> validateRoles(String type, String defaultRole, List<String> roles) {
        if (roles == null || roles.isEmpty() || roles.stream().anyMatch(role -> role == null || role.isBlank())) {
            throw invalid("allowedRoles");
        }
        validateSeparation(roles);
        var allowed = switch (type) {
            case "human" -> SessionIdentity.HUMAN_ROLES;
            case "service" -> Set.of("adapter", "worker");
            case "agent" -> Set.of("config_assistant");
            default -> throw invalid("principalType");
        };
        List<String> unique = roles.stream().distinct().toList();
        if (!unique.contains(defaultRole) || !allowed.containsAll(unique)
            || (!"human".equals(type) && unique.size() != 1)) throw invalid("allowedRoles");
        return unique;
    }

    static void validateSeparation(List<String> roles) {
        if (roles.contains("operator") && roles.contains("authorizer")) {
            throw new PlatformException(400, "SOD_VIOLATION", "业务运行员与独立签发人不能由同一账号兼任");
        }
    }

    private static void requireHuman(UserState user) {
        if (!"human".equals(user.principalType())) throw invalid("principalType");
    }

    private static void requireStatus(String status) {
        if (!"active".equals(status) && !"disabled".equals(status)) throw invalid("status");
    }

    static String required(String value, int max, String field) {
        String normalized = optional(value, max, field);
        if (normalized == null) throw invalid(field);
        return normalized;
    }

    static String optional(String value, int max, String field) {
        if (value == null || value.isBlank()) return null;
        String normalized = value.strip();
        if (normalized.length() > max || normalized.codePoints().anyMatch(Character::isISOControl)) throw invalid(field);
        return normalized;
    }

    private static String optionalId(JsonNode value) {
        if (value == null || value.isNull()) return null;
        if (!value.isTextual()) throw invalid("orgId");
        return optional(value.textValue(), 100, "orgId");
    }

    static PlatformException invalid(String field) {
        return new PlatformException(400, "INVALID_REQUEST", "请检查输入字段", List.of(field));
    }

    private static PlatformException missingOrganization() {
        return new PlatformException(404, "ORG_NOT_FOUND", "组织不存在");
    }

    record OrganizationInput(JsonNode parentOrgId, String name, String code, Integer sortOrder) {}
    record Organization(String orgId, String parentOrgId, String name, String code, int sortOrder, long memberCount) {}
    record CreateUser(String username, String displayName, String email, String orgId, String principalType,
                      String defaultRole, List<String> allowedRoles, String initialPassword, List<String> projectIds) {}
    record User(String accountId, String username, String displayName, String email, String orgId, String orgName,
                String principalType, String status, boolean isPlatformAdmin, String defaultRole,
                List<String> allowedRoles, long projectCount, OffsetDateTime lastLoginAt) {}
    private record UserState(String principalType, String status, boolean platformAdmin, List<String> roles,
                             String passwordHash, String orgUnit, String orgId, String email) {}
}
