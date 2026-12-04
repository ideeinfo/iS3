package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static com.tongji.is3.poc.registry.OfficialProjects.BRIDGE;
import static com.tongji.is3.poc.registry.OfficialProjects.SIPING;

@Component
class OfficialCaseRegistry {
    private static final String BRIDGE_FOLDER = "01_桥梁监测官方案例/";
    private static final String BUILDING_FOLDER = "02_建筑能耗官方案例/";
    private static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    private static final List<AssetSource> ASSETS = List.of(
        new AssetSource(BRIDGE, "BRIDGE-FBX", BRIDGE_FOLDER + "桥梁.fbx", "application/octet-stream"),
        new AssetSource(BRIDGE, "BRIDGE-CRACK-FBX", BRIDGE_FOLDER + "裂缝监测点.FBX", "application/octet-stream"),
        new AssetSource(BRIDGE, "BRIDGE-CRACK-XLSX", BRIDGE_FOLDER + "裂缝监测点数据表.xlsx", XLSX),
        new AssetSource(SIPING, "BUILDINGS-FBX", BUILDING_FOLDER + "四平路建筑.FBX", "application/octet-stream"),
        new AssetSource(SIPING, "BUILDINGS-XLSX", BUILDING_FOLDER + "建筑数据.xlsx", XLSX),
        new AssetSource(SIPING, "BUILDINGS-ANNUAL-XLSX", BUILDING_FOLDER + "建筑年度电量数据.xlsx", XLSX));

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final OfficialExcelParser parser;

    OfficialCaseRegistry(JdbcTemplate jdbc, ObjectMapper json, OfficialExcelParser parser) {
        this.jdbc = jdbc;
        this.json = json;
        this.parser = parser;
    }

    void load(Path source) throws IOException {
        Path root = source.toRealPath();
        Map<String, JsonNode> manifest = new HashMap<>();
        JsonNode entries = json.readTree(root.resolve("DATASET_MANIFEST.json").toFile()).required("files");
        for (JsonNode entry : entries) {
            manifest.put(entry.required("relativePath").asText(), entry);
        }
        Map<String, Path> registered = new HashMap<>();
        for (AssetSource descriptor : ASSETS) {
            JsonNode entry = manifest.get(descriptor.path());
            Path path = root.resolve(descriptor.path()).toRealPath();
            if (entry == null || !path.startsWith(root)) {
                throw new IOException("官方样本未在清单声明：" + descriptor.path());
            }
            long size = entry.required("byteSize").asLong();
            String sha256 = entry.required("sha256").asText();
            if (Files.size(path) != size || !sha256.equals(sha256(path))) {
                throw new IOException("官方样本的字节数或 SHA-256 不一致：" + descriptor.path());
            }
            jdbc.update("""
                INSERT INTO asset_version (project_id, asset_id, version, media_type, byte_size, sha256, storage_key, scope)
                VALUES (?, ?, '1', ?, ?, ?, ?, 'sandbox')
                ON CONFLICT (project_id, asset_id, version) DO NOTHING
                """, descriptor.project().id(), descriptor.id(), descriptor.mediaType(), size, sha256, "official:" + descriptor.path());
            registered.put(descriptor.id(), path);
        }
        seedBridge(registered.get("BRIDGE-CRACK-XLSX"));
        seedBuildings(registered.get("BUILDINGS-XLSX"), registered.get("BUILDINGS-ANNUAL-XLSX"));
    }

    private void seedBridge(Path workbook) throws IOException {
        for (OfficialExcelParser.SourceRow row : read(workbook)) {
            String id = required(row, "monCode");
            String label = required(row, "monName");
            String type = required(row, "monType");
            var attributes = json.createObjectNode().put("monCode", id).put("monName", label)
                .put("monType", "裂缝".equals(type) ? "mon_crack" : type).put("monTypeLabel", type)
                .put("deviceCode", required(row, "deviceCode"))
                .put("sourceAssetId", "BRIDGE-CRACK-XLSX").put("sourceRowNo", row.rowNo());
            recordObject(BRIDGE.id(), id, "point", label, "BRG-01", attributes);
        }
    }

    void seedCampus() {
        recordObject(SIPING.id(), "AREA-SPL", "area", "四平路建筑能耗核算范围", null, json.createObjectNode());
        recordObject(SIPING.id(), "CAMPUS-SIPING", "area", "同济大学四平路校区", "AREA-SPL",
            json.createObjectNode().put("crs", "ENU")
                .put("originLon", new BigDecimal("121.49563")).put("originLat", new BigDecimal("31.285377")));
    }

    private void seedBuildings(Path master, Path annual) throws IOException {
        Map<String, ObjectNode> electricity = new HashMap<>();
        for (OfficialExcelParser.SourceRow row : read(annual)) {
            String id = required(row, "building_id");
            ObjectNode years = electricity.computeIfAbsent(id, ignored -> json.createObjectNode());
            String year = required(row, "year");
            if (years.has(year)) {
                throw new IOException("官方用电量表包含重复楼栋与年度：" + id + " " + year);
            }
            years.put(year, new BigDecimal(required(row, "year_electricity")));
        }
        for (OfficialExcelParser.SourceRow row : read(master)) {
            String id = required(row, "building_id");
            String label = required(row, "building_name");
            var attributes = json.createObjectNode().put("building_id", id).put("building_name", label)
                .put("building_year", Integer.parseInt(required(row, "building_year")))
                .put("building_area", new BigDecimal(required(row, "building_area")))
                .put("sourceAssetId", "BUILDINGS-XLSX").put("sourceRowNo", row.rowNo());
            attributes.set("annualElectricityKwh", electricity.getOrDefault(id, json.createObjectNode()));
            attributes.put("annualElectricityAssetId", "BUILDINGS-ANNUAL-XLSX");
            recordObject(SIPING.id(), id, "facility", label, "CAMPUS-SIPING", attributes);
            recordObject(SIPING.id(), "METER-" + id, "point", label + "电表", id,
                json.createObjectNode().put("deviceCode", id));
        }
    }

    private void recordObject(String project, String id, String kind, String name, String parent, ObjectNode attributes) {
        jdbc.update("""
            INSERT INTO facility (project_id, object_id, kind, label) VALUES (?, ?, ?, ?)
            ON CONFLICT (project_id, object_id) DO NOTHING
            """, project, id, kind, name);
        if (parent != null) {
            jdbc.update("""
                INSERT INTO object_relation (project_id, child_id, parent_id, valid_from)
                VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING
                """, project, id, parent, RegistryService.UTC_MICROS.format(Instant.EPOCH));
        }
        jdbc.update("""
            INSERT INTO config_version (project_id, config_id, version, kind, state, config_json)
            VALUES (?, ?, '1', 'object_attributes', 'published', ?)
            ON CONFLICT (project_id, config_id, version) DO NOTHING
            """, project, "object-attrs:" + id, attributes.toString());
    }

    private List<OfficialExcelParser.SourceRow> read(Path path) throws IOException {
        try (var source = Files.newInputStream(path)) {
            return parser.parse(source);
        }
    }

    private static String required(OfficialExcelParser.SourceRow row, String field) throws IOException {
        String value = row.values().get(field);
        if (value == null || value.isBlank()) {
            throw new IOException("官方台账第 " + row.rowNo() + " 行缺少 " + field);
        }
        return value;
    }

    private static String sha256(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var input = new DigestInputStream(Files.newInputStream(file), digest)) {
                input.transferTo(OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    private record AssetSource(OfficialProjects project, String id, String path, String mediaType) {}
}
