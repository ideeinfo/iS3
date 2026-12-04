package com.tongji.is3.poc.analysis;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.IndexSpec;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TwinMetricTableTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void readsTheDeclaredRowsObjectAndMeasurementEvenWhenACanonicalValueExists() throws Exception {
        var index = json.readValue("""
            {"itemsKey":"meters","objectKey":"meterId","valueKey":"settlement"}
            """, IndexSpec.class);
        var file = json.readTree("""
            {"meters":[{"meterId":"WEST","settlement":12.5,"value":99},{"meterId":"EAST","settlement":null}]}
            """);
        var values = TwinMetricTable.read(file, index);
        assertThat(values.get("WEST")).isEqualByComparingTo("12.5");
        assertThat(values).containsKey("EAST");
        assertThat(values.get("EAST")).isNull();
    }

    @Test
    void readsCanonicalAndLegacyDeclaredFieldAndRejectsUnmappedOrAmbiguousRows() throws Exception {
        var index = json.readValue("{}", IndexSpec.class);
        var file = json.readTree("""
            {"rule":{"field":"oldWidth"},"items":[{"objectId":"a","oldWidth":0.14},{"objectId":"b","value":4}]}
            """);
        var values = TwinMetricTable.read(file, index);
        assertThat(values.get("a")).isEqualByComparingTo("0.14");
        assertThat(values.get("b")).isEqualByComparingTo("4");
        for (String invalid : new String[]{
            "{}", "{\"items\":[{\"objectId\":\"a\",\"settlement\":12.5}]}",
            "{\"items\":[{\"meterId\":\"a\",\"value\":0}]}",
            "{\"items\":[{\"objectId\":\"a\",\"value\":null},{\"objectId\":\"a\",\"value\":1}]}"
        }) {
            assertThatThrownBy(() -> TwinMetricTable.read(json.readTree(invalid), index))
                .isInstanceOf(PlatformException.class);
        }
    }
}
