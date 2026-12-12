package com.tongji.is3.poc.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HeightGridTest {
    @Test
    void readsLegacyAndRoundTripsWideSamplesAndNoData() {
        var grid = new ObjectMapper().createObjectNode().put("columns", 2).put("rows", 2).put("heightsCm", "6APoA+gD6AM=");
        assertThat(HeightGrid.centimetres(grid)).containsExactly(1000, 1000, 1000, 1000);
        var range = grid.putArray("ellipsoidRangeM").add(-327.68).add(8848.86);
        assertThat(HeightGrid.validRange(grid, range)).isFalse();
        int[] samples = {-32768, 50000, 884886, HeightGrid.MISSING};
        HeightGrid.write(grid, samples);
        assertThat(grid.path("heightEncoding").asText()).isEqualTo("int32-le-cm");
        assertThat(HeightGrid.validRange(grid, range)).isTrue();
        assertThat(HeightGrid.centimetres(grid)).containsExactly(samples);
        grid.put("heightEncoding", "int16-le-cm");
        assertThatThrownBy(() -> HeightGrid.centimetres(grid)).isInstanceOf(IllegalArgumentException.class);
        grid.put("heightEncoding", "float32");
        assertThatThrownBy(() -> HeightGrid.centimetres(grid)).isInstanceOf(IllegalArgumentException.class);
        HeightGrid.write(grid, new int[]{-32767, 0, 32767, HeightGrid.MISSING});
        assertThat(HeightGrid.centimetres(grid)).containsExactly(-32767, 0, 32767, HeightGrid.MISSING);
    }
}
