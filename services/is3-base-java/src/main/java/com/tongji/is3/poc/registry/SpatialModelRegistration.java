package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.SpatialAnchor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

@Service
class SpatialModelRegistration {
    private static final double WGS84_SEMI_MAJOR_M = 6_378_137;
    private static final double WGS84_ECCENTRICITY_SQUARED = 0.0066943799901413165;
    private final JdbcTemplate jdbc;
    private final RegistryService registry;
    private final DataServiceAdapter assets;
    private final ObjectMapper json;
    private final AuditEventStore audit;

    SpatialModelRegistration(JdbcTemplate jdbc, RegistryService registry, DataServiceAdapter assets,
                             ObjectMapper json, AuditEventStore audit) {
        this.jdbc = jdbc;
        this.registry = registry;
        this.assets = assets;
        this.json = json;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public Pose get(SessionIdentity identity, String assetId, String version) {
        assets.requireAsset(identity, assetId, version);
        return find(identity.projectId(), assetId, version)
            .orElseThrow(() -> new PlatformException(404, "REGISTRATION_NOT_FOUND", "该模型版本尚未配准"));
    }

    @Transactional
    public Pose save(SessionIdentity identity, String assetId, String version, Change change) {
        if (change == null || change.anchor() == null || change.expectedRevision() == null || change.expectedRevision() < 0)
            throw invalid("anchor");
        var anchor = change.anchor();
        var matrix = matrix(anchor);
        String project = identity.projectId();
        registry.lockProject(project);
        var asset = assets.catalogAsset(identity, assetId, version);
        if (!supported(asset.mediaType(), asset.fileName())) throw invalid("assetId");
        long current = find(project, assetId, version).map(Pose::revision).orElse(0L);
        if (current != change.expectedRevision())
            throw new PlatformException(409, "VERSION_CONFLICT", "模型配准已变更，请重新载入后再保存");
        long revision = current + 1;
        jdbc.update("""
            INSERT INTO spatial_model_registration
              (project_id,asset_id,version,revision,anchor_json,matrix_json,updated_by)
            VALUES (?,?,?,?,?::jsonb,?::jsonb,?) ON CONFLICT (project_id,asset_id,version) DO UPDATE
            SET revision=excluded.revision,anchor_json=excluded.anchor_json,matrix_json=excluded.matrix_json,
                updated_by=excluded.updated_by,updated_at=now()
            """, project, assetId, version, revision, json.valueToTree(anchor).toString(),
            json.valueToTree(matrix).toString(), identity.principal());
        audit.append(project, assetId, identity.principal(), "saveSpatialModelRegistration",
            json.createObjectNode().put("version", version).put("revision", revision));
        return new Pose(revision, anchor, matrix);
    }

    private Optional<Pose> find(String project, String asset, String version) {
        return jdbc.query("""
            SELECT revision,anchor_json::text,matrix_json::text FROM spatial_model_registration
            WHERE project_id=? AND asset_id=? AND version=?
            """, (row, index) -> {
                try {
                    return new Pose(row.getLong(1), json.readValue(row.getString(2), SpatialAnchor.class),
                        json.readValue(row.getString(3), new TypeReference<List<Double>>() {}));
                } catch (JsonProcessingException malformed) {
                    throw new IllegalStateException("模型配准记录无法读取", malformed);
                }
            }, project, asset, version).stream().findFirst();
    }

    private static boolean supported(String mediaType, String name) {
        String filename = name == null ? "" : name.toLowerCase(Locale.ROOT);
        return mediaType.equals("model/gltf-binary") || mediaType.equals("model/gltf+json")
            || mediaType.equals("application/vnd.is3.spatial-bundle+json")
            || filename.endsWith(".gltf") || filename.endsWith(".glb");
    }

    static List<Double> matrix(SpatialAnchor anchor) {
        if (anchor.longitude() == null || anchor.latitude() == null || anchor.heightM() == null) throw invalid("anchor");
        double longitude = Math.toRadians(number(anchor.longitude(), 0, -180, 180, "longitude"));
        double latitude = Math.toRadians(number(anchor.latitude(), 0, -90, 90, "latitude"));
        double height = number(anchor.heightM(), 0, -20_000, 100_000, "heightM")
            + number(anchor.geoidOffsetM(), 0, -250, 250, "geoidOffsetM");
        double heading = Math.toRadians(-number(anchor.headingDeg(), 0, -360, 360, "headingDeg"));
        double pitch = Math.toRadians(-number(anchor.pitchDeg(), 0, -90, 90, "pitchDeg"));
        double roll = Math.toRadians(number(anchor.rollDeg(), 0, -180, 180, "rollDeg"));
        double scale = number(anchor.scale(), 1, 0.000001, 10_000, "scale");
        double slon = Math.sin(longitude), clon = Math.cos(longitude);
        double slat = Math.sin(latitude), clat = Math.cos(latitude);
        double sh = Math.sin(heading), ch = Math.cos(heading);
        double sp = Math.sin(pitch), cp = Math.cos(pitch);
        double sr = Math.sin(roll), cr = Math.cos(roll);

        // Cesium 姿态约定为负 Z 航向、负 Y 俯仰、正 X 横滚。按列保存本地坐标到 ECEF 的矩阵。
        double[][] enu = {{-slon,-slat*clon,clat*clon},{clon,-slat*slon,clat*slon},{0,clat,slat}};
        double[][] rotation = {{ch*cp,ch*sp*sr-sh*cr,ch*sp*cr+sh*sr},
            {sh*cp,sh*sp*sr+ch*cr,sh*sp*cr-ch*sr},{-sp,cp*sr,cp*cr}};
        var matrix = new ArrayList<Double>(16);
        for (int col = 0; col < 3; col++) {
            for (int row = 0; row < 3; row++) {
                double value = enu[row][0]*rotation[0][col] + enu[row][1]*rotation[1][col] + enu[row][2]*rotation[2][col];
                matrix.add(value * scale);
            }
            matrix.add(0.0);
        }
        double primeVertical = WGS84_SEMI_MAJOR_M / Math.sqrt(1 - WGS84_ECCENTRICITY_SQUARED * slat * slat);
        matrix.add((primeVertical + height) * clat * clon);
        matrix.add((primeVertical + height) * clat * slon);
        matrix.add((primeVertical * (1 - WGS84_ECCENTRICITY_SQUARED) + height) * slat);
        matrix.add(1.0);
        return List.copyOf(matrix);
    }

    private static double number(BigDecimal value, double defaultValue, double min, double max, String field) {
        double result = value == null ? defaultValue : value.doubleValue();
        if (!Double.isFinite(result) || result < min || result > max) throw invalid(field);
        return result;
    }

    private static PlatformException invalid(String field) {
        return new PlatformException(422, "INVALID_MODEL_REGISTRATION", "请检查模型格式、坐标或配准参数", List.of(field));
    }

    record Pose(long revision, SpatialAnchor anchor, List<Double> matrix) {}
    record Change(Long expectedRevision, SpatialAnchor anchor) {}
}
