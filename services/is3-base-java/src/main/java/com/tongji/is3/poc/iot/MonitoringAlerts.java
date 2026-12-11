package com.tongji.is3.poc.iot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.registry.RegistryObjectKind;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class MonitoringAlerts {
    private static final Set<String> KINDS = Set.of("threshold", "rate", "offline");
    private static final Set<String> SEVERITIES = Set.of("notice", "warning", "alarm", "critical");
    private static final Set<String> DIRECTIONS = Set.of("above", "below");

    private static final RowMapper<Rule> RULE = (row, index) -> new Rule(
        row.getObject("rule_id", UUID.class), row.getLong("revision"), row.getString("name"), row.getString("point_id"),
        row.getString("measurement_code"), row.getString("measurement_ver"), row.getString("kind"), row.getString("severity"),
        row.getString("direction"), row.getObject("limit_value", Double.class), row.getString("unit"),
        row.getObject("window_seconds", Integer.class), row.getBoolean("enabled"),
        row.getObject("activated_at", OffsetDateTime.class));
    private static final RowMapper<Alert> ALERT = (row, index) -> new Alert(
        row.getObject("alert_id", UUID.class), row.getObject("rule_id", UUID.class), row.getString("rule_name"),
        row.getString("kind"), row.getString("severity"), row.getString("point_id"), row.getString("device_id"),
        row.getString("channel"), row.getObject("opened_at", OffsetDateTime.class),
        row.getObject("resolved_at", OffsetDateTime.class), row.getObject("sampled_at", OffsetDateTime.class),
        row.getObject("sample_seq", Integer.class), row.getObject("value", Double.class), row.getString("unit"));

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;
    private final ApplicationEventPublisher changes;
    private final AuditEventStore audit;
    private final ObjectMapper json;
    private final Clock clock;

    public MonitoringAlerts(JdbcTemplate jdbc, ApplicationEventPublisher changes, AuditEventStore audit,
                            ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
        this.changes = changes;
        this.audit = audit;
        this.json = json;
        this.clock = clock;
    }

    List<Rule> rules(SessionIdentity identity) {
        return named.query("""
            SELECT * FROM monitoring_alert_rule
            WHERE project_id=:project AND (:all OR point_id IN (:points))
            ORDER BY enabled DESC, name, rule_id
            """, scope(identity), RULE);
    }

    @Transactional
    public Rule save(SessionIdentity identity, UUID id, RuleChange change) {
        validate(change);
        String project = identity.projectId();
        if (id != null) {
            var previous = jdbc.query("SELECT * FROM monitoring_alert_rule WHERE project_id=? AND rule_id=? FOR UPDATE",
                RULE, project, id).stream().findFirst().orElseThrow(() -> missing("规则"));
            requireScope(identity, previous.pointId());
            if (change.expectedRevision() == null || previous.revision() != change.expectedRevision()) {
                throw new PlatformException(409, "ALERT_RULE_CHANGED", "规则已修改，请刷新后重试");
            }
        }
        requireScope(identity, change.pointId());
        validateScope(project, change);
        var now = now();
        Rule saved;
        if (id == null) {
            saved = jdbc.queryForObject("""
                INSERT INTO monitoring_alert_rule (project_id,name,point_id,measurement_code,measurement_ver,
                    kind,severity,direction,limit_value,unit,window_seconds,enabled,activated_at,updated_by)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?) RETURNING *
                """, RULE, project, change.name().strip(), change.pointId(), change.measurementCode(),
                change.measurementVersion(), change.kind(), change.severity(), change.direction(), change.limit(),
                change.unit(), change.windowSeconds(), change.enabled(), now, identity.principal());
        } else {
            saved = jdbc.queryForObject("""
                UPDATE monitoring_alert_rule SET revision=revision+1,name=?,point_id=?,measurement_code=?,measurement_ver=?,
                    kind=?,severity=?,direction=?,limit_value=?,unit=?,window_seconds=?,enabled=?,activated_at=?,updated_by=?
                WHERE project_id=? AND rule_id=? RETURNING *
                """, RULE, change.name().strip(), change.pointId(), change.measurementCode(), change.measurementVersion(),
                change.kind(), change.severity(), change.direction(), change.limit(), change.unit(), change.windowSeconds(),
                change.enabled(), now, identity.principal(), project, id);
            notifyPoints(project, jdbc.queryForList("""
                UPDATE monitoring_alert SET resolved_at=greatest(opened_at,?) WHERE project_id=? AND rule_id=?
                  AND resolved_at IS NULL RETURNING point_id
                """, String.class, now, project, id));
        }
        audit.append(project, saved.ruleId().toString(), identity.principal(), "monitoring.alertRule.save",
            json.createObjectNode().put("revision", saved.revision()).put("enabled", saved.enabled()));
        return saved;
    }

    List<Alert> list(SessionIdentity identity, boolean activeOnly) {
        var parameters = new java.util.HashMap<>(scope(identity));
        parameters.put("activeOnly", activeOnly);
        return named.query("""
            SELECT * FROM monitoring_alert
            WHERE project_id=:project AND (:all OR point_id IN (:points)) AND (NOT :activeOnly OR resolved_at IS NULL)
            ORDER BY opened_at DESC, alert_id LIMIT 200
            """, parameters, ALERT);
    }

    // 与观测同事务。通道锁由统一入口持有，每个告警规则按主键顺序锁定。
    void observe(Sample sample) {
        var now = now();
        var rules = jdbc.query("""
            SELECT r.* FROM monitoring_alert_rule r
            JOIN project p ON p.project_id=r.project_id AND p.status='active'
            JOIN facility f ON f.project_id=r.project_id AND f.object_id=? AND f.archived_at IS NULL
            WHERE r.project_id=? AND r.enabled AND (r.point_id=? OR (r.measurement_code=? AND r.measurement_ver=?))
            ORDER BY r.rule_id FOR UPDATE OF r
            """, RULE, sample.pointId(), sample.projectId(), sample.pointId(), sample.measurementCode(), sample.measurementVersion());
        jdbc.update("""
            INSERT INTO monitoring_channel_activity(project_id,device_id,channel,point_id,binding_from,received_at)
            VALUES (?,?,?,?,?,?)
            ON CONFLICT (project_id,device_id,channel,point_id) DO UPDATE
              SET binding_from=excluded.binding_from, received_at=excluded.received_at
            WHERE monitoring_channel_activity.binding_from::timestamptz <= excluded.binding_from::timestamptz
            """, sample.projectId(), sample.deviceId(), sample.channel(), sample.pointId(), sample.bindingFrom(), now);
        for (var rule : rules) {
            if ("offline".equals(rule.kind())) {
                resolve(sample.projectId(), rule.ruleId(), sample.deviceId(), sample.channel(), sample.pointId(), now);
            } else if ("good".equals(sample.quality()) && sample.value() != null && rule.unit().equals(sample.unit())) {
                Double value = "threshold".equals(rule.kind()) ? sample.value() : changeOverWindow(rule, sample);
                if (value == null) continue;
                if ("above".equals(rule.direction()) ? value >= rule.limit() : value <= rule.limit()) {
                    open(sample.projectId(), rule, sample.deviceId(), sample.channel(), sample.pointId(), now,
                        sample.sampledAt(), sample.sequence(), value, sample.unit());
                } else {
                    resolve(sample.projectId(), rule.ruleId(), sample.deviceId(), sample.channel(), sample.pointId(), now);
                }
            }
        }
    }

    @Scheduled(fixedDelayString = "${is3.monitoring.offline-poll-ms:1000}")
    @Transactional
    public void evaluateOffline() {
        var now = now();
        var rules = jdbc.query("""
            SELECT r.* FROM monitoring_alert_rule r
            JOIN project p ON p.project_id=r.project_id AND p.status='active'
            WHERE r.enabled AND r.kind='offline' ORDER BY r.project_id,r.rule_id FOR UPDATE OF r SKIP LOCKED
            """, (row, index) -> new ProjectRule(row.getString("project_id"), RULE.mapRow(row, index)));
        for (var item : rules) {
            var rule = item.rule();
            var project = item.projectId();
            var due = jdbc.query("""
                SELECT b.device_id,b.channel,b.point_id FROM channel_binding b
                JOIN facility f ON f.project_id=b.project_id AND f.object_id=b.point_id AND f.archived_at IS NULL
                LEFT JOIN iot_channel_revision r ON r.project_id=b.project_id AND r.channel_id=b.channel_id
                    AND r.revision=b.binding_revision
                LEFT JOIN iot_standard_channel s ON s.project_id=r.project_id AND s.product_id=r.product_id
                    AND s.product_ver=r.product_ver AND s.standard_code=r.standard_code
                LEFT JOIN monitoring_channel_activity a ON a.project_id=b.project_id AND a.device_id=b.device_id
                    AND a.channel=b.channel AND a.point_id=b.point_id AND a.binding_from=b.valid_from
                WHERE b.project_id=? AND b.valid_to IS NULL AND b.valid_from::timestamptz<=?::timestamptz
                  AND (b.point_id=? OR (s.measurement_code=? AND s.measurement_ver=?))
                  AND greatest(b.valid_from::timestamptz,?::timestamptz,a.received_at)<=?::timestamptz
                  AND NOT EXISTS (SELECT 1 FROM monitoring_alert a WHERE a.project_id=b.project_id AND a.rule_id=?
                    AND a.device_id=b.device_id AND a.channel=b.channel AND a.point_id=b.point_id AND a.resolved_at IS NULL)
                ORDER BY b.device_id,b.channel LIMIT 100
                """, (row, i) -> new Stream(row.getString(1), row.getString(2), row.getString(3)),
                project, now, rule.pointId(), rule.measurementCode(), rule.measurementVersion(), rule.activatedAt(),
                now.minusSeconds(rule.windowSeconds()), rule.ruleId());
            for (var stream : due) {
                open(project, rule, stream.deviceId(), stream.channel(), stream.pointId(), now, null, null, null, null);
            }
            notifyPoints(project, jdbc.queryForList("""
                UPDATE monitoring_alert a SET resolved_at=greatest(a.opened_at,?) WHERE a.project_id=? AND a.rule_id=?
                  AND a.resolved_at IS NULL AND NOT EXISTS (
                    SELECT 1 FROM channel_binding b JOIN facility f ON f.project_id=b.project_id AND f.object_id=b.point_id
                    WHERE b.project_id=a.project_id AND b.device_id=a.device_id AND b.channel=a.channel
                      AND b.point_id=a.point_id AND b.valid_to IS NULL AND f.archived_at IS NULL
                  ) RETURNING point_id
                """, String.class, now, project, rule.ruleId()));
        }
    }

    private Double changeOverWindow(Rule rule, Sample sample) {
        var boundary = sample.sampledAt().minusSeconds(rule.windowSeconds());
        return jdbc.query("""
            SELECT sampled_at,value_si FROM observation
            WHERE project_id=? AND device_id=? AND channel=? AND point_id=? AND unit_si=?
              AND sampled_at>=? AND sampled_at<=? AND quality='good' AND NOT manually_excluded
            ORDER BY sampled_at DESC,seq DESC LIMIT 1
            """, (row, i) -> {
            var earlier = row.getObject(1, OffsetDateTime.class);
            double elapsed = Duration.between(earlier, sample.sampledAt()).toMillis() / 1000.0;
            return (sample.value() - row.getDouble(2)) * rule.windowSeconds() / elapsed;
        }, sample.projectId(), sample.deviceId(), sample.channel(), sample.pointId(), sample.unit(),
            boundary.minusSeconds(rule.windowSeconds()), boundary).stream().filter(Double::isFinite).findFirst().orElse(null);
    }

    private void open(String project, Rule rule, String device, String channel, String point, OffsetDateTime now,
                      OffsetDateTime sampledAt, Integer sequence, Double value, String unit) {
        int inserted = jdbc.update("""
            INSERT INTO monitoring_alert (project_id,rule_id,rule_revision,rule_name,kind,severity,point_id,device_id,channel,
                opened_at,sampled_at,sample_seq,value,unit) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            ON CONFLICT (project_id,rule_id,device_id,channel,point_id) WHERE resolved_at IS NULL DO NOTHING
            """, project, rule.ruleId(), rule.revision(), rule.name(), rule.kind(), rule.severity(), point, device, channel,
            now, sampledAt, sequence, value, unit);
        if (inserted > 0) changes.publishEvent(new MonitoringAlertUpdates.Change(project, point));
    }

    private void resolve(String project, UUID rule, String device, String channel, String point, OffsetDateTime now) {
        int updated = jdbc.update("""
            UPDATE monitoring_alert SET resolved_at=greatest(opened_at,?) WHERE project_id=? AND rule_id=?
              AND device_id=? AND channel=? AND point_id=? AND resolved_at IS NULL
            """, now, project, rule, device, channel, point);
        if (updated > 0) changes.publishEvent(new MonitoringAlertUpdates.Change(project, point));
    }

    private void notifyPoints(String project, List<String> points) {
        points.stream().distinct().forEach(point -> changes.publishEvent(new MonitoringAlertUpdates.Change(project, point)));
    }

    private static Map<String, Object> scope(SessionIdentity identity) {
        return Map.of("project", identity.projectId(), "all", identity.allObjects(), "points",
            identity.objectIds().isEmpty() ? Set.of("") : identity.objectIds());
    }

    private static void requireScope(SessionIdentity identity, String point) {
        if (point != null) {
            identity.requireObject(identity.projectId(), point);
        } else if (!identity.allObjects()) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "测量项规则需要工程级数据权限");
        }
    }

    private void validateScope(String project, RuleChange change) {
        if (change.pointId() != null) {
            var kinds = jdbc.queryForList("""
                SELECT kind FROM facility WHERE project_id=? AND object_id=? AND archived_at IS NULL
                """, String.class, project, change.pointId());
            if (kinds.stream().noneMatch(RegistryObjectKind::isPoint)) throw missing("活动测点");
        } else {
            var units = jdbc.queryForList("""
                SELECT unit FROM iot_measurement_version WHERE project_id=? AND measurement_code=? AND version=?
                """, String.class, project, change.measurementCode(), change.measurementVersion());
            if (units.isEmpty()) throw missing("测量项版本");
            if (!"offline".equals(change.kind()) && !units.getFirst().equals(change.unit())) {
                throw invalid("数值规则的单位须与测量项版本一致");
            }
        }
    }

    private static void validate(RuleChange change) {
        if (change.name() == null || change.name().isBlank() || change.name().strip().length() > 120
            || change.kind() == null || !KINDS.contains(change.kind())
            || change.severity() == null || !SEVERITIES.contains(change.severity()) || change.enabled() == null) {
            throw invalid("请填写规则名称、类型、等级和启用状态");
        }
        if ((change.pointId() == null) == (change.measurementCode() == null)
            || (change.measurementCode() == null) != (change.measurementVersion() == null)) {
            throw invalid("规则须指定一个测点或一个测量项版本");
        }
        boolean offline = "offline".equals(change.kind());
        if (offline && (change.direction() != null || change.limit() != null || change.unit() != null)) {
            throw invalid("断线规则只使用超时秒数");
        }
        if (!offline && (change.direction() == null || !DIRECTIONS.contains(change.direction())
            || change.limit() == null || !Double.isFinite(change.limit()) || change.unit() == null || change.unit().isBlank())) {
            throw invalid("请填写比较方向、有限阈值和单位");
        }
        Integer window = change.windowSeconds();
        if ("threshold".equals(change.kind()) ? window != null : window == null || window < 1 || window > 604800) {
            throw invalid("断线时长或速率窗口须为 1 到 604800 秒");
        }
    }

    private OffsetDateTime now() { return OffsetDateTime.now(clock.withZone(ZoneOffset.UTC)); }

    static PlatformException invalid(String message) { return new PlatformException(400, "INVALID_ALERT_RULE", message); }
    private static PlatformException missing(String subject) { return new PlatformException(404, "NOT_FOUND", subject + "不存在"); }

    record Rule(UUID ruleId, long revision, String name, String pointId, String measurementCode, String measurementVersion,
                String kind, String severity, String direction, Double limit, String unit, Integer windowSeconds,
                boolean enabled, OffsetDateTime activatedAt) {}
    record RuleChange(Long expectedRevision, String name, String pointId, String measurementCode, String measurementVersion,
                      String kind, String severity, String direction, Double limit, String unit, Integer windowSeconds,
                      Boolean enabled) {}
    record Alert(UUID alertId, UUID ruleId, String ruleName, String kind, String severity, String pointId, String deviceId,
                 String channel, OffsetDateTime openedAt, OffsetDateTime resolvedAt, OffsetDateTime sampledAt,
                 Integer sampleSequence, Double value, String unit) {}
    record Sample(String projectId, String pointId, String deviceId, String channel, String bindingFrom, String measurementCode,
                  String measurementVersion, OffsetDateTime sampledAt, int sequence, Double value, String unit, String quality) {}
    private record ProjectRule(String projectId, Rule rule) {}
    private record Stream(String deviceId, String channel, String pointId) {}
}
