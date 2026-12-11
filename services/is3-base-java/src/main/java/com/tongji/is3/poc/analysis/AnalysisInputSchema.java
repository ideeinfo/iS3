package com.tongji.is3.poc.analysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.tongji.is3.poc.common.PlatformException;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.Set;

final class AnalysisInputSchema {
    private static final Set<String> COMMON = Set.of("$schema", "type", "title", "titleEn", "description", "default", "enum");
    private static final Set<String> NUMERIC = Set.of("minimum", "maximum");

    private AnalysisInputSchema() {}

    static void checkDefinition(JsonNode schema) {
        if (schema == null || !"object".equals(schema.path("type").asText()) || schema.toString().length() > 16_384) {
            throw invalid("输入 Schema 须为 JSON 对象定义，且长度不超过 16384 字符");
        }
        checkSchema(schema, 0);
    }

    static JsonNode validate(JsonNode schema, JsonNode input) {
        if (input == null || input.toString().length() > 16_384) throw invalid("参数必须为 JSON 对象且不超过 16384 字符");
        checkValue(schema, input, "$");
        return input;
    }

    private static void checkSchema(JsonNode schema, int depth) {
        if (!schema.isObject() || depth > 4) throw invalid("Schema 的属性定义最多嵌套四层");
        String type = schema.path("type").asText();
        Set<String> keywords = switch (type) {
            case "object" -> Set.of("properties", "required", "additionalProperties");
            case "array" -> Set.of("items", "minItems", "maxItems");
            case "string" -> Set.of("minLength", "maxLength");
            case "integer", "number" -> NUMERIC;
            case "boolean" -> Set.of();
            default -> throw invalid("Schema 属性类型无效");
        };
        schema.fieldNames().forEachRemaining(field -> {
            if (!COMMON.contains(field) && !keywords.contains(field)) throw invalid("Schema 关键字超出支持范围：" + field);
        });
        for (String key : Set.of("title", "titleEn", "description")) {
            if (schema.has(key) && (!schema.get(key).isTextual() || schema.get(key).asText().length() > 1000)) {
                throw invalid("Schema 标题或说明过长或类型有误");
            }
        }
        if (schema.has("$schema") && (depth != 0 || !"https://json-schema.org/draft/2020-12/schema".equals(schema.get("$schema").asText()))) {
            throw invalid("Schema 版本须为 JSON Schema 2020-12");
        }
        switch (type) {
            case "object" -> {
                JsonNode properties = schema.path("properties");
                if (!properties.isObject() || properties.size() > 24
                    || schema.has("additionalProperties") && !schema.get("additionalProperties").isBoolean()
                    || schema.path("additionalProperties").asBoolean()) {
                    throw invalid("对象须声明最多 24 个属性，并关闭额外属性");
                }
                properties.fields().forEachRemaining(entry -> {
                    if (!entry.getKey().matches("[A-Za-z][A-Za-z0-9_]{0,63}")) throw invalid("Schema 属性名格式无效");
                    checkSchema(entry.getValue(), depth + 1);
                });
                if (schema.has("required")) {
                    if (!schema.get("required").isArray()) throw invalid("required 须为属性名数组");
                    var found = new HashSet<String>();
                    for (JsonNode key : schema.get("required")) {
                        if (!key.isTextual() || !properties.has(key.asText()) || !found.add(key.asText())) {
                            throw invalid("required 包含无效或重复属性");
                        }
                    }
                }
            }
            case "array" -> {
                checkBounds(schema, "minItems", "maxItems", 96);
                checkSchema(schema.path("items"), depth + 1);
            }
            case "string" -> checkBounds(schema, "minLength", "maxLength", 2000);
            case "integer", "number" -> checkBounds(schema, "minimum", "maximum", null);
            default -> { }
        }
        if (schema.has("enum")) {
            JsonNode choices = schema.get("enum");
            if (!choices.isArray() || choices.isEmpty() || choices.size() > 30 || type.equals("object") || type.equals("array")) {
                throw invalid("enum 须包含 1 至 30 个标量选项");
            }
            var definition = ((com.fasterxml.jackson.databind.node.ObjectNode) schema).deepCopy();
            definition.remove("enum");
            var unique = new HashSet<JsonNode>();
            for (JsonNode choice : choices) {
                checkValue(definition, choice, "enum");
                if (!unique.add(choice)) throw invalid("enum 存在重复选项");
            }
        }
        if (schema.has("default")) checkValue(schema, schema.get("default"), "default");
    }

