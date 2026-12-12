package com.tongji.is3.poc.iot;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.CsvRecords;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.common.WorkbookRecords;
import com.tongji.is3.poc.generated.model.IngestObservation200Response;
import com.tongji.is3.poc.generated.model.Raw;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

@Service
public class MonitoringSeries {
    static final int MAX_IMPORT_BYTES = 1024 * 1024;
    private static final int MAX_EXPORT_ROWS = 50_000;
    private static final List<String> HISTORY_HEADER = List.of("sampledAt", "deviceId", "channel", "seq", "payload");
    private static final Map<String, String> INTERVALS = Map.of("minute", "1 minute", "hour", "1 hour", "day", "1 day");
    private static final List<String> EXPORT_HEADER = List.of("sampledAt", "deviceId", "channel", "unit", "count",
        "value", "mean", "min", "max", "quality", "manuallyExcluded", "correctionReason",
        "bindingRevision", "bindingKind", "bindingStart", "bindingEnd", "bindingInferred", "templateId", "templateVersion");
    private final JdbcTemplate jdbc;
    private final TwinIotUnifyService ingestion;
    private final AuditEventStore audit;
    private final ObjectMapper json;
    private final Clock clock;

    public MonitoringSeries(JdbcTemplate jdbc, TwinIotUnifyService ingestion, AuditEventStore audit,
                            ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.ingestion = ingestion;
        this.audit = audit;
        this.json = json;
        this.clock = clock;
    }

    SeriesPage page(SessionIdentity identity, String point, OffsetDateTime from, OffsetDateTime to, String granularity,
                    int offset, int limit, boolean includeExcluded) {
        return page(identity, point, from, to, granularity, offset, limit, includeExcluded, "UTC");
    }

    SeriesPage page(SessionIdentity identity, String point, OffsetDateTime from, OffsetDateTime to, String granularity,
                    int offset, int limit, boolean includeExcluded, String timeZone) {
        if (offset < 0 || limit < 1 || limit > 1000) throw invalid("分页上限为一千条");
        String effective = resolution(from, to, granularity);
        return new SeriesPage(effective, rows(identity, point, from, to, effective, offset, limit, includeExcluded, timeZone));
    }

    private List<SeriesRow> rows(SessionIdentity identity, String point, OffsetDateTime from, OffsetDateTime to,
                                 String granularity, int offset, int limit, boolean includeExcluded, String timeZone) {
        if (!java.time.ZoneId.getAvailableZoneIds().contains(timeZone)) throw invalid("请选择有效的工程时区");
        identity.requireObject(identity.projectId(), point);
        if ("raw".equals(granularity)) {
            return jdbc.query("""
                SELECT sampled_at,device_id,channel,unit_si,seq,quality,value_si,manually_excluded,
                       correction_revision,correction_reason,coalesce(o.binding_revision,o.trial_revision),
                       CASE WHEN o.channel_id IS NOT NULL THEN 'standard' WHEN o.trial_revision IS NOT NULL THEN 'trial' END,
                       source.valid_from::timestamptz,source.valid_to::timestamptz,o.binding_inferred,o.template_id,o.template_ver
                FROM observation o LEFT JOIN LATERAL (
                    SELECT b.valid_from,b.valid_to FROM channel_binding b
                    WHERE b.project_id=o.project_id AND b.device_id=o.device_id AND b.channel=o.channel
                        AND b.point_id=o.point_id AND ((b.channel_id=o.channel_id AND b.binding_revision=o.binding_revision)
                            OR b.trial_revision=o.trial_revision)
                ) source ON true WHERE project_id=? AND point_id=? AND sampled_at>=? AND sampled_at<=?
                    AND (? OR NOT manually_excluded)
                ORDER BY sampled_at,device_id,channel,seq LIMIT ? OFFSET ?
                """, (row, i) -> new SeriesRow(row.getObject(1, OffsetDateTime.class), row.getString(2), row.getString(3),
                row.getString(4), row.getObject(7, Double.class) == null ? 0 : 1,
                row.getObject(7, Double.class), null, null, null, row.getInt(5),
                row.getString(6), row.getBoolean(8), row.getLong(9), row.getString(10),
                row.getObject(11, Long.class), row.getString(12), row.getObject(13, OffsetDateTime.class),
                row.getObject(14, OffsetDateTime.class), row.getBoolean(15), row.getString(16), row.getString(17)),
                identity.projectId(), point, from, to, includeExcluded, limit, offset);
        }
        return jdbc.query("""
            SELECT date_trunc(?::text,sampled_at,?::text) AS bucket,device_id,channel,unit_si,
                   count(value_si),avg(value_si),min(value_si),max(value_si)
            FROM observation WHERE project_id=? AND point_id=? AND sampled_at>=? AND sampled_at<=?
              AND NOT manually_excluded AND value_si IS NOT NULL
            GROUP BY bucket,device_id,channel,unit_si ORDER BY bucket,device_id,channel,unit_si LIMIT ? OFFSET ?
            """, (row, i) -> new SeriesRow(row.getObject(1, OffsetDateTime.class), row.getString(2), row.getString(3),
            row.getString(4), row.getLong(5), null, row.getObject(6, Double.class), row.getObject(7, Double.class),
            row.getObject(8, Double.class), null, null, false, 0, null, null, null, null, null, null, null, null),
            granularity, timeZone, identity.projectId(), point, from, to, limit, offset);
    }

