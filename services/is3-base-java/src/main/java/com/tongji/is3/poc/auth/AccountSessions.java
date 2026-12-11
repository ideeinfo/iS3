package com.tongji.is3.poc.auth;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.common.PlatformException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Service
public class AccountSessions implements ApplicationRunner {
    static final String CONTEXT_HEADER = "X-IS3-Session-Context";
    private static final Duration SESSION_TTL = Duration.ofHours(8);
    private static final Pattern SESSION_TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final String ACCOUNT_COLUMNS = """
        a.account_id, a.username, a.display_name, a.org_unit, a.password_hash,
        a.sso_subject, a.default_role, a.allowed_roles_json, a.is_test_account, a.is_platform_admin
        """;
    private static final TypeReference<List<String>> ROLE_LIST = new TypeReference<>() {};
    private final SecureRandom random = new SecureRandom();
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    private final String siteMode;
    private final String testPassword;
    private final String dummyPasswordHash;
    private final boolean showTestAccounts;
    private final MockSsoProofs mockSso;

    public AccountSessions(JdbcTemplate jdbc, ObjectMapper json, Clock clock,
                           @Value("${is3.site:fixed}") String siteMode,
                           @Value("${is3.mode:local}") String mode,
                           @Value("${server.address:}") String bindAddress,
                           @Value("${IS3_AUTH_SEED_PASSWORD:}") String testPassword,
                           @Value("${IS3_AUTH_ALLOW_SHORT_TEST_PASSWORD:false}") boolean allowShortTestPassword,
                           @Value("${IS3_AUTH_SHOW_TEST_ACCOUNTS:false}") boolean showTestAccounts,
                           @Value("${IS3_AUTH_MOCK_SSO_PROOF:}") String mockSsoKey,
                           @Value("${IS3_AUTH_MOCK_SSO_USERNAME:}") String mockSsoUsername) {
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
        if (!Set.of("fixed", "vehicle").contains(siteMode)) {
            throw new IllegalArgumentException("IS3_SITE must be fixed or vehicle");
        }
        this.siteMode = siteMode;
        boolean fixtureMode = Set.of("local", "test", "sandbox").contains(mode);
        this.testPassword = fixtureMode ? testPassword : "";
        boolean loopbackDemo = "local".equals(mode) && Set.of("127.0.0.1", "::1").contains(bindAddress);
        boolean fixedSandbox = allowShortTestPassword && "sandbox".equals(mode) && "fixed".equals(siteMode);
        int minimumPasswordLength = loopbackDemo || fixedSandbox ? 6 : 12;
        if (!this.testPassword.isEmpty()
            && (this.testPassword.length() < minimumPasswordLength || this.testPassword.length() > 1024)) {
            throw new IllegalArgumentException("试用账号口令长度须为 " + minimumPasswordLength + " 至 1024 个字符");
        }
        this.showTestAccounts = showTestAccounts && !this.testPassword.isEmpty();
        this.mockSso = new MockSsoProofs(fixtureMode ? mockSsoKey : "", fixtureMode ? mockSsoUsername : "");
        this.dummyPasswordHash = PasswordHash.encode(randomToken());
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        if (testPassword.isEmpty()) {
            return;
        }
        var accounts = jdbc.query("""
            SELECT account_id, password_hash FROM user_account WHERE principal_type='human' AND is_test_account AND status='active'
            """, (rs, row) -> new AccountPassword(rs.getString(1), rs.getString(2)));
        for (var account : accounts) {
            if (!PasswordHash.isManaged(account.hash())
                && (account.hash() == null || !PasswordHash.matches(testPassword, account.hash()))) {
                jdbc.update("UPDATE user_account SET password_hash=? WHERE account_id=?",
                    PasswordHash.encode(testPassword), account.id());
                jdbc.update("DELETE FROM auth_session WHERE account_id=?", account.id());
            }
        }
    }

    @Transactional
    public IssuedSession login(LoginRequest request, String browserToken) {
        if (request == null || request.mode() == null) {
            throw invalidRequest();
        }
        return switch (request.mode()) {
            case "password" -> passwordLogin(request, browserToken);
            case "sso" -> ssoLogin(request, browserToken);
            case "context" -> changeContext(request, browserToken);
            default -> throw invalidRequest();
        };
    }

