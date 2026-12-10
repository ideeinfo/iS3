package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.AssetRef;
import com.tongji.is3.poc.generated.model.FacilityZoneProfile;
import com.tongji.is3.poc.generated.model.SaveFacilityZoneProfileRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

@Service
public class FacilityZoneService {
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private final JdbcTemplate jdbc;
    private final DataServiceAdapter assets;
    private final ObjectMapper json;
    private final Clock clock;
    private final AuditEventStore audit;

    public FacilityZoneService(JdbcTemplate jdbc, DataServiceAdapter assets, ObjectMapper json,
                               Clock clock, AuditEventStore audit) {
        this.jdbc = jdbc;
        this.assets = assets;
        this.json = json;
        this.clock = clock;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public List<FacilityZoneProfile> listZones(SessionIdentity identity, String facilityId) {
        String project = identity.projectId();
        if (facilityId != null && !facilityId.isBlank()) {
            identity.requireObject(project, facilityId);
        }
        var now = clock.instant().atOffset(ZoneOffset.UTC);
        var rows = jdbc.query("""
            WITH RECURSIVE lineage(zone_id, current_id, depth, path) AS (
              SELECT f.object_id, f.object_id, 0, ARRAY[f.object_id]
              FROM facility f
              WHERE f.project_id = ? AND f.kind = 'zone'
              UNION ALL
              SELECT l.zone_id, r.parent_id, l.depth + 1, l.path || r.parent_id
              FROM lineage l
              JOIN object_relation r ON r.project_id = ? AND r.child_id = l.current_id
                AND r.valid_from::timestamptz <= ? AND (r.valid_to IS NULL OR r.valid_to::timestamptz > ?)
              WHERE NOT (r.parent_id = ANY(l.path)) AND l.depth < 16
            ),
            zone_facility AS (
              SELECT DISTINCT ON (l.zone_id) l.zone_id, f.object_id AS facility_id, f.label AS facility_name
              FROM lineage l
              JOIN facility f ON f.project_id = ? AND f.object_id = l.current_id AND f.kind = 'facility'
              WHERE l.depth > 0
              ORDER BY l.zone_id, l.depth ASC
            ),
            direct_parent AS (
              SELECT DISTINCT ON (r.child_id) r.child_id, r.parent_id
              FROM object_relation r
              WHERE r.project_id = ? AND r.valid_from::timestamptz <= ?
                AND (r.valid_to IS NULL OR r.valid_to::timestamptz > ?)
              ORDER BY r.child_id, r.valid_from::timestamptz DESC
            )
            SELECT f.object_id, f.label, dp.parent_id, zf.facility_id, zf.facility_name,
                   p.crs, p.vertical_datum, p.boundary_source, p.source_asset_id, p.source_asset_version,
                   p.source_feature_id, p.area_m2, p.geometry_json::text, COALESCE(p.revision, 0),
                   p.updated_by, p.updated_at
            FROM facility f
            LEFT JOIN direct_parent dp ON dp.child_id = f.object_id
            LEFT JOIN zone_facility zf ON zf.zone_id = f.object_id
            LEFT JOIN facility_zone_profile p ON p.project_id = f.project_id AND p.object_id = f.object_id
            WHERE f.project_id = ? AND f.kind = 'zone'
            ORDER BY zf.facility_id NULLS LAST, f.object_id
            """, (rs, idx) -> {
            String sourceAssetId = rs.getString(9);
            String sourceAssetVer = rs.getString(10);
            AssetRef sourceAsset = sourceAssetId != null && sourceAssetVer != null
                ? new AssetRef(sourceAssetId, sourceAssetVer) : null;
            String sourceStr = rs.getString(8);
            FacilityZoneProfile.BoundarySourceEnum boundarySource = sourceStr == null ? null
                : FacilityZoneProfile.BoundarySourceEnum.fromValue(sourceStr);
            Object areaObj = rs.getObject(12);
            Double areaM2 = areaObj == null ? null : ((Number) areaObj).doubleValue();
            String geomText = rs.getString(13);
            Map<String, Object> geometry = geomText == null ? null : parseMap(geomText);
            OffsetDateTime updatedAt = rs.getObject(16, OffsetDateTime.class);
            return new FacilityZoneProfile(
                rs.getString(1),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                rs.getString(5),
                rs.getString(6),
                rs.getString(7),
                boundarySource,
                sourceAsset,
                rs.getString(11),
                areaM2,
                geometry,
                rs.getLong(14),
                rs.getString(15),
                updatedAt
            );
        }, project, project, now, now, project, project, now, now, project);

        return rows.stream()
            .filter(z -> identity.allObjects() || identity.objectIds().contains(z.objectId()))
            .filter(z -> facilityId == null || facilityId.isBlank() || facilityId.equals(z.facilityId()))
            .toList();
    }

    @Transactional
    public FacilityZoneProfile saveProfile(SessionIdentity identity, String objectId, SaveFacilityZoneProfileRequest body) {
        String project = identity.projectId();
        identity.requireObject(project, objectId);
        if (!identity.roles().contains("project_admin")) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "维护设施分区空间范围需要工程与数据管理员岗位");
        }
        var kind = jdbc.query("""
            SELECT kind FROM facility WHERE project_id = ? AND object_id = ?
            """, (rs, idx) -> rs.getString(1), project, objectId).stream().findFirst().orElse(null);
        if (!"zone".equals(kind)) {
            throw new PlatformException(422, "INVALID_ZONE_OBJECT", "目标对象不存在或不是设施分区（zone）类别");
        }
        String facilityId = findAncestorFacility(project, objectId);
        if (facilityId == null) {
            throw new PlatformException(422, "INVALID_ZONE_OBJECT", "设施分区必须归属于当前工程的已登记设施");
        }
        if (!(body.geometry() instanceof Map<?, ?> geomMap) || geomMap.isEmpty()) {
            throw new PlatformException(422, "INVALID_ZONE_GEOMETRY", "请提供有效的分区空间范围几何定义");
        }
        String sourceAssetId = null;
        String sourceAssetVer = null;
        if (body.sourceAsset() != null) {
            assets.requireAsset(identity, body.sourceAsset().assetId(), body.sourceAsset().version());
            sourceAssetId = body.sourceAsset().assetId();
            sourceAssetVer = body.sourceAsset().version();
        }
        long expected = body.expectedRevision();
        long current = jdbc.query("""
            SELECT revision FROM facility_zone_profile WHERE project_id = ? AND object_id = ? FOR UPDATE
            """, (rs, idx) -> rs.getLong(1), project, objectId).stream().findFirst().orElse(0L);
        if (current != expected) {
            throw new PlatformException(409, "ZONE_PROFILE_CONFLICT", "设施分区空间资料已被更新，请刷新后重试");
        }
        long nextRevision = expected + 1;
        String geometryJson = writeJson(body.geometry());
        OffsetDateTime now = clock.instant().atOffset(ZoneOffset.UTC);
        if (current == 0L) {
            jdbc.update("""
                INSERT INTO facility_zone_profile(
                    project_id, object_id, crs, vertical_datum, boundary_source,
                    source_asset_id, source_asset_version, source_feature_id, area_m2,
                    geometry_json, revision, updated_by, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?)
                """, project, objectId, body.crs().strip(), blankToNull(body.verticalDatum()),
                body.boundarySource().getValue(), sourceAssetId, sourceAssetVer,
                blankToNull(body.sourceFeatureId()), body.areaM2(), geometryJson, nextRevision,
                identity.principal(), now);
        } else {
            int updated = jdbc.update("""
                UPDATE facility_zone_profile
                SET crs = ?, vertical_datum = ?, boundary_source = ?,
                    source_asset_id = ?, source_asset_version = ?, source_feature_id = ?,
                    area_m2 = ?, geometry_json = ?::jsonb, revision = ?, updated_by = ?, updated_at = ?
                WHERE project_id = ? AND object_id = ? AND revision = ?
                """, body.crs().strip(), blankToNull(body.verticalDatum()),
                body.boundarySource().getValue(), sourceAssetId, sourceAssetVer,
                blankToNull(body.sourceFeatureId()), body.areaM2(), geometryJson, nextRevision,
                identity.principal(), now, project, objectId, expected);
            if (updated != 1) {
                throw new PlatformException(409, "ZONE_PROFILE_CONFLICT", "设施分区空间资料已被更新，请刷新后重试");
            }
        }
        var auditPayload = json.createObjectNode()
            .put("objectId", objectId)
            .put("facilityId", facilityId)
            .put("crs", body.crs().strip())
            .put("boundarySource", body.boundarySource().getValue())
            .put("revision", nextRevision);
        if (sourceAssetId != null) {
            auditPayload.put("sourceAssetId", sourceAssetId).put("sourceAssetVersion", sourceAssetVer);
        }
        audit.append(project, objectId, identity.principal(), "facilityZoneProfileSaved", auditPayload);
        return listZones(identity, facilityId).stream()
            .filter(z -> objectId.equals(z.objectId()))
            .findFirst()
            .orElseThrow(() -> new IllegalStateException("Saved facility zone profile missing"));
    }

    public String findAncestorFacility(String project, String objectId) {
        var now = clock.instant().atOffset(ZoneOffset.UTC);
        return jdbc.query("""
            WITH RECURSIVE lineage(current_id, depth, path) AS (
              SELECT CAST(? AS text), 0, ARRAY[CAST(? AS text)]
              UNION ALL
              SELECT r.parent_id, l.depth + 1, l.path || r.parent_id
              FROM lineage l
              JOIN object_relation r ON r.project_id = ? AND r.child_id = l.current_id
                AND r.valid_from::timestamptz <= ? AND (r.valid_to IS NULL OR r.valid_to::timestamptz > ?)
              WHERE NOT (r.parent_id = ANY(l.path)) AND l.depth < 16
            )
            SELECT f.object_id
            FROM lineage l
            JOIN facility f ON f.project_id = ? AND f.object_id = l.current_id AND f.kind = 'facility'
            WHERE l.depth > 0
            ORDER BY l.depth ASC
            LIMIT 1
            """, (rs, idx) -> rs.getString(1), objectId, objectId, project, now, now, project)
            .stream().findFirst().orElse(null);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private Map<String, Object> parseMap(String value) {
        try {
            return json.readValue(value, MAP_TYPE);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Invalid persisted zone geometry JSON", error);
        }
    }

    private String writeJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new PlatformException(422, "INVALID_ZONE_GEOMETRY", "分区几何 JSON 序列化失败");
        }
    }
}
