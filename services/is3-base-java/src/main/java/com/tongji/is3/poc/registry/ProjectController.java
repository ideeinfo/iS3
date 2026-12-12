package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.common.AuditEventStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.tongji.is3.poc.generated.api.ProjectsApi;
import com.tongji.is3.poc.generated.model.CreateProjectRequest;
import com.tongji.is3.poc.generated.model.ProjectList;
import com.tongji.is3.poc.generated.model.ProjectSpatial;
import com.tongji.is3.poc.generated.model.ProjectSummary;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

@RestController
public class ProjectController implements ProjectsApi {
    private static final Pattern PROJECT_ID_PATTERN = Pattern.compile("^[A-Z0-9][A-Z0-9_-]{2,31}$");
    private final HttpServletRequest request;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    private static final String SUMMARY = """
        SELECT p.project_id, p.name, p.name_en, p.case_id, p.vertical_datum, p.cell_size_m,
               p.status, p.description, p.is_protected, p.archived_at,
               s.origin_lon, s.origin_lat, s.local_crs, s.default_view_json, s.origin_alt, s.default_radius_m
        FROM project p JOIN project_spatial s ON s.project_id = p.project_id
        """;
    private final ProjectMemberships memberships;
    private final AuditEventStore audit;

    ProjectController(HttpServletRequest request, JdbcTemplate jdbc, ObjectMapper json, ProjectMemberships memberships) {
        this(request, jdbc, json, memberships, new AuditEventStore(jdbc, java.time.Clock.systemUTC()));
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ProjectController(HttpServletRequest request, JdbcTemplate jdbc, ObjectMapper json,
                             ProjectMemberships memberships, AuditEventStore audit) {
        this.memberships = memberships;
        this.audit = audit;
        this.request = request;
        this.jdbc = jdbc;
        this.json = json;
    }

    public ResponseEntity<ProjectList> listProjects() {
        return listProjects(false);
    }

    @Override
    public ResponseEntity<ProjectList> listProjects(Boolean includeArchived) {
        var projectIds = SessionIdentity.require(request).projectIds();
        if (projectIds.isEmpty()) {
            return ResponseEntity.ok(new ProjectList(List.of()));
        }
        var projects = List.copyOf(projectIds);
        String places = String.join(",", Collections.nCopies(projects.size(), "?"));
        String filter = Boolean.TRUE.equals(includeArchived) ? "" : " AND p.status='active'";
        var rows = jdbc.query(SUMMARY + " WHERE p.project_id IN (" + places + ")" + filter
            + " ORDER BY p.entry_order, p.project_id", this::summarize, projects.toArray());
        return ResponseEntity.ok(new ProjectList(rows));
    }

    @Override
    @Transactional
    public ResponseEntity<ProjectSummary> createProject(CreateProjectRequest input) {
        SessionIdentity identity = SessionIdentity.require(request);
        if (input == null || input.projectId() == null || !PROJECT_ID_PATTERN.matcher(input.projectId()).matches()) {
            throw new PlatformException(422, "INVALID_PROJECT", "项目编号须为 3～32 位大写字母、数字、下划线或连字符");
        }
        if (input.originLon() == null || input.originLat() == null
            || input.originLon().doubleValue() < -180.0 || input.originLon().doubleValue() > 180.0
            || input.originLat().doubleValue() < -90.0 || input.originLat().doubleValue() > 90.0) {
            throw new PlatformException(422, "INVALID_SPATIAL", "经纬度超出 WGS84 合法范围（经度 -180..180，纬度 -90..90）");
        }
        String projectId = input.projectId().strip();
        String name = input.name().strip();
        String nameEn = input.nameEn() == null || input.nameEn().isBlank() ? name : input.nameEn().strip();
        if (!SetupValidation.validCaseLabel(input.caseId())) {
            throw new PlatformException(422, "INVALID_PROJECT", "请填写 1 至 80 个字符的业务标签", List.of("caseId"));
        }
        String caseId = input.caseId().strip();
        if (input.localCrs() == null || input.localCrs().isBlank() || input.verticalDatum() == null || input.verticalDatum().isBlank()) {
            throw new PlatformException(422, "INVALID_SPATIAL", "请填写局部坐标系和高程基准", List.of("localCrs", "verticalDatum"));
        }
        String localCrs = input.localCrs().strip();
        String verticalDatum = input.verticalDatum().strip();
        BigDecimal cellSize = input.cellSizeM();
        Map<String, Object> defaultView = defaultViewMap();
        if (input.defaultView() instanceof Map<?, ?> rawMap && !rawMap.isEmpty()) {
            Map<String, Object> normalized = new LinkedHashMap<>();
            rawMap.forEach((k, v) -> normalized.put(String.valueOf(k), v));
            defaultView = normalized;
        }
        String viewJson = writeView(defaultView);
        try {
            jdbc.update("""
                INSERT INTO project (project_id, name, name_en, case_id, vertical_datum, cell_size_m)
                VALUES (?, ?, ?, ?, ?, ?)
                """, projectId, name, nameEn, caseId, verticalDatum,
                cellSize == null ? null : cellSize.doubleValue());
        } catch (DuplicateKeyException duplicate) {
            throw new PlatformException(409, "VERSION_CONFLICT", "项目编号已存在：" + projectId);
        }
        jdbc.update("""
            INSERT INTO project_spatial (project_id, origin_lon, origin_lat, local_crs, default_view_json)
            VALUES (?, ?, ?, ?, ?)
            """, projectId, input.originLon().doubleValue(), input.originLat().doubleValue(), localCrs, viewJson);
        String rootAreaId = "AREA-" + projectId;
        jdbc.update("""
            INSERT INTO facility (project_id, object_id, kind, label)
            VALUES (?, ?, 'area', ?)
            ON CONFLICT (project_id, object_id) DO NOTHING
            """, projectId, rootAreaId, name + " 总区");
        memberships.grantCreator(projectId, identity.principal());
        return ResponseEntity.status(HttpStatus.CREATED).body(summary(projectId));
    }

    @PutMapping("/projects/{projectId}")
    @Transactional
    public ProjectSummary updateProject(@PathVariable String projectId, @RequestBody JsonNode input) {
        var identity = lockProject(projectId);
        if (!"active".equals(summary(projectId).status()))
            throw new PlatformException(409, "PROJECT_ARCHIVED", "工程已归档，请先恢复工程");
        String name = required(input.path("name").textValue(), "name", 160);
        String nameEn = input.hasNonNull("nameEn") ? required(input.get("nameEn").textValue(), "nameEn", 160) : null;
        String description = input.path("description").textValue();
        if (description != null && description.length() > 4000) throw invalid("description");
        String crs = input.hasNonNull("crsCode") ? required(input.get("crsCode").textValue(), "crsCode", 120) : null;
        Double lon = coordinate(input, "originLon", -180, 180);
        Double lat = coordinate(input, "originLat", -90, 90);
        Double alt = coordinate(input, "originAlt", -Double.MAX_VALUE, Double.MAX_VALUE);
        Double radius = coordinate(input, "defaultRadiusM", Math.nextUp(0d), Double.MAX_VALUE);
        jdbc.update("""
            UPDATE project SET name=?,name_en=COALESCE(?,name_en),
                description=CASE WHEN ? THEN ? ELSE description END WHERE project_id=?
            """, name, nameEn, input.has("description"), description, projectId);
        jdbc.update("""
            UPDATE project_spatial SET local_crs=COALESCE(?,local_crs),origin_lon=COALESCE(?,origin_lon),
                origin_lat=COALESCE(?,origin_lat),origin_alt=CASE WHEN ? THEN ? ELSE origin_alt END,
                default_radius_m=CASE WHEN ? THEN ? ELSE default_radius_m END WHERE project_id=?
            """, crs, lon, lat, input.has("originAlt"), alt, input.has("defaultRadiusM"), radius, projectId);
        audit.append(projectId, projectId, identity.principal(), "updateProject", json.createObjectNode().put("name", name));
        return summary(projectId);
    }

    @PostMapping("/projects/{projectId}/archive")
    @Transactional
    public ProjectSummary archiveProject(@PathVariable String projectId) {
        var identity = lockProject(projectId);
        var project = summary(projectId);
        if (Boolean.TRUE.equals(project.isProtected())) {
            throw new PlatformException(403, "PROTECTED_PROJECT", "官方示范工程已锁定，不能归档");
        }
        if (jdbc.update("""
            UPDATE project SET status='archived',archived_at=now(),archived_by=?
            WHERE project_id=? AND status='active'
            """, identity.principal(), projectId) > 0) {
            audit.append(projectId, projectId, identity.principal(), "archiveProject", json.createObjectNode());
        }
        return summary(projectId);
    }

    @PostMapping("/projects/{projectId}/restore")
    @Transactional
    public ProjectSummary restoreProject(@PathVariable String projectId) {
        var identity = lockProject(projectId);
        if (jdbc.update("""
            UPDATE project SET status='active',archived_at=NULL,archived_by=NULL
            WHERE project_id=? AND status='archived'
            """, projectId) > 0) {
            audit.append(projectId, projectId, identity.principal(), "restoreProject", json.createObjectNode());
        }
        return summary(projectId);
    }

    private SessionIdentity lockProject(String projectId) {
        var identity = SessionIdentity.require(request);
        if (!identity.projectIds().contains(projectId) || !identity.roles().contains("project_admin")
            || !Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM user_account_project g JOIN user_account a USING(account_id)
                WHERE g.project_id=? AND g.account_id=? AND a.status='active'
                    AND jsonb_exists(a.allowed_roles_json::jsonb,'project_admin')
                    AND (g.project_roles_json IS NULL OR jsonb_exists(g.project_roles_json,'project_admin')))
                """, Boolean.class, projectId, identity.principal()))) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "当前会话无此工程的管理权限");
        }
        jdbc.queryForObject("SELECT project_id FROM project WHERE project_id=? FOR NO KEY UPDATE",
            String.class, projectId);
        return identity;
    }

    private ProjectSummary summary(String projectId) {
        return jdbc.queryForObject(SUMMARY + " WHERE p.project_id=?", this::summarize, projectId);
    }

    private ProjectSummary summarize(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        String name = row.getString("name");
        String english = row.getString("name_en");
        var spatial = new ProjectSpatial(row.getBigDecimal("origin_lon"), row.getBigDecimal("origin_lat"),
            row.getString("local_crs"), row.getString("vertical_datum"), row.getBigDecimal("cell_size_m"),
            readView(row.getString("default_view_json")), row.getBigDecimal("origin_alt"),
            row.getBigDecimal("default_radius_m"));
        return new ProjectSummary(row.getString("project_id"), name,
            english == null || english.isBlank() ? name : english, row.getString("case_id"), spatial,
            row.getString("status"), row.getString("description"), row.getBoolean("is_protected"),
            row.getObject("archived_at", java.time.OffsetDateTime.class));
    }

    private static String required(String value, String field, int limit) {
        if (value == null || value.isBlank() || value.strip().length() > limit) throw invalid(field);
        return value.strip();
    }

    private static Double coordinate(JsonNode input, String field, double min, double max) {
        var value = input.path(field);
        if (value.isMissingNode() || value.isNull()) return null;
        if (!value.isNumber() || !Double.isFinite(value.asDouble()) || value.asDouble() < min || value.asDouble() > max) {
            throw invalid(field);
        }
        return value.asDouble();
    }

    private static PlatformException invalid(String field) {
        return new PlatformException(400, "INVALID_PROJECT", "请检查工程名称与空间基准", List.of(field));
    }

    private static Map<String, Object> defaultViewMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("center", List.of(0, 0, 20));
        map.put("zoom", 16);
        return map;
    }

    private Map<String, Object> readView(String value) {
        try {
            return json.readValue(value, new TypeReference<>() {});
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("项目默认视图格式无效", error);
        }
    }

    private String writeView(Map<String, Object> value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new PlatformException(422, "INVALID_SPATIAL", "默认视点配置格式无效");
        }
    }
}