    @Transactional
    public void correct(SessionIdentity identity, Correction input) {
        identity.requireObject(identity.projectId(), input.pointId());
        if (input.sampledAt() == null || input.sequence() == null || input.sequence() < 0
            || !identifier(input.deviceId()) || !identifier(input.channel()) || input.expectedRevision() == null
            || input.expectedRevision() < 0 || input.excluded() == null || input.reason() == null
            || input.reason().isBlank() || input.reason().strip().length() > 500) {
            throw invalid("请填写观测标识、当前修订和质量修订原因");
        }
        int updated = jdbc.update("""
            UPDATE observation SET manually_excluded=?,correction_revision=correction_revision+1,
                correction_reason=?,corrected_at=?,corrected_by=?
            WHERE project_id=? AND point_id=? AND device_id=? AND channel=? AND sampled_at=? AND seq=?
              AND correction_revision=?
            """, input.excluded(), input.reason().strip(), now(), identity.principal(), identity.projectId(), input.pointId(),
            input.deviceId(), input.channel(), input.sampledAt(), input.sequence(), input.expectedRevision());
        if (updated != 1) throw new PlatformException(409, "OBSERVATION_CHANGED", "该观测已变更或不可用，请刷新后核对");
        audit.append(identity.projectId(), input.pointId(), identity.principal(), "monitoring.observation.correct",
            json.createObjectNode().put("deviceId", input.deviceId()).put("channel", input.channel())
                .put("sampledAt", input.sampledAt().toString()).put("sequence", input.sequence())
                .put("revision", input.expectedRevision() + 1).put("excluded", input.excluded()));
    }

    List<HistoryTemplates.Binding> currentBindings(SessionIdentity user, String point) {
        var instant = now();
        return HistoryTemplates.bindings(jdbc, user, point).stream()
            .filter(b -> b.covers(b.deviceId(), b.channel(), instant)).toList();
    }

