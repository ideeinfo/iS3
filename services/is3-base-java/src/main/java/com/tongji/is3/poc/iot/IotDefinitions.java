package com.tongji.is3.poc.iot;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.IotDefinitionRef;
import com.tongji.is3.poc.generated.model.IotMeasurementVersion;
import com.tongji.is3.poc.generated.model.IotProductDefinition;
import com.tongji.is3.poc.generated.model.IotStandardChannel;
import com.tongji.is3.poc.generated.model.Template;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class IotDefinitions {
    private static final Set<String> NUMERIC_TYPES = Set.of("integer", "long", "float", "double", "number", "decimal");
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    IotDefinitions(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public List<IotMeasurementVersion> measurements(SessionIdentity identity) {
        return jdbc.query("""
            SELECT measurement_code, version, label, unit, dict_code, dict_ver, field_code, template_id, template_ver
            FROM iot_measurement_version WHERE project_id=? ORDER BY measurement_code, version
            """, (row, index) -> new IotMeasurementVersion(row.getString(1), row.getString(2), row.getString(3),
            row.getString(4), new IotDefinitionRef(row.getString(5), row.getString(6)), row.getString(7),
            new IotDefinitionRef(row.getString(8), row.getString(9))), identity.projectId());
    }

    @Transactional
    public IotMeasurementVersion publishMeasurement(SessionIdentity identity, IotMeasurementVersion input) {
        requireProjectWrite(identity);
        String project = identity.projectId();
        IotDefinitionRef dict = reference(input.dictionary(), "字典");
        IotDefinitionRef rule = reference(input.template(), "换算模板");
        String code = text(input.measurementCode(), "测量项编码");
        String version = text(input.version(), "测量项版本");
        String label = text(input.label(), "测量项名称");
        String unit = text(input.unit(), "工程单位");
        String field = text(input.fieldCode(), "字典字段");
        var dictionary = jdbc.query("""
            SELECT schema_json FROM meta_dict WHERE project_id=? AND dict_code=? AND version=?
            AND kind='timeseries' AND state='published'
            """, (row, index) -> row.getString(1), project, dict.code(), dict.version())
            .stream().findFirst().orElseThrow(() -> invalid("请选择本工程已发布的时序字典版本"));
        JsonNode fields = decode(json, dictionary, JsonNode.class).path("fields");
        var matches = new ArrayList<JsonNode>();
        fields.forEach(candidate -> {
            if (field.equals(candidate.path("code").asText())) matches.add(candidate);
        });
        if (matches.size() != 1 || !NUMERIC_TYPES.contains(matches.getFirst().path("dataType").asText())
            || !"ts_field".equals(matches.getFirst().path("tag").asText())) {
            throw invalid("请选择时序字典中唯一的数值量测字段");
        }
        Template template = publishedTemplate(jdbc, json, project, rule.code(), rule.version());
        if (!unit.equals(matches.getFirst().path("unit").asText()) || !unit.equals(template.targetUnit())) {
            throw invalid("字典字段、换算模板和测量项的工程单位须一致");
        }
        int inserted = jdbc.update("""
            INSERT INTO iot_measurement_version
                (project_id, measurement_code, version, label, unit, dict_code, dict_ver, field_code, template_id, template_ver)
            VALUES (?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING
            """, project, code, version, label, unit, dict.code(), dict.version(), field, rule.code(), rule.version());
        if (inserted != 1) throw conflict("测量项版本已发布，请使用新版本");
        return new IotMeasurementVersion(code, version, label, unit, dict, field, rule);
    }

    public List<IotProductDefinition> products(SessionIdentity identity) {
        return jdbc.query("""
            SELECT p.spec_json FROM iot_product p
            WHERE p.project_id=? AND EXISTS (SELECT 1 FROM iot_standard_channel c
                WHERE (c.project_id,c.product_id,c.product_ver)=(p.project_id,p.product_id,p.version))
            ORDER BY p.product_id,p.version
            """, (row, index) -> decode(json, row.getString(1), IotProductDefinition.class), identity.projectId());
    }

    @Transactional
    public IotProductDefinition publishProduct(SessionIdentity identity, IotProductDefinition input) {
        requireProjectWrite(identity);
        String project = identity.projectId();
        String product = text(input.productId(), "产品编号");
        String version = text(input.version(), "产品版本");
        String name = text(input.name(), "产品名称");
        if (input.standardChannels() == null || input.standardChannels().isEmpty()) {
            throw invalid("请配置至少一个标准通道");
        }
        var codes = new HashSet<String>();
        var slots = new ArrayList<IotStandardChannel>();
        var dictionaries = new HashSet<IotDefinitionRef>();
        var rules = new HashSet<IotDefinitionRef>();
        for (IotStandardChannel channel : input.standardChannels()) {
            String standard = text(channel.standardCode(), "标准通道编码");
            if (!codes.add(standard)) throw invalid("标准通道编码重复：" + standard);
            IotDefinitionRef measurement = reference(channel.measurement(), "测量项");
            IotDefinitionRef override = channel.templateOverride() == null ? null : reference(channel.templateOverride(), "覆盖模板");
            String field = channel.payloadFieldOverride() == null ? null : text(channel.payloadFieldOverride(), "载荷取值字段");
            MeasurementDefaults defaults = defaults(project, measurement);
            IotDefinitionRef chosen = override == null ? defaults.template() : override;
            Template template = publishedTemplate(jdbc, json, project, chosen.code(), chosen.version());
            if (!defaults.unit().equals(template.targetUnit())) {
                throw invalid("标准通道 " + standard + " 的模板输出单位与测量项不一致");
            }
            slots.add(new IotStandardChannel(standard, measurement, override, field));
            dictionaries.add(defaults.dictionary());
            rules.add(chosen);
        }
        var definition = new IotProductDefinition(product, version, name, List.copyOf(slots));
        IotDefinitionRef dictionary = dictionaries.size() == 1 ? dictionaries.iterator().next() : null;
        IotDefinitionRef rule = rules.size() == 1 ? rules.iterator().next() : null;
        int inserted = jdbc.update("""
            INSERT INTO iot_product (project_id,product_id,version,dict_code,dict_ver,spec_json,template_id,template_ver)
            VALUES (?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING
            """, project, product, version, dictionary == null ? null : dictionary.code(), dictionary == null ? null : dictionary.version(),
            json.valueToTree(definition).toString(), rule == null ? null : rule.code(), rule == null ? null : rule.version());
        if (inserted != 1) throw conflict("产品版本已发布，请使用新版本");
        for (IotStandardChannel slot : slots) {
            IotDefinitionRef override = slot.templateOverride();
            jdbc.update("""
                INSERT INTO iot_standard_channel (project_id,product_id,product_ver,standard_code,measurement_code,
                    measurement_ver,template_id,template_ver,payload_field_override) VALUES (?,?,?,?,?,?,?,?,?)
                """, project, product, version, slot.standardCode(), slot.measurement().code(), slot.measurement().version(),
                override == null ? null : override.code(), override == null ? null : override.version(), slot.payloadFieldOverride());
        }
        return definition;
    }

    private MeasurementDefaults defaults(String project, IotDefinitionRef reference) {
        return jdbc.query("""
            SELECT unit,dict_code,dict_ver,template_id,template_ver FROM iot_measurement_version
            WHERE project_id=? AND measurement_code=? AND version=?
            """, (row, index) -> new MeasurementDefaults(row.getString(1),
            new IotDefinitionRef(row.getString(2), row.getString(3)), new IotDefinitionRef(row.getString(4), row.getString(5))),
            project, reference.code(), reference.version()).stream().findFirst()
            .orElseThrow(() -> invalid("请选择本工程已发布的测量项版本"));
    }

    static Template publishedTemplate(JdbcTemplate jdbc, ObjectMapper json, String project, String id, String version) {
        return jdbc.query("""
            SELECT config_json FROM config_version WHERE project_id=? AND config_id=? AND version=?
              AND kind='iotTemplate' AND state='published'
            """, (row, index) -> decode(json, row.getString(1), Template.class), project, id, version)
            .stream().findFirst().orElseThrow(() -> invalid("请选择本工程已发布的换算模板版本"));
    }

    static <T> T decode(ObjectMapper json, String value, Class<T> type) {
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Invalid persisted IoT configuration", error);
        }
    }

    static void requireProjectWrite(SessionIdentity identity) {
        if (!identity.allObjects()) throw new PlatformException(403, "FORBIDDEN_SCOPE", "设备配置需要工程级权限");
    }

    static String text(String value, String field) {
        if (value == null || value.strip().isEmpty() || value.chars().anyMatch(Character::isISOControl)) {
            throw invalid("请填写有效的" + field);
        }
        return value.strip();
    }

    static IotDefinitionRef reference(IotDefinitionRef value, String name) {
        if (value == null) throw invalid("请选择" + name);
        return new IotDefinitionRef(text(value.code(), name + "编号"), text(value.version(), name + "版本"));
    }

    static PlatformException invalid(String message) {
        return new PlatformException(422, "INVALID_IOT_CONFIGURATION", message);
    }

    static PlatformException conflict(String message) {
        return new PlatformException(409, "IOT_CONFIGURATION_CONFLICT", message);
    }

    private record MeasurementDefaults(String unit, IotDefinitionRef dictionary, IotDefinitionRef template) {}
}
