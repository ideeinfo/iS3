package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.generated.api.MeasurementPointsApi;
import com.tongji.is3.poc.generated.model.MeasurementPointPage;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class MeasurementPointDirectory implements MeasurementPointsApi {
    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectSetupRegistry setups;
    private final HttpServletRequest request;
    private final ObjectMapper json;
    private final Clock clock;

    public MeasurementPointDirectory(NamedParameterJdbcTemplate jdbc, ProjectSetupRegistry setups, HttpServletRequest request, ObjectMapper json, Clock clock) {
        this.jdbc=jdbc;
        this.setups=setups;
        this.request=request;
        this.json=json;
        this.clock=clock;
    }

    private static final String DIRECTORY = """
        WITH RECURSIVE cfg AS (SELECT CAST(:setup AS jsonb) AS doc, CAST(:scope AS jsonb) AS scope),
        ancestry(point_id, current_id, depth, path) AS (
          SELECT f.object_id, f.object_id, 0, ARRAY[f.object_id]
          FROM facility f
          WHERE f.project_id=:project AND f.kind IN ('point','monitor_point')
          UNION ALL
          SELECT a.point_id, r.parent_id, a.depth + 1, a.path || r.parent_id
          FROM ancestry a
          JOIN object_relation r ON r.project_id=:project AND r.child_id=a.current_id
            AND r.valid_from::timestamptz <= :now AND (r.valid_to IS NULL OR r.valid_to::timestamptz > :now)
          WHERE NOT (r.parent_id = ANY(a.path)) AND a.depth < 16
        ),
        point_facility AS (
          SELECT DISTINCT ON (a.point_id) a.point_id, f.object_id AS facility_id, f.label AS facility_name
          FROM ancestry a
          JOIN facility f ON f.project_id=:project AND f.object_id=a.current_id AND f.kind='facility'
          WHERE a.depth > 0
          ORDER BY a.point_id, a.depth ASC
        ),
        points AS (
          SELECT f.object_id AS id, f.label AS name, par.object_id AS parent, par.label AS parent_name,
                 pf.facility_id, pf.facility_name,
                 coalesce(b.channel_code,p.cfg_point->>'channel',CASE WHEN p.cfg_point IS NOT NULL THEN doc->>'channel' END) AS channel,
                 b.product_id, p.cfg_point, cfg.doc
          FROM facility f CROSS JOIN cfg
          CROSS JOIN LATERAL (SELECT doc->'points'->f.object_id AS cfg_point) p
          LEFT JOIN LATERAL (SELECT r.parent_id FROM object_relation r WHERE r.project_id=f.project_id AND r.child_id=f.object_id
            AND r.valid_from::timestamptz <= :now AND (r.valid_to IS NULL OR r.valid_to::timestamptz > :now)
            ORDER BY r.valid_from::timestamptz DESC LIMIT 1) rel ON true
          LEFT JOIN facility par ON par.project_id=f.project_id AND par.object_id=rel.parent_id
            AND (:all OR jsonb_exists(cfg.scope,par.object_id))
          LEFT JOIN point_facility pf ON pf.point_id=f.object_id
            AND (:all OR jsonb_exists(cfg.scope,pf.facility_id))
          LEFT JOIN LATERAL (SELECT channel_code,product_id FROM twin_iot_unified_binding WHERE project_id=f.project_id
            AND point_id=f.object_id AND site_mode=:site AND status='active' ORDER BY binding_id LIMIT 1) b ON true
          WHERE f.project_id=:project AND f.kind IN ('point','monitor_point') AND (:all OR jsonb_exists(cfg.scope,f.object_id))
        ), directory AS MATERIALIZED (
          SELECT id,name,parent,parent_name,facility_id,facility_name,channel,coalesce(nullif(product.label,''),channel,parent_name,:uncategorized) AS category
          FROM points p
          LEFT JOIN LATERAL (SELECT v FROM jsonb_array_elements(doc->'channels') v WHERE v->>'channel'=channel LIMIT 1) ch ON true
          LEFT JOIN LATERAL (SELECT ref->'name'->>CAST(:language AS int) AS label FROM jsonb_array_elements(doc->'productReferences') ref
            WHERE ref->>'id'=coalesce(product_id,ch.v->>'productId',CASE WHEN cfg_point IS NOT NULL THEN doc->>'productId' END)
              OR (ch.v IS NULL AND cfg_point IS NOT NULL AND coalesce(product_id,doc->>'productId')=doc->>'productId'
                AND jsonb_array_length(doc->'productReferences')=1) LIMIT 1) product ON true
        ), matches AS (
          SELECT * FROM directory WHERE (:category='' OR category=:category)
            AND (:q='' OR strpos(lower(concat_ws(' ',id,name,parent_name,facility_name,channel,category)),lower(:q))>0)
        ), paged AS (SELECT * FROM matches ORDER BY category,id LIMIT :limit OFFSET :offset)
        SELECT jsonb_strip_nulls(jsonb_build_object(
          'searchHints',CASE WHEN :q='' AND :category='' AND :offset=0 AND
            (SELECT count(*) BETWEEN :limit+1 AND 2048 AND sum(octet_length(id)+octet_length(name)+octet_length(category)+48)<=131072 FROM directory)
            THEN (SELECT jsonb_agg(jsonb_build_object('objectId',id,'name',name,'category',category) ORDER BY category,id)
                  FROM directory) END,
          'items',coalesce((SELECT jsonb_agg(jsonb_strip_nulls(jsonb_build_object('objectId',id,'name',name,'category',category,
             'parentId',parent,'parentName',parent_name,'facilityId',facility_id,'facilityName',facility_name,'channel',channel)) ORDER BY category,id) FROM paged),'[]'::jsonb),
          'total',(SELECT count(*) FROM matches),
          'categories',coalesce((SELECT jsonb_agg(DISTINCT category ORDER BY category) FROM directory),'[]'::jsonb)))::text
        """;

    @Override
    public ResponseEntity<MeasurementPointPage> listMeasurementPoints(String q, String category, String language, String site, Integer offset, Integer limit) {
        var identity=SessionIdentity.require(request);
        var config=setups.effectiveDocument(identity.projectId()).path("iot");
        var params=new org.springframework.jdbc.core.namedparam.MapSqlParameterSource();
        boolean english=language!=null && language.startsWith("en");
        params.addValues(Map.of("project",identity.projectId(),"scope",json.valueToTree(identity.objectIds()).toString(),
            "all",identity.allObjects(),"setup",config.isObject()?config.toString():"{}","now", clock.instant().atOffset(ZoneOffset.UTC),
            "site",site==null?"fixed":site,"language",english?1:0,"uncategorized",english?"Uncategorized":"未分类"));
        params.addValues(Map.of("category",category==null?"":category,"q",q==null?"":q.strip(),"offset",offset,"limit",limit));
        String result=jdbc.queryForObject(DIRECTORY,params,String.class);
        try { return ResponseEntity.ok(json.readValue(result,MeasurementPointPage.class)); }
        catch (JsonProcessingException invalid) { throw new IllegalStateException("Invalid point catalog result",invalid); }
    }
}
