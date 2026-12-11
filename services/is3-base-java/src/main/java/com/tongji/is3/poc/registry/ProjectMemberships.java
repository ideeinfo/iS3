package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.MemberAccessEvent;
import com.tongji.is3.poc.generated.model.ProjectMember;
import com.tongji.is3.poc.generated.model.ProjectMemberList;
import java.time.OffsetDateTime;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ProjectMemberships {
    private final JdbcTemplate jdbc;
    private final AuditEventStore audit;
    private final ObjectMapper json;

    public ProjectMemberships(JdbcTemplate jdbc, AuditEventStore audit, ObjectMapper json) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.json = json;
    }

    void grantCreator(String project, String account) {
        int inserted = jdbc.update("""
            INSERT INTO user_account_project(account_id, project_id)
            SELECT account_id, ? FROM user_account WHERE account_id=? AND status='active'
            """, project, account);
        if (inserted != 1) throw forbidden();
        record(project, account, account, "grantProjectMember");
    }

    @Transactional(readOnly = true)
    public ProjectMemberList list(SessionIdentity identity) {
        if (!identity.platformAdmin()) requireMembership(identity);
        return state(identity.projectId());
    }

    @Transactional
    public ProjectMemberList grant(SessionIdentity identity, String username) {
        lock(identity);
        String account = jdbc.query("SELECT account_id FROM user_account WHERE username=? AND status='active'",
            (row, i) -> row.getString(1), username.strip()).stream().findFirst()
            .orElseThrow(() -> new PlatformException(404, "ACCOUNT_NOT_FOUND", "账号不存在或已停用"));
        int inserted = jdbc.update("""
            INSERT INTO user_account_project(account_id,project_id) VALUES (?,?)
            ON CONFLICT (account_id,project_id) DO NOTHING
            """, account, identity.projectId());
        if (inserted > 0) record(identity.projectId(), account, identity.principal(), "grantProjectMember");
        return state(identity.projectId());
    }

    @Transactional
    public ProjectMemberList revoke(SessionIdentity identity, String account) {
        lock(identity);
        if (account.equals(identity.principal())) {
            throw new PlatformException(409, "SELF_REVOCATION", "无法撤销当前操作账号的工程权限");
        }
        int removed = jdbc.update("DELETE FROM user_account_project WHERE account_id=? AND project_id=?",
            account, identity.projectId());
        if (removed > 0) record(identity.projectId(), account, identity.principal(), "revokeProjectMember");
        return state(identity.projectId());
    }

    private void lock(SessionIdentity identity) {
        jdbc.queryForObject("SELECT project_id FROM project WHERE project_id=? FOR UPDATE", String.class, identity.projectId());
        requireMembership(identity);
    }

    private void requireMembership(SessionIdentity identity) {
        if (!identity.roles().contains("project_admin")
            || !Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM user_account_project g JOIN user_account a USING(account_id)
                WHERE g.project_id=? AND g.account_id=? AND a.status='active')
                """, Boolean.class, identity.projectId(), identity.principal()))) throw forbidden();
    }

    private static PlatformException forbidden() {
        return new PlatformException(403, "FORBIDDEN_SCOPE", "当前账号无工程成员管理权限");
    }

    private void record(String project, String account, String actor, String action) {
        audit.append(project, account, actor, action, json.createObjectNode().put("accountId", account));
    }

    private ProjectMemberList state(String project) {
        var members = jdbc.query("""
            SELECT a.account_id,a.username,a.display_name,a.status,a.allowed_roles_json,g.project_roles_json
            FROM user_account a JOIN user_account_project g USING(account_id) WHERE g.project_id=? ORDER BY a.username
            """, (row, i) -> new ProjectMember(row.getString(1), row.getString(2), row.getString(3),
                row.getString(4), parseRoles(row.getString(5)), parseRoles(row.getString(6))), project);
        var history = jdbc.query("""
            SELECT business_ref,actor,action,occurred_at FROM audit_event
            WHERE project_id=? AND action IN ('grantProjectMember','revokeProjectMember')
            ORDER BY occurred_at DESC,entry_id DESC LIMIT 100
            """, (row, i) -> new MemberAccessEvent(row.getString(1), row.getString(2), row.getString(3),
                row.getObject(4, OffsetDateTime.class)), project);
        return new ProjectMemberList(members, history);
    }

    private java.util.List<String> parseRoles(String value) {
        if (value == null) return null;
        try {
            return json.readValue(value, new com.fasterxml.jackson.core.type.TypeReference<>() {});
        } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
            throw new IllegalStateException("成员岗位数据格式无效", malformed);
        }
    }
}