    @Transactional
    public HistoryResult importData(SessionIdentity identity, String point, boolean preview, String expectedHash, String expectedBindingDigest, byte[] source) {
        identity.requireObject(identity.projectId(), point);
        if (source.length > MAX_IMPORT_BYTES) throw new PlatformException(413, "SERIES_IMPORT_LIMIT", "CSV 或 Excel 文件最大为 1 MiB");
        String hash = digest(source);
        if (!preview && !hash.equals(expectedHash)) {
            throw new PlatformException(409, "SERIES_IMPORT_CHANGED", "上传文件已变更，请重新预检");
        }
        var bindings = jdbc.query("""
            SELECT jsonb_build_array(device_id,channel,channel_id,binding_revision,trial_revision,valid_from,valid_to,
              template_id,template_ver)::text FROM channel_binding WHERE project_id=? AND point_id=?
            ORDER BY device_id,channel,valid_from FOR SHARE
            """, (rs, index) -> rs.getString(1), identity.projectId(), point);
        String bindingDigest = digest((identity.projectId() + "\n" + point + "\n" + String.join("\n", bindings))
            .getBytes(StandardCharsets.UTF_8));
        if (!preview && !bindingDigest.equals(expectedBindingDigest)) {
            throw new PlatformException(409, "SERIES_BINDING_CHANGED", "工程、测点或通道绑定已变更，请重新预检");
        }
        boolean excel = source.length >= 4 && source[0] == 'P' && source[1] == 'K';
        var sheet = excel ? WorkbookRecords.read(source, 1000, 5, true)
            : CsvRecords.read(source, 1000, HISTORY_HEADER.size(), MonitoringSeries::invalid);
        if (sheet.size() < 2 || sheet.getFirst().size() != 5
            || !sheet.getFirst().subList(0, 4).stream().map(String::strip).toList().equals(HISTORY_HEADER.subList(0, 4)))
            throw invalid("请使用当前测点模板并至少填写一条记录");
        String field = sheet.getFirst().getLast().strip();
        var rules = HistoryTemplates.bindings(jdbc, identity, point);
        if (!"payload".equals(field) && rules.stream().noneMatch(b -> field.equals(b.field())))
            throw invalid("末列与测点换算字段不一致，请按当前绑定重新下载模板");
        var rows = new ArrayList<HistoryRow>();
        var issues = new ArrayList<HistoryIssue>();
        var known = new HashMap<HistoryKey, Object>();
        int repeated = 0, missing = 0, conflicts = 0;
        for (int i = 1; i < sheet.size(); i++) {
            var cells = sheet.get(i);
            if (cells.stream().allMatch(String::isBlank)) continue;
            try {
                if (excel && cells.size() == 4) cells.add("");
                Raw sample = readHistory(cells, field, rules);
                var key = new HistoryKey(sample.deviceId(), sample.channel(), sample.sampledAt(), sample.seq());
                var previous = known.putIfAbsent(key, sample.payload());
                if (previous == null) rows.add(new HistoryRow(i + 1, sample));
                else if (previous.equals(sample.payload())) repeated++;
                else { conflicts++; issues.add(new HistoryIssue(i + 1, "同一通道、时间和序号含不同的历史报文")); }
            } catch (IllegalArgumentException | DateTimeParseException | JsonProcessingException error) {
                issues.add(new HistoryIssue(i + 1, "payload".equals(field) ? "报文须包含有效的时间、通道、序号和 JSON 对象"
                    : "请核对采集时间及其时区、绑定有效期、设备、通道、整数序号和数值"));
            }
        }
        if (rows.isEmpty() && issues.isEmpty()) throw invalid("文件没有可导入的数据行");
        rows.sort(Comparator.comparing((HistoryRow row) -> row.sample().deviceId())
            .thenComparing(row -> row.sample().channel()).thenComparing(row -> row.sample().sampledAt())
            .thenComparingInt(row -> row.sample().seq()));
        int accepted = 0;
        for (var row : rows) {
            if (!preview && !issues.isEmpty()) break;
            try {
                var result = ingestion.importHistory(identity, row.sample(), point, preview);
                if (result.outcome() == IngestObservation200Response.OutcomeEnum.DUPLICATE) repeated++;
                else {
                    accepted++;
                    if (result.outcome() == IngestObservation200Response.OutcomeEnum.MISSING) missing++;
                }
            } catch (PlatformException error) {
                if (error.status().value() >= 500) throw error;
                if (error.status().value() == 409) conflicts++;
                // 范围错误仅报告行号，不公开其他测点或会话信息。
                var message = error.status().value() == 403 ? "通道不在当前测点或岗位范围内" : error.getMessage();
                issues.add(new HistoryIssue(row.line(), message));
            }
        }
        issues.sort(Comparator.comparingInt(HistoryIssue::line));
        if (!preview && !issues.isEmpty()) {
            throw new PlatformException(400, "INVALID_SERIES_IMPORT", "历史数据有无效记录，批量写入已撤销", List.of(),
                Map.of("issues", issues));
        }
        if (!preview && accepted > 0) {
            audit.append(identity.projectId(), point, identity.principal(), "monitoring.history.import",
                json.createObjectNode().put("sha256", hash).put("inserted", accepted).put("duplicates", repeated));
        }
        return new HistoryResult(hash, bindingDigest, preview, accepted, repeated, missing, conflicts, List.copyOf(issues));
    }

