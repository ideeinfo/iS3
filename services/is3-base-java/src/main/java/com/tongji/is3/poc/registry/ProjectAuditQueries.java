package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.api.ProjectAuditEventsApi;
import com.tongji.is3.poc.generated.model.*;
import jakarta.servlet.http.HttpServletRequest;
import java.time.OffsetDateTime;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ProjectAuditQueries implements ProjectAuditEventsApi {
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;
    private final HttpServletRequest request;
    public ProjectAuditQueries(NamedParameterJdbcTemplate jdbc, ObjectMapper json, HttpServletRequest request) {
        this.jdbc=jdbc;
        this.json=json;
        this.request=request;
    }

    private MapSqlParameterSource parameters(SessionIdentity identity, int offset, int limit) {
        return new MapSqlParameterSource(Map.of("project",identity.projectId(),"all",identity.allObjects(),
            "scope",json.valueToTree(identity.objectIds()).toString(),"offset",offset,"limit",limit));
    }

    private static final String BINDINGS = """
        SELECT entry_id,business_ref,actor,occurred_at::timestamptz AS stamp,detail_json::jsonb AS detail
        FROM audit_event WHERE project_id=:project AND action='unifyIotTwinBinding'
          AND (:all OR (jsonb_exists(CAST(:scope AS jsonb),detail_json::jsonb->'after'->>'pointId')
           AND (detail_json::jsonb->'before' IS NULL OR jsonb_exists(CAST(:scope AS jsonb),detail_json::jsonb->'before'->>'pointId'))))
        """;
    private BindingPosition readPosition(String text) {
        try { return text==null?null:json.readValue(text,BindingPosition.class); }
        catch(JsonProcessingException ex) { throw new IllegalStateException("Invalid stored binding position",ex); }
    }

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public BindingRevisionPage revisions(SessionIdentity identity, String id, int offset, int limit) {
        var params=parameters(identity,offset,limit).addValue("id",id);
        String source=" FROM ("+BINDINGS+") events WHERE business_ref=:id";
        var total=jdbc.queryForObject("SELECT count(*)"+source,params,Long.class);
        var rows=jdbc.query("SELECT (detail->>'revision')::bigint AS rev,actor,stamp,detail->'after',detail->'before'"+source+
            " ORDER BY rev DESC LIMIT :limit OFFSET :offset",params,(rs,n)->new BindingRevision(rs.getLong(1),rs.getString(2),
            rs.getObject(3,OffsetDateTime.class),readPosition(rs.getString(4)),readPosition(rs.getString(5))));
        return new BindingRevisionPage(rows,total);
    }

    @Override
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public ResponseEntity<ProjectAuditPage> listProjectAuditEvents(String actor,String action,OffsetDateTime from,OffsetDateTime to,Integer offset,Integer limit) {
        var identity=SessionIdentity.require(request);
        if (identity.roles().stream().noneMatch(r->r.equals("data")||r.equals("integrator"))
            || !Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM user_account_project m JOIN user_account a USING(account_id)
              WHERE m.project_id=:project AND a.status='active' AND a.account_id=:actor)
            """,Map.of("project",identity.projectId(),"actor",identity.principal()),Boolean.class)))
            throw new PlatformException(403,"FORBIDDEN_SCOPE","工程审计需要本工程的系统集成师或数据管理员岗位");
        if (from!=null && to!=null && from.isAfter(to)) throw new PlatformException(422,"INVALID_RANGE","起始时间不得晚于结束时间");
        var params=parameters(identity,offset,limit).addValue("actor",actor==null?"":actor.strip()).addValue("action",action==null?"":action)
            .addValue("from",from).addValue("to",to);
        String source="""
            WITH publications AS (SELECT *,lag(version) OVER(ORDER BY generation) AS prior_version,
              row_number() OVER(PARTITION BY version ORDER BY generation)>1 AS restored
              FROM project_setup_publication WHERE project_id=:project), events AS (
            SELECT published_at::timestamptz AS stamp,author AS actor,CASE WHEN restored THEN 'rollbackProjectSetup' ELSE 'publishProjectSetup' END AS action,
              asset_id AS target,version AS revision,prior_version AS previous,lpad(generation::text,20,'0') AS tie FROM publications
            UNION ALL SELECT stamp,actor,'unifyIotTwinBinding',business_ref,detail->>'revision',
              nullif(((detail->>'revision')::bigint-1),0)::text,entry_id FROM (
            """+BINDINGS+"""
            ) bindings), filtered AS (SELECT * FROM events WHERE (:actor='' OR strpos(lower(actor),lower(:actor))>0)
              AND (:action='' OR action=:action) AND (CAST(:from AS timestamptz) IS NULL OR stamp>=:from)
              AND (CAST(:to AS timestamptz) IS NULL OR stamp<=:to))
            """;
        var total=jdbc.queryForObject(source+"SELECT count(*) FROM filtered",params,Long.class);
        var rows=jdbc.query(source+"SELECT * FROM filtered ORDER BY stamp DESC,tie DESC,action LIMIT :limit OFFSET :offset",params,
            (rs,n)->new ProjectAuditEntry(rs.getObject("stamp",OffsetDateTime.class),rs.getString("actor"),rs.getString("action"),
            rs.getString("target"),rs.getString("revision"),rs.getString("previous")));
        return ResponseEntity.ok(new ProjectAuditPage(rows,total));
    }
}
