package com.tongji.is3.poc.analysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.IndexSpec;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class TwinMetricTable {
    private TwinMetricTable() {}

    static Map<String, BigDecimal> read(JsonNode file, IndexSpec index) {
        if (file == null || !file.isObject() || index == null) {
            throw invalid("对象指标缺少文件或索引", "index");
        }
        String itemsKey = index.itemsKey() == null ? "items" : index.itemsKey();
        String objectKey = index.objectKey() == null ? "objectId" : index.objectKey();
        JsonNode rows = file.path(itemsKey);
        if (!rows.isArray()) throw invalid("对象指标缺少数据行数组", "index.itemsKey");
        String declaredField = file.path("rule").path("field").textValue();
        var values = new HashMap<String, BigDecimal>();
        for (JsonNode row : rows) {
            String id = row.path(objectKey).textValue();
            if (id == null || id.isBlank() || values.containsKey(id)) {
                throw invalid("对象指标行缺少唯一的对象标识", "index.objectKey");
            }
            String valueKey = index.valueKey();
            if (valueKey == null) {
                valueKey = row.has("value") || declaredField == null ? "value" : declaredField;
            }
            JsonNode raw = row.path(valueKey);
            if (!raw.isNumber() && !raw.isNull()) {
                throw invalid("对象指标行缺少已声明的数值字段或字段类型错误", "index.valueKey");
            }
            values.put(id, raw.isNull() ? null : raw.decimalValue());
        }
        return values;
    }

    private static PlatformException invalid(String message, String field) {
        return new PlatformException(422, "INVALID_REQUEST", message, List.of(field));
    }
}
