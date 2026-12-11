package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.MetaDictionary;
import com.tongji.is3.poc.generated.model.MetaDictionaryFieldsInner;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.util.NumberToTextConverter;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

final class BusinessDataFiles {
    static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final int MAX_ROWS = 1_000;
    private static final int MAX_COLUMNS = 256;
    private final ObjectMapper json;

    BusinessDataFiles(ObjectMapper json) {
        this.json = json;
    }

    Report inspect(MetaDictionary dictionary, String format, byte[] source) {
        if (source.length > MAX_BYTES) throw new PlatformException(413, "DATA_IMPORT_LIMIT", "每次最多导入 2 MiB");
        List<List<String>> rows = switch (format) {
            case "csv" -> readCsv(source);
            case "xlsx" -> readWorkbook(source);
            default -> throw invalidFile("仅支持 UTF-8 CSV 或 XLSX 文件");
        };
        String digest = sha256(source);
        if (rows.size() < 2) return new Report(digest, List.of(), List.of(new RowIssue(1, List.of(), "文件没有可导入的数据行")));
        Map<String, MetaDictionaryFieldsInner> fields = dictionary.fields().stream()
            .collect(Collectors.toMap(MetaDictionaryFieldsInner::code, Function.identity()));
        var headers = rows.getFirst().stream().map(String::strip).toList();
        var seen = new HashSet<String>();
        var badHeaders = headers.stream().filter(code -> !fields.containsKey(code) || !seen.add(code)).toList();
        if (!badHeaders.isEmpty()) return new Report(digest, List.of(), List.of(new RowIssue(1, badHeaders, "表头需使用不重复的字典字段代码")));
        var valid = new ArrayList<JsonNode>();
        var issues = new ArrayList<RowIssue>();
        for (int index = 1; index < rows.size(); index++) {
            var row = rows.get(index);
            if (row.stream().allMatch(String::isBlank)) continue;
            if (row.size() > headers.size() && row.subList(headers.size(), row.size()).stream().anyMatch(cell -> !cell.isBlank())) {
                issues.add(new RowIssue(index + 1, List.of(), "该行有超出表头的单元格"));
                continue;
            }
            ObjectNode values = json.createObjectNode();
            var invalid = new LinkedHashSet<String>();
            for (int column = 0; column < Math.min(headers.size(), row.size()); column++) {
                String cell = row.get(column);
                if (cell.isBlank()) continue;
                String code = headers.get(column);
                try {
                    putValue(values, fields.get(code), cell);
                } catch (IllegalArgumentException malformed) {
                    invalid.add(code);
                }
            }
            invalid.addAll(DictionaryValues.invalidFields(dictionary, values));
            if (invalid.isEmpty()) valid.add(values);
            else issues.add(new RowIssue(index + 1, List.copyOf(invalid), "必填或类型校验失败"));
        }
        if (valid.isEmpty() && issues.isEmpty()) issues.add(new RowIssue(1, List.of(), "文件没有可导入的数据行"));
        return new Report(digest, List.copyOf(valid), List.copyOf(issues));
    }

    private static void putValue(ObjectNode values, MetaDictionaryFieldsInner field, String cell) {
        String code = field.code();
        String trimmed = cell.strip();
        switch (field.dataType()) {
            case STRING -> values.put(code, cell);
            case TIMESTAMP -> values.put(code, trimmed);
            case INTEGER -> values.put(code, Long.parseLong(trimmed));
            case DOUBLE -> values.put(code, new BigDecimal(trimmed));
            case BOOLEAN -> {
                if (!"true".equalsIgnoreCase(trimmed) && !"false".equalsIgnoreCase(trimmed))
                    throw new IllegalArgumentException("布尔值须为 true 或 false");
                values.put(code, Boolean.parseBoolean(trimmed));
            }
        }
    }

