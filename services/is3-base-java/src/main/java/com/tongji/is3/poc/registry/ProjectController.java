package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.PlatformException;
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

    private final ProjectMemberships memberships;

    public ProjectController(HttpServletRequest request, JdbcTemplate jdbc, ObjectMapper json, ProjectMemberships memberships) {
        this.memberships = memberships;
        this.request = request;
        this.jdbc = jdbc;
        this.json = json;
    }

    @Override
    public ResponseEntity<ProjectList> listProjects() {
        var projectIds = SessionIdentity.require(request).projectIds();
        if (projectIds.isEmpty()) {
            return ResponseEntity.ok(new ProjectList(List.of()));
        }
        var projects = List.copyOf(projectIds);
        String places = String.join(",", Collections.nCopies(projects.size(), "?"));
        var rows = jdbc.query("""
            SELECT p.project_id, p.name, p.name_en, p.case_id, p.vertical_datum, p.cell_size_m,
                   s.origin_lon, s.origin_lat, s.local_crs, s.default_view_json
            FROM project p JOIN project_spatial s ON s.project_id = p.project_id
            WHERE p.project_id IN (%s) ORDER BY p.entry_order, p.project_id
            """.formatted(places), (row, index) -> {
            String name = row.getString("name");
            String nameEn = row.getString("name_en");
            return new ProjectSummary(row.getString("project_id"), name,
                nameEn == null || nameEn.isBlank() ? name : nameEn, row.getString("case_id"),
                new ProjectSpatial(row.getBigDecimal("origin_lon"), row.getBigDecimal("origin_lat"),
                    row.getString("local_crs"), row.getString("vertical_datum"), row.getBigDecimal("cell_size_m"),
                    readView(row.getString("default_view_json"))));
        }, projects.toArray());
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
        ProjectSummary created = new ProjectSummary(projectId, name, nameEn,
            caseId,
            new ProjectSpatial(input.originLon(), input.originLat(), localCrs, verticalDatum, cellSize, defaultView));
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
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
