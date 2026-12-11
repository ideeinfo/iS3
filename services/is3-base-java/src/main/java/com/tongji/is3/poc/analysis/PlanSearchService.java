package com.tongji.is3.poc.analysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.DemoClockProvider;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.CreatePlanRequest;
import com.tongji.is3.poc.generated.model.EmergencyPlanRecord;
import com.tongji.is3.poc.generated.model.PlanMatches;
import com.tongji.is3.poc.generated.model.PlanMatchesItemsInner;
import com.tongji.is3.poc.generated.model.PlanQuery;
import com.tongji.is3.poc.registry.ProjectSetupRegistry;
import com.tongji.is3.poc.registry.HazardVocabulary;
import com.tongji.is3.poc.registry.OfficialHistory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

@Component
public class PlanSearchService {
    private static final String SEED_GRAPH = """
        SELECT result FROM ag_catalog.cypher('%s', $$
            MERGE (hazard:Hazard {projectId:$project, objectId:$object, name:$hazard})
            MERGE (plan:Plan {projectId:$project, planId:$plan, version:$version})
            MERGE (hazard)-[:HAS_PLAN]->(plan)
            RETURN plan.planId
        $$, ?) AS seed(result ag_catalog.agtype)
        """;
    private static final String SEARCH_GRAPH = """
        SELECT plan_id::text, plan_version::text
        FROM ag_catalog.cypher('%s', $$
            MATCH (hazard:Hazard)-[:HAS_PLAN]->(plan:Plan)
            RETURN hazard.projectId, hazard.objectId, hazard.name, plan.projectId, plan.planId, plan.version
        $$) AS matches(project ag_catalog.agtype, object_id ag_catalog.agtype, hazard_name ag_catalog.agtype,
                        plan_project ag_catalog.agtype, plan_id ag_catalog.agtype, plan_version ag_catalog.agtype)
        WHERE project::text=? AND plan_project::text=? AND (object_id::text=? OR object_id::text='*') AND hazard_name::text=?
        """;

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;
    private final RunOrchestrator runs;
    private final AnalysisResultStore results;
    private final DemoClockProvider demoClock;
    private final ProjectSetupRegistry setups;
    private final OfficialHistory history;
    private final String seedQuery;
    private final String graphQuery;

    public PlanSearchService(JdbcTemplate jdbc, ObjectMapper json, PlatformTransactionManager tx,
                             RunOrchestrator runs, AnalysisResultStore results, DemoClockProvider demoClock,
                             ProjectSetupRegistry setups,
                             OfficialHistory history,
                             @Value("${is3.analysis.plan-graph:is3_disaster_graph}") String graphName) {
        this.jdbc = jdbc;
        this.json = json;
        this.transaction = new TransactionTemplate(tx);
        this.runs = runs;
        this.results = results;
        this.demoClock = demoClock;
        this.setups = setups;
        this.history = history;
        if (!graphName.matches("[a-z][a-z0-9_]{0,45}")) {
            throw new IllegalArgumentException("Invalid installation graph name");
        }
        this.seedQuery = SEED_GRAPH.formatted(graphName);
        this.graphQuery = SEARCH_GRAPH.formatted(graphName);
    }

    @Transactional(readOnly = true)
    public List<EmergencyPlanRecord> listPlans(SessionIdentity identity) {
        String project = identity.projectId();
        var records = new ArrayList<>(jdbc.query("""
            SELECT plan_id, version, hazard, object_id, clause, condition_text, source_name, body_text, valid_from, valid_until
            FROM emergency_plan
            WHERE project_id = ?
            ORDER BY plan_id, version
            """, (rs, i) -> new EmergencyPlanRecord(
            rs.getString("plan_id"),
            rs.getString("version"),
            rs.getString("hazard"),
            rs.getString("object_id"),
            rs.getString("clause"),
            rs.getString("condition_text"),
            rs.getString("source_name"),
            rs.getString("body_text"),
            OffsetDateTime.parse(rs.getString("valid_from")),
            OffsetDateTime.parse(rs.getString("valid_until"))
        ), project));
        records.removeIf(plan -> !identity.allObjects() && !identity.objectIds().contains(plan.objectId()));
        for (EmergencyPlanRecord plan : configuredPlans(project)) {
            if (!identity.allObjects() && !identity.objectIds().contains(plan.objectId())) continue;
            if (records.stream().noneMatch(item -> item.planId().equals(plan.planId()) && item.version().equals(plan.version())))
                records.add(plan);
        }
        return records;
    }

