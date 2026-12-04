package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;

import static com.tongji.is3.poc.registry.OfficialProjects.BRIDGE;
import static com.tongji.is3.poc.registry.OfficialProjects.SHATIN;
import static com.tongji.is3.poc.registry.OfficialProjects.SIPING;

@Component
@Order(0)
@ConditionalOnProperty(prefix = "is3.seed", name = "enabled", havingValue = "true")
public class RegistryDemoBootstrap implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Path sampleRoot;
    private final Path officialRoot;
    private final String mode;
    private final OfficialCaseRegistry officialCases;

    public RegistryDemoBootstrap(JdbcTemplate jdbc, ObjectMapper json, OfficialCaseRegistry officialCases,
                                 @Value("${is3.seed.sample-root:/samples}") String sampleRoot,
                                 @Value("${is3.seed.official-case-root:}") String officialRoot,
                                 @Value("${is3.mode:local}") String mode) {
        this.jdbc = jdbc;
        this.json = json;
        this.sampleRoot = Path.of(sampleRoot);
        this.officialRoot = officialRoot.isBlank() ? null : Path.of(officialRoot);
        this.mode = mode;
        this.officialCases = officialCases;
    }

    @Override
    @Transactional(rollbackFor = IOException.class)
    public void run(ApplicationArguments args) throws IOException {
        if (!"sandbox".equals(mode)) {
            throw new IllegalStateException("示范数据初始化要求沙箱模式");
        }
        JsonNode sample = read("case.json");
        seedObject(SHATIN, sample.required("root"));
        for (JsonNode object : sample.required("seedObjects")) {
            if (!Set.of("BRG-01", "SPAN-01").contains(object.required("objectId").asText())) {
                seedObject(SHATIN, object);
            }
        }
        // Complete the original demonstration ledger once using the same approved source rows as the import example.
        if (jdbc.update("""
            INSERT INTO config_version (project_id,config_id,version,kind,state,config_json)
            VALUES (?, 'seed:approved-ledger', '1','seed','published','{}')
            ON CONFLICT DO NOTHING
            """, SHATIN.id()) == 1) {
            var approved = new HashSet<Integer>();
            sample.required("approvedRows").forEach(row -> approved.add(row.intValue()));
            for (JsonNode row : sample.required("cleanRows")) {
                if (approved.contains(row.required("rowNo").intValue()) && !Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT EXISTS(SELECT 1 FROM facility WHERE project_id=? AND object_id=?)", Boolean.class,
                    SHATIN.id(), row.required("objectId").asText()))) seedObject(SHATIN, row);
            }
        }
        recordObject(BRIDGE, "AREA-BRIDGE", "area", "桥梁结构监测范围", null);
        recordObject(BRIDGE, "BRG-01", "facility", "监测桥梁", "AREA-BRIDGE");
        recordObject(BRIDGE, "SPAN-01", "component", "中跨梁段", "BRG-01");
        officialCases.seedCampus();
        JsonNode assets = read("assets.json");
        JsonNode projectAssets = read("project-assets.json");
        JsonNode template = sample.required("registryTemplate");
        for (OfficialProjects project : OfficialProjects.values()) {
            seedProjectAssets(project, assets, projectAssets.required(project.id()));
            ProjectSetupRegistry.adoptSeed(jdbc, project.id());
            JsonNode upgrade = projectAssets.required(project.id()).path("setupUpgrade");
            if (upgrade.isObject()) ProjectSetupRegistry.advanceSeed(jdbc, project.id(), upgrade);
            for (JsonNode step : projectAssets.required(project.id()).path("setupUpgrades"))
                ProjectSetupRegistry.advanceSeed(jdbc, project.id(), step);
            jdbc.update("""
                INSERT INTO config_version (project_id, config_id, version, kind, state, config_json)
                VALUES (?, ?, ?, 'registry_template', 'published', ?)
                ON CONFLICT (project_id, config_id, version) DO NOTHING
                """, project.id(), template.required("templateId").asText(), template.required("version").asText(), template.toString());
        }
        seedShatinDictionary(sample);
        if (officialRoot != null) {
            officialCases.load(officialRoot);
            seedOfficialProduct(BRIDGE, "PROD-BRIDGE-CRACK", "mon_crack_width", "裂缝宽度采集",
                "CRACK-MM", "crackWidth", "mm");
            seedOfficialProduct(SIPING, "PROD-CAMPUS-ENERGY", "mon_building_energy", "建筑电量采集",
                "ENERGY-KWH", "realtime_electricity", "kWh");
        }
    }

    private void seedProjectAssets(OfficialProjects project, JsonNode assets, JsonNode catalog) {
        Set<String> allowed = new HashSet<>();
        catalog.required("sampleAssetIds").forEach(id -> allowed.add(id.asText()));
        for (JsonNode asset : assets) {
            if (allowed.contains(asset.required("assetId").asText())) {
                seedAsset(project, asset);
            }
        }
        catalog.required("scopedAssets").forEach(asset -> seedAsset(project, asset));
    }

    private void seedAsset(OfficialProjects project, JsonNode asset) {
        jdbc.update("""
            INSERT INTO asset_version (project_id, asset_id, version, media_type, byte_size, sha256, storage_key, scope)
            VALUES (?, ?, ?, ?, ?, ?, ?, 'sandbox')
            ON CONFLICT (project_id, asset_id, version) DO NOTHING
            """, project.id(), asset.required("assetId").asText(), asset.required("version").asText(),
            asset.required("mediaType").asText(), asset.required("byteSize").asLong(), asset.required("sha256").asText(),
            "sample:" + asset.required("file").asText());
    }

    private void seedShatinDictionary(JsonNode sample) throws IOException {
        String project = SHATIN.id();
        JsonNode water = read("requests/publishDictionary.json");
        seedDictionary(project, water);
        var entrance = json.createObjectNode().put("dictCode", "facility_entrance").put("version", "1")
            .put("kind", "general").put("label", "入口台账");
        var fields = entrance.putArray("fields");
        fields.addObject().put("code", "objectId").put("name", "标识").put("dataType", "string");
        fields.addObject().put("code", "name").put("name", "名称").put("dataType", "string");
        seedDictionary(project, entrance);
        seedProduct(project, "PROD-WATER-GAUGE", water.required("dictCode").asText(), sample.required("bindingTemplate"));
    }

    private void seedOfficialProduct(OfficialProjects project, String productId, String dictionaryId, String label,
                                     String templateId, String field, String unit) {
        var dictionary = json.createObjectNode().put("dictCode", dictionaryId).put("version", "1")
            .put("kind", "timeseries").put("label", label);
        var fields = dictionary.putArray("fields");
        fields.addObject().put("code", "deviceCode").put("name", "设备编号").put("dataType", "string")
            .put("tag", "ts_identity");
        fields.addObject().put("code", "sampledAt").put("name", "采集时间").put("dataType", "timestamp")
            .put("tag", "ts_time");
        fields.addObject().put("code", field).put("name", label).put("dataType", "double")
            .put("tag", "ts_field").put("unit", unit);
        seedDictionary(project.id(), dictionary);
        var template = json.createObjectNode().put("templateId", templateId).put("version", "1")
            .put("field", field).put("sourceUnit", unit).put("targetUnit", unit).put("factor", 1)
            .put("offset", 0).put("timeField", "sampledAt");
        seedProduct(project.id(), productId, dictionaryId, template);
    }

    private void seedProduct(String project, String productId, String dictionaryId, JsonNode template) {
        String templateId = template.required("templateId").asText();
        String templateVersion = template.required("version").asText();
        jdbc.update("""
            INSERT INTO config_version (project_id, config_id, version, kind, state, config_json)
            VALUES (?, ?, ?, 'iotTemplate', 'published', ?)
            ON CONFLICT (project_id, config_id, version) DO NOTHING
            """, project, templateId, templateVersion, template.toString());
        var product = json.createObjectNode();
        product.set("template", template);
        jdbc.update("""
            INSERT INTO iot_product (project_id, product_id, version, dict_code, dict_ver, spec_json, template_id, template_ver)
            SELECT project_id, ?, '1', ?, '1', ?, config_id, version FROM config_version
            WHERE project_id=? AND config_id=? AND version=? AND kind='iotTemplate' AND state='published'
              AND config_json::jsonb=?::jsonb
            ON CONFLICT (project_id, product_id, version) DO NOTHING
            """, productId, dictionaryId, product.toString(), project, templateId, templateVersion, template.toString());
    }

    private void seedObject(OfficialProjects project, JsonNode object) {
        recordObject(project, object.required("objectId").asText(), object.required("kind").asText(),
            object.required("name").asText(), object.hasNonNull("parentId") ? object.get("parentId").asText() : null);
    }

    private void recordObject(OfficialProjects project, String id, String kind, String name, String parent) {
        jdbc.update("""
            INSERT INTO facility (project_id, object_id, kind, label) VALUES (?, ?, ?, ?)
            ON CONFLICT (project_id, object_id) DO NOTHING
            """, project.id(), id, kind, name);
        if (parent != null) {
            jdbc.update("""
                INSERT INTO object_relation (project_id, child_id, parent_id, valid_from)
                VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING
                """, project.id(), id, parent, RegistryService.UTC_MICROS.format(Instant.EPOCH));
        }
    }

    private void seedDictionary(String project, JsonNode dictionary) {
        jdbc.update("""
            INSERT INTO meta_dict (project_id, dict_code, version, kind, label, schema_json, state)
            VALUES (?, ?, ?, ?, ?, ?, 'published')
            ON CONFLICT (project_id, dict_code, version) DO NOTHING
            """, project, dictionary.required("dictCode").asText(), dictionary.required("version").asText(),
            dictionary.required("kind").asText(), dictionary.required("label").asText(), dictionary.toString());
    }

    private JsonNode read(String file) throws IOException {
        return json.readTree(sampleRoot.resolve(file).toFile());
    }
}
