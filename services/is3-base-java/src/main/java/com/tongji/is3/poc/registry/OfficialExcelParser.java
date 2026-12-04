package com.tongji.is3.poc.registry;

import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.tongji.is3.poc.registry.RegistryImportPlanner.invalid;

@Component
public class OfficialExcelParser {
    public List<SourceRow> parse(InputStream input) throws IOException {
        try (var workbook = WorkbookFactory.create(input)) {
            var sheet = workbook.getSheetAt(0);
            DataFormatter formatter = new DataFormatter(Locale.ROOT);
            formatter.setUseCachedValuesForFormulaCells(true);
            Row codes = sheet.getRow(0);
            if (codes == null || codes.getLastCellNum() < 2 || sheet.getLastRowNum() < 5) {
                throw invalid("工作簿需要五行属性定义，数据从第六行 B 列开始");
            }

            var headers = new LinkedHashMap<Integer, String>();
            var distinct = new HashSet<String>();
            for (int col = 1; col < codes.getLastCellNum(); col++) {
                String code = formatter.formatCellValue(codes.getCell(col)).strip();
                if (code.isEmpty()) {
                    continue;
                }
                if (!distinct.add(code)) {
                    throw invalid("属性编码不得重复");
                }
                headers.put(col, code);
            }
            if (headers.isEmpty()) {
                throw invalid("工作簿没有可读取的属性编码");
            }

            var rows = new ArrayList<SourceRow>();
            for (int index = 5; index <= sheet.getLastRowNum(); index++) {
                Row row = sheet.getRow(index);
                if (row != null) {
                    for (int col = 1; col < row.getLastCellNum(); col++) {
                        if (!headers.containsKey(col) && !formatter.formatCellValue(row.getCell(col)).isBlank()) {
                            throw invalid("第 " + (index + 1) + " 行出现没有属性编码的数据列");
                        }
                    }
                    var values = new LinkedHashMap<String, String>();
                    headers.forEach((col, name) -> values.put(name, formatter.formatCellValue(row.getCell(col)).strip()));
                    if (values.values().stream().anyMatch(value -> !value.isEmpty())) {
                        rows.add(new SourceRow(index + 1, values));
                    }
                }
            }
            return List.copyOf(rows);
        }
    }

    public record SourceRow(int rowNo, Map<String, String> values) {
        public SourceRow {
            values = Collections.unmodifiableMap(new LinkedHashMap<>(values));
        }
    }
}