    @Transactional(readOnly = true)
    public Optional<AuthSession> session(String browserToken) {
        return activeSession(browserToken, false).flatMap(active -> {
            var projects = projectsFor(active.account().id());
            var roles = effectiveRoles(active.account(), active.projectId());
            return projects.contains(active.projectId()) && roles.contains(active.role())
                ? Optional.of(sessionView(active.account(), active.role(), active.projectId(), projects, roles))
                : Optional.empty();
        });
    }

    @Transactional(readOnly = true)
    public SessionIdentity identity(String browserToken, boolean readOnly, String expectedContext) {
        AuthSession session = session(browserToken).orElseThrow(SessionTokens::invalidSession);
        String context = String.join(":", session.accountId(), session.projectId(), session.role());
        if (expectedContext != null && !context.equals(expectedContext)) {
            throw new PlatformException(409, "STALE_CONTEXT", "会话的工程或岗位已切换，请刷新后重试");
        }
        return new SessionIdentity(session.projectId(), session.accountId(), session.rolesFor(readOnly), Set.of(), true,
            Set.copyOf(session.projectIds()), null, session.isPlatformAdmin(), false);
    }

    public LoginHints hints() {
        List<TestAccountHint> accounts = !showTestAccounts ? List.of() : jdbc.query("""
            SELECT username, display_name, default_role FROM (
                SELECT DISTINCT ON (default_role) username, display_name, default_role
                FROM user_account
                WHERE principal_type='human' AND is_test_account AND password_hash IS NOT NULL AND status='active'
                ORDER BY default_role, jsonb_array_length(allowed_roles_json::jsonb) DESC, username
            ) representatives
            ORDER BY CASE default_role WHEN 'project_admin' THEN 0 WHEN 'iot_engineer' THEN 1
                WHEN 'operator' THEN 2 WHEN 'authorizer' THEN 3 ELSE 4 END
            """, (rs, row) -> new TestAccountHint(rs.getString(1), rs.getString(2), rs.getString(3)));
        return new LoginHints(accounts, mockSso.enabled());
    }

    @Transactional
    public void logout(String browserToken) {
        if (validToken(browserToken)) {
            jdbc.update("DELETE FROM auth_session WHERE token_hash=?", tokenHash(browserToken));
        }
    }

    private IssuedSession passwordLogin(LoginRequest request, String browserToken) {
        if (request.username() == null || request.username().isBlank() || request.username().length() > 254
            || request.password() == null || request.password().isEmpty() || request.password().length() > 1024
            || request.ssoProof() != null) {
            throw invalidRequest();
        }
        var account = findPasswordAccount(request.username().strip());
        String hash = account.filter(a -> !a.testAccount() || !testPassword.isEmpty())
            .map(Account::passwordHash).orElse(null);
        if (!PasswordHash.matches(request.password(), hash == null ? dummyPasswordHash : hash) || hash == null) {
            throw SessionTokens.invalidSession();
        }
        return credentialSession(account.orElseThrow(), request, browserToken);
    }

    private IssuedSession ssoLogin(LoginRequest request, String browserToken) {
        if (request.password() != null || request.username() != null) {
            throw invalidRequest();
        }
        Instant now = clock.instant();
        var proof = mockSso.verify(request.ssoProof(), now);
        Account account = findAccount(mockSso.username()).filter(Account::testAccount)
            .filter(a -> a.ssoSubject() != null).orElseThrow(SessionTokens::invalidSession);
        jdbc.update("DELETE FROM auth_mock_sso_use WHERE expires_at <= ?", utc(now));
        int inserted = jdbc.update("""
            INSERT INTO auth_mock_sso_use (proof_nonce, expires_at) VALUES (?, ?) ON CONFLICT DO NOTHING
            """, proof.nonce(), utc(proof.expiresAt()));
        if (inserted != 1) {
            throw SessionTokens.invalidSession();
        }
        return credentialSession(account, request, browserToken);
    }

    private IssuedSession credentialSession(Account account, LoginRequest request, String browserToken) {
        List<String> projects = projectsFor(account.id());
        if (projects.isEmpty()) {
            throw forbidden();
        }
        String project = request.projectId() == null ? projects.getFirst() : request.projectId();
        List<String> roles = effectiveRoles(account, project);
        String role = selectRole(request.role(), account.defaultRole(), roles);
        requireScope(projects, project, role, roles);
        jdbc.update("UPDATE user_account SET last_login_at=? WHERE account_id=?", utc(clock.instant()), account.id());
        Instant now = clock.instant();
        jdbc.update("DELETE FROM auth_session WHERE expires_at <= ?", utc(now));
        logout(browserToken);
        return createSession(account, project, role, projects, now.plus(SESSION_TTL));
    }

