package com.tongji.is3.poc.iot;

import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.AssetRef;
import com.tongji.is3.poc.generated.model.FacilityZoneBinding;
import com.tongji.is3.poc.generated.model.FacilityZoneBindingChoice;
import com.tongji.is3.poc.generated.model.SaveFacilityZoneBindings;
import com.tongji.is3.poc.generated.model.ActivateIotChannel;
import com.tongji.is3.poc.generated.model.ChangeIotDeviceSource;
import com.tongji.is3.poc.generated.model.CreateIotProductRequest;
import com.tongji.is3.poc.generated.model.ConversionTemplateRef;
import com.tongji.is3.poc.generated.model.IotChannelChange;
import com.tongji.is3.poc.generated.model.IotDeviceSource;
import com.tongji.is3.poc.generated.model.IotMeasurementVersion;
import com.tongji.is3.poc.generated.model.IotProductDefinition;
import com.tongji.is3.poc.generated.model.IotProductVersionRef;
import com.tongji.is3.poc.generated.model.IotTrialBatch;
import com.tongji.is3.poc.generated.model.IotTrialGroup;
import com.tongji.is3.poc.generated.model.IotTrialResult;
import com.tongji.is3.poc.generated.model.IngestObservation200Response;
import com.tongji.is3.poc.generated.model.IotTaskRequest;
import com.tongji.is3.poc.generated.model.Observation;
import com.tongji.is3.poc.generated.model.PreviewTelemetryRequest;
import com.tongji.is3.poc.generated.model.Raw;
import com.tongji.is3.poc.generated.model.RegisterIotDevice;
import com.tongji.is3.poc.generated.model.SaveIotChannelDraft;
import com.tongji.is3.poc.generated.model.SavePointLocation;
import com.tongji.is3.poc.generated.model.SetIotWireChannel;
import com.tongji.is3.poc.generated.model.Template;
import com.tongji.is3.poc.generated.model.UnifyIotTwinBindingRequest;
import com.tongji.is3.poc.registry.ProjectSetupRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@EnabledIfEnvironmentVariable(named = "IS3_TEST_JDBC_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "IS3_TEST_IOT_PY_URL", matches = ".+")
class IotUnifyTest {
    private static final Path SAMPLES = Path.of("..", "..", "samples");
    private static final String PROJECT = "TJ-DEMO";
    private static final Clock SERVER_CLOCK = Clock.fixed(Instant.parse("2026-11-25T06:00:00Z"), ZoneOffset.UTC);
    private static final OffsetDateTime FROM = OffsetDateTime.parse("2026-11-16T08:00:00+08:00");
    private static final OffsetDateTime TO = OffsetDateTime.parse("2026-11-16T08:30:00+08:00");
    private final JsonMapper json = JsonMapper.builder().findAndAddModules()
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).build();
    private final SessionIdentity iot = new SessionIdentity(PROJECT, "operator", Set.of("iot_engineer"), Set.of("PT-01", "PT-02"), false);
    private final SessionIdentity adapter = new SessionIdentity(PROJECT, "gateway", Set.of("adapter"), Set.of("PT-01", "PT-02"), false);
    private final SessionIdentity viewer = new SessionIdentity(PROJECT, "reviewer", Set.of("viewer"), Set.of("PT-01", "PT-02"), false);
    private JdbcTemplate admin;
    private JdbcTemplate jdbc;
    private DriverManagerDataSource source;
    private TransactionTemplate transactions;
    private String schema;
    private TwinIotUnifyService service;

    @BeforeEach
    void createIndependentSchema() throws Exception {
        admin = new JdbcTemplate(dataSource());
        schema = "iot_test_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + schema);
        source = dataSource();
        source.setSchema(schema);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V1__core_schema.sql")).execute(source);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V15__mqtt_listener_feedback.sql")).execute(source);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V17__binding_revisions_and_directory.sql")).execute(source);
        jdbc = new JdbcTemplate(source);
        jdbc.execute("""
            ALTER TABLE observation ALTER COLUMN sampled_at TYPE timestamptz USING sampled_at::timestamptz,
              ALTER COLUMN received_at TYPE timestamptz USING received_at::timestamptz
            """);
        transactions = new TransactionTemplate(new DataSourceTransactionManager(source));
        service = newService(System.getenv("IS3_TEST_IOT_PY_URL"));
        jdbc.update("INSERT INTO project VALUES (?, '模拟项目'), ('P02', '其他项目')", PROJECT);
        jdbc.update("INSERT INTO facility VALUES (?, 'PT-01', 'point', '北入口水尺'), (?, 'PT-02', 'monitor_point', '备用测点')",
            PROJECT, PROJECT);
        jdbc.update("INSERT INTO meta_dict VALUES (?, 'mon_water_depth', '1', 'timeseries', '水深', '{}', 'published')", PROJECT);
        jdbc.update("INSERT INTO iot_product VALUES (?, 'PROD-WATER-GAUGE', '1', 'mon_water_depth', '1', ?)", PROJECT,
            json.createObjectNode().set("template", json.readTree(SAMPLES.resolve("case.json").toFile()).path("bindingTemplate")).toString());
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V18__iot_product_template_reference.sql")).execute(source);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V19_1__iot_device_channels.sql")).execute(source);
        new ResourceDatabasePopulator(
            new ClassPathResource("db/migration/V19_2__iot_facility_zone_bindings.sql"),
            new ClassPathResource("db/migration/V20_2__facility_zone_objects.sql")).execute(source);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V19_3__measurement_point_location.sql")).execute(source);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V27__monitoring_alerts_and_series_quality.sql")).execute(source);
        // 物联专用夹具只建至 V27，不包含 V32 的归档触发器。
        var revisions = new ClassPathResource("db/migration/V33__trial_binding_revisions.sql")
            .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        jdbc.execute(revisions.replaceAll("(?m)^ALTER TABLE .* TRIGGER project_active_before_write;$", ""));
    }

    @Test
    void assessesLiveThresholdRateAndDisconnectWithScopedAlertHistory() throws Exception {
        enableGovernance();
        var audit = new AuditEventStore(jdbc, SERVER_CLOCK);
        var monitoring = new MonitoringAlerts(jdbc, ignored -> {}, audit, json, SERVER_CLOCK);
        service = new TwinIotUnifyService(jdbc, json, new IotPythonClient(System.getenv("IS3_TEST_IOT_PY_URL")),
            SERVER_CLOCK, mock(PointPlacementVerifier.class), audit, monitoring);
        var request = sample("previewTelemetry", PreviewTelemetryRequest.class);
        var proposal = transaction(() -> service.preview(iot, request));
        transaction(() -> service.activate(iot, proposal.previewId()));
        var wire = request.bindings().getFirst();
        var origin = SERVER_CLOCK.instant().atOffset(ZoneOffset.UTC).minusSeconds(50);
        var threshold = transaction(() -> monitoring.save(iot, null, new MonitoringAlerts.RuleChange(null, "水位预警",
            wire.pointId(), null, null, "threshold", "warning", "above", .2, "m", null, true)));
        transaction(() -> monitoring.save(iot, null, new MonitoringAlerts.RuleChange(null, "短时变化",
            wire.pointId(), null, null, "rate", "notice", "above", .1, "m", 10, true)));
        transaction(() -> monitoring.save(iot, null, new MonitoringAlerts.RuleChange(null, "检测断线",
            wire.pointId(), null, null, "offline", "alarm", null, null, null, 2, true)));

        ingest(new Raw(wire.deviceId(), wire.channel(), 1, origin, Map.of("depth_mm", 100)));
        var triggering = new Raw(wire.deviceId(), wire.channel(), 2, origin.plusSeconds(10), Map.of("depth_mm", 320));
        ingest(triggering);
        ingest(triggering);
        assertThat(monitoring.list(viewer, true)).extracting(MonitoringAlerts.Alert::kind)
            .containsExactlyInAnyOrder("threshold", "rate");
        assertThat(monitoring.list(new SessionIdentity(PROJECT, "separate", Set.of("viewer"), Set.of(), false), true)).isEmpty();

        var offline = new MonitoringAlerts(jdbc, ignored -> {}, audit, json, Clock.offset(SERVER_CLOCK, Duration.ofSeconds(3)));
        transaction(() -> { offline.evaluateOffline(); offline.evaluateOffline(); return null; });
        assertThat(monitoring.list(viewer, true)).extracting(MonitoringAlerts.Alert::kind)
            .containsExactlyInAnyOrder("threshold", "rate", "offline");
        ingest(new Raw(wire.deviceId(), wire.channel(), 3, origin.plusSeconds(20), Map.of("depth_mm", 100)));
        assertThat(monitoring.list(viewer, true)).isEmpty();
        assertThat(monitoring.list(viewer, false)).hasSize(3).allMatch(item -> item.resolvedAt() != null);
        assertThatThrownBy(() -> transaction(() -> monitoring.save(iot, threshold.ruleId(),
            new MonitoringAlerts.RuleChange(2L, "旧版本", wire.pointId(), null, null, "threshold", "warning",
                "above", .2, "m", null, true)))).isInstanceOfSatisfying(PlatformException.class,
            error -> assertThat(error.code()).isEqualTo("ALERT_RULE_CHANGED"));
    }

    @Test
    void importsBoundBusinessColumnsInBothFormatsWithoutLosingZeroOrMissing() throws Exception {
        var request = sample("previewTelemetry", PreviewTelemetryRequest.class);
        var proposal = transaction(() -> service.preview(iot, request));
        transaction(() -> service.activate(iot, proposal.previewId()));
        var wire = request.bindings().getFirst();
        var point = wire.pointId();
        var time = SERVER_CLOCK.instant().atOffset(ZoneOffset.UTC).minusMinutes(10);
        var series = new MonitoringSeries(jdbc, service, new AuditEventStore(jdbc, SERVER_CLOCK), json, SERVER_CLOCK);
        var binding = series.currentBindings(iot, point).getFirst();
        assertThat(binding.field()).isEqualTo("depth_mm");
        assertThat(new String(HistoryTemplates.file(binding, "csv"), java.nio.charset.StandardCharsets.UTF_8))
            .contains(wire.deviceId(), "depth_mm").doesNotContain("payload");
        var template = HistoryTemplates.file(binding, "xlsx");
        var out = new java.io.ByteArrayOutputStream();
        try (var book = new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(template))) {
            var sheet = book.getSheetAt(0);
            sheet.getRow(1).getCell(0).setCellValue(time.toString());
            sheet.getRow(1).getCell(4).setCellValue(0);
            var second = sheet.createRow(2);
            second.createCell(0).setCellValue(time.plusSeconds(1).toString());
            second.createCell(1).setCellValue(wire.deviceId());
            second.createCell(2).setCellValue(wire.channel());
            second.createCell(3).setCellValue(2);
            book.write(out);
        }
        var bytes = out.toByteArray();
        var preview = transaction(() -> series.importData(iot, point, true, null, null, bytes));
        assertThat(preview.issues()).isEmpty();
        assertThat(preview.missing()).isOne();
        assertThat(count("observation")).isZero();
        assertThat(transaction(() -> series.importData(iot, point, false, preview.sha256(), preview.bindingDigest(), bytes)).accepted()).isEqualTo(2);
        var text = "sampledAt,deviceId,channel,seq,depth_mm\n" + time + "," + wire.deviceId() + "," + wire.channel() + ",1,0.0\n";
        var csv = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(transaction(() -> series.importData(iot, point, true, null, null, csv)).duplicates()).isOne();
        var changed = text.replace(",0.0", ",7").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(transaction(() -> series.importData(iot, point, true, null, null, changed)).conflicts()).isOne();
        assertThatThrownBy(() -> transaction(() -> series.importData(iot, point, true, null, null,
            text.replace("depth_mm", "other").getBytes(java.nio.charset.StandardCharsets.UTF_8))))
            .isInstanceOf(PlatformException.class);
        var rows = series.page(viewer, point, time, time.plusMinutes(1), "raw", 0, 10, false).items();
        assertThat(rows).hasSize(2);
        assertThat(rows.getFirst().value()).isZero();
        assertThat(rows.getLast().value()).isNull();
    }

    @Test
    void importsHistoryIdempotentlyAndExposesCorrectedRowsAndTimescaleStatistics() throws Exception {
        var request = sample("previewTelemetry", PreviewTelemetryRequest.class);
        var proposal = transaction(() -> service.preview(iot, request));
        transaction(() -> service.activate(iot, proposal.previewId()));
        var wire = request.bindings().getFirst();
        var time = SERVER_CLOCK.instant().atOffset(ZoneOffset.UTC).minusMinutes(10);
        var series = new MonitoringSeries(jdbc, service, new AuditEventStore(jdbc, SERVER_CLOCK), json, SERVER_CLOCK);
        var csv = ("""
            sampledAt,deviceId,channel,seq,payload
            %s,%s,%s,1,"{""depth_mm"":100}"
            %s,%s,%s,2,"{""depth_mm"":500}"
            """.formatted(time, wire.deviceId(), wire.channel(), time.plusSeconds(1), wire.deviceId(), wire.channel()))
            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var check = transaction(() -> series.importData(iot, wire.pointId(), true, null, null, csv));
        assertThat(check.issues()).isEmpty();
        assertThat(check.accepted()).isEqualTo(2);
        assertThat(count("observation")).isZero();
        assertThatThrownBy(() -> transaction(() -> series.importData(iot, wire.pointId(), false, check.sha256(), "old", csv)))
            .isInstanceOf(PlatformException.class).hasMessageContaining("重新预检");
        assertThat(transaction(() -> series.importData(iot, wire.pointId(), false, check.sha256(), check.bindingDigest(), csv)).accepted()).isEqualTo(2);
        assertThat(transaction(() -> series.importData(iot, wire.pointId(), false, check.sha256(), check.bindingDigest(), csv)).duplicates()).isEqualTo(2);
        var correction = new MonitoringSeries.Correction(wire.pointId(), wire.deviceId(), wire.channel(),
            time.plusSeconds(1), 2, 0L, true, "现场复核毛刺");
        transaction(() -> { series.correct(iot, correction); return null; });
        var daily = series.page(viewer, wire.pointId(), time, time.plusMinutes(1), "day", 0, 10, false, "Asia/Shanghai");
        assertThat(daily.items().getFirst().sampledAt().getHour()).isEqualTo(16);
        assertThat(service.query(viewer, wire.pointId(), time, time.plusMinutes(1), "OTHER", wire.channel(), true)).isEmpty();
        var included = service.query(viewer, wire.pointId(), time, time.plusMinutes(1), wire.deviceId(), wire.channel(), true);
        assertThat(included).hasSize(2);
        assertThat(included.getFirst().deviceId()).isEqualTo(wire.deviceId());
        assertThat(included.getFirst().bindingRevision()).isEqualTo(1L);
        assertThat(included.getFirst().bindingKind()).isEqualTo("trial");
        assertThat(included.getFirst().bindingInferred()).isFalse();
        assertThat(daily.items().getFirst().bindingRevision()).isNull();
        assertThat(included.getLast().manuallyExcluded()).isTrue();
        assertThat(included.getLast().value()).isNull();
        var bucket = series.page(viewer, wire.pointId(), time, time.plusMinutes(1), "minute", 0, 10, false);
        assertThat(bucket.items()).singleElement().satisfies(row -> {
            assertThat(row.count()).isEqualTo(1);
            assertThat(row.mean()).isEqualTo(.1);
            assertThat(row.max()).isEqualTo(.1);
        });
        assertThat(series.page(viewer, wire.pointId(), time, time.plusMinutes(1), "raw", 0, 10, true).items())
            .extracting(MonitoringSeries.SeriesRow::manuallyExcluded).containsExactly(false, true);
        assertThat(service.query(viewer, wire.pointId(), time, time.plusMinutes(1))).hasSize(1);
        assertThat(new String(series.export(viewer, wire.pointId(), time, time.plusMinutes(1), "minute", "csv"),
            java.nio.charset.StandardCharsets.UTF_8)).contains("0.1").doesNotContain("0.5");
        try (var workbook = new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(
            series.export(viewer, wire.pointId(), time, time.plusMinutes(1), "minute", "xlsx")))) {
            assertThat(workbook.getSheetAt(0).getRow(1).getCell(6).getNumericCellValue()).isEqualTo(.1);
        }
    }

    @Test
    void pinsTrialRevisionAtSampleTimeAcrossRebindingAndLateImport() throws Exception {
        var request = sample("previewTelemetry", PreviewTelemetryRequest.class);
        var preview = transaction(() -> service.preview(iot, request));
        transaction(() -> service.activate(iot, preview.previewId()));
        var wire = request.bindings().getFirst();
        var series = new MonitoringSeries(jdbc, service, new AuditEventStore(jdbc, SERVER_CLOCK), json, SERVER_CLOCK);
        var cut = FROM.plusMinutes(10);
        jdbc.update("UPDATE channel_binding SET valid_to=? WHERE project_id=? AND device_id=? AND channel=?",
            cut.toInstant().toString(), PROJECT, wire.deviceId(), wire.channel());
        jdbc.update("""
            INSERT INTO channel_binding(project_id,device_id,channel,point_id,template_id,template_ver,valid_from,product_id,product_ver)
            SELECT project_id,device_id,channel,point_id,template_id,template_ver,valid_to,product_id,product_ver
            FROM channel_binding WHERE project_id=? AND device_id=? AND channel=?
            """, PROJECT, wire.deviceId(), wire.channel());
        var csv = ("sampledAt,deviceId,channel,seq,depth_mm\n%s,%s,%s,1,0\n%s,%s,%s,2,125\n"
            .formatted(cut, wire.deviceId(), wire.channel(), cut.minusSeconds(1), wire.deviceId(), wire.channel()))
            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var check = transaction(() -> series.importData(iot, wire.pointId(), true, null, null, csv));
        assertThat(check.issues()).isEmpty();
        transaction(() -> series.importData(iot, wire.pointId(), false, check.sha256(), check.bindingDigest(), csv));
        var rows = series.page(viewer, wire.pointId(), FROM, TO, "raw", 0, 10, false).items();
        assertThat(rows).extracting(MonitoringSeries.SeriesRow::bindingRevision).containsExactly(1L, 2L);
        assertThat(rows.getFirst().bindingEnd().toInstant()).isEqualTo(cut.toInstant());
        assertThat(rows.getLast().bindingStart().toInstant()).isEqualTo(cut.toInstant());
        assertThat(series.currentBindings(iot, wire.pointId()).getFirst().bindingRevision()).isEqualTo(2L);
        assertThat(new String(series.export(viewer, wire.pointId(), FROM, TO, "raw", "csv"),
            java.nio.charset.StandardCharsets.UTF_8)).contains("bindingRevision", "trial");
        try (var book = new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(
            series.export(viewer, wire.pointId(), FROM, TO, "raw", "xlsx")))) {
            assertThat(book.getSheetAt(0).getRow(2).getCell(12).getStringCellValue()).isEqualTo("2");
        }
    }

    private void enableGovernance() throws Exception {
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V7__account_auth.sql")).execute(source);
        try (var connection = source.getConnection()) {
            connection.setAutoCommit(false);
            var governance = new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V19__consolidate_platform_roles.sql"),
                new ClassPathResource("db/migration/V23__rbac_lifecycle_crud_and_s3_storage.sql"));
            governance.populate(connection);
            connection.commit();
        }
    }

    @Test
    void pointLocationIsRevisionedScopedAndIndependentOfCollection() throws Exception {
        var location = new PointLocationStore(jdbc, json, mock(PointPlacementVerifier.class), new AuditEventStore(jdbc, SERVER_CLOCK));
        var first = json.readValue("""
            {"coordinate":{"e":270,"n":-295,"u":3.4,"crs":"ENU","placement":{"method":"gis-surface",
              "asset":{"assetId":"GIS-SCENE","version":"1"},"layerId":"GIS-SCENE","verticalDatum":"LOCAL-Z",
              "unit":"m","configurationVersion":"1"}},"expectedRevision":0}
            """, SavePointLocation.class);
        var second = json.readValue("""
            {"coordinate":{"e":271,"n":-295,"u":3.5,"crs":"ENU","placement":{"method":"gis-surface",
              "asset":{"assetId":"GIS-SCENE","version":"1"},"layerId":"GIS-SCENE","verticalDatum":"LOCAL-Z",
              "unit":"m","configurationVersion":"1"}},"expectedRevision":1}
            """, SavePointLocation.class);
        assertThat(transactions.execute(status -> location.save(iot, "PT-01", first)).revision()).isEqualTo(1);
        assertThat(transactions.execute(status -> location.save(iot, "PT-01", second)).revision()).isEqualTo(2);
        assertThatThrownBy(() -> transactions.execute(status -> location.save(iot, "PT-01", first)))
            .isInstanceOf(PlatformException.class).hasMessageContaining("位置已更新");
        assertThatThrownBy(() -> location.save(viewer, "PT-02", first)).isInstanceOf(PlatformException.class);
        assertThat(location.list(new SessionIdentity(PROJECT, "limited", Set.of("viewer"), Set.of("PT-02"), false))).isEmpty();
        assertThat(location.list(viewer)).singleElement().satisfies(found -> {
            assertThat(found.coordinate()).isEqualTo(second.coordinate());
            assertThat(found.revision()).isEqualTo(2);
        });
        assertThat(jdbc.queryForObject("SELECT count(*) FROM channel_binding", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM iot_task", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_event WHERE action='savePointLocation'", Integer.class)).isEqualTo(2);
    }

    @AfterEach
    void dropTestSchema() {
        if (schema != null) {
            admin.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @Test
    void previewsActivatesAndPersistsTheSixRealFramesWithTheSameTemplate() throws Exception {
        var request = sample("previewTelemetry", PreviewTelemetryRequest.class);
        var preview = transaction(() -> service.preview(iot, request));
        assertThat(preview.samples()).hasSize(1);
        assertThat(preview.samples().getFirst().value()).isEqualByComparingTo("0.120");
        assertThat(count("observation")).isZero();
        assertThat(count("channel_binding")).isZero();
        assertThat(count("config_version")).isEqualTo(1);

        var published = transaction(() -> service.activate(iot, preview.previewId()));
        assertThat(published.templateId()).isEqualTo("DEPTH-MM");
        assertThat(published.count()).isEqualTo(2);
        assertThat(count("config_version")).isEqualTo(1);
        assertThat(count("channel_binding")).isEqualTo(2);
        var directory = new IotDeviceChannels(jdbc, json, SERVER_CLOCK, null, new AuditEventStore(jdbc, SERVER_CLOCK));
        assertThat(directory.legacyChannels(iot)).extracting(row -> row.pointId()).containsExactly("PT-01", "PT-02");
        assertThat(directory.legacyChannels(new SessionIdentity(PROJECT, "scoped", Set.of("viewer"), Set.of("PT-02"), false)))
            .extracting(row -> row.pointId()).containsExactly("PT-02");
        assertThat(service.readWorkspace(iot).channelBindings())
            .allSatisfy(row -> {
                assertThat(row.productId()).isEqualTo("PROD-WATER-GAUGE");
                assertThat(row.productVersion()).isEqualTo("1");
            }).extracting(row -> row.pointId()).containsExactly("PT-01", "PT-02");
        assertThat(service.readWorkspace(new SessionIdentity(PROJECT, "scoped", Set.of("viewer"), Set.of("PT-02"), false))
            .channelBindings()).singleElement().satisfies(row -> assertThat(row.pointId()).isEqualTo("PT-02"));

        List<Raw> frames = Files.readAllLines(SAMPLES.resolve("telemetry.ndjson")).stream().map(text -> {
            try {
                return json.readValue(text, Raw.class);
            } catch (Exception error) {
                throw new IllegalStateException("Invalid source telemetry fixture", error);
            }
        }).toList();
        assertThat(frames).hasSize(6);
        assertThat(ingest(frames.get(0)).outcome().getValue()).isEqualTo("stored");
        assertThat(ingest(frames.get(1)).outcome().getValue()).isEqualTo("duplicate");
        assertThatThrownBy(() -> ingest(frames.get(2))).isInstanceOfSatisfying(PlatformException.class,
            error -> assertThat(error.status().value()).isEqualTo(409));
        assertThat(ingest(frames.get(3)).outcome().getValue()).isEqualTo("late");
        assertThat(ingest(frames.get(4)).outcome().getValue()).isEqualTo("missing");
        var gatewayReceipt = OffsetDateTime.parse("2026-11-16T00:15:01Z");
        var second = transaction(() -> service.ingest(adapter, frames.get(5), gatewayReceipt));
        assertThat(second.outcome().getValue()).isEqualTo("stored");
        assertThat(second.pointId()).isEqualTo("PT-02");
        assertThat(count("observation")).isEqualTo(4);

        var resumed = newService(System.getenv("IS3_TEST_IOT_PY_URL"));
        var firstPoint = resumed.query(viewer, "PT-01", FROM, TO);
        assertThat(firstPoint).extracting(Observation::quality).containsExactly(Observation.QualityEnum.LATE,
            Observation.QualityEnum.GOOD, Observation.QualityEnum.MISSING);
        assertThat(firstPoint.get(0).value()).isEqualByComparingTo("0.090");
        assertThat(firstPoint.get(1).value()).isEqualByComparingTo("0.120");
        assertThat(firstPoint.get(1).rawValue()).isEqualByComparingTo("120");
        assertThat(firstPoint.get(2).value()).isNull();
        var otherPoint = resumed.query(viewer, "PT-02", FROM, TO).getFirst();
        assertThat(otherPoint.value()).isEqualByComparingTo("0.080");
        assertThat(otherPoint.templateVersion()).isEqualTo(firstPoint.get(1).templateVersion());
        assertThat(firstPoint.get(1).receivedAt().toInstant()).isEqualTo(SERVER_CLOCK.instant());
        assertThat(otherPoint.receivedAt().toInstant()).isEqualTo(gatewayReceipt.toInstant());

        var limited = new SessionIdentity(PROJECT, "limited", Set.of("viewer"), Set.of("PT-02"), false);
        assertThatThrownBy(() -> resumed.query(limited, "PT-01", FROM, TO)).isInstanceOfSatisfying(PlatformException.class,
            error -> assertThat(error.code()).isEqualTo("FORBIDDEN_SCOPE"));
        var foreign = new SessionIdentity("P02", "operator", Set.of("viewer"), Set.of(), true);
        assertThat(resumed.query(foreign, "PT-01", FROM, TO)).isEmpty();
    }

    @Test
    void unifiesBindingWithPythonDispatchAndRollsBackAConflictingMarkerAndTask() throws Exception {
        var request = sample("unifyIotTwinBinding", UnifyIotTwinBindingRequest.class);
        var unavailable = newService("http://127.0.0.1:1");
        assertThatThrownBy(() -> transaction(() -> unavailable.unify(iot, request)))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(503));
        assertThat(count("channel_binding")).isZero();
        assertThat(count("iot_task")).isZero();
        assertThat(count("twin_iot_unified_binding")).isZero();

        var result = transaction(() -> service.unify(iot, request));
        assertThat(result.status().getValue()).isEqualTo("active");
        assertThat(result.suitgpMarkerId()).startsWith("POC-TAG-");
        assertThat(result.pythonDispatchSnakeCase().unitFactor()).isEqualByComparingTo("0.001");
        var workspace = service.readWorkspace(viewer);
        assertThat(workspace.products()).singleElement().satisfies(product ->
            assertThat(product.template().factor()).isEqualByComparingTo("0.001"));
        assertThat(workspace.bindings()).singleElement().satisfies(binding -> {
            assertThat(binding.pointId()).isEqualTo("PT-01");
            assertThat(binding.markerCoord().e()).isEqualByComparingTo("270.0");
        });
        var scoped = new SessionIdentity(PROJECT, "scoped", Set.of("viewer"), Set.of("PT-02"), false);
        assertThat(service.readWorkspace(scoped).bindings()).isEmpty();
        var otherProject = new SessionIdentity("P02", "foreign", Set.of("viewer"), Set.of(), true);
        assertThat(service.readWorkspace(otherProject).products()).isEmpty();
        assertThat(service.readWorkspace(otherProject).bindings()).isEmpty();
        String stored = jdbc.queryForObject("SELECT py_task_payload_json FROM twin_iot_unified_binding", String.class);
        var dispatch = json.readTree(stored);
        assertThat(dispatch.path("gateway_id").asText()).isEqualTo("GW-CPP-01");
        assertThat(dispatch.path("device_id").asText()).isEqualTo("DEV-01");
        assertThat(dispatch.path("channel_code").asText()).isEqualTo("h");
        assertThat(dispatch.path("point_id").asText()).isEqualTo("PT-01");
        assertThat(count("channel_binding")).isEqualTo(1);
        assertThat(count("iot_task")).isEqualTo(1);
        assertThat(count("config_version")).isEqualTo(2);

        ObjectNode competingJson = json.valueToTree(request);
        competingJson.put("bindingId", "OTHER-BIND");
        var competing = json.treeToValue(competingJson, UnifyIotTwinBindingRequest.class);
        assertThatThrownBy(() -> transaction(() -> service.unify(iot, competing)))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(409));
        assertThat(count("iot_task")).isEqualTo(1);
        assertThat(count("config_version")).isEqualTo(2);
        assertThat(count("twin_iot_unified_binding")).isEqualTo(1);
    }

    @Test
    void rejectsAnOldEditAndKeepsTheCommittedPlacementAndHistory() throws Exception {
        var initial = sample("unifyIotTwinBinding", UnifyIotTwinBindingRequest.class);
        assertThat(transaction(() -> service.unify(iot, initial)).revision()).isEqualTo(1);
        ObjectNode draft = json.valueToTree(initial);
        draft.put("expectedRevision", 1);
        draft.put("bimElementId", "updated-element");
        ((ObjectNode) draft.get("markerCoord")).put("u", 4.75);
        var change = json.treeToValue(draft, UnifyIotTwinBindingRequest.class);
        var other = new SessionIdentity(PROJECT, "second-operator", Set.of("iot_engineer"), Set.of(), true);
        assertThat(transaction(() -> service.unify(other, change)).revision()).isEqualTo(2);
        draft.put("bimElementId", "stale-element");
        var stale = json.treeToValue(draft, UnifyIotTwinBindingRequest.class);
        assertThatThrownBy(() -> transaction(() -> service.unify(iot, stale))).isInstanceOfSatisfying(
            PlatformException.class, e -> assertThat(e.code()).isEqualTo("BINDING_REVISION_CONFLICT"));
        assertThat(service.readWorkspace(iot).bindings().getFirst().bimElementId()).isEqualTo("updated-element");
        var audit = new com.tongji.is3.poc.registry.ProjectAuditQueries(
            new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(jdbc), json, null);
        var page = audit.revisions(other, initial.bindingId(), 0, 10);
        assertThat(page.total()).isEqualTo(2);
        assertThat(page.items().getFirst().actor()).isEqualTo("second-operator");
        assertThat(page.items().getFirst().before().elementId()).isEqualTo(initial.bimElementId());
        assertThat(page.items().getFirst().after().coordinate().u().doubleValue()).isEqualTo(4.75);
    }

    @Test
    void writesAndStopsAConfiguredAcquisitionTask() throws Exception {
        var defaults = sample("upsertIotTask", IotTaskRequest.class);
        var configured = new IotTaskRequest(defaults.taskCode(), defaults.productId(), defaults.productVersion(),
            defaults.targetDictCode(), IotTaskRequest.ProtocolEnum.HTTP, defaults.endpoint(), defaults.desiredState());
        assertThat(transaction(() -> service.upsertTask(iot, configured)).state().getValue()).isEqualTo("online");
        var stop = new IotTaskRequest(configured.taskCode(), configured.productId(), configured.productVersion(),
            configured.targetDictCode(), configured.protocol(), configured.endpoint(), IotTaskRequest.DesiredStateEnum.STOPPED);
        assertThat(transaction(() -> service.upsertTask(iot, stop)).state().getValue()).isEqualTo("stopped");
        assertThat(jdbc.queryForObject("SELECT state FROM iot_task WHERE task_code=?", String.class, configured.taskCode()))
            .isEqualTo("stopped");
        assertThat(count("iot_task")).isEqualTo(1);
        jdbc.update("""
            INSERT INTO iot_task VALUES (?, 'IOT-BIND-01', 'PROD-WATER-GAUGE', '1', 'replay', '{}', 'online')
            """, PROJECT);
        var reader = new SessionIdentity(PROJECT, "reviewer", Set.of("project_admin"), Set.of(), true);
        assertThat(service.listTasks(reader)).singleElement().satisfies(task -> {
            assertThat(task.taskCode()).isEqualTo(configured.taskCode());
            assertThat(task.state().getValue()).isEqualTo("stopped");
            assertThat(task.protocol().getValue()).isEqualTo("http");
            assertThat(task.endpoint()).isEqualTo(configured.endpoint());
            assertThat(task.targetDictCode()).isEqualTo(configured.targetDictCode());
        });
        assertThat(service.listTasks(new SessionIdentity("P02", "reviewer", Set.of("project_admin"), Set.of(), true))).isEmpty();
        assertThatThrownBy(() -> service.listTasks(iot)).isInstanceOfSatisfying(PlatformException.class,
            error -> assertThat(error.status().value()).isEqualTo(403));
    }

    @Test
    void readsRegisteredProductMetadataWithoutRevealingTheListenerTopicToViewers() throws Exception {
        var template = json.treeToValue(json.readTree(SAMPLES.resolve("case.json").toFile()).path("bindingTemplate"), Template.class);
        var operator = new SessionIdentity(PROJECT, "operator", Set.of("iot_engineer"), Set.of(), true);
        var product = transaction(() -> service.createProduct(operator,
            new CreateIotProductRequest("MONITOR-02", "v7", "河谷流量计", "mon_flux", "monitor/flux/raw", new ConversionTemplateRef(template.templateId(), template.version()))));
        assertThat(product.topic()).isEqualTo("monitor/flux/raw");
        assertThat(service.readWorkspace(operator).products()).filteredOn(item -> item.productId().equals("MONITOR-02"))
            .singleElement().satisfies(item -> assertThat(item).isEqualTo(product));
        assertThat(service.readWorkspace(viewer).products()).filteredOn(item -> item.productId().equals("MONITOR-02"))
            .singleElement().satisfies(item -> {
                assertThat(item.version()).isEqualTo("v7");
                assertThat(item.name()).isEqualTo("河谷流量计");
                assertThat(item.topic()).isNull();
            });
    }

    @Test
    void publishesImmutableTemplatesThenReferencesThemFromProductsAndSampling() throws Exception {
        var rule = sample("publishIotTemplate", Template.class);
        var request = sample("createIotProduct", CreateIotProductRequest.class);
        var engineer = new SessionIdentity(PROJECT, "engineer", Set.of("iot_engineer"), Set.of(), true);
        var other = new SessionIdentity("P02", "operator", Set.of("iot_engineer"), Set.of(), true);
        assertThatThrownBy(() -> transaction(() -> service.registerTemplate(iot, rule)))
            .isInstanceOfSatisfying(PlatformException.class, e -> assertThat(e.status().value()).isEqualTo(403));
        assertThatThrownBy(() -> transaction(() -> service.createProduct(engineer, request)))
            .isInstanceOfSatisfying(PlatformException.class, e -> assertThat(e.status().value()).isEqualTo(422));
        assertThat(transaction(() -> service.registerTemplate(engineer, rule))).isEqualTo(rule);
        assertThat(service.listTemplates(engineer)).contains(rule);
        assertThat(service.listTemplates(other)).isEmpty();
        assertThat(transaction(() -> service.createProduct(engineer, request)).template()).isEqualTo(rule);
        assertThat(transaction(() -> service.createProduct(engineer, request)).template()).isEqualTo(rule);
        assertThatThrownBy(() -> transaction(() -> service.createProduct(other, request)))
            .isInstanceOfSatisfying(PlatformException.class, e -> assertThat(e.status().value()).isEqualTo(422));
        var changed = new Template(rule.templateId(), rule.version(), rule.field(), rule.sourceUnit(), rule.targetUnit(),
            rule.factor().multiply(java.math.BigDecimal.TEN), rule.offset(), rule.timeField());
        assertThatThrownBy(() -> transaction(() -> service.registerTemplate(engineer, changed)))
            .isInstanceOfSatisfying(PlatformException.class, e -> assertThat(e.status().value()).isEqualTo(409));
        var anotherVersion = new CreateIotProductRequest(request.productId(), request.version(),
            "Different definition", request.dictionaryCode(), request.topic(), request.templateRef());
        assertThatThrownBy(() -> transaction(() -> service.createProduct(engineer, anotherVersion)))
            .isInstanceOfSatisfying(PlatformException.class, e -> assertThat(e.status().value()).isEqualTo(409));
        var sample = sample("previewTelemetry", PreviewTelemetryRequest.class);
        var foreignProduct = new PreviewTelemetryRequest(new IotProductVersionRef(request.productId(), "missing"),
            sample.bindings(), sample.messages());
        assertThatThrownBy(() -> transaction(() -> service.preview(iot, foreignProduct)))
            .isInstanceOfSatisfying(PlatformException.class, e -> assertThat(e.status().value()).isEqualTo(422));
    }

    private TwinIotUnifyService newService(String pythonUrl) {
        return new TwinIotUnifyService(jdbc, json, new IotPythonClient(pythonUrl), SERVER_CLOCK,
            org.mockito.Mockito.mock(PointPlacementVerifier.class), new com.tongji.is3.poc.common.AuditEventStore(jdbc, SERVER_CLOCK),
            org.mockito.Mockito.mock(MonitoringAlerts.class));
    }

    @Test
    void registersStandardChannelsAndSwitchesVerifiedCollectionIntervals() throws Exception {
        var engineer = new SessionIdentity(PROJECT, "engineer", Set.of("iot_engineer"), Set.of(), true);
        var foreign = new SessionIdentity("P02", "engineer", Set.of("iot_engineer"), Set.of(), true);
        var definitions = new IotDefinitions(jdbc, json);
        var python = new IotPythonClient(System.getenv("IS3_TEST_IOT_PY_URL"));
        var channels = new IotDeviceChannels(jdbc, json, SERVER_CLOCK, python, new AuditEventStore(jdbc, SERVER_CLOCK));
        var later = Clock.offset(SERVER_CLOCK, Duration.ofMinutes(1));
        var switched = new IotDeviceChannels(jdbc, json, later, python, new AuditEventStore(jdbc, later));
        var measurement = sample("publishMeasurementVersion", IotMeasurementVersion.class);
        var product = sample("publishProductVersion", IotProductDefinition.class);
        var registration = sample("registerDevice", RegisterIotDevice.class);
        var rule = json.treeToValue(json.readTree(SAMPLES.resolve("case.json").toFile()).path("bindingTemplate"), Template.class);
        transaction(() -> service.registerTemplate(engineer, rule));
        jdbc.update("UPDATE meta_dict SET schema_json=? WHERE project_id=? AND dict_code=?",
            """
            {"fields":[{"code":"depthM","dataType":"string","tag":"ts_field","unit":"m"}]}
            """, PROJECT, measurement.dictionary().code());
        assertThatThrownBy(() -> transaction(() -> definitions.publishMeasurement(engineer, measurement)))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(422));
        jdbc.update("UPDATE meta_dict SET schema_json=replace(schema_json, 'string', 'double') WHERE project_id=?", PROJECT);
        assertThatThrownBy(() -> transaction(() -> definitions.publishMeasurement(foreign, measurement)))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(422));
        assertThat(transaction(() -> definitions.publishMeasurement(engineer, measurement))).isEqualTo(measurement);
        assertThat(transaction(() -> definitions.publishProduct(engineer, product))).isEqualTo(product);
        assertThat(transaction(() -> channels.register(engineer, registration)).revision()).isEqualTo(1L);
        assertThat(channels.devices(foreign)).isEmpty();
        var instances = channels.channels(engineer, registration.deviceId(), null, null);
        assertThat(instances).extracting(row -> row.standardCode()).containsExactly("depth_a", "depth_b");
        var channel = instances.getFirst().channelId();
        var backup = instances.getLast().channelId();
        assertThat(transaction(() -> channels.assignWire(engineer, channel, new SetIotWireChannel("h", "WIRING-001", 1L))).revision())
            .isEqualTo(2L);
        assertThatThrownBy(() -> transaction(() -> channels.assignWire(engineer, backup, new SetIotWireChannel("h", "WIRING-001", 1L))))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(409));
        assertThat(transaction(() -> channels.saveDraft(engineer, channel, new SaveIotChannelDraft("PT-01", 2L))).revision())
            .isEqualTo(3L);
        assertThat(count("channel_binding")).isZero();
        assertThat(count("observation")).isZero();

        var firstTime = SERVER_CLOCK.instant().atOffset(ZoneOffset.UTC).plusSeconds(1);
        var first = new Raw(registration.deviceId(), "h", 1, firstTime, Map.of("depth_mm", 120));
        var group = new IotTrialGroup(registration.deviceId(), "h", channel, 3L, List.of(first));
        var digest = sample("trialChannelGroups", IotTrialBatch.class).inputSHA256();
        var sampleReceipt = transaction(() -> channels.trial(engineer, new IotTrialBatch(
            IotTrialBatch.SourceEnum.SAMPLE, digest, List.of(group)))).items().getFirst();
        assertThatThrownBy(() -> transaction(() -> channels.activate(engineer, channel, new ActivateIotChannel(3L, sampleReceipt.receiptId()))))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(409));
        var unmatched = new IotTrialGroup(registration.deviceId(), "unknown", null, null,
            List.of(new Raw(registration.deviceId(), "unknown", 1, firstTime, Map.of())));
        transaction(() -> channels.assignWire(engineer, backup, new SetIotWireChannel("h2", "WIRING-002", 1L)));
        transaction(() -> channels.saveDraft(engineer, backup, new SaveIotChannelDraft("PT-02", 2L)));
        var invalidGroup = new IotTrialGroup(registration.deviceId(), "h2", backup, 3L,
            List.of(new Raw(registration.deviceId(), "h2", 1, firstTime, Map.of("backup_mm", true))));
        var trials = transaction(() -> channels.trial(engineer, new IotTrialBatch(
            IotTrialBatch.SourceEnum.FIELD_FILE, digest, List.of(group, invalidGroup, unmatched)))).items();
        assertThat(trials).extracting(IotTrialResult::outcome).containsExactly(
            IotTrialResult.OutcomeEnum.PASSED, IotTrialResult.OutcomeEnum.FAILED, IotTrialResult.OutcomeEnum.UNMATCHED);
        assertThat(trials.getFirst().samples().getFirst().value()).isEqualByComparingTo("0.120");
        assertThat(count("observation")).isZero();
        assertThat(transaction(() -> channels.activate(engineer, channel, new ActivateIotChannel(3L, trials.getFirst().receiptId()))).revision())
            .isEqualTo(4L);
        var facilityBindings = verifyFacilityZoneBindings(engineer, registration.deviceId(), channel, backup);

        var site = registration.source();
        var signedGateway = new SessionIdentity(PROJECT, "gateway", Set.of("adapter"), Set.of(), true,
            Set.of(PROJECT), new SessionIdentity.GatewayScope(site.siteId(), site.gatewayId()));
        assertThatThrownBy(() -> ingest(first)).isInstanceOfSatisfying(PlatformException.class,
            error -> assertThat(error.status().value()).isEqualTo(403));
        assertThat(transaction(() -> service.ingest(signedGateway, first, null)).pointId()).isEqualTo("PT-01");
        assertThat(transaction(() -> channels.saveDraft(engineer, channel, new SaveIotChannelDraft("PT-02", 4L))).revision())
            .isEqualTo(5L);
        var beforeSwitch = new Raw(registration.deviceId(), "h", 2, firstTime.plusSeconds(2), Map.of("depth_mm", 123));
        assertThat(transaction(() -> service.ingest(signedGateway, beforeSwitch, null)).pointId()).isEqualTo("PT-01");
        assertThatThrownBy(() -> transaction(() -> channels.activate(engineer, channel, new ActivateIotChannel(5L, trials.getFirst().receiptId()))))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(409));
        var afterSwitch = new Raw(registration.deviceId(), "h", 3, firstTime.plusMinutes(1), Map.of("depth_mm", 125));
        var change = new IotTrialGroup(registration.deviceId(), "h", channel, 5L, List.of(afterSwitch));
        var receipt = transaction(() -> switched.trial(engineer, new IotTrialBatch(
            IotTrialBatch.SourceEnum.FIELD_FILE, digest, List.of(change)))).items().getFirst().receiptId();
        assertThat(transaction(() -> switched.activate(engineer, channel, new ActivateIotChannel(5L, receipt))).revision()).isEqualTo(6L);
        assertThat(facilityBindings.read(engineer).links().getFirst().channel()).isNull();
        var nextSource = new IotDeviceSource(site.siteId(), "GW-02", site.protocolAddress());
        assertThat(transaction(() -> switched.configureSource(engineer, registration.deviceId(),
            new ChangeIotDeviceSource(nextSource, 1L, "Gateway replaced"))).revision()).isEqualTo(2L);
        assertThatThrownBy(() -> transaction(() -> service.ingest(signedGateway, afterSwitch, null)))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(403));
        var nextGateway = new SessionIdentity(PROJECT, "gateway-2", Set.of("adapter"), Set.of(), true,
            Set.of(PROJECT), new SessionIdentity.GatewayScope(nextSource.siteId(), nextSource.gatewayId()));
        assertThat(transaction(() -> service.ingest(nextGateway, afterSwitch, null)).pointId()).isEqualTo("PT-02");
        var late = new Raw(registration.deviceId(), "h", 4, beforeSwitch.sampledAt().plusSeconds(1), Map.of("depth_mm", 124));
        assertThat(transaction(() -> service.ingest(signedGateway, late, null))).satisfies(result -> {
            assertThat(result.pointId()).isEqualTo("PT-01");
            assertThat(result.outcome()).isEqualTo(IngestObservation200Response.OutcomeEnum.LATE);
        });
        assertThat(jdbc.queryForList("SELECT binding_revision FROM observation ORDER BY seq", Long.class))
            .containsExactly(3L, 3L, 5L, 3L);
        var stopped = new IotDeviceChannels(jdbc, json, Clock.offset(later, Duration.ofMinutes(1)), python, new AuditEventStore(jdbc, later));
        assertThat(transaction(() -> stopped.stop(engineer, channel, new IotChannelChange(6L, "Field service"))).state()).isEqualTo("stopped");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM channel_binding WHERE valid_to IS NULL", Integer.class)).isZero();
    }

    private IotFacilityZoneBindings verifyFacilityZoneBindings(SessionIdentity engineer, String device, UUID channel, UUID backup)
        throws Exception {
        jdbc.update("INSERT INTO facility VALUES (?, 'TUNNEL', 'facility', 'Tunnel')", PROJECT);
        jdbc.update("INSERT INTO object_relation VALUES (?, 'PT-01', 'TUNNEL', '0001-01-01', NULL)", PROJECT);
        jdbc.update("INSERT INTO asset_version VALUES (?, 'REPLAY', '1', 'application/json', 0, ?, 'fixture:replay', 'shared')",
            PROJECT, "a".repeat(64));
        var document = json.readTree("""
            {"profile":{"surveyedFacility":{"id":"TUNNEL","model":{"assetId":"MODEL","version":"1"},
              "replay":{"assetId":"REPLAY","version":"1"},
              "replayBindings":[{"zoneId":"north","pointId":"PT-01","deviceId":"%s","channelCode":"h"}]}}}
            """.formatted(device));
        var replay = json.readTree("""
            {"zones":[{"id":"north","ring":[[0,0],[1,0],[0,1]]},{"id":"south","ring":[[1,0],[2,0],[1,1]]}]}
            """);
        var setups = mock(ProjectSetupRegistry.class);
        when(setups.effectiveDocument(PROJECT)).thenReturn(document);
        when(setups.lockEffectiveRevision(PROJECT)).thenReturn(new ProjectSetupRegistry.EffectiveRevision("before", document));
        when(setups.requireFacilityReplay(any(), any())).thenReturn(replay);
        var bindings = new IotFacilityZoneBindings(jdbc, json, setups);
        var initial = bindings.read(engineer);
        assertThat(initial.revision()).isZero();
        assertThat(initial.links()).singleElement().satisfies(link -> assertThat(link.channel().channelId()).isEqualTo(channel));
        var valid = new FacilityZoneBindingChoice("north", channel, "PT-01", null);
        var invalid = new FacilityZoneBindingChoice("north", backup, "PT-01", null);
        var duplicatePoint = new FacilityZoneBindingChoice("south", channel, "PT-01", null);
        for (var wrong : List.of(List.of(invalid), List.of(valid, duplicatePoint))) {
            var bad = new SaveFacilityZoneBindings("TUNNEL", new AssetRef("REPLAY", "1"), 0L, wrong);
            assertThatThrownBy(() -> transaction(() -> bindings.save(engineer, bad)))
                .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(422));
        }
        var input = new SaveFacilityZoneBindings("TUNNEL", new AssetRef("REPLAY", "1"), 0L, List.of(valid));
        var reader = new SessionIdentity(PROJECT, "inspector", Set.of("viewer"), Set.of("TUNNEL"), false);
        assertThatThrownBy(() -> transaction(() -> bindings.save(reader, input)))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(403));
        assertThat(transaction(() -> bindings.save(engineer, input)).revision()).isEqualTo(1L);
        assertThat(bindings.read(engineer).links()).isEqualTo(initial.links());
        assertThat(bindings.read(reader).choices()).isEmpty();
        assertThat(bindings.read(reader).links()).singleElement().satisfies(link -> assertThat(link.channel()).isNull());
        assertThatThrownBy(() -> transaction(() -> bindings.save(engineer, input)))
            .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(409));
        return bindings;
    }

    private IngestObservation200Response ingest(Raw frame) {
        return transaction(() -> service.ingest(adapter, frame, null));
    }

    private <T> T transaction(Supplier<T> action) {
        return transactions.execute(ignored -> action.get());
    }

    private <T> T sample(String fixture, Class<T> type) throws Exception {
        return json.readValue(SAMPLES.resolve("requests").resolve(fixture + ".json").toFile(), type);
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    private static DriverManagerDataSource dataSource() {
        return new DriverManagerDataSource(System.getenv("IS3_TEST_JDBC_URL"),
            System.getenv("IS3_TEST_DB_USER"), System.getenv("IS3_TEST_DB_PASSWORD"));
    }
}
