package com.tongji.is3.poc.analysis;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

public final class GridNodeSampler {
    private static final BigDecimal TWO = BigDecimal.valueOf(2);

    private final Geometry geometry;
    private final BigDecimal noData;
    private final BigDecimal[][] values;

    private GridNodeSampler(Geometry geometry, BigDecimal noData, BigDecimal[][] values) {
        this.geometry = geometry;
        this.noData = noData;
        this.values = values;
    }

    public static GridNodeSampler readAsc(Reader source) throws IOException {
        return readAsc(source, Long.MAX_VALUE);
    }

    static GridNodeSampler readAsc(Reader source, long maximumCells) throws IOException {
        var reader = new BufferedReader(source);
        Map<String, BigDecimal> header = new HashMap<>();
        try {
            for (int i = 0; i < 6; i++) {
                String[] field = fields(reader.readLine());
                if (field.length != 2 || header.putIfAbsent(field[0].toLowerCase(Locale.ROOT),
                    new BigDecimal(field[1])) != null) {
                    throw new IOException("Malformed or repeated ASC header field");
                }
            }
            int rows = required(header, "nrows").intValueExact();
            int cols = required(header, "ncols").intValueExact();
            if ((long) rows * cols > maximumCells) throw new IOException("ASC exceeds the cell count limit");
            BigDecimal cell = required(header, "cellsize");
            BigDecimal xLeft = required(header, "xllcorner");
            BigDecimal yBottom = required(header, "yllcorner");
            Geometry geometry = new Geometry(xLeft, yBottom.add(cell.multiply(BigDecimal.valueOf(rows))),
                cell, rows, cols);
            BigDecimal[][] values = new BigDecimal[rows][];
            for (int row = 0; row < rows; row++) {
                String[] line = fields(reader.readLine());
                if (line.length != cols) {
                    throw new IOException("Unexpected column count on ASC row " + (row + 1));
                }
                values[row] = Arrays.stream(line).map(BigDecimal::new).toArray(BigDecimal[]::new);
            }
            for (String tail; (tail = reader.readLine()) != null;) {
                if (!tail.isBlank()) {
                    throw new IOException("Unexpected data after the last ASC row");
                }
            }
            return new GridNodeSampler(geometry, required(header, "nodata_value"), values);
        } catch (ArithmeticException | IllegalArgumentException invalid) {
            throw new IOException("Invalid ASC extent or cell value", invalid);
        }
    }

    public Geometry geometry() {
        return geometry;
    }

    BigDecimal noData() {
        return noData;
    }

    DepthSummary depthSummary(BigDecimal threshold) {
        long wet = 0;
        long aboveThreshold = 0;
        double sum = 0;
        double max = 0;
        for (int row = 0; row < values.length; row++) {
            for (int column = 0; column < values[row].length; column++) {
                var raw = values[row][column];
                if (raw.compareTo(noData) == 0 || raw.signum() == 0) continue;
                double depth = raw.doubleValue();
                if (!(depth > 0 && depth <= 12000)) throw new IllegalArgumentException(
                    "第 " + (row + 1) + " 行第 " + (column + 1) + " 列水深超出 0 至 12000 米范围");
                wet++;
                if (raw.compareTo(threshold) >= 0) aboveThreshold++;
                sum += depth;
                max = Math.max(max, depth);
            }
        }
        double cellArea = Math.pow(geometry.cellSize().doubleValue(), 2);
        return new DepthSummary(wet, wet * cellArea, aboveThreshold * cellArea, sum * cellArea, max);
    }

    record DepthSummary(long wetCells, double inundatedAreaM2, double deepAreaM2, double volumeM3, double maxDepthM) {}

    public Optional<Cell> sampleAt(BigDecimal easting, BigDecimal northing) {
        return geometry.locate(easting, northing).map(i -> sampleCell(i.row(), i.col()));
    }

    public Cell sampleCell(int row, int col) {
        if (row < 1 || col < 1 || row > geometry.rows() || col > geometry.cols()) {
            throw new IllegalArgumentException("Cell index outside the ASC extent");
        }
        BigDecimal rawValue = values[row - 1][col - 1];
        return new Cell(new Index(row, col), rawValue.compareTo(noData) == 0 ? null : rawValue);
    }

    public GridNodeSampler crop(Geometry tile) {
        Index start = geometry.locate(tile.xul(), tile.yul())
            .orElseThrow(() -> new IllegalArgumentException("Tile origin outside the raster"));
        BigDecimal cell = geometry.cellSize();
        BigDecimal expectedX = geometry.xul().add(cell.multiply(BigDecimal.valueOf(start.col() - 1L)));
        BigDecimal expectedY = geometry.yul().subtract(cell.multiply(BigDecimal.valueOf(start.row() - 1L)));
        int rowOffset = start.row() - 1;
        int colOffset = start.col() - 1;
        if (tile.cellSize().compareTo(cell) != 0 || tile.xul().compareTo(expectedX) != 0
            || tile.yul().compareTo(expectedY) != 0 || tile.rows() > geometry.rows() - rowOffset
            || tile.cols() > geometry.cols() - colOffset) {
            throw new IllegalArgumentException("Tile is not aligned with the source raster");
        }
        BigDecimal[][] cropped = new BigDecimal[tile.rows()][];
        for (int row = 0; row < tile.rows(); row++) {
            cropped[row] = Arrays.copyOfRange(values[row + rowOffset], colOffset, colOffset + tile.cols());
        }
        return new GridNodeSampler(tile, noData, cropped);
    }

    private static String[] fields(String line) throws IOException {
        if (line == null || line.isBlank()) {
            throw new IOException("Missing ASC header or data row");
        }
        return line.trim().split("\\s+");
    }

    private static BigDecimal required(Map<String, BigDecimal> header, String field) throws IOException {
        BigDecimal value = header.get(field);
        if (value == null) {
            throw new IOException("Missing ASC header field " + field);
        }
        return value;
    }

    public record Geometry(BigDecimal xul, BigDecimal yul, BigDecimal cellSize, int rows, int cols) {
        public Geometry {
            if (rows < 1 || cols < 1 || cellSize.signum() <= 0) {
                throw new IllegalArgumentException("ASC dimensions and cell size must be positive");
            }
        }

        public static Geometry fromUpperLeftCenter(BigDecimal centerE, BigDecimal centerN, BigDecimal cellSize,
                                                   int rows, int cols) {
            BigDecimal offset = cellSize.divide(TWO);
            return new Geometry(centerE.subtract(offset), centerN.add(offset), cellSize, rows, cols);
        }

        public Optional<Index> locate(BigDecimal easting, BigDecimal northing) {
            BigDecimal dx = easting.subtract(xul);
            BigDecimal dy = yul.subtract(northing);
            if (dx.signum() < 0 || dy.signum() < 0 || dx.compareTo(cellSize.multiply(BigDecimal.valueOf(cols))) >= 0
                || dy.compareTo(cellSize.multiply(BigDecimal.valueOf(rows))) >= 0) {
                return Optional.empty();
            }
            int row = dy.divide(cellSize, 0, RoundingMode.FLOOR).intValueExact() + 1;
            int col = dx.divide(cellSize, 0, RoundingMode.FLOOR).intValueExact() + 1;
            return Optional.of(new Index(row, col));
        }
    }

    public record Index(int row, int col) {}

    /** Null value denotes a masked cell. A dry cell retains its measured zero. */
    public record Cell(Index index, BigDecimal value) {}
}
