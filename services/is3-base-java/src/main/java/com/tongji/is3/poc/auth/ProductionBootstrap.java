package com.tongji.is3.poc.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Component
@ConditionalOnProperty(name = "is3.mode", havingValue = "production")
class ProductionBootstrap implements ApplicationRunner {
    private static final String INITIAL_PROJECT = "PRJ-WORKSPACE";
    private final JdbcTemplate jdbc;
    private final String username;
    private final String password;
    private final boolean upgrading;

    ProductionBootstrap(JdbcTemplate jdbc,
                        @Value("${IS3_BOOTSTRAP_ADMIN_USERNAME:}") String username,
                        @Value("${IS3_BOOTSTRAP_ADMIN_PASSWORD:}") String password,
                        @Value("${IS3_LEGACY_OFFICIAL_COMPATIBILITY:false}") boolean upgrading) {
        this.jdbc = jdbc;
        this.username = username.strip();
        this.password = password;
        this.upgrading = upgrading;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rows -> null, AccessDirectory.ADMIN_LOCK);
        boolean initialized = Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM user_account a
                JOIN user_account_project m USING(account_id) JOIN project p USING(project_id)
                WHERE a.principal_type='human' AND NOT a.is_test_account AND a.is_platform_admin
                  AND a.status='active' AND a.password_hash IS NOT NULL AND p.status='active'
                  AND coalesce(m.project_roles_json, a.allowed_roles_json::jsonb)
                      @> '["project_admin"]'::jsonb)
            """, Boolean.class));
        if (initialized) return;
        if (!username.matches("[A-Za-z0-9][A-Za-z0-9._+@-]{0,253}") || password.isBlank()) {
            throw new IllegalStateException("首次启动需要设置正式管理员登录名和初始口令");
        }
        String passwordHash = PasswordHash.encodeManaged(password);
        String account = resolveAdmin(passwordHash);
        jdbc.update("""
            INSERT INTO project(project_id,name,name_en,case_id,vertical_datum)
            VALUES (?,'初始工作区','Initial workspace','workspace','WGS 84 椭球高')
            ON CONFLICT (project_id) DO NOTHING
            """, INITIAL_PROJECT);
        jdbc.update("""
            INSERT INTO project_spatial(project_id,origin_lon,origin_lat,local_crs,default_view_json)
            VALUES (?,0,0,'EPSG:4326','{}')
            ON CONFLICT (project_id) DO NOTHING
            """, INITIAL_PROJECT);
        jdbc.update("""
            INSERT INTO user_account_project(account_id,project_id,project_roles_json,updated_by)
            VALUES (?,?, '["project_admin","viewer"]'::jsonb,?)
            ON CONFLICT (account_id,project_id) DO NOTHING
            """, account, INITIAL_PROJECT, account);
    }

    private String resolveAdmin(String passwordHash) {
        var matches = jdbc.query("""
            SELECT account_id, is_test_account AND is_platform_admin AND status='active'
                               AND principal_type='human' AS eligible
            FROM user_account WHERE lower(username)=lower(?) OR lower(login_alias)=lower(?) FOR UPDATE
            """, (result, row) -> new ExistingAdmin(result.getString(1), result.getBoolean(2)), username, username);
        if (matches.isEmpty()) {
            String account = "USR-" + UUID.randomUUID();
            jdbc.update("""
                INSERT INTO user_account(account_id,username,display_name,org_unit,org_id,password_hash,default_role,
                                         allowed_roles_json,status,principal_type,is_platform_admin)
                VALUES (?,?,'平台管理员','同济 iS3','ORG-ROOT',?,'project_admin','["project_admin","viewer"]','active','human',true)
                """, account, username, passwordHash);
            return account;
        }
        if (!upgrading || matches.size() != 1 || !matches.getFirst().eligible()) {
            throw new IllegalStateException("正式管理员登录名已被占用");
        }
        String account = matches.getFirst().account();
        // 沿用管理身份与工程授权，轮换凭据并注销以原试用口令建立的会话。
        jdbc.update("UPDATE user_account SET is_test_account=false,password_hash=?,updated_at=now() WHERE account_id=?",
            passwordHash, account);
        jdbc.update("DELETE FROM auth_session WHERE account_id=?", account);
        return account;
    }

    private record ExistingAdmin(String account, boolean eligible) {}
}
