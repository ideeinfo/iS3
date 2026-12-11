package com.tongji.is3.poc.auth;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
class ServiceAccessTokens {
    private static final String BEARER_PREFIX = "Bearer is3_svc_";
    private static final Pattern TOKEN = Pattern.compile("is3_svc_[A-Za-z0-9_-]{43}");
    private static final TypeReference<List<String>> STRINGS = new TypeReference<>() {};
    private static final Map<String, String> ROLES = Map.of(
        "iot_ingest_bot", "adapter", "ai_assistant", "config_assistant", "project_admin", "project_admin",
        "iot_engineer", "iot_engineer", "viewer", "viewer");
    private final SecureRandom random = new SecureRandom();
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final AuditEventStore audit;

    ServiceAccessTokens(JdbcTemplate jdbc, ObjectMapper json, AuditEventStore audit) {
        this.jdbc = jdbc;
        this.json = json;
        this.audit = audit;
    }

    List<Token> list() {
        return jdbc.query("""
            SELECT token_id,name,account_id,role_name,token_prefix,project_scope_json,
                   expires_at,revoked_at,last_used_at,created_at
            FROM service_access_token ORDER BY created_at DESC, token_id
            """, (rs, row) -> new Token(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
            rs.getString(5), readScope(rs.getString(6)), rs.getObject(7, OffsetDateTime.class),
            rs.getObject(8, OffsetDateTime.class), rs.getObject(9, OffsetDateTime.class),
            rs.getObject(10, OffsetDateTime.class)));
    }

    @Transactional
    public Issued issue(SessionIdentity actor, Issue input) {
        String name = AccessDirectory.required(input.name(), 160, "name");
        String account = AccessDirectory.required(input.accountId(), 100, "accountId");
        String role = input.roleName() == null ? null : ROLES.get(input.roleName());
        if (role == null) throw AccessDirectory.invalid("roleName");
        if (input.projectScope() == null || input.projectScope().isEmpty()
            || input.projectScope().stream().anyMatch(id -> id == null || id.isBlank())) {
            throw AccessDirectory.invalid("projectScope");
        }
        Integer days = input.expiresInDays();
        if (days != null && days < 1) throw AccessDirectory.invalid("expiresInDays");
        boolean active = jdbc.query("""
            SELECT status FROM user_account WHERE account_id=? FOR UPDATE
            """, (rs, row) -> "active".equals(rs.getString(1)), account).stream().findFirst().orElse(false);
        List<String> scope = input.projectScope().stream().distinct().toList();
        if (!active || !grantedProjects(account, role).containsAll(scope)) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "服务令牌的工程和岗位必须在账号授权范围内");
        }
        byte[] entropy = new byte[32];
        random.nextBytes(entropy);
        String plain = "is3_svc_" + Base64.getUrlEncoder().withoutPadding().encodeToString(entropy);
        String id = "SVC-" + UUID.randomUUID();
        String prefix = plain.substring(0, 12);
        jdbc.update("""
            INSERT INTO service_access_token(token_id,name,account_id,role_name,token_prefix,token_sha256,
                project_scope_json,expires_at,created_by)
            VALUES (?,?,?,?,?,?,CAST(? AS jsonb),now()+make_interval(days=>?),?)
            """, id, name, account, input.roleName(), prefix, hash(plain), json.valueToTree(scope).toString(),
            days, actor.principal());
        audit.append(actor.projectId(), id, actor.principal(), "issueServiceAccessToken", json.createObjectNode());
        return new Issued(id, prefix, plain);
    }

    @Transactional
    public void revoke(SessionIdentity actor, String id) {
        int changed = jdbc.update("""
            UPDATE service_access_token SET revoked_at=now(),revoked_by=? WHERE token_id=? AND revoked_at IS NULL
            """, actor.principal(), id);
        if (changed != 0) {
            audit.append(actor.projectId(), id, actor.principal(), "revokeServiceAccessToken", json.createObjectNode());
        } else if (!Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM service_access_token WHERE token_id=?)", Boolean.class, id))) {
            throw new PlatformException(404, "TOKEN_NOT_FOUND", "服务令牌不存在");
        }
    }

    static boolean accepts(String header) {
        return header != null && header.startsWith(BEARER_PREFIX);
    }

    @Transactional
    public SessionIdentity authenticate(String header, String requestedProject) {
        String token = header.substring("Bearer ".length());
        if (!TOKEN.matcher(token).matches()) throw SessionTokens.invalidSession();
        String hash = hash(token);
        var access = jdbc.query("""
            SELECT t.token_id,t.account_id,t.role_name,t.project_scope_json
            FROM service_access_token t JOIN user_account a USING(account_id)
            WHERE t.token_sha256=? AND t.revoked_at IS NULL AND (t.expires_at IS NULL OR t.expires_at>now())
                AND a.status='active'
            """, (rs, row) -> new Grant(rs.getString(1), rs.getString(2), ROLES.get(rs.getString(3)),
            readScope(rs.getString(4))), hash).stream().findFirst().orElseThrow(SessionTokens::invalidSession);
        List<String> granted = grantedProjects(access.account(), access.role()).stream()
            .filter(access.scope()::contains).toList();
        if (granted.isEmpty()) throw SessionTokens.invalidSession();
        String project = requestedProject == null ? granted.getFirst() : requestedProject;
        if (!granted.contains(project)) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "此工程不在服务令牌的授权范围内");
        }
        if (jdbc.update("""
            UPDATE service_access_token SET last_used_at=now() WHERE token_id=? AND revoked_at IS NULL
                AND (expires_at IS NULL OR expires_at>now())
            """, access.id()) != 1) throw SessionTokens.invalidSession();
        return new SessionIdentity(project, access.account(), Set.of(access.role()), Set.of(), true,
            Set.copyOf(granted), null, false, true);
    }

    private List<String> grantedProjects(String account, String role) {
        return jdbc.queryForList("""
            SELECT g.project_id FROM user_account_project g JOIN user_account a USING(account_id)
            JOIN project p USING(project_id)
            WHERE g.account_id=? AND a.status='active' AND p.status='active'
                AND jsonb_exists(a.allowed_roles_json::jsonb, ?)
                AND (g.project_roles_json IS NULL OR jsonb_exists(g.project_roles_json, ?))
            ORDER BY p.entry_order,g.project_id
            """, String.class, account, role, role);
    }

    private List<String> readScope(String scope) {
        try {
            return json.readValue(scope, STRINGS);
        } catch (JsonProcessingException malformed) {
            throw new IllegalStateException("服务令牌工程范围数据格式无效", malformed);
        }
    }

    private static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 不可用", unavailable);
        }
    }

    record Issue(String name, String accountId, String roleName, List<String> projectScope, Integer expiresInDays) {}
    record Issued(String tokenId, String tokenPrefix, String plainToken) {}
    record Token(String tokenId, String name, String accountId, String roleName, String tokenPrefix,
                 List<String> projectScope, OffsetDateTime expiresAt, OffsetDateTime revokedAt,
                 OffsetDateTime lastUsedAt, OffsetDateTime createdAt) {}
    private record Grant(String id, String account, String role, List<String> scope) {}
}
