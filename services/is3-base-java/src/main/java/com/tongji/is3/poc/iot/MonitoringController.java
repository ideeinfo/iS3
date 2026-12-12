package com.tongji.is3.poc.iot;

import com.tongji.is3.poc.auth.SessionIdentity;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/poc/v1/monitoring")
class MonitoringController {
    private final MonitoringAlerts alerts;
    private final MonitoringAlertUpdates updates;
    private final MonitoringSeries series;

    MonitoringController(MonitoringAlerts alerts, MonitoringAlertUpdates updates, MonitoringSeries series) {
        this.alerts = alerts;
        this.updates = updates;
        this.series = series;
    }

    @GetMapping("/alert-rules")
    List<MonitoringAlerts.Rule> listMonitoringRules(HttpServletRequest request) {
        return alerts.rules(SessionIdentity.require(request));
    }

    @PostMapping("/alert-rules")
    @ResponseStatus(HttpStatus.CREATED)
    MonitoringAlerts.Rule createMonitoringRule(HttpServletRequest request, @RequestBody MonitoringAlerts.RuleChange body) {
        return alerts.save(SessionIdentity.require(request), null, body);
    }

    @PutMapping("/alert-rules/{ruleId}")
    MonitoringAlerts.Rule updateMonitoringRule(HttpServletRequest request, @PathVariable UUID ruleId,
                                               @RequestBody MonitoringAlerts.RuleChange body) {
        return alerts.save(SessionIdentity.require(request), ruleId, body);
    }

    @GetMapping("/alerts")
    ResponseEntity<List<MonitoringAlerts.Alert>> listMonitoringAlerts(HttpServletRequest request,
                                                                     @RequestParam(defaultValue = "true") boolean activeOnly) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(alerts.list(SessionIdentity.require(request), activeOnly));
    }

    @GetMapping(path = "/alerts/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    ResponseEntity<SseEmitter> streamMonitoringAlerts(HttpServletRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .header("X-Accel-Buffering", "no").body(updates.subscribe(SessionIdentity.require(request)));
    }

    @GetMapping("/series")
    MonitoringSeries.SeriesPage queryMonitoringSeries(HttpServletRequest request, @RequestParam String pointId,
                                                      @RequestParam OffsetDateTime from, @RequestParam OffsetDateTime to,
                                                      @RequestParam(defaultValue = "auto") String resolution,
                                                      @RequestParam(defaultValue = "0") int offset,
                                                      @RequestParam(defaultValue = "1000") int limit,
                                                      @RequestParam(defaultValue = "false") boolean includeExcluded,
                                                      @RequestParam(defaultValue = "UTC") String timeZone) {
        return series.page(SessionIdentity.require(request), pointId, from, to, resolution, offset, limit, includeExcluded, timeZone);
    }

    @PutMapping("/series/quality")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void correctMonitoringSample(HttpServletRequest request, @RequestBody MonitoringSeries.Correction input) {
        series.correct(SessionIdentity.require(request), input);
    }

    @GetMapping("/series/templates")
    ResponseEntity<?> getHistoryTemplates(HttpServletRequest request, @RequestParam String pointId,
                                          @RequestParam(defaultValue = "fields") String format,
                                          @RequestParam(required = false) String deviceId,
                                          @RequestParam(required = false) String channel) throws IOException {
        var bindings = series.currentBindings(SessionIdentity.require(request), pointId);
        var response = ResponseEntity.ok().cacheControl(CacheControl.noStore());
        if ("fields".equals(format)) return response.body(bindings);
        var rule = bindings.stream().filter(b -> b.deviceId().equals(deviceId) && b.channel().equals(channel))
            .findFirst().orElseThrow(() -> new com.tongji.is3.poc.common.PlatformException(
                409, "SERIES_BINDING_CHANGED", "请选择当前测点已激活的设备和通道"));
        byte[] file = HistoryTemplates.file(rule, format);
        String mime = "csv".equals(format) ? "text/csv; charset=UTF-8" :
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
        return response.contentType(MediaType.parseMediaType(mime))
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("history." + format).build().toString())
            .body(file);
    }

    @PostMapping(path = "/series/imports", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    MonitoringSeries.HistoryResult importMonitoringHistory(HttpServletRequest request, @RequestParam String pointId,
                                                          @RequestParam(defaultValue = "true") boolean dryRun,
                                                          @RequestParam(required = false) String expectedSha256,
                                                          @RequestParam(required = false) String expectedBindingDigest) throws IOException {
        var identity = SessionIdentity.require(request);
        var bytes = request.getInputStream().readNBytes(MonitoringSeries.MAX_IMPORT_BYTES + 1);
        return series.importData(identity, pointId, dryRun, expectedSha256, expectedBindingDigest, bytes);
    }

    @GetMapping("/series/export")
    ResponseEntity<byte[]> exportMonitoringSeries(HttpServletRequest request, @RequestParam String pointId,
                                                   @RequestParam OffsetDateTime from, @RequestParam OffsetDateTime to,
                                                   @RequestParam(defaultValue = "auto") String resolution,
                                                   @RequestParam(defaultValue = "csv") String format,
                                                   @RequestParam(defaultValue = "UTC") String timeZone) throws IOException {
        var bytes = series.export(SessionIdentity.require(request), pointId, from, to, resolution, format, timeZone);
        String mime = "csv".equals(format) ? "text/csv; charset=UTF-8" :
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.parseMediaType(mime))
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("observations." + format).build().toString())
            .body(bytes);
    }
}