    @Transactional
    public EmergencyPlanRecord createPlan(SessionIdentity identity, CreatePlanRequest request) {
        if (request == null || request.validFrom() == null || request.validUntil() == null
            || !request.validFrom().isBefore(request.validUntil())) {
            throw new PlatformException(422, "INVALID_PLAN", "预案生效时间必须早于失效时间");
        }
        if (!"*".equals(request.objectId())) {
            identity.requireObject(identity.projectId(), request.objectId());
        } else if (!identity.allObjects()) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "全工程通配预案需要工程级权限");
        }
        String project = identity.projectId();
        jdbc.update("""
            INSERT INTO emergency_plan
              (project_id, plan_id, version, hazard, object_id, clause, condition_text, source_name, body_text, valid_from, valid_until)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (project_id, plan_id, version) DO UPDATE SET
              hazard = EXCLUDED.hazard,
              object_id = EXCLUDED.object_id,
              clause = EXCLUDED.clause,
              condition_text = EXCLUDED.condition_text,
              source_name = EXCLUDED.source_name,
              body_text = EXCLUDED.body_text,
              valid_from = EXCLUDED.valid_from,
              valid_until = EXCLUDED.valid_until
            """, project, request.planId().strip(), request.version().strip(), request.hazard().strip(),
            request.objectId().strip(), request.clause().strip(), request.condition().strip(),
            request.source().strip(), request.bodyText().strip(),
            request.validFrom().toString(), request.validUntil().toString());
        return new EmergencyPlanRecord(
            request.planId().strip(), request.version().strip(), request.hazard().strip(), request.objectId().strip(),
            request.clause().strip(), request.condition().strip(), request.source().strip(), request.bodyText().strip(),
            request.validFrom(), request.validUntil());
    }

    public PlanMatches search(SessionIdentity identity, PlanQuery query, String demoClockHeader) {
        if (!"*".equals(query.objectId())) {
            identity.requireObject(identity.projectId(), query.objectId());
        } else if (!identity.allObjects()) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "全工程检索需要工程级权限");
        }
        boolean hasEvent = query.eventId() != null && !query.eventId().isBlank();
        if (hasEvent) {
            runs.requireEvent(identity, query.eventId());
        }
        if (query.resultId() != null && !query.resultId().isBlank()) {
            results.manifest(identity, query.resultId());
        }
        Instant asOf = demoClockHeader == null ? query.asOf().toInstant() : demoClock.businessTime(demoClockHeader);
        try {
            return transaction.execute(ignored -> find(identity.projectId(), query, asOf, hasEvent));
        } catch (DataAccessException | IllegalStateException unavailable) {
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "预案图谱或受控预案暂不可用");
        }
    }

    private PlanMatches find(String project, PlanQuery query, Instant asOf, boolean hasEvent) {
        var vocabulary = new HazardVocabulary(setups.effectiveDocument(project).path("workflows").path("duty").path("hazards"));
        String hazard = vocabulary.normalize(query.hazard());
        var customRows = jdbc.query("""
            SELECT plan_id, version, hazard, object_id, clause, condition_text, source_name, valid_from, valid_until
            FROM emergency_plan
            WHERE project_id = ? AND (object_id = ? OR object_id = '*')
            ORDER BY plan_id, version
            """, (rs, i) -> new StoredPlan(
            rs.getString("plan_id"), rs.getString("version"), rs.getString("hazard"), rs.getString("object_id"),
            rs.getString("clause"), rs.getString("condition_text"), rs.getString("source_name"),
            OffsetDateTime.parse(rs.getString("valid_from")), OffsetDateTime.parse(rs.getString("valid_until"))
        ), project, query.objectId()).stream()
            .filter(p -> vocabulary.normalize(p.hazard()).equalsIgnoreCase(hazard))
            .toList();

        var candidates = new ArrayList<>(customRows);
        var references = configuredPlans(project).stream().filter(plan -> (plan.objectId().equals(query.objectId()) || "*".equals(plan.objectId()))
            && vocabulary.normalize(plan.hazard()).equalsIgnoreCase(hazard))
            .filter(plan -> customRows.stream().noneMatch(row -> row.planId().equals(plan.planId()) && row.version().equals(plan.version())))
            .toList();
        if (!references.isEmpty()) {
            jdbc.execute("LOAD 'age'");
            jdbc.queryForObject("SELECT set_config('search_path', 'ag_catalog,' || current_setting('search_path'), true)", String.class);
            jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", row -> null, "is3:plan-graph:" + project);
            for (var plan : references) {
                var values = json.createObjectNode().put("project", project).put("object", plan.objectId())
                    .put("hazard", vocabulary.normalize(plan.hazard())).put("plan", plan.planId()).put("version", plan.version());
                jdbc.query(seedQuery, ps -> ps.setObject(1, values.toString(), java.sql.Types.OTHER), row -> {});
            }
            var linked = jdbc.query(graphQuery, (row, ignored) -> new PlanRef(row.getString(1), row.getString(2)),
                project, project, query.objectId(), hazard);
            for (var plan : references) {
                if (!linked.contains(new PlanRef(plan.planId(), plan.version()))) continue;
                candidates.add(new StoredPlan(plan.planId(), plan.version(), plan.hazard(), plan.objectId(), plan.clause(),
                    plan.condition(), plan.source(), plan.validFrom(), plan.validUntil()));
            }
        }
        var matched = new ArrayList<PlanMatchesItemsInner>();
        boolean expired = false;
        for (var plan : candidates) {
            if (asOf.isBefore(plan.validFrom().toInstant())) continue;
            if (!asOf.isBefore(plan.validUntil().toInstant())) {
                expired = true;
                continue;
            }
            String docNo = plan.source() != null && !plan.source().isBlank() ? plan.source() : (plan.planId() + "-v" + plan.version());
            var item = new PlanMatchesItemsInner(
                plan.planId(), plan.version(), plan.clause(), plan.source(), plan.validUntil(), plan.condition(),
                docNo, plan.clause(), "工程防灾指挥中心", "approved"
            );
            matched.add(item);
            if (hasEvent) recordEvidence(project, query, asOf, item);
        }
        String searchedScope = "项目=" + project + " · 灾种=" + hazard + " · 对象=" + query.objectId();
        return new PlanMatches(!matched.isEmpty() ? PlanMatches.StatusEnum.MATCHED
            : expired ? PlanMatches.StatusEnum.EXPIRED : PlanMatches.StatusEnum.NO_MATCH,
            matched, searchedScope, matched.size() > 1);
    }

    private List<EmergencyPlanRecord> configuredPlans(String project) {
        if (!history.allows(project)) return List.of();
        JsonNode doc = setups.effectiveDocument(project);
        JsonNode plans = doc.path("workflows").path("duty").path("referencePlans");
        if (!doc.path("capabilities").path("duty").asBoolean(true) || !plans.isArray()) return List.of();
        try { return List.of(json.treeToValue(plans, EmergencyPlanRecord[].class)); }
        catch (com.fasterxml.jackson.core.JsonProcessingException error) { throw new IllegalStateException("Invalid configured reference plans", error); }
    }

    private void recordEvidence(String project, PlanQuery query, Instant asOf, PlanMatchesItemsInner item) {
        var evidence = json.createObjectNode().put("asOf", asOf.toString()).put("objectId", query.objectId())
            .put("resultId", query.resultId()).set("match", json.valueToTree(item));
        jdbc.update("""
            INSERT INTO plan_evidence (project_id,event_id,plan_id,version,clause,evidence_json) VALUES (?,?,?,?,?,?)
            ON CONFLICT (project_id,event_id,plan_id,version,clause) DO UPDATE SET evidence_json=EXCLUDED.evidence_json
            """, project, query.eventId(), item.planId(), item.version(), item.clause(), evidence.toString());
    }

    private record PlanRef(String id, String version) {}
    private record StoredPlan(String planId, String version, String hazard, String objectId,
                              String clause, String condition, String source,
                              OffsetDateTime validFrom, OffsetDateTime validUntil) {}
}