    private Raw readHistory(List<String> cells, String field, List<HistoryTemplates.Binding> rules) throws JsonProcessingException {
        if (cells.size() != HISTORY_HEADER.size() || !identifier(cells.get(1)) || !identifier(cells.get(2))) {
            throw new IllegalArgumentException();
        }
        var sampledAt = OffsetDateTime.parse(cells.get(0).strip()).withOffsetSameInstant(ZoneOffset.UTC)
            .truncatedTo(ChronoUnit.MICROS);
        int sequence = Integer.parseInt(cells.get(3).strip());
        Map<String, Object> payload;
        if ("payload".equals(field)) {
            payload = json.readValue(cells.get(4), new TypeReference<Map<String, Object>>() {});
        } else {
            var rule = rules.stream().filter(b -> b.covers(cells.get(1), cells.get(2), sampledAt))
                .findFirst().orElseThrow(IllegalArgumentException::new);
            if (!rule.field().equals(field)) throw new IllegalArgumentException();
            var value = cells.get(4).strip();
            var number = value.isEmpty() ? null : new java.math.BigDecimal(value).stripTrailingZeros();
            if (number != null && (number.precision() > 38 || Math.abs((long) number.scale()) > 100))
                throw new IllegalArgumentException();
            payload = new HashMap<>();
            payload.put(field, number == null ? null : number.scale() < 0 ? number.setScale(0) : number);
        }
        if (sampledAt.isAfter(now()) || sequence < 0 || payload == null) throw new IllegalArgumentException();
        return new Raw(cells.get(1), cells.get(2), sequence, sampledAt, payload);
    }

    byte[] export(SessionIdentity identity, String point, OffsetDateTime from, OffsetDateTime to,
                  String granularity, String format) throws IOException {
        return export(identity, point, from, to, granularity, format, "UTC");
    }

    byte[] export(SessionIdentity identity, String point, OffsetDateTime from, OffsetDateTime to,
                  String granularity, String format, String timeZone) throws IOException {
        String effective = resolution(from, to, granularity);
        var values = rows(identity, point, from, to, effective, 0, MAX_EXPORT_ROWS + 1, false, timeZone);
        if (values.size() > MAX_EXPORT_ROWS) {
            throw new PlatformException(413, "SERIES_EXPORT_LIMIT", "导出最多五万行，请缩短时间或选择更长聚合粒度");
        }
        if ("csv".equals(format)) {
            var csv = new StringBuilder("\uFEFF").append(String.join(",", EXPORT_HEADER)).append("\r\n");
            for (var row : values) {
                var valuesAtSample = cells(row);
                for (int column = 0; column < valuesAtSample.size(); column++) {
                    if (column != 0) csv.append(',');
                    csv.append(csvCell(valuesAtSample.get(column), column < 4 || column > 8));
                }
                csv.append("\r\n");
            }
            return csv.toString().getBytes(StandardCharsets.UTF_8);
        }
        if (!"xlsx".equals(format)) throw invalid("请选择 CSV 或 XLSX 导出格式");
        try (var workbook = new SXSSFWorkbook(100); var output = new ByteArrayOutputStream()) {
            var sheet = workbook.createSheet("Observations");
            var header = sheet.createRow(0);
            for (int column = 0; column < EXPORT_HEADER.size(); column++) {
                header.createCell(column).setCellValue(EXPORT_HEADER.get(column));
            }
            int line = 1;
            for (var sample : values) {
                var row = sheet.createRow(line++);
                var cells = cells(sample);
                for (int column = 0; column < cells.size(); column++) {
                    var value = cells.get(column);
                    if (column >= 4 && column <= 8 && !value.isBlank()) row.createCell(column).setCellValue(Double.parseDouble(value));
                    else row.createCell(column).setCellValue(value);
                }
            }
            workbook.write(output);
            return output.toByteArray();
        }
    }

