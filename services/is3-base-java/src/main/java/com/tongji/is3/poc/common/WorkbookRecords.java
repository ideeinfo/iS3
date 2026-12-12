package com.tongji.is3.poc.common;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.util.NumberToTextConverter;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

public final class WorkbookRecords {
    private WorkbookRecords() {}

    public static List<List<String>> read(byte[] source, int maxRows, int maxColumns, boolean explicitOffset) {
        try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(source))) {
            var rows = new ArrayList<List<String>>();
            if (workbook.getNumberOfSheets() == 0) return rows;
            var sheet = workbook.getSheetAt(0);
            if (sheet.getLastRowNum() > maxRows) throw invalidFile("每次最多导入一千条记录");
            for (int index = 0; index <= sheet.getLastRowNum(); index++) {
                var row = sheet.getRow(index);
                var cells = new ArrayList<String>();
                if (row != null) {
                    if (row.getLastCellNum() > maxColumns) throw invalidFile("文件列数超过上限");
                    for (int column = 0; column < row.getLastCellNum(); column++) {
                        var cell = row.getCell(column);
                        cells.add(cell == null ? "" : workbookValue(cell, explicitOffset));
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

    private static String workbookValue(Cell cell, boolean explicitOffset) {
        if (explicitOffset && cell.getCellType() == org.apache.poi.ss.usermodel.CellType.NUMERIC && DateUtil.isCellDateFormatted(cell))
            throw invalidFile("采集时间须使用带时区的文本，例如 2026-11-16T08:15:00+08:00");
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

    private static PlatformException invalidFile(String message) {
        return new PlatformException(422, "INVALID_DATA_FILE", message, List.of("file"));
    }

}
