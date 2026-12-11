package com.tongji.is3.poc.duty;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class EmergencyCases {
    private static final RowMapper<Event> EVENT = (row, index) -> new Event(
        row.getString("event_id"), row.getString("mode"), row.getString("object_id"), row.getString("summary"),
        row.getObject("source_time", OffsetDateTime.class), row.getObject("alert_id", UUID.class), row.getString("run_id"),
        row.getObject("created_at", OffsetDateTime.class), row.getString("created_by"));
    private static final String READ = """
        SELECT e.event_id,c.mode,e.object_id,e.summary,e.source_time::timestamptz AS source_time,
               c.alert_id,c.run_id,c.created_at,c.created_by
        FROM emergency_event c JOIN event_record e USING (project_id,event_id)
        """;
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;
    private final AuditEventStore audit;
    private final ObjectMapper json;
    private final Clock clock;
    private final boolean sandbox;

    public EmergencyCases(JdbcTemplate jdbc, AuditEventStore audit, ObjectMapper json, Clock clock,
                          @Value("${is3.mode:local}") String mode) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
        this.audit = audit;
        this.json = json;
        this.clock = clock;
        this.sandbox = "sandbox".equals(mode);
    }

    List<Event> list(SessionIdentity identity, String mode) {
        requireMode(mode);
        return named.query(READ + """
            WHERE c.project_id=:project AND c.mode=:mode AND (:all OR e.object_id IN (:objects))
            ORDER BY c.created_at DESC,c.event_id LIMIT 200
            """, scope(identity, mode), EVENT);
    }

    List<AnalysisSource> analysisSources(SessionIdentity identity, String mode) {
        requireMode(mode);
        return named.query("""
            SELECT r.run_id,r.object_id,e.summary,r.service_id,e.source_time::timestamptz
            FROM business_run r JOIN event_record e USING(project_id,event_id)
            WHERE r.project_id=:project AND r.compute='succeeded' AND r.ingest='ready'
              AND (:all OR r.object_id IN (:objects))
              AND (:mode='sandbox' OR e.source<>'sandboxNotice')
              AND EXISTS (SELECT 1 FROM result_record result WHERE result.project_id=r.project_id AND result.run_id=r.run_id)
            ORDER BY e.source_time::timestamptz DESC,r.run_id LIMIT 150
            """, scope(identity, mode), (row, i) -> new AnalysisSource(row.getString(1), row.getString(2),
            row.getString(3), row.getString(4), row.getObject(5, OffsetDateTime.class)));
    }

    @Transactional
    public Event create(SessionIdentity identity, NewEvent input) {
        requireMode(input.mode());
        if ((input.alertId() == null) == (input.runId() == null) || input.runId() != null && input.runId().isBlank()) {
            throw invalid("请选择一条物联告警或已接收的分析成果");
        }
        String project = identity.projectId();
        Source source = source(project, input);
        identity.requireObject(project, source.objectId());
        String summary = input.summary() == null || input.summary().isBlank() ? source.summary() : input.summary().strip();
        if (summary.length() > 1000) throw invalid("事件摘要最多一千字");
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", result -> null,
            "is3:emergency:" + project.length() + ":" + project + ":" + input.mode() + ":"
                + (input.alertId() == null ? "run:" + input.runId() : "alert:" + input.alertId()));
        var existing = jdbc.query(READ + """
            WHERE c.project_id=? AND c.mode=? AND c.alert_id IS NOT DISTINCT FROM ?::uuid
              AND c.run_id IS NOT DISTINCT FROM ?::text
            """, EVENT, project, input.mode(), input.alertId(), input.runId());
        if (!existing.isEmpty()) return existing.getFirst();
        var eventId = "EM-" + UUID.randomUUID();
        String origin = "sandbox".equals(input.mode()) ? "sandboxNotice" : input.alertId() == null ? "manual" : "observation";
        var now = now();
        jdbc.update("""
            INSERT INTO event_record(project_id,event_id,object_id,source_time,summary,source) VALUES (?,?,?,?,?,?)
            """, project, eventId, source.objectId(), source.occurredAt().toInstant().toString(), summary, origin);
        jdbc.update("""
            INSERT INTO emergency_event(project_id,event_id,mode,alert_id,run_id,created_at,created_by) VALUES (?,?,?,?,?,?,?)
            """, project, eventId, input.mode(), input.alertId(), input.runId(), now, identity.principal());
        audit.append(project, eventId, identity.principal(), "emergency.event.create", json.valueToTree(input));
        return new Event(eventId, input.mode(), source.objectId(), summary, source.occurredAt(),
            input.alertId(), input.runId(), now, identity.principal());
    }

    Event requireEvent(SessionIdentity identity, String id, String mode) {
        requireMode(mode);
        var event = jdbc.query(READ + " WHERE c.project_id=? AND c.event_id=? AND c.mode=?",
            EVENT, identity.projectId(), id, mode).stream().findFirst().orElseThrow(EmergencyCases::missing);
        identity.requireObject(identity.projectId(), event.objectId());
        return event;
    }

    List<Plot> plots(SessionIdentity identity, String eventId, String mode) {
        requireEvent(identity, eventId, mode);
        return jdbc.query("""
            SELECT plot_id,kind,label,public.ST_AsGeoJSON(geometry) AS shape,created_at,created_by
            FROM emergency_plot WHERE project_id=? AND event_id=? ORDER BY created_at,plot_id
            """, (row, index) -> new Plot(row.getObject(1, UUID.class), row.getString(2), row.getString(3), decode(row.getString(4)),
            row.getObject(5, OffsetDateTime.class), row.getString(6)), identity.projectId(), eventId);
    }

    @Transactional
    public Plot addPlot(SessionIdentity identity, String eventId, NewPlot input) {
        requireEvent(identity, eventId, input.mode());
        var shape = geometry(input);
        if (input.label() == null || input.label().isBlank() || input.label().strip().length() > 120) {
            throw invalid("标绘名称须为 1 至 120 个字符");
        }
        var valid = jdbc.queryForObject("""
            SELECT public.ST_IsValid(shape) AND public.ST_IsSimple(shape) AND
                CASE WHEN public.ST_GeometryType(shape)='ST_Polygon' THEN public.ST_Area(shape)>0
                     ELSE public.ST_Length(shape)>0 END
            FROM (SELECT public.ST_GeomFromGeoJSON(?) AS shape) data
            """, Boolean.class, shape.toString());
        if (!Boolean.TRUE.equals(valid)) throw invalid("标绘存在重叠、自交或重合节点，请核对坐标");
        var now = now();
        var id = jdbc.queryForObject("""
            INSERT INTO emergency_plot(project_id,event_id,kind,label,geometry,created_at,created_by)
            VALUES (?,?,?,?,public.ST_SetSRID(public.ST_GeomFromGeoJSON(?),4326),?,?) RETURNING plot_id
            """, UUID.class, identity.projectId(), eventId, input.kind(), input.label().strip(), shape.toString(), now, identity.principal());
        audit.append(identity.projectId(), eventId, identity.principal(), "emergency.plot.create",
            json.createObjectNode().put("plotId", id.toString()).put("kind", input.kind()));
        return new Plot(id, input.kind(), input.label().strip(), shape, now, identity.principal());
    }

    private JsonNode geometry(NewPlot input) {
        boolean polygon = "risk".equals(input.kind());
        var vertices = input.vertices();
        if (!polygon && !"route".equals(input.kind()) || vertices == null
            || vertices.size() < (polygon ? 3 : 2) || vertices.size() > 300) {
            throw invalid("风险区需要 3 至 300 个节点，路线需要 2 至 300 个节点");
        }
        var coordinates = new ArrayList<List<Double>>();
        for (var coordinate : vertices) {
            if (coordinate == null || coordinate.size() != 2 || !validNumber(coordinate.get(0), 180)
                || !validNumber(coordinate.get(1), 90)) {
                throw invalid("标绘坐标须使用 WGS 84 经度、纬度");
            }
            if (coordinates.contains(coordinate)) throw invalid("标绘节点须使用不同位置");
            coordinates.add(coordinate);
        }
        if (polygon) coordinates.add(coordinates.getFirst());
        var shape = json.createObjectNode().put("type", polygon ? "Polygon" : "LineString");
        shape.set("coordinates", json.valueToTree(polygon ? List.of(coordinates) : coordinates));
        return shape;
    }

    private Source source(String project, NewEvent input) {
        if (input.alertId() != null) {
            return jdbc.query("""
                SELECT point_id,rule_name,opened_at FROM monitoring_alert WHERE project_id=? AND alert_id=?
                """, (row, i) -> new Source(row.getString(1), row.getString(2), row.getObject(3, OffsetDateTime.class)),
                project, input.alertId()).stream().findFirst().orElseThrow(EmergencyCases::missing);
        }
        return jdbc.query("""
            SELECT r.object_id,e.summary,e.source_time::timestamptz
            FROM business_run r JOIN event_record e USING (project_id,event_id)
            WHERE r.project_id=? AND r.run_id=? AND r.compute='succeeded' AND r.ingest='ready'
              AND (?='sandbox' OR e.source<>'sandboxNotice')
              AND EXISTS (SELECT 1 FROM result_record rr WHERE rr.project_id=r.project_id AND rr.run_id=r.run_id)
            """, (row, i) -> new Source(row.getString(1), row.getString(2), row.getObject(3, OffsetDateTime.class)),
            project, input.runId(), input.mode()).stream().findFirst().orElseThrow(EmergencyCases::missing);
    }

    private void requireMode(String mode) {
        if (!"operational".equals(mode) && !"sandbox".equals(mode)) throw invalid("请选择正式运行或演练沙箱");
        if ("sandbox".equals(mode) && !sandbox) throw new PlatformException(403, "SANDBOX_DISABLED", "当前环境未启用演练沙箱");
    }

    private static Map<String, Object> scope(SessionIdentity identity, String mode) {
        return Map.of("project",identity.projectId(),"mode",mode,"all",identity.allObjects(),"objects",
            identity.objectIds().isEmpty() ? Set.of("") : identity.objectIds());
    }

    private static boolean validNumber(Double coordinate, double bound) {
        return coordinate != null && Double.isFinite(coordinate) && Math.abs(coordinate) <= bound;
    }

    private JsonNode decode(String source) {
        try {
            return json.readTree(source);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("无法读取已保存的标绘", error);
        }
    }

    private OffsetDateTime now() { return OffsetDateTime.now(clock.withZone(ZoneOffset.UTC)); }
    private static PlatformException invalid(String message) { return new PlatformException(400, "INVALID_EMERGENCY_INPUT", message); }
    private static PlatformException missing() { return new PlatformException(404, "NOT_FOUND", "该模式下没有对应事件或可用来源"); }

    record Event(String eventId, String mode, String objectId, String summary, OffsetDateTime sourceTime, UUID alertId,
                 String runId, OffsetDateTime createdAt, String createdBy) {}
    record NewEvent(String mode, UUID alertId, String runId, String summary) {}
    record NewPlot(String mode, String kind, String label, List<List<Double>> vertices) {}
    record Plot(UUID plotId, String kind, String label, JsonNode geometry, OffsetDateTime createdAt, String createdBy) {}
    record AnalysisSource(String runId, String objectId, String summary, String serviceId, OffsetDateTime sourceTime) {}
    private record Source(String objectId, String summary, OffsetDateTime occurredAt) {}
}