    private IssuedSession changeContext(LoginRequest request, String browserToken) {
        if (request.password() != null || request.username() != null || request.ssoProof() != null
            || (request.role() == null && request.projectId() == null)) {
            throw invalidRequest();
        }
        ActiveSession active = activeSession(browserToken, true).orElseThrow(SessionTokens::invalidSession);
        Account account = active.account();
        List<String> projects = projectsFor(account.id());
        String project = request.projectId() == null ? active.projectId() : request.projectId();
        List<String> roles = effectiveRoles(account, project);
        String role = selectRole(request.role(), active.role(), roles);
        requireScope(projects, project, role, roles);
        logout(browserToken);
        return createSession(account, project, role, projects, active.expiresAt());
    }

    private IssuedSession createSession(Account account, String project, String role, List<String> projects,
                                        Instant expiresAt) {
        String token = randomToken();
        jdbc.update("""
            INSERT INTO auth_session (token_hash, account_id, project_id, role_name, expires_at)
            VALUES (?, ?, ?, ?, ?)
            """, tokenHash(token), account.id(), project, role, utc(expiresAt));
        return new IssuedSession(sessionView(account, role, project, projects, effectiveRoles(account, project)), token,
            Duration.between(clock.instant(), expiresAt));
    }

    private AuthSession sessionView(Account account, String role, String project, List<String> projects,
                                    List<String> roles) {
        return new AuthSession(account.id(), account.username(), account.displayName(), account.orgUnit(), role,
            roles, project, projects, siteMode, false, false, account.platformAdmin());
    }

    private Optional<Account> findAccount(String username) {
        return jdbc.query("SELECT " + ACCOUNT_COLUMNS + """
            FROM user_account a WHERE a.username=? AND a.status='active' AND a.principal_type='human' FOR UPDATE OF a
            """, accountMapper(), username).stream().findFirst();
    }

    private Optional<Account> findPasswordAccount(String identifier) {
        // 原账号名优先，即使账号停用也不允许回退到其他账号的别名。
        return jdbc.query("SELECT " + ACCOUNT_COLUMNS + """
            FROM user_account a
            WHERE a.account_id=COALESCE(
                (SELECT account_id FROM user_account WHERE username=?),
                (
                    SELECT aliased.account_id FROM user_account aliased WHERE aliased.login_alias=?
                    AND NOT EXISTS (
                        SELECT 1 FROM user_account original
                        WHERE lower(original.username)=aliased.login_alias
                        AND original.account_id<>aliased.account_id
                    )
                )
            ) AND a.status='active' AND a.principal_type='human' FOR UPDATE OF a
            """, accountMapper(), identifier, identifier.toLowerCase(Locale.ROOT)).stream().findFirst();
    }

    private Optional<ActiveSession> activeSession(String token, boolean lock) {
        if (!validToken(token)) {
            return Optional.empty();
        }
        String sql = "SELECT " + ACCOUNT_COLUMNS + """
            , s.project_id, s.role_name, s.expires_at
            FROM auth_session s JOIN user_account a ON a.account_id=s.account_id
            WHERE s.token_hash=? AND s.expires_at > ? AND a.status='active' AND a.principal_type='human'
            """;
        return jdbc.query(sql + (lock ? " FOR UPDATE OF s" : ""), (rs, row) ->
            new ActiveSession(accountMapper().mapRow(rs, row), rs.getString("project_id"), rs.getString("role_name"),
                rs.getObject("expires_at", OffsetDateTime.class).toInstant()), tokenHash(token), utc(clock.instant()))
            .stream().filter(a -> a.account().roles().contains(a.role()))
            .filter(a -> !a.account().testAccount() || !testPassword.isEmpty()
                || (mockSso.enabled() && mockSso.username().equals(a.account().username())))
            .findFirst();
    }

    private RowMapper<Account> accountMapper() {
        return (rs, row) -> new Account(rs.getString("account_id"), rs.getString("username"),
            rs.getString("display_name"), rs.getString("org_unit"), rs.getString("password_hash"),
            rs.getString("sso_subject"), rs.getString("default_role"), accountRoles(rs.getString("allowed_roles_json")),
            rs.getBoolean("is_test_account"), rs.getBoolean("is_platform_admin"));
    }