    private static List<String> cells(SeriesRow row) {
        return List.of(row.sampledAt().toInstant().toString(), row.deviceId(), row.channel(), row.unit(), String.valueOf(row.count()),
            text(row.value()), text(row.mean()), text(row.min()), text(row.max()), text(row.quality()),
            String.valueOf(row.manuallyExcluded()), text(row.correctionReason()), text(row.bindingRevision()),
            text(row.bindingKind()), text(row.bindingStart()), text(row.bindingEnd()), text(row.bindingInferred()),
            text(row.templateId()), text(row.templateVersion()));
    }

    private static String csvCell(String value, boolean text) {
        String starting = value.stripLeading();
        if (text && !starting.isEmpty() && "=+-@".indexOf(starting.charAt(0)) >= 0) value = "'" + value;
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    private static String resolution(OffsetDateTime from, OffsetDateTime to, String type) {
        if (from == null || to == null || !from.isBefore(to) || Duration.between(from, to).compareTo(Duration.ofDays(366)) > 0) {
            throw invalid("查询时间须递增且跨度最多 366 天");
        }
        Duration window = Duration.between(from, to);
        if ("auto".equals(type)) {
            if (window.compareTo(Duration.ofHours(2)) <= 0) return "minute";
            return window.compareTo(Duration.ofDays(7)) <= 0 ? "hour" : "day";
        }
        if ("raw".equals(type) || INTERVALS.containsKey(type)) return type;
        throw invalid("聚合粒度须为自动、原始、分钟、小时或日");
    }

    private static boolean identifier(String value) {
        return value != null && !value.isBlank() && value.length() <= 128
            && value.chars().noneMatch(Character::isISOControl);
    }

    private static String text(Object value) { return value == null ? "" : value.toString(); }

    private static String digest(byte[] source) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private OffsetDateTime now() { return OffsetDateTime.now(clock.withZone(ZoneOffset.UTC)); }

    private static PlatformException invalid(String message) {
        return new PlatformException(400, "INVALID_SERIES_INPUT", message);
    }

    record SeriesRow(OffsetDateTime sampledAt, String deviceId, String channel, String unit, long count, Double value,
                     Double mean, Double min, Double max, Integer sequence, String quality, boolean manuallyExcluded,
                     long correctionRevision, String correctionReason, Long bindingRevision, String bindingKind,
                     OffsetDateTime bindingStart, OffsetDateTime bindingEnd, Boolean bindingInferred,
                     String templateId, String templateVersion) {}
    record SeriesPage(String resolution, List<SeriesRow> items) {}
    record Correction(String pointId, String deviceId, String channel, OffsetDateTime sampledAt, Integer sequence,
                      Long expectedRevision, Boolean excluded, String reason) {}
    record HistoryIssue(int line, String message) {}
    record HistoryResult(String sha256, String bindingDigest, boolean dryRun, int accepted, int duplicates, int missing, int conflicts, List<HistoryIssue> issues) {}
    private record HistoryKey(String deviceId, String channel, OffsetDateTime timestamp, int sequence) {}
    private record HistoryRow(int line, Raw sample) {}
}
