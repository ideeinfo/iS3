package com.tongji.is3.poc.iot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.PointLocation;
import com.tongji.is3.poc.generated.model.PointLocationCoordinate;
import com.tongji.is3.poc.generated.model.SavePointLocation;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PointLocationStore {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final PointPlacementVerifier verifier;
    private final AuditEventStore audit;

    public PointLocationStore(JdbcTemplate jdbc, ObjectMapper json, PointPlacementVerifier verifier, AuditEventStore audit) {
        this.jdbc = jdbc;
        this.json = json;
        this.verifier = verifier;
        this.audit = audit;
    }

    public List<PointLocation> list(SessionIdentity identity) {
        return jdbc.query("""
            SELECT point_id, bim_element_id, coordinate_json, revision
            FROM measurement_point_location WHERE project_id=? ORDER BY point_id
            """, this::location, identity.projectId()).stream()
            .filter(point -> identity.allObjects() || identity.objectIds().contains(point.pointId()))
            .toList();
    }

    @Transactional
    public PointLocation save(SessionIdentity identity, String pointId, SavePointLocation input) {
        if (!identity.roles().contains("iot_engineer"))
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "保存位置需要物联接入工程师岗位");
        String project = identity.projectId();
        identity.requireObject(project, pointId);
        verifier.check(identity, pointId, input);
        var point = jdbc.queryForList("""
            SELECT object_id FROM facility WHERE project_id=? AND object_id=? AND kind IN ('point','monitor_point')
            FOR UPDATE
            """, String.class, project, pointId);
        if (point.isEmpty())
            throw new PlatformException(404, "NOT_FOUND", "未找到此台账测点");
        var previous = jdbc.query("""
            SELECT point_id, bim_element_id, coordinate_json, revision
            FROM measurement_point_location WHERE project_id=? AND point_id=?
            """, this::location, project, pointId).stream().findFirst().orElse(null);
        long base = previous == null ? 0 : previous.revision();
        if (input.expectedRevision() == null || input.expectedRevision() != base)
            throw new PlatformException(409, "POINT_LOCATION_CONFLICT", "测点位置已更新，请重新载入");

        var next = new PointLocation(pointId, input.coordinate(), base + 1, input.bimElementId());
        jdbc.update("""
            INSERT INTO measurement_point_location(project_id,point_id,bim_element_id,coordinate_json,revision)
            VALUES (?,?,?,?,?)
            ON CONFLICT (project_id,point_id) DO UPDATE SET bim_element_id=EXCLUDED.bim_element_id,
                coordinate_json=EXCLUDED.coordinate_json, revision=EXCLUDED.revision
            """, project, pointId, next.bimElementId(), json.valueToTree(next.coordinate()).toString(), next.revision());
        var detail = json.createObjectNode();
        if (previous != null) detail.set("before", json.valueToTree(previous));
        detail.set("after", json.valueToTree(next));
        audit.append(project, pointId, identity.principal(), "savePointLocation", detail);
        return next;
    }

    private PointLocation location(ResultSet row, int index) throws SQLException {
        return new PointLocation(row.getString("point_id"),
            IotDefinitions.decode(json, row.getString("coordinate_json"), PointLocationCoordinate.class),
            row.getLong("revision"), row.getString("bim_element_id"));
    }
}
