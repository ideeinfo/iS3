package com.tongji.is3.poc.analysis;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class GridNodeSamplerTest {
    @Test
    void northEntranceAndBorderUseOuterOriginForFullAndAlignedTile() throws IOException {
        Path source = Path.of("../../samples/files/depth-0830.asc");
        assumeTrue(Files.isRegularFile(source), "Official sample files are mounted outside the JAR image");
        try (var reader = Files.newBufferedReader(source)) {
            var full = GridNodeSampler.readAsc(reader);
            var extent = GridNodeSampler.Geometry.fromUpperLeftCenter(d("185"), d("-90"), d("5"), 64, 64);
            var tile = full.crop(extent);
            assertThat(full.geometry().xul()).isEqualByComparingTo("-1632.50");
            assertThat(full.geometry().yul()).isEqualByComparingTo("1122.50");
            assertThat(tile.geometry().xul()).isEqualByComparingTo("182.50");
            assertThat(tile.geometry().yul()).isEqualByComparingTo("-87.50");

            assertCell(full, "270", "-295", 284, 381, "0.310");
            assertCell(full, "267.6", "-295", 284, 381, "0.310");
            assertCell(full, "270", "-292.6", 284, 381, "0.310");
            assertCell(full, "267.4", "-295", 284, 380, "0.313");
            assertCell(full, "270", "-292.4", 283, 381, "0.312");
            assertCell(tile, "270", "-295", 42, 18, "0.310");
            assertCell(tile, "267.6", "-295", 42, 18, "0.310");
            assertCell(tile, "270", "-292.6", 42, 18, "0.310");
            assertCell(tile, "267.4", "-295", 42, 17, "0.313");
            assertCell(tile, "270", "-292.4", 41, 18, "0.312");
            assertCell(full, "-1630", "1120", 1, 1, null);
            assertCell(full, "-1630", "-295", 284, 1, "0.000");
        }
        try (var reader = Files.newBufferedReader(Path.of("../../samples/files/depth-0815.asc"))) {
            assertCell(GridNodeSampler.readAsc(reader), "270", "-295", 284, 381, "0.140");
        }
    }

    @Test
    void matchesBothFloodThresholdsAndDecimalGridLines() throws IOException {
        for (String time : new String[]{"0815", "0830"}) {
            try (var reader = Files.newBufferedReader(Path.of("../../samples/files/depth-" + time + ".asc"))) {
                var grid = GridNodeSampler.readAsc(reader);
                assertThat(grid.depthSummary(d("0")).deepAreaM2()).isEqualTo(time.equals("0815") ? 641550 : 926400);
                assertThat(grid.depthSummary(d("0.30")).deepAreaM2()).isEqualTo(time.equals("0815") ? 350 : 61675);
            }
        }
        var grid = GridNodeSampler.readAsc(new StringReader(
            "ncols 4\nnrows 1\nxllcorner 0\nyllcorner 0\ncellsize 0.1\nNODATA_value -9999\n0 -1 2 3\n"));
        assertCell(grid, "0.3", "0.05", 1, 4, "3");
        assertThatThrownBy(() -> grid.depthSummary(BigDecimal.ZERO)).hasMessageContaining("第 1 行第 2 列");
    }

    @Test
    void boundaryInclusionAndMalformedDataAreExplicit() throws IOException {
        String tinyAsc = """
            ncols 2
            nrows 2
            xllcorner 0
            yllcorner 0
            cellsize 5
            NODATA_value -9999
            0 -9999
            1 2
            """;
        var grid = GridNodeSampler.readAsc(new StringReader(tinyAsc));
        assertCell(grid, "0", "10", 1, 1, "0");
        assertCell(grid, "5", "10", 1, 2, null);
        assertCell(grid, "0", "5", 2, 1, "1");
        assertThat(grid.sampleAt(d("10"), d("5"))).isEmpty();
        assertThat(grid.sampleAt(d("0"), d("0"))).isEmpty();
        assertThatThrownBy(() -> GridNodeSampler.readAsc(new StringReader(tinyAsc.replace("1 2", "1"))))
            .isInstanceOf(IOException.class).hasMessageContaining("column count");
    }

    @Test
    void floodSummarySeparatesDryAndMaskedCellsAndBoundsAllocation() throws IOException {
        String source = """
            ncols 3
            nrows 2
            xllcorner 0
            yllcorner 0
            cellsize 5
            NODATA_value -9999
            0.0 -9999 0.1
            0.2 0.4 0
            """;
        var raster = GridNodeSampler.readAsc(new StringReader(source), 6);
        var summary = raster.depthSummary(d("0.3"));
        assertThat(summary.wetCells()).isEqualTo(3);
        assertThat(summary.inundatedAreaM2()).isEqualTo(75);
        assertThat(summary.deepAreaM2()).isEqualTo(25);
        assertThat(summary.volumeM3()).isCloseTo(17.5, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(summary.maxDepthM()).isEqualTo(0.4);
        assertThatThrownBy(() -> GridNodeSampler.readAsc(new StringReader(source), 5))
            .isInstanceOf(IOException.class).hasMessageContaining("cell count");
        var negative = GridNodeSampler.readAsc(new StringReader(source.replace("0.4", "-0.4")), 6);
        assertThatThrownBy(() -> negative.depthSummary(d("0.3"))).isInstanceOf(IllegalArgumentException.class);
    }

    private static void assertCell(GridNodeSampler sampler, String easting, String northing, int row, int col,
                                   String expected) {
        var cell = sampler.sampleAt(d(easting), d(northing)).orElseThrow();
        assertThat(cell.index()).isEqualTo(new GridNodeSampler.Index(row, col));
        if (expected == null) {
            assertThat(cell.value()).isNull();
        } else {
            assertThat(cell.value()).isEqualByComparingTo(expected);
        }
    }

    private static BigDecimal d(String value) {
        return new BigDecimal(value);
    }
}