    private List<String> accountRoles(String roleJson) {
        try {
            List<String> roles = json.readValue(roleJson, ROLE_LIST);
            if (roles == null || roles.isEmpty() || roles.stream().anyMatch(r -> r == null
                || !SessionIdentity.HUMAN_ROLES.contains(r))
                || (roles.contains("operator") && roles.contains("authorizer"))) {
                throw forbidden();
            }
            return roles.stream().distinct().toList();
        } catch (JsonProcessingException exception) {
            throw forbidden();
        }
    }

    private List<String> projectsFor(String accountId) {
        return jdbc.queryForList("""
            SELECT g.project_id FROM user_account_project g JOIN project p USING (project_id)
            JOIN user_account a USING (account_id)
            WHERE g.account_id=? AND (g.project_roles_json IS NULL OR EXISTS (
                SELECT 1 FROM jsonb_array_elements_text(a.allowed_roles_json::jsonb) role
                WHERE jsonb_exists(g.project_roles_json, role)
            ))
            ORDER BY (p.status='archived'), p.entry_order, g.project_id
            """, String.class, accountId);
    }

    private List<String> effectiveRoles(Account account, String project) {
        return jdbc.query("""
            SELECT project_roles_json FROM user_account_project WHERE account_id=? AND project_id=?
            """, (row, index) -> {
                String configured = row.getString(1);
                return configured == null ? account.roles()
                    : accountRoles(configured).stream().filter(account.roles()::contains).toList();
            }, account.id(), project).stream().findFirst().orElse(List.of());
    }

    private static String selectRole(String explicit, String preferred, List<String> roles) {
        if (explicit != null) return explicit;
        return roles.contains(preferred) || roles.isEmpty() ? preferred : roles.getFirst();
    }

    private static void requireScope(List<String> projects, String project, String role, List<String> roles) {
        if (!roles.contains(role) || !projects.contains(project)) throw forbidden();
    }

    private String randomToken() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static boolean validToken(String token) {
        return token != null && SESSION_TOKEN.matcher(token).matches();
    }

    private static String tokenHash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("Session hashing is unavailable", exception);
        }
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static PlatformException forbidden() {
        return new PlatformException(403, "FORBIDDEN_SCOPE", "The account cannot use this role or project");
    }

    private static PlatformException invalidRequest() {
        return new PlatformException(400, "INVALID_REQUEST", "The supplied login fields do not match the login mode");
    }

    public record LoginRequest(String mode, String username, String password, String ssoProof, String projectId,
                               String role) {}

    public record AuthSession(String accountId, String username, String displayName, String orgUnit,
                              String role, List<String> allowedRoles, String projectId, List<String> projectIds,
                              String siteMode, boolean iotDirectoryAvailable, boolean telemetryReplayAvailable,
                              boolean isPlatformAdmin) {
        AuthSession(String accountId, String username, String displayName, String orgUnit, String role,
                    List<String> allowedRoles, String projectId, List<String> projectIds, String siteMode) {
            this(accountId, username, displayName, orgUnit, role, allowedRoles, projectId, projectIds, siteMode, false, false, false);
        }

        Set<String> rolesFor(boolean readOnly) {
            return readOnly && !"viewer".equals(role) && allowedRoles.contains("viewer")
                ? Set.of(role, "viewer") : Set.of(role);
        }

        AuthSession withIotCapabilities(boolean directoryAvailable, boolean replayAvailable) {
            return new AuthSession(accountId, username, displayName, orgUnit, role, allowedRoles, projectId, projectIds,
                siteMode, directoryAvailable, replayAvailable, isPlatformAdmin);
        }
    }

    public record TestAccountHint(String username, String displayName, String role) {}

    public record LoginHints(List<TestAccountHint> testAccounts, boolean ssoEnabled) {}

    public record IssuedSession(AuthSession account, String token, Duration remaining) {}

    private record Account(String id, String username, String displayName, String orgUnit, String passwordHash,
                           String ssoSubject, String defaultRole, List<String> roles, boolean testAccount, boolean platformAdmin) {}

    private record AccountPassword(String id, String hash) {}

    private record ActiveSession(Account account, String projectId, String role, Instant expiresAt) {}
}
