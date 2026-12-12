package com.tongji.is3.poc.iot;

import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.PlatformException;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.stream.Collectors;

final class HistoryTemplates {
    private HistoryTemplates() {}

    record Binding(String deviceId, String channel, String field, String sourceUnit, String targetUnit,
                   String templateId, String version, OffsetDateTime start, OffsetDateTime end, long bindingRevision, String bindingKind) {
        boolean covers(String device, String wire, OffsetDateTime instant) {
            return deviceId.equals(device) && channel.equals(wire) && !instant.isBefore(start)
                && (end == null || instant.isBefore(end));
        }
    }

    static List<Binding> bindings(JdbcTemplate jdbc, SessionIdentity user, String point) {
        user.requireObject(user.projectId(), point);
        return jdbc.query("""
            SELECT b.device_id,b.channel,c.config_json::jsonb->>'field',c.config_json::jsonb->>'sourceUnit',
                c.config_json::jsonb->>'targetUnit',b.template_id,b.template_ver,b.valid_from::timestamptz,b.valid_to::timestamptz,
                coalesce(b.binding_revision,b.trial_revision),case when b.channel_id is null then 'trial' else 'standard' end
            FROM channel_binding b JOIN config_version c ON b.project_id=c.project_id AND b.template_id=c.config_id
                AND b.template_ver=c.version
            WHERE b.project_id=? AND b.point_id=? ORDER BY b.device_id,b.channel,b.valid_from::timestamptz DESC
            """, (rs, n) -> new Binding(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
            rs.getString(5), rs.getString(6), rs.getString(7), rs.getObject(8, OffsetDateTime.class),
            rs.getObject(9, OffsetDateTime.class), rs.getLong(10), rs.getString(11)), user.projectId(), point);
    }

    static byte[] file(Binding b, String format) throws IOException {
        if ("payload".equals(b.field()) || List.of("seq", "deviceId", "sampledAt", "channel").contains(b.field()))
            throw new PlatformException(422, "INVALID_TEMPLATE_FIELD", "换算字段名与模板保留列冲突");
        var header = List.of("sampledAt", "deviceId", "channel", "seq", b.field());
        var values = List.of("", b.deviceId(), b.channel(), "1", "");
        if ("csv".equals(format)) {
            var csv = new StringBuilder("\uFEFF");
            for (var row : List.of(header, values)) {
                if (row.stream().anyMatch(v -> v.stripLeading().matches("(?s)^[+@=-].*")))
                    throw new PlatformException(422, "INVALID_TEMPLATE_FIELD", "字段含电子表格保留前缀，请使用 Excel 模板");
                csv.append(row.stream().map(v -> "\"" + v.replace("\"", "\"\"") + "\"")
                    .collect(Collectors.joining(","))).append("\r\n");
            }
            return csv.toString().getBytes(StandardCharsets.UTF_8);
        }
        if (!"xlsx".equals(format)) throw new PlatformException(400, "INVALID_SERIES_INPUT", "请选择 CSV 或 Excel");
        try (var book = new XSSFWorkbook(); var bytes = new ByteArrayOutputStream()) {
            var sheet = book.createSheet("历史补录");
            var text = book.createCellStyle();
            text.setDataFormat(book.createDataFormat().getFormat("@"));
            for (int i = 0; i < 5; i++) {
                sheet.setColumnWidth(i, (i == 0 ? 34 : 22) * 256);
                if (i < 3) sheet.setDefaultColumnStyle(i, text);
            }
            for (var row : List.of(header, values)) {
                var target = sheet.createRow(sheet.getPhysicalNumberOfRows());
                for (int i = 0; i < 5; i++) target.createCell(i).setCellValue(row.get(i));
            }
            sheet.createFreezePane(0, 1);
            book.write(bytes);
            return bytes.toByteArray();
        }
    }
}