    private static void checkBounds(JsonNode schema, String min, String max, Integer limit) {
        for (String key : Set.of(min, max)) {
            if (!schema.has(key)) continue;
            JsonNode value = schema.get(key);
            if (!finite(value) || limit != null && (!value.isIntegralNumber() || !value.canConvertToInt()
                || value.intValue() < 0 || value.intValue() > limit)) throw invalid("Schema 边界值无效：" + key);
        }
        if (schema.has(min) && schema.has(max) && schema.get(min).decimalValue().compareTo(schema.get(max).decimalValue()) > 0) {
            throw invalid("Schema 最小值大于最大值");
        }
    }

    private static void checkValue(JsonNode schema, JsonNode value, String path) {
        boolean correct = switch (schema.path("type").asText()) {
            case "object" -> value.isObject();
            case "array" -> value.isArray();
            case "boolean" -> value.isBoolean();
            case "integer" -> finite(value) && value.decimalValue().stripTrailingZeros().scale() <= 0;
            case "number" -> finite(value);
            case "string" -> value.isTextual();
            default -> false;
        };
        if (!correct) throw invalid("参数类型无效：" + path);
        if (schema.has("enum")) {
            boolean present = false;
            for (JsonNode option : schema.get("enum")) {
                present |= value.equals(option)
                    || value.isNumber() && option.isNumber() && value.decimalValue().compareTo(option.decimalValue()) == 0;
            }
            if (!present) throw invalid("参数不在选项范围内：" + path);
        }
        if (value.isObject()) {
            JsonNode properties = schema.get("properties");
            for (JsonNode key : schema.path("required")) {
                if (!value.has(key.asText())) throw invalid("缺少必填参数：" + path + "." + key.asText());
            }
            value.fields().forEachRemaining(entry -> {
                String fieldPath = path + "." + entry.getKey();
                if (!properties.has(entry.getKey())) throw invalid("未声明的参数：" + fieldPath);
                checkValue(properties.get(entry.getKey()), entry.getValue(), fieldPath);
            });
        } else if (value.isArray()) {
            requireRange(schema, BigDecimal.valueOf(value.size()), "minItems", "maxItems", 96, path);
            for (int i = 0; i < value.size(); i++) checkValue(schema.get("items"), value.get(i), path + "[" + i + "]");
        } else if (value.isTextual()) {
            String text = value.asText();
            requireRange(schema, BigDecimal.valueOf(text.codePointCount(0, text.length())), "minLength", "maxLength", 2000, path);
        } else if (value.isNumber()) {
            requireRange(schema, value.decimalValue(), "minimum", "maximum", null, path);
        }
    }

    private static boolean finite(JsonNode node) {
        return node.isNumber() && Double.isFinite(node.doubleValue());
    }

    private static void requireRange(JsonNode schema, BigDecimal value, String min, String max, Integer limit, String path) {
        if (schema.has(min) && value.compareTo(schema.get(min).decimalValue()) < 0
            || schema.has(max) && value.compareTo(schema.get(max).decimalValue()) > 0
            || limit != null && value.compareTo(BigDecimal.valueOf(limit)) > 0) {
            throw invalid("参数超出允许范围：" + path);
        }
    }

    private static PlatformException invalid(String detail) {
        return new PlatformException(422, "INVALID_ANALYSIS_PARAMETERS", detail);
    }
}
