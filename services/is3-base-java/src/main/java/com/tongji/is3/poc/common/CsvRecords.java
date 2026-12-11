package com.tongji.is3.poc.common;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

public final class CsvRecords {
    private CsvRecords() {}

    public static List<List<String>> read(byte[] source, int maxRows, int maxColumns,
                                          Function<String, PlatformException> error) {
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(source)).toString();
        } catch (CharacterCodingException failure) {
            throw error.apply("CSV 文件须采用 UTF-8 编码");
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
                addField(row, field, maxColumns, error);
                closed = false;
                if (c != ',') {
                    addRow(rows, row, maxRows, error);
                    row = new ArrayList<>();
                    if (c == '\r' && index + 1 < text.length() && text.charAt(index + 1) == '\n') index++;
                }
            } else if (c == '"' && field.isEmpty() && !closed) {
                quoted = true;
            } else {
                if (c == '"' || closed) throw error.apply("CSV 引号位置无效");
                field.append(c);
            }
        }
        if (quoted) throw error.apply("CSV 含未闭合的引号");
        if (!row.isEmpty() || !field.isEmpty() || closed) {
            addField(row, field, maxColumns, error);
            addRow(rows, row, maxRows, error);
        }
        return rows;
    }

    private static void addField(List<String> row, StringBuilder field, int maxColumns,
                                 Function<String, PlatformException> error) {
        if (row.size() >= maxColumns) throw error.apply("文件列数超过上限");
        row.add(field.toString());
        field.setLength(0);
    }

    private static void addRow(List<List<String>> rows, List<String> row, int maxRows,
                               Function<String, PlatformException> error) {
        if (rows.size() > maxRows) throw error.apply("每次最多导入一千条记录");
        rows.add(row);
    }

}