    private static List<List<String>> readWorkbook(byte[] source) {
        try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(source))) {
            var rows = new ArrayList<List<String>>();
            if (workbook.getNumberOfSheets() == 0) return rows;
            var sheet = workbook.getSheetAt(0);
            if (sheet.getLastRowNum() > MAX_ROWS) throw invalidFile("每次最多导入一千条记录");
            for (int index = 0; index <= sheet.getLastRowNum(); index++) {
                var row = sheet.getRow(index);
                var cells = new ArrayList<String>();
                if (row != null) {
                    if (row.getLastCellNum() > MAX_COLUMNS) throw invalidFile("文件列数超过上限");
                    for (int column = 0; column < row.getLastCellNum(); column++) {
                        var cell = row.getCell(column);
                        cells.add(cell == null ? "" : workbookValue(cell));
                    }
                }
                rows.add(cells);
            }
            return rows;
        } catch (IOException | RuntimeException failure) {
            if (failure instanceof PlatformException rejected) throw rejected;
            throw invalidFile("无法读取 XLSX 文件");
        }
    }

    private static String workbookValue(Cell cell) {
        return switch (cell.getCellType()) {
            case BLANK, _NONE -> "";
            case STRING -> cell.getStringCellValue();
            case BOOLEAN -> Boolean.toString(cell.getBooleanCellValue());
            case NUMERIC -> DateUtil.isCellDateFormatted(cell)
                ? cell.getLocalDateTimeCellValue().atOffset(ZoneOffset.UTC).toString()
                : NumberToTextConverter.toText(cell.getNumericCellValue());
            case FORMULA, ERROR -> throw invalidFile("请将公式或错误单元格替换为实际值");
        };
    }

    private static List<List<String>> readCsv(byte[] source) {
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(source)).toString();
        } catch (CharacterCodingException failure) {
            throw invalidFile("CSV 文件须采用 UTF-8 编码");
        }
        var rows = new ArrayList<List<String>>();
        var row = new ArrayList<String>();
        var field = new StringBuilder();
        boolean quoted = false;
        boolean closed = false;
        int start = text.startsWith("\uFEFF") ? 1 : 0;
        for (int index = start; index < text.length(); index++) {
            char c = text.charAt(index);
            if (quoted) {
                if (c != '"') field.append(c);
                else if (index + 1 < text.length() && text.charAt(index + 1) == '"') {
                    field.append(c);
                    index++;
                } else {
                    quoted = false;
                    closed = true;
                }
            } else if (c == ',' || c == '\n' || c == '\r') {
                addField(row, field);
                closed = false;
                if (c != ',') {
                    addRow(rows, row);
                    row = new ArrayList<>();
                    if (c == '\r' && index + 1 < text.length() && text.charAt(index + 1) == '\n') index++;
                }
            } else if (c == '"' && field.isEmpty() && !closed) {
                quoted = true;
            } else {
                if (c == '"' || closed) throw invalidFile("CSV 引号位置无效");
                field.append(c);
            }
        }
        if (quoted) throw invalidFile("CSV 含未闭合的引号");
        if (!row.isEmpty() || !field.isEmpty() || closed) {
            addField(row, field);
            addRow(rows, row);
        }
        return rows;
    }

    private static void addField(List<String> row, StringBuilder field) {
        if (row.size() >= MAX_COLUMNS) throw invalidFile("文件列数超过上限");
        row.add(field.toString());
        field.setLength(0);
    }

    private static void addRow(List<List<String>> rows, List<String> row) {
        if (rows.size() > MAX_ROWS) throw invalidFile("每次最多导入一千条记录");
        rows.add(row);
    }

    byte[] csv(MetaDictionary dictionary, List<JsonNode> rows) {
        var csv = new StringBuilder("\uFEFF");
        csv.append(dictionary.fields().stream().map(field -> quote(field.code(), true)).collect(Collectors.joining(","))).append("\r\n");
        for (var row : rows) {
            var cells = new ArrayList<String>(dictionary.fields().size());
            for (var field : dictionary.fields()) {
                var value = row.path(field.code());
                cells.add(quote(value.asText(""), value.isTextual()));
            }
            csv.append(String.join(",", cells)).append("\r\n");
        }
        return csv.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String quote(String cell, boolean text) {
        String leading = cell.stripLeading();
        if (text && !leading.isEmpty() && "=+-@".indexOf(leading.charAt(0)) >= 0) cell = "'" + cell;
        return "\"" + cell.replace("\"", "\"\"") + "\"";
    }

    private static String sha256(byte[] source) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("缺少 SHA-256 摘要算法", unavailable);
        }
    }

    private static PlatformException invalidFile(String message) {
        return new PlatformException(422, "INVALID_DATA_FILE", message, List.of("file"));
    }

    record RowIssue(int rowNumber, List<String> fields, String message) {}
    record Report(String sha256, List<JsonNode> values, List<RowIssue> issues) {}
}
