package com.tongji.is3.poc.iot;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.IdempotencyAspect;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.registry.RegistryObjectKind;
import com.tongji.is3.poc.generated.model.ActivateBindings201Response;
import com.tongji.is3.poc.generated.model.Binding;
import com.tongji.is3.poc.generated.model.CreateIotProductRequest;
import com.tongji.is3.poc.generated.model.IngestObservation200Response;
import com.tongji.is3.poc.generated.model.IotChannelBindingRecord;
import com.tongji.is3.poc.generated.model.IotProductVersionRef;
import com.tongji.is3.poc.generated.model.IotTaskEndpoint;
import com.tongji.is3.poc.generated.model.IotTaskRecord;
import com.tongji.is3.poc.generated.model.IotTaskRequest;
import com.tongji.is3.poc.generated.model.IotTwinBindingRecord;
import com.tongji.is3.poc.generated.model.IotTwinProduct;
import com.tongji.is3.poc.generated.model.IotTwinWorkspace;
import com.tongji.is3.poc.generated.model.Observation;
import com.tongji.is3.poc.generated.model.PreviewTelemetry200Response;
import com.tongji.is3.poc.generated.model.PreviewTelemetryRequest;
import com.tongji.is3.poc.generated.model.Raw;
import com.tongji.is3.poc.generated.model.Template;
import com.tongji.is3.poc.generated.model.UnifyIotTwinBindingRequest;
import com.tongji.is3.poc.generated.model.UnifyIotTwinBindingRequestMarkerCoord;
import com.tongji.is3.poc.generated.model.UnifyIotTwinBindingResult;
import com.tongji.is3.poc.generated.model.UnifyIotTwinBindingResultPythonDispatchSnakeCase;
import com.tongji.is3.poc.generated.model.UpsertIotTask200Response;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import com.tongji.is3.poc.common.AuditEventStore;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class TwinIotUnifyService {
    private static final DateTimeFormatter UTC_MICROS = new DateTimeFormatterBuilder().appendInstant(6).toFormatter();
    private static final String BEGINNING_OF_HISTORY = "0001-01-01T00:00:00.000000Z";
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final IotPythonClient python;
    private final PointPlacementVerifier placements;
    private final Clock clock;
    private final AuditEventStore audit;
    private final MonitoringAlerts monitoring;

    public TwinIotUnifyService(JdbcTemplate jdbc, ObjectMapper json, IotPythonClient python, Clock clock,
                              PointPlacementVerifier placements, AuditEventStore audit, MonitoringAlerts monitoring) {
        this.jdbc = jdbc;
        this.json = json;
        this.python = python;
        this.placements = placements;
        this.clock = clock;
        this.audit = audit;
        this.monitoring = monitoring;
    }

    @Transactional
    public PreviewTelemetry200Response preview(SessionIdentity identity, PreviewTelemetryRequest request) {
        if (request.bindings().isEmpty() || request.messages().isEmpty()) {
            throw invalid("请选择测点并添加至少一条试采报文");
        }
        IotProductVersionRef reference = request.product();
        Template template = productTemplate(product(identity.projectId(), reference.productId(), reference.version()));
        Map<Channel, Binding> byChannel = new HashMap<>();
        for (Binding binding : request.bindings()) {
            if (binding == null) {
                throw invalid("测点绑定不能为空");
            }
            requirePoint(identity, binding.pointId());
            if (byChannel.putIfAbsent(new Channel(binding.deviceId(), binding.channel()), binding) != null) {
                throw invalid("一个通道只能配置一个试采测点");
            }
        }
        var results = new ArrayList<Observation>();
        Map<Channel, OffsetDateTime> latest = new HashMap<>();
        Map<FrameKey, String> fingerprints = new HashMap<>();
        for (Raw message : request.messages()) {
            JsonNode payload = requirePayload(message);
            Channel key = new Channel(message.deviceId(), message.channel());
            Binding binding = byChannel.get(key);
            if (binding == null) {
                throw invalid("试采报文中的设备和通道未建立绑定");
            }
            OffsetDateTime sampledAt = utc(message.sampledAt().toInstant());
            FrameKey frame = new FrameKey(key, sampledAt, message.seq());
            String fingerprint = sha(encode(payload));
            String previous = fingerprints.putIfAbsent(frame, fingerprint);
            if (previous != null) {
                if (!previous.equals(fingerprint)) {
                    throw invalid("试采报文存在同序号异值，请核对原始记录");
                }
                continue;
            }
            var converted = convert(template, payload, sampledAt, latest.get(key));
            results.add(observation(binding.pointId(), template, sampledAt, utc(clock.instant()), converted, message));
            latest.merge(key, sampledAt, (first, second) -> first.isAfter(second) ? first : second);
        }
        String id = "IOT-P-" + UUID.randomUUID();
        jdbc.update("""
            INSERT INTO iot_preview (project_id, preview_id, input_hash, template_json, samples_json, state, created_at)
            VALUES (?, ?, ?, ?, ?, 'previewed', ?)
            """, identity.projectId(), id, sha(encode(request)),
            encode(new PreviewDefinition(template, request.bindings(), reference)), encode(results), timestamp(clock.instant()));
        return new PreviewTelemetry200Response(id, results);
    }

    void requirePreviewScope(SessionIdentity identity, String id) {
        PreviewRow preview = findPreview(identity.projectId(), id, false);
        preview.definition().bindings().forEach(binding -> identity.requireObject(identity.projectId(), binding.pointId()));
    }

    @Transactional
    public ActivateBindings201Response activate(SessionIdentity identity, String id) {
        PreviewRow row = findPreview(identity.projectId(), id, true);
        if (!"previewed".equals(row.state())) {
            throw conflict("这次预览已提交或失效，请重新预览");
        }
        PreviewDefinition preview = row.definition();
        var reference = preview.product();
        if (reference == null) {
            throw conflict("这次试采需要选择产品版本，请重新预览");
        }
        Template template = productTemplate(product(identity.projectId(), reference.productId(), reference.version()));
        if (!template.equals(preview.template())) {
            throw conflict("产品换算规则已变化，请重新预览");
        }
        List<Binding> bindings = preview.bindings().stream()
            .sorted(Comparator.comparing(Binding::deviceId).thenComparing(Binding::channel)).toList();
        bindings.stream().map(Binding::deviceId).distinct()
            .forEach(device -> requireLegacyDevice(identity.projectId(), device));
        for (Binding binding : bindings) {
            requirePoint(identity, binding.pointId());
            lockChannel(identity.projectId(), binding.deviceId(), binding.channel());
        }
        for (Binding binding : bindings) {
            activateChannel(identity, binding, template, reference);
        }
        jdbc.update("UPDATE iot_preview SET state='activated' WHERE project_id=? AND preview_id=?",
            identity.projectId(), id);
        return new ActivateBindings201Response(preview.template().templateId(), preview.template().version(), bindings.size());
    }

    @Transactional
    public IngestObservation200Response ingest(SessionIdentity identity, Raw message, OffsetDateTime receivedAt) {
        return ingest(identity, message, receivedAt, null, false);
    }

    IngestObservation200Response importHistory(SessionIdentity identity, Raw message, String expectedPoint, boolean preview) {
        return ingest(identity, message, null, expectedPoint, preview);
    }

    private IngestObservation200Response ingest(SessionIdentity identity, Raw message, OffsetDateTime receivedAt,
                                                 String expectedPoint, boolean preview) {
        JsonNode payload = requirePayload(message);
        String original = encode(payload);
        String fingerprint = sha(original);
        String project = identity.projectId();
        String device = message.deviceId();
        String channel = message.channel();
        OffsetDateTime sampledAt = utc(message.sampledAt().toInstant()).truncatedTo(ChronoUnit.MICROS);
        IotDeviceChannels.lockDevice(jdbc, project, device);
        if (identity.roles().contains("adapter") && IotDeviceChannels.registered(jdbc, project, device)) {
            requireGatewaySource(identity, device, sampledAt);
        }
        lockChannel(project, device, channel);

        var previous = jdbc.query("""
            SELECT point_id, raw_hash FROM observation
            WHERE project_id=? AND device_id=? AND channel=? AND sampled_at::timestamptz=?::timestamptz AND seq=?
            """, (result, index) -> new KnownFrame(result.getString(1), result.getString(2)),
            project, device, channel, sampledAt, message.seq()).stream().findFirst();
        if (previous.isPresent()) {
            var existing = previous.get();
            identity.requireObject(project, existing.pointId());
            requireImportPoint(expectedPoint, existing.pointId());
            if (!existing.hash().equals(fingerprint)) {
                throw conflict("同一设备、通道、采集时间和序号已收到不同的原始报文");
            }
            return new IngestObservation200Response(existing.pointId(), IngestObservation200Response.OutcomeEnum.DUPLICATE);
        }
        var binding = jdbc.query("""
            SELECT b.point_id, c.config_json, b.channel_id, b.binding_revision, b.valid_from, b.valid_to,
                   s.measurement_code, s.measurement_ver FROM channel_binding b
            JOIN config_version c ON c.project_id=b.project_id AND c.config_id=b.template_id AND c.version=b.template_ver
            LEFT JOIN iot_channel_revision r ON r.project_id=b.project_id AND r.channel_id=b.channel_id
                AND r.revision=b.binding_revision
            LEFT JOIN iot_standard_channel s ON s.project_id=r.project_id AND s.product_id=r.product_id
                AND s.product_ver=r.product_ver AND s.standard_code=r.standard_code
            WHERE b.project_id=? AND b.device_id=? AND b.channel=? AND b.valid_from::timestamptz<=?::timestamptz
              AND (b.valid_to IS NULL OR b.valid_to::timestamptz>?::timestamptz)
            ORDER BY b.valid_from DESC LIMIT 1
            """, (result, index) -> new ActiveBinding(result.getString(1), decode(result.getString(2), Template.class),
                result.getObject(3, UUID.class), result.getObject(4, Long.class), result.getString(5),
                result.getString(6) == null, result.getString(7), result.getString(8)),
            project, device, channel, sampledAt, sampledAt).stream().findFirst()
            .orElseThrow(() -> invalid("该时刻的设备通道没有已激活的测点绑定"));
        identity.requireObject(project, binding.pointId());
        requireImportPoint(expectedPoint, binding.pointId());

        OffsetDateTime latest = jdbc.queryForObject("""
            SELECT max(sampled_at::timestamptz) FROM observation WHERE project_id=? AND device_id=? AND channel=?
            """, OffsetDateTime.class, project, device, channel);
        var conversion = convert(binding.template(), payload, sampledAt, latest);
        var response = new IngestObservation200Response(binding.pointId(),
            IngestObservation200Response.OutcomeEnum.fromValue(conversion.outcome()));
        if (preview) return response;
        // Only the gateway ingestion controller accepts a supplied receipt timestamp.
        OffsetDateTime received = utc(receivedAt == null ? clock.instant() : receivedAt.toInstant());
        Observation result = observation(binding.pointId(), binding.template(), sampledAt, received, conversion, message);
        jdbc.update("""
            INSERT INTO observation (project_id, device_id, channel, sampled_at, seq, point_id, received_at, raw_hash,
              raw_json, raw_value, raw_unit, value_si, unit_si, quality, template_id, template_ver, channel_id, binding_revision)
            VALUES (?, ?, ?, ?::timestamptz, ?, ?, ?::timestamptz, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """, project, device, channel, sampledAt, message.seq(), result.pointId(), result.receivedAt(), fingerprint, original,
            result.rawValue(), result.rawUnit(), result.value(), result.unit(), result.quality().getValue(),
            binding.template().templateId(), binding.template().version(), binding.channelId(), binding.revision());
        if (expectedPoint == null && binding.current()) {
            monitoring.observe(new MonitoringAlerts.Sample(project, result.pointId(), device, channel, binding.from(),
                binding.measurementCode(), binding.measurementVersion(), sampledAt, message.seq(),
                result.value() == null ? null : result.value().doubleValue(), result.unit(), result.quality().getValue()));
        }
        return response;
    }

    private static void requireImportPoint(String expectedPoint, String actualPoint) {
        if (expectedPoint != null && !expectedPoint.equals(actualPoint)) {
            throw invalid("该时刻的通道未绑定到选中的补录测点");
        }
    }

    public List<Observation> query(SessionIdentity identity, String pointId, OffsetDateTime from, OffsetDateTime to) {
        return query(identity, pointId, from, to, null, null, false);
    }

    public List<Observation> query(SessionIdentity identity, String pointId, OffsetDateTime from, OffsetDateTime to,
                                   String device, String channel, boolean includeExcluded) {
        identity.requireObject(identity.projectId(), pointId);
        if (from == null || to == null || from.isAfter(to)) throw invalid("观测时间范围无效");
        var observations = jdbc.query("""
            SELECT point_id, sampled_at::timestamptz AS sampled, received_at::timestamptz AS received,
                   CASE WHEN NOT manually_excluded THEN raw_value END AS raw_value, raw_unit,
                   CASE WHEN NOT manually_excluded THEN value_si END AS value_si, unit_si, quality, template_ver,
                   device_id, channel, seq, manually_excluded, coalesce(binding_revision,trial_revision) AS source_revision,
                   CASE WHEN channel_id IS NOT NULL THEN 'standard' WHEN trial_revision IS NOT NULL THEN 'trial' END AS source_kind,
                   binding_inferred
            FROM observation
            WHERE project_id=? AND point_id=? AND sampled_at::timestamptz BETWEEN ?::timestamptz AND ?::timestamptz
              AND (? OR NOT manually_excluded)
              AND device_id=COALESCE(?::text,device_id) AND channel=COALESCE(?::text,channel)
            ORDER BY sampled_at::timestamptz, device_id, channel, seq DESC LIMIT 10001
            """, (result, index) -> new Observation(result.getString("point_id"),
            result.getObject("sampled", OffsetDateTime.class), result.getObject("received", OffsetDateTime.class),
            result.getBigDecimal("raw_value"), result.getString("raw_unit"), result.getBigDecimal("value_si"),
            result.getString("unit_si"), Observation.QualityEnum.fromValue(result.getString("quality")),
            result.getString("template_ver"), result.getString("device_id"), result.getString("channel"),
            result.getInt("seq"), result.getBoolean("manually_excluded"), result.getObject("source_revision", Long.class),
            result.getString("source_kind"), result.getBoolean("binding_inferred")),
            identity.projectId(), pointId, from, to, includeExcluded, device, channel);
        if (observations.size() > 10000)
            throw new PlatformException(413, "OBSERVATION_LIMIT", "观测超过一万条，请缩短时间范围或使用时序分页");
        return observations;
    }

    @Transactional(readOnly = true)
    public List<IotTaskRecord> listTasks(SessionIdentity identity) {
        if (!identity.allObjects()) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "监听任务配置需要工程级权限");
        }
        return jdbc.query("""
            SELECT task.task_code, task.product_id, task.product_ver, product.dict_code,
                   task.protocol, task.endpoint_json, task.state,
                   CASE WHEN task.protocol <> 'mqtt' THEN NULL
                        WHEN task.state <> 'online' THEN 'stopped'
                        WHEN task.listener_seen_at > now() - interval '30 seconds' THEN task.listener_status
                        ELSE 'pending' END
            FROM iot_task task
            JOIN iot_product product ON product.project_id = task.project_id
              AND product.product_id = task.product_id AND product.version = task.product_ver
            WHERE task.project_id = ? AND task.protocol IN ('mqtt', 'http')
            ORDER BY task.task_code
            """, (row, index) -> new IotTaskRecord(row.getString(1), row.getString(2), row.getString(3),
            row.getString(4), IotTaskRecord.ProtocolEnum.fromValue(row.getString(5)),
            decode(row.getString(6), IotTaskEndpoint.class),
            IotTaskRecord.StateEnum.fromValue(row.getString(7)),
            row.getString(8) == null ? null : IotTaskRecord.ListenerStateEnum.fromValue(row.getString(8))), identity.projectId());
    }

    public List<Template> listTemplates(SessionIdentity identity) {
        return jdbc.query("""
            SELECT config_json FROM config_version WHERE project_id=? AND kind='iotTemplate' AND state='published'
            ORDER BY config_id, version
            """, (row, index) -> decode(row.getString(1), Template.class), identity.projectId());
    }

    @Transactional
    public Template registerTemplate(SessionIdentity identity, Template input) {
        if (!identity.allObjects()) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "换算模板发布需要工程级权限");
        }
        if (List.of(input.templateId(), input.version(), input.field(), input.sourceUnit(), input.targetUnit())
            .stream().anyMatch(String::isBlank)) {
            throw invalid("请完整填写模板编号、版本、载荷字段和单位");
        }
        Template template = new Template(input.templateId().strip(), input.version().strip(), input.field().strip(),
            input.sourceUnit().strip(), input.targetUnit().strip(), input.factor(), input.offset(), input.timeField());
        if (publishTemplate(identity.projectId(), template)) {
            audit.append(identity.projectId(), template.templateId(), identity.principal(), "publishIotTemplate",
                json.valueToTree(template));
        }
        return template;
    }

    @Transactional
    public IotTwinProduct createProduct(SessionIdentity identity, CreateIotProductRequest request) {
        if (!identity.allObjects()) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "物联产品登记需要工程级权限");
        }
        if (request == null || request.productId() == null || request.productId().isBlank()
            || request.version() == null || request.version().isBlank()
            || request.name() == null || request.name().isBlank() || request.topic() == null || request.topic().isBlank()
            || request.dictionaryCode() == null || request.dictionaryCode().isBlank()
            || request.templateRef() == null) {
            throw invalid("请完整填写产品编号、版本、名称、主题、目标时序字典与换算模板");
        }
        String project = identity.projectId();
        String productId = request.productId().strip();
        String version = request.version().strip();
        String dictCode = request.dictionaryCode().strip();
        String name = request.name().strip();
        String topic = request.topic().strip();
        var reference = request.templateRef();
        Template template = getTemplate(project, reference.templateId().strip(), reference.version().strip());
        String dictVer = jdbc.query(
            "SELECT version FROM meta_dict WHERE project_id=? AND dict_code=? ORDER BY version DESC LIMIT 1",
            (rs, i) -> rs.getString(1), project, dictCode).stream().findFirst().orElse(null);
        if (dictVer == null) {
            dictVer = "1";
            String defaultSchema = encode(Map.of(
                "fields", List.of(
                    Map.of("code", "point_id", "type", "string", "tag", "ts_identity"),
                    Map.of("code", "sampled_at", "type", "datetime", "tag", "ts_time"),
                    Map.of("code", template.field(), "type", "number",
                        "unit", template.targetUnit(), "tag", "ts_field")
                )
            ));
            jdbc.update("""
                INSERT INTO meta_dict (project_id, dict_code, version, kind, label, schema_json, state)
                VALUES (?, ?, ?, 'timeseries', ?, ?, 'published')
                ON CONFLICT (project_id, dict_code, version) DO NOTHING
                """, project, dictCode, dictVer, name + "时序字典", defaultSchema);
        }
        // The snapshot lets the previous server read products during an image rollback.
        String specJson = encode(Map.of("name", name, "topic", topic, "template", template));
        int inserted = jdbc.update("""
            INSERT INTO iot_product (project_id, product_id, version, dict_code, dict_ver, spec_json, template_id, template_ver)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (project_id, product_id, version) DO NOTHING
            """, project, productId, version, dictCode, dictVer, specJson, template.templateId(), template.version());
        if (inserted == 0) {
            boolean same = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT dict_code=? AND spec_json::jsonb=?::jsonb AND template_id=? AND template_ver=?
                FROM iot_product WHERE project_id=? AND product_id=? AND version=?
                """, Boolean.class, dictCode, specJson, template.templateId(), template.version(), project, productId, version));
            if (!same) {
                throw conflict("该产品版本已登记，请使用新版本");
            }
        }
        return new IotTwinProduct(productId, version, dictCode, template, name, topic);
    }

    @Transactional
    public UpsertIotTask200Response upsertTask(SessionIdentity identity, IotTaskRequest request) {
        if (!identity.roles().contains("iot_engineer")) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "网关监听任务需要物联接入工程师岗位");
        }
        Product product = product(identity.projectId(), request.productId(), request.productVersion());
        if (!product.dictionary().equals(request.targetDictCode())) {
            throw invalid("采集任务的目标字典与产品版本不一致");
        }
        if (request.protocol() == IotTaskRequest.ProtocolEnum.MQTT) {
            var endpoint = request.endpoint();
            String topic = endpoint.topic();
            String host = endpoint.host();
            if (endpoint.port() > 65535 || host.isBlank() || host.chars().anyMatch(Character::isWhitespace)
                    || host.contains("/") || host.contains("@") || host.indexOf(0) >= 0
                    || topic.isBlank() || topic.length() > 1000 || topic.indexOf(0) >= 0) {
                throw invalid("请填写有效的 MQTT 主机、端口和订阅主题");
            }
            var levels = topic.split("/", -1);
            for (int i = 0; i < levels.length; i++) {
                if ((levels[i].contains("#") && !(levels[i].equals("#") && i == levels.length - 1))
                        || (levels[i].contains("+") && !levels[i].equals("+"))) {
                    throw invalid("MQTT 通配符必须占单独一级，# 只能位于末级");
                }
            }
        }
        String state = request.desiredState().getValue();
        storeTask(identity.projectId(), request.taskCode(), request.productId(), request.productVersion(),
            request.protocol().getValue(), encode(request.endpoint()), state);
        return new UpsertIotTask200Response(request.taskCode(), UpsertIotTask200Response.StateEnum.fromValue(state));
    }

    @Transactional(readOnly = true)
    public IotTwinWorkspace readWorkspace(SessionIdentity identity) {
        String project = identity.projectId();
        boolean canReadTopic = identity.roles().contains("iot_engineer") || identity.roles().contains("project_admin");
        List<IotTwinProduct> products = jdbc.query("""
            SELECT product.product_id, product.version, product.dict_code, rule.config_json AS template,
                   product.spec_json::jsonb->>'name' AS name, product.spec_json::jsonb->>'topic' AS topic
            FROM iot_product product JOIN config_version rule ON rule.project_id=product.project_id
              AND rule.config_id=product.template_id AND rule.version=product.template_ver
            WHERE product.project_id=? AND rule.kind='iotTemplate' AND rule.state='published'
              AND NOT EXISTS (SELECT 1 FROM iot_standard_channel c
                  WHERE (c.project_id,c.product_id,c.product_ver)=(product.project_id,product.product_id,product.version))
            ORDER BY product.product_id, product.version
            """, (row, index) -> new IotTwinProduct(row.getString("product_id"), row.getString("version"),
            row.getString("dict_code"), decode(row.getString("template"), Template.class),
            row.getString("name"), canReadTopic ? row.getString("topic") : null), project);
        List<IotTwinBindingRecord> bindings = jdbc.query("""
            SELECT binding_id, site_mode, gateway_id, device_id, channel_code, point_id,
                   product_id, product_ver, bim_element_id, marker_coord_json, revision
            FROM twin_iot_unified_binding
            WHERE project_id=? AND status='active'
            ORDER BY binding_id
            """, (row, index) -> new IotTwinBindingRecord(row.getString("binding_id"),
            IotTwinBindingRecord.SiteModeEnum.fromValue(row.getString("site_mode")),
            row.getString("gateway_id"), row.getString("device_id"), row.getString("channel_code"),
            row.getString("point_id"), row.getString("product_id"), row.getString("product_ver"),
            row.getString("bim_element_id"), decode(row.getString("marker_coord_json"), UnifyIotTwinBindingRequestMarkerCoord.class),
            IotTwinBindingRecord.StatusEnum.ACTIVE, row.getLong("revision")), project).stream()
            .filter(row -> identity.allObjects() || identity.objectIds().contains(row.pointId()))
            .toList();
        List<IotChannelBindingRecord> channels = jdbc.query("""
            SELECT device_id, channel, point_id, template_id, template_ver, product_id, product_ver,
                coalesce(binding_revision,trial_revision), CASE WHEN channel_id IS NULL THEN 'trial' ELSE 'standard' END,
                valid_from::timestamptz
            FROM channel_binding WHERE project_id=? AND valid_to IS NULL
            ORDER BY device_id, channel
            """, (row, index) -> new IotChannelBindingRecord(row.getString(1), row.getString(2),
            row.getString(3), row.getString(4), row.getString(5), row.getString(6), row.getString(7),
            row.getLong(8), row.getString(9), row.getObject(10, OffsetDateTime.class)), project).stream()
            .filter(row -> identity.allObjects() || identity.objectIds().contains(row.pointId()))
            .toList();
        return new IotTwinWorkspace(products, bindings, channels, List.of());
    }

    @Transactional
    public UnifyIotTwinBindingResult unify(SessionIdentity identity, UnifyIotTwinBindingRequest request) {
        requirePoint(identity, request.pointId());
        placements.check(identity, request);
        if (request.engineMode() == UnifyIotTwinBindingRequest.EngineModeEnum.SUITGP && request.suitgpProjectId() == null) {
            throw invalid("选择 SUITGP 时请指定工程");
        }
        if (request.conditionRules().isEmpty() || request.conditionRules().contains(null)) {
            throw invalid("请填写三维标签的条件着色规则");
        }
        String project = identity.projectId();
        var reference = new IotProductVersionRef(request.productId(), request.productVersion());
        Template template = productTemplate(product(project, reference.productId(), reference.version()));
        if (request.unitFactor() != null && request.unitFactor().compareTo(template.factor()) != 0) {
            throw conflict("换算系数与产品模板不一致，请先发布新版本");
        }
        var dispatch = new UnifyIotTwinBindingResultPythonDispatchSnakeCase(request.gatewayId(), request.deviceId(),
            request.channelCode(), request.pointId(),
            UnifyIotTwinBindingResultPythonDispatchSnakeCase.SiteModeEnum.fromValue(request.siteMode().getValue()), template.factor());
        python.validateDispatch(dispatch);
        requireLegacyDevice(project, request.deviceId());
        lockChannel(project, request.deviceId(), request.channelCode());
        var previous = jdbc.query("""
            SELECT binding_id, point_id, bim_element_id, marker_coord_json, revision
            FROM twin_iot_unified_binding WHERE project_id=? AND device_id=? AND channel_code=? FOR UPDATE
            """, (row, index) -> new PriorBinding(row.getString(1), row.getLong(5),
            position(row.getString(2), row.getString(3), decode(row.getString(4), JsonNode.class))),
            project, request.deviceId(), request.channelCode()).stream().findFirst().orElse(null);
        long base = previous == null ? 0 : previous.revision();
        if (previous != null) identity.requireObject(project, previous.position().path("pointId").asText());
        if (request.expectedRevision() == null || request.expectedRevision() != base
            || previous != null && !previous.id().equals(request.bindingId())) {
            throw new PlatformException(409, "BINDING_REVISION_CONFLICT", "该通道的绑定已经变化，请重新载入后核对");
        }
        activateChannel(identity, new Binding(request.deviceId(), request.channelCode(), request.pointId()), template, reference);
        String taskId = "IOT-BIND-" + request.bindingId();
        String markerId = "POC-TAG-" + request.bindingId();
        storeTask(project, taskId, request.productId(), request.productVersion(), "replay", encode(dispatch), "online");
        String marker = encode(new MarkerConfig(request.engineMode().getValue(), request.suitgpProjectId(),
            request.bimElementId(), json.valueToTree(request.markerCoord()), json.valueToTree(request.conditionRules())));
        jdbc.update("""
            INSERT INTO config_version (project_id, config_id, version, kind, state, config_json)
            VALUES (?, ?, '1', 'iotSceneMarker', 'published', ?)
            ON CONFLICT (project_id, config_id, version) DO UPDATE SET config_json=EXCLUDED.config_json
            """, project, markerId, marker);
        try {
            int count = jdbc.update("""
                INSERT INTO twin_iot_unified_binding (project_id, binding_id, site_mode, gateway_id, device_id,
                  channel_code, point_id, product_id, product_ver, engine_mode, suitgp_project_id, bim_element_id,
                  marker_coord_json, condition_rule_json, py_task_payload_json, status)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'active')
                ON CONFLICT (project_id, binding_id) DO UPDATE SET site_mode=EXCLUDED.site_mode,
                  gateway_id=EXCLUDED.gateway_id, point_id=EXCLUDED.point_id, product_id=EXCLUDED.product_id,
                  product_ver=EXCLUDED.product_ver, engine_mode=EXCLUDED.engine_mode,
                  suitgp_project_id=EXCLUDED.suitgp_project_id, bim_element_id=EXCLUDED.bim_element_id,
                  marker_coord_json=EXCLUDED.marker_coord_json, condition_rule_json=EXCLUDED.condition_rule_json,
                  py_task_payload_json=EXCLUDED.py_task_payload_json, status='active'
                WHERE twin_iot_unified_binding.device_id=EXCLUDED.device_id
                  AND twin_iot_unified_binding.channel_code=EXCLUDED.channel_code
                  AND twin_iot_unified_binding.revision=?
                """, project, request.bindingId(), request.siteMode().getValue(), request.gatewayId(), request.deviceId(),
                request.channelCode(), request.pointId(), request.productId(), request.productVersion(), request.engineMode().getValue(),
                request.suitgpProjectId(), request.bimElementId(), encode(request.markerCoord()), encode(request.conditionRules()),
                encode(dispatch), base);
            if (count == 0) {
                throw conflict("该挂接编号已用于其他设备通道");
            }
        } catch (DuplicateKeyException exception) {
            throw conflict("该设备通道已经存在孪生挂接");
        }
        var details = json.createObjectNode().put("revision", base + 1);
        if (previous != null) details.set("before", previous.position());
        details.set("after", position(request.pointId(), request.bimElementId(), json.valueToTree(request.markerCoord())));
        audit.append(project, request.bindingId(), identity.principal(), "unifyIotTwinBinding", details);
        return new UnifyIotTwinBindingResult(request.bindingId(), UnifyIotTwinBindingResult.StatusEnum.ACTIVE, taskId,
            markerId, dispatch, base + 1);
    }

    private record PriorBinding(String id, long revision, JsonNode position) {}

    private JsonNode position(String point, String element, JsonNode source) {
        var result = json.createObjectNode().put("pointId", point).put("elementId", element);
        var coordinate = result.putObject("coordinate");
        for (String field : List.of("e", "n", "u", "crs")) coordinate.set(field, source.required(field));
        return result;
    }

    private void storeTask(String project, String task, String product, String version, String protocol, String endpoint, String state) {
        jdbc.update("""
            INSERT INTO iot_task (project_id, task_code, product_id, product_ver, protocol, endpoint_json, state)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (project_id, task_code) DO UPDATE SET product_id=EXCLUDED.product_id,
              product_ver=EXCLUDED.product_ver, protocol=EXCLUDED.protocol, endpoint_json=EXCLUDED.endpoint_json,
              state=EXCLUDED.state, listener_generation=iot_task.listener_generation+1,
              listener_status=NULL, listener_seen_at=NULL
            WHERE (iot_task.product_id, iot_task.product_ver, iot_task.protocol, iot_task.endpoint_json, iot_task.state)
                IS DISTINCT FROM (EXCLUDED.product_id, EXCLUDED.product_ver, EXCLUDED.protocol, EXCLUDED.endpoint_json, EXCLUDED.state)
            """, project, task, product, version, protocol, endpoint, state);
    }

    private Product product(String project, String id, String version) {
        return jdbc.query("""
            SELECT product.dict_code, rule.config_json
            FROM iot_product product LEFT JOIN config_version rule ON rule.project_id=product.project_id
              AND rule.config_id=product.template_id AND rule.version=product.template_ver
              AND rule.kind='iotTemplate' AND rule.state='published'
            WHERE product.project_id=? AND product.product_id=? AND product.version=?
              AND NOT EXISTS (SELECT 1 FROM iot_standard_channel c
                  WHERE (c.project_id,c.product_id,c.product_ver)=(product.project_id,product.product_id,product.version))
            """, (result, index) -> new Product(result.getString(1), result.getString(2)), project, id, version)
            .stream().findFirst().orElseThrow(() -> invalid("找不到所选产品版本"));
    }

    private Template productTemplate(Product product) {
        if (product.templateJson() == null) {
            throw invalid("该产品版本需要指定已发布的换算模板");
        }
        return decode(product.templateJson(), Template.class);
    }

    private Template getTemplate(String project, String id, String version) {
        return jdbc.query("""
            SELECT config_json FROM config_version
            WHERE project_id=? AND config_id=? AND version=? AND kind='iotTemplate' AND state='published'
            """, (row, index) -> decode(row.getString(1), Template.class), project, id, version)
            .stream().findFirst().orElseThrow(() -> invalid("找不到本工程已发布的换算模板版本"));
    }

    private boolean publishTemplate(String project, Template template) {
        String body = encode(template);
        int added = jdbc.update("""
            INSERT INTO config_version (project_id, config_id, version, kind, state, config_json)
            VALUES (?, ?, ?, 'iotTemplate', 'published', ?) ON CONFLICT (project_id, config_id, version) DO NOTHING
            """, project, template.templateId(), template.version(), body);
        if (added == 0) {
            boolean same = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT kind='iotTemplate' AND state='published' AND config_json::jsonb=?::jsonb
                FROM config_version WHERE project_id=? AND config_id=? AND version=?
                """, Boolean.class, body, project, template.templateId(), template.version()));
            if (!same) {
                throw conflict("同名模板版本已存在且配置不同，请使用新版本");
            }
        }
        return added > 0;
    }

    private void activateChannel(SessionIdentity identity, Binding binding, Template template, IotProductVersionRef product) {
        String project = identity.projectId();
        var current = jdbc.query("""
            SELECT point_id, template_id, template_ver, valid_from, product_id, product_ver FROM channel_binding
            WHERE project_id=? AND device_id=? AND channel=? AND valid_to IS NULL
            """, (result, index) -> new CurrentChannel(result.getString(1), result.getString(2), result.getString(3),
            result.getString(4), result.getString(5), result.getString(6)),
            project, binding.deviceId(), binding.channel()).stream().findFirst();
        String effective = BEGINNING_OF_HISTORY;
        if (current.isPresent()) {
            CurrentChannel prior = current.get();
            identity.requireObject(project, prior.pointId());
            if (prior.pointId().equals(binding.pointId()) && prior.templateId().equals(template.templateId())
                && prior.templateVersion().equals(template.version())) {
                if (prior.productId() == null) {
                    jdbc.update("""
                        UPDATE channel_binding SET product_id=?, product_ver=?
                        WHERE project_id=? AND device_id=? AND channel=? AND valid_from=?
                        """, product.productId(), product.version(), project, binding.deviceId(), binding.channel(), prior.validFrom());
                    return;
                }
                if (prior.productId().equals(product.productId()) && prior.productVersion().equals(product.version())) {
                    return;
                }
            }
            Instant previous = Instant.parse(prior.validFrom());
            Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
            effective = timestamp(now.isAfter(previous) ? now : previous.plus(1, ChronoUnit.MICROS));
            jdbc.update("""
                UPDATE channel_binding SET valid_to=? WHERE project_id=? AND device_id=? AND channel=? AND valid_to IS NULL
                """, effective, project, binding.deviceId(), binding.channel());
        }
        jdbc.update("""
            INSERT INTO channel_binding (project_id, device_id, channel, valid_from, point_id, template_id, template_ver, product_id, product_ver)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """, project, binding.deviceId(), binding.channel(), effective, binding.pointId(), template.templateId(),
            template.version(), product.productId(), product.version());
    }

    private void requireGatewaySource(SessionIdentity identity, String device, OffsetDateTime sampledAt) {
        var scope = identity.gateway();
        if (scope == null || !Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM iot_device_source_period WHERE project_id=? AND device_id=?
                AND site_id=? AND gateway_id=? AND valid_from<=? AND (valid_to IS NULL OR valid_to>?))
            """, Boolean.class, identity.projectId(), device, scope.siteId(), scope.gatewayId(), sampledAt, sampledAt))) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "报文来源与该设备的有效站点、网关不一致");
        }
    }

    private void requireLegacyDevice(String project, String device) {
        IotDeviceChannels.lockDevice(jdbc, project, device);
        if (IotDeviceChannels.registered(jdbc, project, device)) {
            throw conflict("已建档设备请使用设备通道目录管理绑定");
        }
    }

    private void lockChannel(String project, String device, String channel) {
        // A channel's rebindings and ingests share the same transaction lock.
        String key = "is3:iot:" + project.length() + ":" + project + device.length() + ":" + device + channel;
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", result -> null, key);
    }

    private PreviewRow findPreview(String project, String id, boolean lock) {
        String query = "SELECT template_json, state FROM iot_preview WHERE project_id=? AND preview_id=?";
        return jdbc.query(lock ? query + " FOR UPDATE" : query,
            (result, index) -> new PreviewRow(decode(result.getString(1), PreviewDefinition.class), result.getString(2)),
            project, id).stream().findFirst().orElseThrow(() -> invalid("找不到本项目的试采预览"));
    }

    private void requirePoint(SessionIdentity identity, String pointId) {
        identity.requireObject(identity.projectId(), pointId);
        var kinds = jdbc.queryForList("SELECT kind FROM facility WHERE project_id=? AND object_id=?",
            String.class, identity.projectId(), pointId);
        if (kinds.stream().noneMatch(RegistryObjectKind::isPoint)) {
            throw invalid("请先在台账中登记该测点");
        }
    }

    private JsonNode requirePayload(Raw raw) {
        if (raw == null || raw.seq() == null || raw.seq() < 0 || raw.deviceId() == null || raw.deviceId().isBlank()
            || raw.channel() == null || raw.channel().isBlank() || raw.sampledAt() == null) {
            throw invalid("报文必须包含有效的设备、通道和序号");
        }
        JsonNode value = json.valueToTree(raw.payload());
        if (!value.isObject()) {
            throw invalid("原始报文必须是 JSON 对象");
        }
        return value;
    }

    private IotPythonClient.Conversion convert(Template template, JsonNode payload, OffsetDateTime sampledAt,
                                                OffsetDateTime latest) {
        return python.convert(new IotPythonClient.ConversionRequest(template.field(), template.factor(), template.offset(),
            sampledAt, payload, latest, null));
    }

    private static Observation observation(String point, Template template, OffsetDateTime sampled, OffsetDateTime received,
                                           IotPythonClient.Conversion conversion, Raw message) {
        Observation.QualityEnum quality = switch (conversion.outcome()) {
            case "stored" -> Observation.QualityEnum.GOOD;
            case "late" -> Observation.QualityEnum.LATE;
            case "missing" -> Observation.QualityEnum.MISSING;
            default -> throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "物联管控服务返回了未知处理结果");
        };
        if ((quality == Observation.QualityEnum.MISSING) != (conversion.valueSi() == null)
            || (conversion.rawValue() == null) != (conversion.valueSi() == null)) {
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "物联管控服务返回的数值与状态不一致");
        }
        return new Observation(point, sampled, received, conversion.rawValue(), template.sourceUnit(), conversion.valueSi(),
            template.targetUnit(), quality, template.version(), message.deviceId(), message.channel(), message.seq(), false, null, null, null);
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Cannot persist IoT configuration", error);
        }
    }

    private <T> T decode(String value, Class<T> type) {
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Invalid persisted IoT configuration", error);
        }
    }

    private static String sha(String json) {
        return IdempotencyAspect.canonicalBodySha256(json.getBytes(StandardCharsets.UTF_8));
    }

    private static OffsetDateTime utc(Instant time) {
        return time.truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC);
    }

    private static String timestamp(Instant time) {
        return UTC_MICROS.format(time);
    }

    private static PlatformException invalid(String message) {
        return new PlatformException(422, "INVALID_TELEMETRY", message);
    }

    private static PlatformException conflict(String message) {
        return new PlatformException(409, "VERSION_CONFLICT", message);
    }

    private record Channel(String device, String channel) {}
    private record FrameKey(Channel channel, OffsetDateTime sampledAt, int sequence) {}
    private record PreviewDefinition(Template template, List<Binding> bindings, IotProductVersionRef product) {}
    private record PreviewRow(PreviewDefinition definition, String state) {}
    private record KnownFrame(String pointId, String hash) {}
    private record ActiveBinding(String pointId, Template template, UUID channelId, Long revision, String from,
                                 boolean current, String measurementCode, String measurementVersion) {}
    private record CurrentChannel(String pointId, String templateId, String templateVersion, String validFrom,
                                  String productId, String productVersion) {}
    private record Product(String dictionary, String templateJson) {}
    private record MarkerConfig(String engineMode, String suitgpProjectId, String elementId, JsonNode coordinate, JsonNode rules) {}
}
