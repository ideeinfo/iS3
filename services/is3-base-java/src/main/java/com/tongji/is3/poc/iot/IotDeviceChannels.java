package com.tongji.is3.poc.iot;

import static com.tongji.is3.poc.iot.IotDefinitions.conflict;
import static com.tongji.is3.poc.iot.IotDefinitions.invalid;
import static com.tongji.is3.poc.iot.IotDefinitions.reference;
import static com.tongji.is3.poc.iot.IotDefinitions.requireProjectWrite;
import static com.tongji.is3.poc.iot.IotDefinitions.text;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.IdempotencyAspect;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.ActivateIotChannel;
import com.tongji.is3.poc.generated.model.ChangeIotDeviceSource;
import com.tongji.is3.poc.generated.model.IotChannelChange;
import com.tongji.is3.poc.generated.model.IotChannelCommandResult;
import com.tongji.is3.poc.generated.model.IotDefinitionRef;
import com.tongji.is3.poc.generated.model.IotDevice;
import com.tongji.is3.poc.generated.model.IotDeviceChannel;
import com.tongji.is3.poc.generated.model.IotDeviceSource;
import com.tongji.is3.poc.generated.model.IotTrialBatch;
import com.tongji.is3.poc.generated.model.IotTrialGroup;
import com.tongji.is3.poc.generated.model.IotTrialResult;
import com.tongji.is3.poc.generated.model.IotTrialResults;
import com.tongji.is3.poc.generated.model.IotTrialSample;
import com.tongji.is3.poc.generated.model.LegacyDeviceChannel;
import com.tongji.is3.poc.generated.model.RegisterIotDevice;
import com.tongji.is3.poc.generated.model.SaveIotChannelDraft;
import com.tongji.is3.poc.generated.model.SetIotWireChannel;
import com.tongji.is3.poc.generated.model.Template;
import com.tongji.is3.poc.registry.RegistryObjectKind;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class IotDeviceChannels {
    private static final DateTimeFormatter UTC_MICROS = new DateTimeFormatterBuilder().appendInstant(6).toFormatter();
    private static final String CHANNELS = """
        SELECT c.channel_id,c.device_id,c.standard_code,c.wire_code,c.revision,d.revision AS device_revision,
               d.product_id,d.product_ver,s.measurement_code,s.measurement_ver,m.unit,s.payload_field_override,
               r.config_json AS rule,active.point_id AS active_point,active.revision AS active_revision,
               draft.point_id AS draft_point,draft.revision AS draft_revision,draft.wire_code AS draft_wire,
               draft.effective_template_id,draft.effective_template_ver,
               EXISTS (SELECT 1 FROM iot_channel_revision past
                       WHERE (past.project_id,past.channel_id)=(c.project_id,c.channel_id)
                         AND past.state='closed') AS has_history
        FROM iot_device_channel c JOIN iot_device d USING (project_id,device_id)
        JOIN iot_standard_channel s ON (s.project_id,s.product_id,s.product_ver,s.standard_code)=
                                       (d.project_id,d.product_id,d.product_ver,c.standard_code)
        JOIN iot_measurement_version m ON (m.project_id,m.measurement_code,m.version)=
                                         (s.project_id,s.measurement_code,s.measurement_ver)
        JOIN config_version r ON (r.project_id,r.config_id,r.version)=
            (m.project_id,coalesce(s.template_id,m.template_id),coalesce(s.template_ver,m.template_ver))
        LEFT JOIN iot_channel_revision active ON (active.project_id,active.channel_id)=(c.project_id,c.channel_id)
             AND active.state='enabled'
        LEFT JOIN iot_channel_revision draft ON (draft.project_id,draft.channel_id)=(c.project_id,c.channel_id)
             AND draft.state='draft'
        """;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    private final IotPythonClient python;
    private final AuditEventStore audit;

    IotDeviceChannels(JdbcTemplate jdbc, ObjectMapper json, Clock clock, IotPythonClient python, AuditEventStore audit) {
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
        this.python = python;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public List<IotDevice> devices(SessionIdentity identity) {
        boolean transportVisible = identity.roles().contains("iot_engineer");
        return jdbc.query("""
            SELECT d.device_id,d.product_id,d.product_ver,d.state,d.revision,d.site_id,d.gateway_id,d.protocol_address
            FROM iot_device d WHERE d.project_id=? ORDER BY d.device_id
            """, (row, index) -> new IotDevice(row.getString(1), new IotDefinitionRef(row.getString(2), row.getString(3)),
            IotDevice.StateEnum.fromValue(row.getString(4)), row.getLong(5),
            transportVisible && row.getString(6) != null
                ? new IotDeviceSource(row.getString(6), row.getString(7), row.getString(8)) : null), identity.projectId())
            .stream().filter(device -> identity.allObjects()
                || !channels(identity, device.deviceId(), null, null).isEmpty()).toList();
    }

    @Transactional(readOnly = true)
    public List<IotDeviceChannel> channels(SessionIdentity who, String device, String point, String measurement) {
        if (point != null) who.requireObject(who.projectId(), point);
        return jdbc.query(CHANNELS + """
            WHERE c.project_id=? AND c.retired_at IS NULL AND (?::text IS NULL OR c.device_id=?)
              AND (?::text IS NULL OR s.measurement_code=?)
              AND (?::text IS NULL OR active.point_id=? OR draft.point_id=?)
            ORDER BY c.device_id,c.standard_code
            """, this::channelRow, who.projectId(), device, device, measurement, measurement, point, point, point)
            .stream().filter(row -> who.allObjects() || visible(who, row.activePoint()) || visible(who, row.draftPoint()))
            .map(row -> row.view(who)).toList();
    }

    @Transactional(readOnly = true)
    public List<LegacyDeviceChannel> legacyChannels(SessionIdentity who) {
        return jdbc.query("""
            SELECT b.device_id,b.channel,b.point_id FROM channel_binding b
            WHERE b.project_id=? AND b.valid_to IS NULL AND b.channel_id IS NULL
            AND NOT EXISTS (SELECT 1 FROM iot_device d WHERE (d.project_id,d.device_id)=(b.project_id,b.device_id))
            ORDER BY b.device_id,b.channel
            """, (row, i) -> new LegacyDeviceChannel(row.getString(1), row.getString(2), row.getString(3)), who.projectId())
            .stream().filter(row -> visible(who, row.pointId())).toList();
    }

    @Transactional
    public IotDevice register(SessionIdentity identity, RegisterIotDevice input) {
        requireProjectWrite(identity);
        String project = identity.projectId();
        String device = text(input.deviceId(), "设备编号");
        IotDefinitionRef product = reference(input.product(), "产品");
        lockDevice(jdbc, project, device);
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM channel_binding WHERE project_id=? AND device_id=?)
                OR EXISTS(SELECT 1 FROM observation WHERE project_id=? AND device_id=?)
            """, Boolean.class, project, device, project, device))) {
            throw conflict("设备编号已有采集历史，请通过存量通道签认补全");
        }
        List<String> standards = jdbc.queryForList("""
            SELECT standard_code FROM iot_standard_channel
            WHERE project_id=? AND product_id=? AND product_ver=? ORDER BY standard_code
            """, String.class, project, product.code(), product.version());
        if (standards.isEmpty()) throw invalid("请选择已发布标准通道的产品版本");
        IotDeviceSource source = normalize(input.source());
        OffsetDateTime now = now();
        try {
            jdbc.update("""
                INSERT INTO iot_device (project_id,device_id,product_id,product_ver,site_id,gateway_id,protocol_address,registered_at)
                VALUES (?,?,?,?,?,?,?,?)
                """, project, device, product.code(), product.version(), source == null ? null : source.siteId(),
                source == null ? null : source.gatewayId(), source == null ? null : source.protocolAddress(), now);
        } catch (DuplicateKeyException error) {
            throw conflict("设备编号或来源地址已登记");
        }
        for (String slot : standards) {
            jdbc.update("INSERT INTO iot_device_channel (project_id, device_id, standard_code) VALUES (?,?,?)",
                project, device, slot);
        }
        if (source != null) openSource(project, device, source, now, "设备登记");
        return new IotDevice(device, product, IotDevice.StateEnum.ACTIVE, 1L, source);
    }

    @Transactional
    public IotChannelCommandResult configureSource(SessionIdentity identity, String device, ChangeIotDeviceSource input) {
        requireProjectWrite(identity);
        String project = identity.projectId();
        lockDevice(jdbc, project, device);
        long revision = jdbc.query("SELECT revision FROM iot_device WHERE project_id=? AND device_id=? AND state='active'",
            (row, index) -> row.getLong(1), project, device).stream().findFirst().orElseThrow(IotDeviceChannels::missing);
        requireRevision(input.expectedRevision(), revision);
        IotDeviceSource source = normalize(input.source());
        OffsetDateTime now = now();
        if (source == null) throw invalid("请填写设备来源");
        try {
            jdbc.update("""
                UPDATE iot_device SET site_id=?,gateway_id=?,protocol_address=?,revision=revision+1
                WHERE project_id=? AND device_id=?
                """, source.siteId(), source.gatewayId(), source.protocolAddress(), project, device);
        } catch (DuplicateKeyException error) {
            throw conflict("该站点网关的来源地址已被占用");
        }
        OffsetDateTime switchAt = jdbc.query("""
            SELECT valid_from FROM iot_device_source_period
            WHERE project_id=? AND device_id=? AND valid_to IS NULL
            """, (row, index) -> row.getObject(1, OffsetDateTime.class), project, device).stream()
            .findFirst().filter(time -> !now.isAfter(time)).map(time -> time.plus(1, ChronoUnit.MICROS)).orElse(now);
        jdbc.update("UPDATE iot_device_source_period SET valid_to=? WHERE project_id=? AND device_id=? AND valid_to IS NULL",
            switchAt, project, device);
        openSource(project, device, source, switchAt, text(input.reason(), "来源变更依据"));
        return new IotChannelCommandResult(revision + 1, device, "active");
    }

    @Transactional
    public IotChannelCommandResult assignWire(SessionIdentity who, UUID id, SetIotWireChannel input) {
        ChannelEntry row = lockChannel(who, id);
        requireRevision(input.expectedRevision(), row.revision());
        String wire = text(input.wireChannel(), "原始通道号");
        if (wire.equals(row.wire())) return command(row, row.revision(), row.state());
        if (row.activeRevision() != null) throw conflict("请先停止当前采集，再修改原始通道号");
        String project = who.projectId();
        int made = jdbc.update("""
            INSERT INTO iot_wire_channel(project_id,device_id,wire_code,channel_id,evidence)
            VALUES (?,?,?,?,?) ON CONFLICT DO NOTHING
            """, project, row.device(), wire, id, text(input.evidenceRef(), "接线依据"));
        if (made == 0 && !id.equals(jdbc.queryForObject("""
            SELECT channel_id FROM iot_wire_channel WHERE project_id=? AND device_id=? AND wire_code=?
            """, UUID.class, project, row.device(), wire))) {
            throw conflict("该设备的原始通道已登记到另一标准通道");
        }
        cancelDraft(project, id);
        jdbc.update("UPDATE iot_device_channel SET wire_code=?,revision=revision+1 WHERE project_id=? AND channel_id=?",
            wire, project, id);
        return command(row, row.revision() + 1, "unbound");
    }

    @Transactional
    public IotChannelCommandResult saveDraft(SessionIdentity who, UUID id, SaveIotChannelDraft input) {
        ChannelEntry row = lockChannel(who, id);
        requireRevision(input.expectedRevision(), row.revision());
        if (row.wire() == null) throw invalid("请先登记原始通道号");
        String project = who.projectId();
        String point = text(input.pointId(), "台账测点");
        who.requireObject(project, point);
        if (jdbc.queryForList("SELECT kind FROM facility WHERE project_id=? AND object_id=?", String.class, project, point)
            .stream().noneMatch(RegistryObjectKind::isPoint)) throw invalid("请选择本工程已登记的测点");
        Template effective = effectiveTemplate(project, row);
        long revision = row.revision() + 1;
        cancelDraft(project, id);
        jdbc.update("""
            INSERT INTO iot_channel_revision(project_id,channel_id,revision,product_id,product_ver,standard_code,
                point_id,device_id,wire_code,effective_template_id,effective_template_ver,state)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,'draft')
            """, project, id, revision, row.product().code(), row.product().version(), row.slot(),
            point, row.device(), row.wire(), effective.templateId(), effective.version());
        bump(project, id);
        return command(row, revision, "draft");
    }

    @Transactional
    public IotTrialResults trial(SessionIdentity who, IotTrialBatch batch) {
        requireProjectWrite(who);
        String project = who.projectId();
        if (batch.groups().stream().mapToLong(group -> group.frames().size()).sum() > 1000) {
            throw invalid("一次现场试采最多校验 1000 条报文");
        }
        batch.groups().stream().map(IotTrialGroup::deviceId).distinct().sorted()
            .forEach(device -> lockDevice(jdbc, project, device));
        return new IotTrialResults(batch.groups().stream().map(group -> trialGroup(who, batch, group)).toList());
    }

    private IotTrialResult trialGroup(SessionIdentity who, IotTrialBatch batch, IotTrialGroup group) {
        String project = who.projectId();
        var known = jdbc.query("""
            SELECT channel_id FROM iot_wire_channel WHERE project_id=? AND device_id=? AND wire_code=?
            """, (row, index) -> row.getObject(1, UUID.class), project, group.deviceId(), group.wireChannel()).stream().findFirst();
        if (known.isEmpty()) return trialResult(group, null, "unmatched", "原始通道尚未登记");
        ChannelEntry row = readChannel(project, known.get());
        if (!group.wireChannel().equals(row.wire()) || row.draftRevision() == null) {
            return trialResult(group, row, "unbound", "当前通道没有待试采的测点修订");
        }
        if (!Objects.equals(group.channelId(), row.id()) || !Objects.equals(group.expectedRevision(), row.revision())) {
            return trialResult(group, row, "stale", "通道已变更，请重新读取后试采");
        }
        who.requireObject(project, row.draftPoint());
        Template rule = storedRule(project, row);
        var series = new ArrayList<IotTrialSample>();
        var seen = new HashMap<TrialKey, String>();
        OffsetDateTime latest = null;
        boolean valid = false, contradictory = false;
        for (var frame : group.frames()) {
            if (!row.device().equals(frame.deviceId()) || !row.wire().equals(frame.channel())) {
                return trialResult(group, row, "failed", "分组内有设备或通道不匹配的报文");
            }
            JsonNode payload = json.valueToTree(frame.payload());
            if (!payload.isObject() || frame.seq() < 0) {
                return trialResult(group, row, "failed", "报文序号或 JSON 载荷无效");
            }
            var sampledAt = frame.sampledAt().withOffsetSameInstant(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
            String hash = digest(payload);
            String previous = seen.putIfAbsent(new TrialKey(sampledAt, frame.seq()), hash);
            if (previous != null) {
                final boolean duplicate = previous.equals(hash);
                contradictory |= !duplicate;
                series.add(new IotTrialSample(frame.sampledAt(), frame.seq(), null, rule.sourceUnit(), null,
                    rule.targetUnit(), IotTrialSample.QualityEnum.fromValue(duplicate ? "duplicate" : "conflict")));
                continue;
            }
            IotPythonClient.Conversion converted;
            try {
                converted = python.convert(new IotPythonClient.ConversionRequest(rule.field(), rule.factor(), rule.offset(),
                    sampledAt, payload, latest, null));
            } catch (PlatformException error) {
                if (error.status().value() != 422) throw error;
                return trialResult(group, row, "failed", "载荷无法按所选模板换算");
            }
            valid |= converted.valueSi() != null;
            String quality = "stored".equals(converted.outcome()) ? "good" : converted.outcome();
            series.add(new IotTrialSample(frame.sampledAt(), frame.seq(), converted.rawValue(), rule.sourceUnit(),
                converted.valueSi(), rule.targetUnit(), IotTrialSample.QualityEnum.fromValue(quality)));
            if (latest == null || sampledAt.isAfter(latest)) latest = sampledAt;
        }
        String status = valid && !contradictory ? "passed" : "failed";
        var receipt = UUID.randomUUID();
        jdbc.update("""
            INSERT INTO iot_trial_receipt(project_id,receipt_id,channel_id,revision,input_sha256,config_sha256,source,outcome,actor)
            VALUES (?,?,?,?,?,?,?,?,?)
            """, project, receipt, row.id(), row.draftRevision(), batch.inputSHA256(), fingerprint(row, rule),
            batch.source().getValue(), status, who.principal());
        audit.append(project, row.id().toString(), who.principal(), "trialRegisteredChannel",
            json.createObjectNode().put("receiptId",receipt.toString()).put("inputSHA256",batch.inputSHA256())
                .put("source",batch.source().getValue()).put("outcome",status));
        return new IotTrialResult(group.deviceId(), group.wireChannel(), row.id(), row.draftRevision(),
            IotTrialResult.OutcomeEnum.fromValue(status), receipt,
            contradictory ? "同一采样时刻和序号出现不同载荷" : !valid ? "没有可用数值" : null, series);
    }

    @Transactional
    public IotChannelCommandResult activate(SessionIdentity who, UUID id, ActivateIotChannel input) {
        ChannelEntry row = lockChannel(who, id);
        requireRevision(input.expectedRevision(), row.revision());
        if (row.draftRevision() == null) throw conflict("通道没有待启用的测点修订");
        String project = who.projectId();
        Template template = storedRule(project, row);
        String config = fingerprint(row, template);
        boolean confirmed = Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM iot_trial_receipt WHERE project_id=? AND receipt_id=? AND channel_id=?
              AND revision=? AND config_sha256=? AND source='field_file' AND outcome='passed')
            """, Boolean.class, project, input.receiptId(), id, row.draftRevision(), config));
        if (!confirmed) throw conflict("请按当前测点和换算规则完成现场试采");
        String boundary = boundary(project, row);
        closeInterval(project, row, boundary);
        jdbc.update("""
            INSERT INTO channel_binding (project_id,device_id,channel,valid_from,point_id,template_id,template_ver,
                product_id,product_ver,channel_id,binding_revision)
            VALUES (?,?,?,?,?,?,?,?,?,?,?)
            """, project, row.device(), row.draftWire(), boundary, row.draftPoint(), template.templateId(),
            template.version(), row.product().code(), row.product().version(), id, row.draftRevision());
        jdbc.update("UPDATE iot_channel_revision SET state='enabled' WHERE project_id=? AND channel_id=? AND revision=?",
            project, id, row.draftRevision());
        bump(project, id);
        return command(row, row.revision() + 1, "enabled");
    }

    @Transactional
    public IotChannelCommandResult stop(SessionIdentity who, UUID id, IotChannelChange input) {
        ChannelEntry row = lockChannel(who, id);
        requireRevision(input.expectedRevision(), row.revision());
        if (row.activeRevision() == null) throw conflict("当前没有生效的采集区间");
        String project = who.projectId();
        closeInterval(project, row, boundary(project, row));
        cancelDraft(project, id);
        bump(project, id);
        audit.append(project, id.toString(), who.principal(), "closeChannelInterval",
            json.createObjectNode().put("reason", text(input.reason(), "停止原因")));
        return command(row, row.revision() + 1, "stopped");
    }

    static void lockDevice(JdbcTemplate jdbc, String project, String device) {
        // Every writer uses the device lock before resolving aliases or changing a binding interval.
        String key = "is3:iot:device:" + project.length() + ":" + project + device;
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rows -> null, key);
    }

    static boolean registered(JdbcTemplate jdbc, String project, String device) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM iot_device WHERE project_id=? AND device_id=?)
            """, Boolean.class, project, device));
    }

    private ChannelEntry lockChannel(SessionIdentity who, UUID id) {
        requireProjectWrite(who);
        String project = who.projectId();
        String device = jdbc.query("""
            SELECT device_id FROM iot_device_channel WHERE project_id=? AND channel_id=? AND retired_at IS NULL
            """, (row, index) -> row.getString(1), project, id).stream().findFirst().orElseThrow(IotDeviceChannels::missing);
        lockDevice(jdbc, project, device);
        ChannelEntry row = readChannel(project, id);
        if (row.activePoint() != null) who.requireObject(project, row.activePoint());
        if (row.draftPoint() != null) who.requireObject(project, row.draftPoint());
        return row;
    }

    private ChannelEntry readChannel(String project, UUID id) {
        return jdbc.query(CHANNELS + " WHERE c.project_id=? AND c.channel_id=? AND c.retired_at IS NULL",
            this::channelRow, project, id).stream().findFirst().orElseThrow(IotDeviceChannels::missing);
    }

    private ChannelEntry channelRow(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        return new ChannelEntry(row.getObject("channel_id", UUID.class), row.getString("device_id"),
            row.getString("standard_code"), row.getString("wire_code"), row.getLong("revision"),
            row.getLong("device_revision"), new IotDefinitionRef(row.getString("product_id"), row.getString("product_ver")),
            new IotDefinitionRef(row.getString("measurement_code"), row.getString("measurement_ver")), row.getString("unit"),
            row.getString("payload_field_override"), IotDefinitions.decode(json, row.getString("rule"), Template.class),
            row.getString("active_point"), row.getObject("active_revision", Long.class),
            row.getString("draft_point"), row.getObject("draft_revision", Long.class), row.getString("draft_wire"),
            row.getString("effective_template_id"), row.getString("effective_template_ver"), row.getBoolean("has_history"));
    }

    private Template effectiveTemplate(String project, ChannelEntry row) {
        Template template = row.rule();
        if (row.payloadFieldOverride() == null || row.payloadFieldOverride().equals(template.field())) return template;
        String hash = digest(json.valueToTree(List.of(template, row.payloadFieldOverride())));
        var materialized = new Template("iot-effective-" + hash, template.version(), row.payloadFieldOverride(),
            template.sourceUnit(),template.targetUnit(),template.factor(),template.offset(),template.timeField());
        String config = json.valueToTree(materialized).toString();
        jdbc.update("""
            INSERT INTO config_version(project_id,config_id,version,kind,state,config_json)
            VALUES (?,?,?,'iotEffectiveTemplate','published',?) ON CONFLICT DO NOTHING
            """, project, materialized.templateId(), materialized.version(), config);
        boolean same = Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT kind='iotEffectiveTemplate' AND state='published' AND config_json::jsonb=?::jsonb
            FROM config_version WHERE project_id=? AND config_id=? AND version=?
            """, Boolean.class, config, project, materialized.templateId(), materialized.version()));
        if (!same) throw conflict("有效换算规则标识已占用");
        return materialized;
    }

    private Template storedRule(String project, ChannelEntry row) {
        return jdbc.queryForObject("""
            SELECT config_json FROM config_version WHERE project_id=? AND config_id=? AND version=?
            """, (record, index) -> IotDefinitions.decode(json, record.getString(1), Template.class),
            project, row.effectiveTemplate(), row.effectiveVersion());
    }

    private String boundary(String project, ChannelEntry row) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        return jdbc.query("""
            SELECT max(coalesce(valid_to,valid_from)::timestamptz) FROM channel_binding
            WHERE project_id=? AND device_id=? AND channel IN (
                SELECT wire_code FROM iot_wire_channel WHERE project_id=? AND channel_id=?)
            """, (record, index) -> record.getObject(1, OffsetDateTime.class), project, row.device(), project, row.id())
            .stream().filter(Objects::nonNull).map(OffsetDateTime::toInstant).findFirst()
            .filter(prior -> !now.isAfter(prior)).map(prior -> prior.plus(1, ChronoUnit.MICROS))
            .map(UTC_MICROS::format).orElseGet(() -> UTC_MICROS.format(now));
    }

    private void closeInterval(String project, ChannelEntry row, String boundary) {
        if (row.activeRevision() == null) return;
        jdbc.update("UPDATE channel_binding SET valid_to=? WHERE project_id=? AND channel_id=? AND valid_to IS NULL",
            boundary, project, row.id());
        jdbc.update("""
            UPDATE iot_channel_revision SET state='closed' WHERE project_id=? AND channel_id=? AND revision=?
            """, project, row.id(), row.activeRevision());
    }

    private void openSource(String project, String device, IotDeviceSource source, OffsetDateTime at, String evidence) {
        jdbc.update("""
            INSERT INTO iot_device_source_period (project_id,device_id,site_id,gateway_id,protocol_address,valid_from,evidence_ref)
            VALUES (?,?,?,?,?,?,?)
            """, project, device, source.siteId(), source.gatewayId(), source.protocolAddress(), at, evidence);
    }

    private void cancelDraft(String project, UUID id) {
        jdbc.update("UPDATE iot_channel_revision SET state='cancelled' WHERE project_id=? AND channel_id=? AND state='draft'",
            project, id);
    }

    private void bump(String project, UUID id) {
        jdbc.update("UPDATE iot_device_channel SET revision=revision+1 WHERE project_id=? AND channel_id=?", project, id);
    }

    private OffsetDateTime now() {
        return clock.instant().atOffset(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
    }

    private static IotDeviceSource normalize(IotDeviceSource input) {
        return input == null ? null : new IotDeviceSource(text(input.siteId(), "站点标识"), text(input.gatewayId(), "网关标识"),
            input.protocolAddress() == null ? null : text(input.protocolAddress(), "协议地址"));
    }

    private String fingerprint(ChannelEntry row, Template rule) {
        return digest(json.valueToTree(List.of(row.id(), row.draftRevision(), row.draftPoint(),
            row.draftWire(), row.deviceRevision(), rule)));
    }

    private static String digest(JsonNode payload) {
        return IdempotencyAspect.canonicalBodySha256(payload.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void requireRevision(Long expected, long actual) {
        if (!Objects.equals(expected, actual)) throw conflict("记录已变更。当前修订 " + actual + "，请刷新后重试");
    }

    private static PlatformException missing() {
        return new PlatformException(404, "NOT_FOUND", "本工程中找不到该设备或通道");
    }

    private static IotChannelCommandResult command(ChannelEntry row, long revision, String state) {
        return new IotChannelCommandResult(revision, row.id().toString(), state);
    }

    private static IotTrialResult trialResult(IotTrialGroup group, ChannelEntry row, String state, String reason) {
        return new IotTrialResult(group.deviceId(), group.wireChannel(), row == null ? null : row.id(),
            row == null ? null : row.draftRevision(), IotTrialResult.OutcomeEnum.fromValue(state), null, reason, List.of());
    }

    private static boolean visible(SessionIdentity who, String point) {
        return point != null && (who.allObjects() || who.objectIds().contains(point));
    }

    private record TrialKey(OffsetDateTime time, int sequence) {}

    private record ChannelEntry(UUID id, String device, String slot, String wire, long revision, long deviceRevision,
                                IotDefinitionRef product, IotDefinitionRef measurement, String unit,
                                String payloadFieldOverride, Template rule, String activePoint, Long activeRevision,
                                String draftPoint, Long draftRevision, String draftWire, String effectiveTemplate,
                                String effectiveVersion, boolean hasHistory) {
        String state() {
            return draftRevision != null ? "draft" : activeRevision != null ? "enabled" : hasHistory ? "stopped" : "unbound";
        }

        IotDeviceChannel view(SessionIdentity who) {
            boolean current = visible(who, activePoint), candidate = visible(who, draftPoint);
            String stateForScope = candidate ? "draft" : current ? "enabled" : hasHistory ? "stopped" : "unbound";
            return new IotDeviceChannel(id, device, slot, wire, product, measurement, unit, revision,
                current ? activePoint : null, candidate ? draftPoint : null, IotDeviceChannel.StateEnum.fromValue(stateForScope),
                payloadFieldOverride == null ? rule.field() : payloadFieldOverride, rule.sourceUnit(),
                current ? activeRevision : null, candidate ? draftRevision : null);
        }
    }
}
