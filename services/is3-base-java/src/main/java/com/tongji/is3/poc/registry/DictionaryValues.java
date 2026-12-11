package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.databind.JsonNode;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.MetaDictionary;
import com.tongji.is3.poc.generated.model.MetaDictionaryFieldsInner;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

final class DictionaryValues {
    private DictionaryValues() {}

    static void requireValid(MetaDictionary dictionary, JsonNode values) {
        List<String> fields = invalidFields(dictionary, values);
        if (!fields.isEmpty()) throw new PlatformException(422, "DATA_SCHEMA_MISMATCH", "数据与选定字典版本不一致", fields);
    }

    static List<String> invalidFields(MetaDictionary dictionary, JsonNode values) {
        if (values == null || !values.isObject()) return List.of("values");
        var known = new HashSet<String>();
        var invalid = new ArrayList<String>();
        for (var field : dictionary.fields()) {
            known.add(field.code());
            if (!matches(field, values.get(field.code()))) invalid.add(field.code());
        }
        values.fieldNames().forEachRemaining(key -> {
            if (!known.contains(key)) invalid.add(key);
        });
        return List.copyOf(invalid);
    }

    private static boolean matches(MetaDictionaryFieldsInner field, JsonNode value) {
        boolean required = Boolean.TRUE.equals(field.required());
        if (value == null || value.isNull()) return !required;
        return switch (field.dataType()) {
            case STRING -> value.isTextual() && value.textValue().length() <= 4096
                && (!required || !value.textValue().isBlank());
            case INTEGER -> value.isIntegralNumber() && value.canConvertToLong();
            case DOUBLE -> value.isNumber() && Double.isFinite(value.doubleValue());
            case BOOLEAN -> value.isBoolean();
            case TIMESTAMP -> value.isTextual() && validTimestamp(value.textValue());
        };
    }

    private static boolean validTimestamp(String value) {
        try {
            OffsetDateTime.parse(value);
            return true;
        } catch (DateTimeParseException malformed) {
            return false;
        }
    }
}
