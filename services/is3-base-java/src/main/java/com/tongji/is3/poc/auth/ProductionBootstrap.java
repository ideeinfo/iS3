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

    ProductionBootstrap(JdbcTemplate jdbc,
                        @Value("${IS3_BOOTSTRAP_ADMIN_USERNAME:}") String username,
                        @Value("${IS3_BOOTSTRAP_ADMIN_PASSWORD:}") String password) {
        this.jdbc = jdbc;
        this.username = username.strip();
        this.password = password;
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
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM user_account
                WHERE lower(username)=lower(?) OR lower(login_alias)=lower(?))
            """, Boolean.class, username, username))) {
            throw new IllegalStateException("正式管理员登录名已被占用");
        }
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
        String account = "USR-" + UUID.randomUUID();
        jdbc.update("""
            INSERT INTO user_account(account_id,username,display_name,org_unit,org_id,password_hash,default_role,
                                     allowed_roles_json,status,principal_type,is_platform_admin)
            VALUES (?,?,'平台管理员','同济 iS3','ORG-ROOT',?,'project_admin','["project_admin","viewer"]','active','human',true)
            """, account, username, passwordHash);
        jdbc.update("""
            INSERT INTO user_account_project(account_id,project_id,project_roles_json,updated_by)
            VALUES (?,?, '["project_admin","viewer"]'::jsonb,?)
            """, account, INITIAL_PROJECT, account);
    }
}
