package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.CasbinRoleGuard;
import com.tongji.is3.poc.auth.PlatformAuthMvcConfiguration;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.auth.SessionTokens;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.HttpCommandExecutor;
import com.tongji.is3.poc.common.IdempotencyAspect;
import com.tongji.is3.poc.common.OriginalCommandBody;
import com.tongji.is3.poc.common.PlatformErrorAdvice;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.contract.PreviewImportRequest;
import com.tongji.is3.poc.generated.model.CommitImportRequest;
import com.tongji.is3.poc.generated.model.CreateProjectRequest;
import com.tongji.is3.poc.generated.model.ListedObject;
import com.tongji.is3.poc.generated.model.ObjectRow;
import com.tongji.is3.poc.generated.model.PreviewItemsInner;
import com.tongji.is3.poc.generated.model.PreviewItemsInner.StatusEnum;
import com.tongji.is3.poc.generated.model.RegistryTemplate;
import com.tongji.is3.poc.generated.model.RegistryTemplateFieldMap;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;

import java.lang.reflect.Proxy;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.contains;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class RegistryImportTest {
    private static final String PROJECT = "TJ-DEMO";
    private static final String ROOT = "AREA-01";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-25T04:00:00Z"), ZoneOffset.UTC);
    private static final SessionIdentity DATA = new SessionIdentity(PROJECT, "data-reviewer",
        Set.of("project_admin", "viewer"), Set.of(), true);
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    @Test
    void previewsDuplicatesAndMissingParentsThenCommitsNorthEntranceThroughHttp() throws Exception {
        try (var database = new StepTwoDatabase()) {
            RegistryService registry = setup(database);
            PreviewImportRequest bad = new PreviewImportRequest(List.of(
                facility(), entrance(), point(), row(5, "PT-01", "ENT-02", ObjectRow.KindEnum.POINT, "不同归属"),
                row(6, "PT-03", "MISSING", ObjectRow.KindEnum.POINT, "缺上级"),
                row(7, "PT-04", "PT-03", ObjectRow.KindEnum.POINT, "上级有问题")), null, null);
            var rejected = database.transaction(() -> registry.preview(DATA, bad));
            assertThat(rejected.items()).extracting(PreviewItemsInner::status).containsExactly(
                StatusEnum.READY, StatusEnum.READY, StatusEnum.CONFLICT, StatusEnum.CONFLICT,
                StatusEnum.MISSING_PARENT, StatusEnum.BLOCKED);
            assertThatThrownBy(() -> database.transaction(() -> registry.commit(DATA, rejected.previewId(),
                new CommitImportRequest(List.of(2, 3, 4), null))))
                .isInstanceOf(PlatformException.class);
            assertThat(objectIds(registry)).containsExactly(ROOT);

            HttpServletRequest request = requestProxy();
            var audit = new AuditEventStore(database.jdbc, CLOCK);
            var command = new HttpCommandExecutor(new IdempotencyAspect(database.jdbc, JSON, database.manager),
                audit, JSON);
            var auth = new SessionTokens(Base64.getEncoder().encodeToString(new byte[32]), CLOCK);
            var interceptorRegistry = new ExposedInterceptors();
            new PlatformAuthMvcConfiguration(auth, new CasbinRoleGuard(JSON, "/poc/v1"))
                .addInterceptors(interceptorRegistry);
            var zones = org.mockito.Mockito.mock(FacilityZoneService.class);
            var mvc = MockMvcBuilders.standaloneSetup(new RegistryController(request, registry, zones, command))
                .addInterceptors(interceptorRegistry.handlers())
                .setControllerAdvice(new OriginalCommandBody(request), new PlatformErrorAdvice())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(JSON))
                .build();
            String token = "Bearer " + auth.issue(DATA, Duration.ofMinutes(5));
            String checked = mvc.perform(post("/poc/v1/imports/preview")
                    .header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
                    .content(JSON.writeValueAsBytes(new PreviewImportRequest(List.of(point(), facility(), entrance()), null, null))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].status").value("ready"))
                .andReturn().getResponse().getContentAsString();
            String id = JSON.readTree(checked).path("previewId").asText();
            String first = mvc.perform(post("/poc/v1/imports/" + id + "/commit").header("Authorization", token)
                    .header("Idempotency-Key", "north-import-01").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"approvedRows\":[4,2,3]}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.objectIds").value(contains("FAC-001", "ENT-01", "PT-01")))
                .andReturn().getResponse().getContentAsString();
            var replay = mvc.perform(post("/poc/v1/imports/" + id + "/commit").header("Authorization", token)
                    .header("Idempotency-Key", "north-import-01").contentType(MediaType.APPLICATION_JSON)
                    .content("{ \"approvedRows\" : [4, 2, 3] }"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
            assertThat(JSON.readTree(replay)).isEqualTo(JSON.readTree(first));
            assertThat(database.jdbc.queryForObject("SELECT count(*) FROM command_log", Integer.class)).isOne();
            mvc.perform(get("/poc/v1/objects").param("parentId", "ENT-01").header("Authorization", token))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].objectId").value("PT-01"));
            assertThat(objectIds(registry)).containsExactly(ROOT, "ENT-01", "FAC-001", "PT-01");
            assertThatThrownBy(() -> database.transaction(() -> registry.commit(DATA, rejected.previewId(),
                new CommitImportRequest(List.of(2, 3), null))))
                .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.code()).isEqualTo("VERSION_CONFLICT"));
        }
    }

    @Test
    void templateImportDeduplicatesIdenticalRowsAndChecksSelectedParentDependencies() throws Exception {
        try (var database = new StepTwoDatabase()) {
            RegistryService registry = setup(database);
            var template = new RegistryTemplate("REG-FACILITY", "1", new RegistryTemplateFieldMap(
                "对象编号", "上级编号", "类别", "名称"));
            database.transaction(() -> registry.saveTemplate(DATA, "REG-FACILITY", "1", template));
            var body = JSON.readValue("""
                {"templateRef":{"templateId":"REG-FACILITY","version":"1"},"sourceRows":[
                  {"rowNo":2,"values":{"对象编号":"FAC-001","上级编号":"AREA-01","类别":"facility","名称":"通道"}},
                  {"rowNo":3,"values":{"对象编号":"ENT-01","上级编号":"FAC-001","类别":"entrance","名称":"北入口"}},
                  {"rowNo":4,"values":{"对象编号":"ENT-01","上级编号":"FAC-001","类别":"entrance","名称":"北入口"}}
                ]}
                """, PreviewImportRequest.class);
            var preview = database.transaction(() -> registry.preview(DATA, body));
            assertThat(preview.items()).extracting(PreviewItemsInner::status)
                .containsExactly(StatusEnum.READY, StatusEnum.READY, StatusEnum.UNCHANGED);
            assertThatThrownBy(() -> database.transaction(() -> registry.commit(DATA, preview.previewId(),
                new CommitImportRequest(List.of(4), null)))).isInstanceOf(PlatformException.class);
            assertThat(objectIds(registry)).containsExactly(ROOT);
            var committed = database.transaction(() -> registry.commit(DATA, preview.previewId(),
                new CommitImportRequest(List.of(4, 2), null)));
            assertThat(committed.objectIds()).containsExactly("FAC-001", "ENT-01");
            var repeated = database.transaction(() -> registry.preview(DATA, body));
            assertThat(repeated.items()).extracting(PreviewItemsInner::status)
                .containsOnly(StatusEnum.UNCHANGED);
        }
    }

    @Test
    void historicalCorrectionClosesOldRangeAndRejectsCycles() {
        try (var database = new StepTwoDatabase()) {
            RegistryService registry = setup(database);
            var born = OffsetDateTime.parse("2026-11-16T08:00:00+08:00");
            var moved = OffsetDateTime.parse("2026-11-16T08:30:00+08:00");
            var alt = row(7, "ENT-02", "FAC-001", ObjectRow.KindEnum.ENTRANCE, "南入口");
            commit(database, registry, List.of(facility(), entrance(), point(), alt), born);
            var newParent = row(8, "PT-01", "ENT-02", ObjectRow.KindEnum.POINT, "水深点-01");
            commit(database, registry, List.of(newParent), moved);
            var ranges = database.jdbc.query("""
                SELECT parent_id, valid_from, coalesce(valid_to, '') FROM object_relation
                WHERE project_id = ? AND child_id = 'PT-01' ORDER BY valid_from
                """, (row, index) -> List.of(row.getString(1), row.getString(2), row.getString(3)), PROJECT);
            assertThat(ranges).containsExactly(
                List.of("ENT-01", "2026-11-16T00:00:00.000000Z", "2026-11-16T00:30:00.000000Z"),
                List.of("ENT-02", "2026-11-16T00:30:00.000000Z", ""));
            assertThat(registry.listObjects(DATA, "ENT-02")).extracting(ListedObject::objectId).containsExactly("PT-01");
            var cyclic = row(9, "FAC-001", "PT-01", ObjectRow.KindEnum.FACILITY, "通道");
            var preview = database.transaction(() -> registry.preview(DATA, new PreviewImportRequest(List.of(cyclic), null, null)));
            assertThat(preview.items()).extracting(PreviewItemsInner::status).containsExactly(StatusEnum.CONFLICT);
        }
    }

    @Test
    void requiresSpecificObjectGrantsAndHidesParentsOutsideTheScope() {
        try (var database = new StepTwoDatabase()) {
            RegistryService registry = setup(database);
            commit(database, registry, List.of(facility(), entrance(), point()), null);
            var scoped = new SessionIdentity(PROJECT, "scoped-viewer", Set.of("viewer", "project_admin"), Set.of("PT-01"), false);
            assertThat(registry.listObjects(scoped, null)).singleElement().satisfies(row -> {
                assertThat(row.objectId()).isEqualTo("PT-01");
                assertThat(row.parentId()).isNull();
            });
            assertThatThrownBy(() -> database.transaction(
                () -> registry.preview(scoped, new PreviewImportRequest(List.of(point()), null, null))))
                .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.code()).isEqualTo("FORBIDDEN_SCOPE"));
        }
    }

    @Test
    void parsesOfficialExcelFromSixthRowAndColumnB() throws Exception {
        Path root = Path.of(System.getenv().getOrDefault("IS3_TEST_OFFICIAL_ROOT", "../../../同济两新项目/深化设计/测试数据集-三大验证案例"));
        assumeTrue(Files.isDirectory(root), "Official case dataset is mounted in the full workspace");
        var parser = new OfficialExcelParser();
        try (var stream = Files.newInputStream(root.resolve("01_桥梁监测官方案例/裂缝监测点数据表.xlsx"))) {
            var rows = parser.parse(stream);
            assertThat(rows.getFirst().rowNo()).isEqualTo(6);
            assertThat(rows.getFirst().values()).containsEntry("monCode", "C01").containsEntry("deviceCode", "C_censor01");
            assertThat(rows.stream().map(row -> row.values().get("monCode"))).contains("C04");
        }
        try (var stream = Files.newInputStream(root.resolve("02_建筑能耗官方案例/建筑数据.xlsx"))) {
            var rows = parser.parse(stream);
            assertThat(rows.getFirst().rowNo()).isEqualTo(6);
            assertThat(rows.getFirst().values()).containsEntry("building_id", "SPL_088").containsEntry("building_area", "46240");
        }
        try (var stream = Files.newInputStream(root.resolve("02_建筑能耗官方案例/建筑年度电量数据.xlsx"))) {
            var rows = parser.parse(stream);
            assertThat(rows.getFirst().rowNo()).isEqualTo(6);
            assertThat(rows.getFirst().values()).containsEntry("building_id", "SPL_088")
                .containsEntry("year", "2023").containsEntry("year_electricity", "3699200");
        }
    }

    @Test
    void seedsThreeProjectTreesAndKeepsOriginalCaseAssetsScoped() throws Exception {
        Path official = Path.of(System.getenv().getOrDefault("IS3_TEST_OFFICIAL_ROOT", "../../../同济两新项目/深化设计/测试数据集-三大验证案例"));
        assumeTrue(Files.isDirectory(official), "Official case dataset is mounted in the full workspace");
        Path packaged = Path.of("../../samples");
        assumeTrue(Files.isDirectory(packaged), "R3 contract samples are mounted");
        try (var database = new StepTwoDatabase()) {
            database.jdbc.update("INSERT INTO project VALUES (?, '既有项目')", PROJECT);
            database.jdbc.update("INSERT INTO facility VALUES (?, 'ARCHIVE-OBJECT', 'area', '历史记录')", PROJECT);
            new ResourceDatabasePopulator(new ClassPathResource("db/migration/V6__separate_official_projects.sql"),
                new ClassPathResource("db/migration/V13__project_setup_publication.sql"))
                .execute(database.manager.getDataSource());
            var loader = new OfficialCaseRegistry(database.jdbc, JSON, new OfficialExcelParser());
            var bootstrap = new RegistryDemoBootstrap(database.jdbc, JSON, loader, packaged.toString(),
                official.toString(), "sandbox");
            database.transaction(() -> {
                try {
                    bootstrap.run(new DefaultApplicationArguments());
                    return true;
                } catch (java.io.IOException error) {
                    throw new UncheckedIOException(error);
                }
            });
            var registry = new RegistryService(database.jdbc, JSON, CLOCK, new AuditEventStore(database.jdbc, CLOCK));
            var shatin = projectSession(OfficialProjects.SHATIN);
            var bridge = projectSession(OfficialProjects.BRIDGE);
            var siping = projectSession(OfficialProjects.SIPING);
            assertThat(registry.listObjects(bridge, "BRG-01")).extracting(ListedObject::objectId)
                .contains("C01", "C04");
            assertThat(registry.listObjects(siping, "CAMPUS-SIPING")).extracting(ListedObject::objectId)
                .containsExactly("SPL_088", "SPL_092", "SPL_093", "SPL_094");
            assertThat(registry.listObjects(shatin, null)).extracting(ListedObject::objectId)
                .containsExactly("AREA-01", "ENT-01", "FAC-001", "NS23", "PT-01", "PT-02");
            assertThat(registry.listObjects(bridge, null)).extracting(ListedObject::objectId)
                .doesNotContain("AREA-01", "CAMPUS-SIPING");
            assertThat(objectIds(registry)).containsExactly("ARCHIVE-OBJECT");
            String crackAttributes = database.jdbc.queryForObject("""
                SELECT config_json FROM config_version
                WHERE project_id = ? AND config_id = 'object-attrs:C01' AND version = '1'
                """, String.class, bridge.projectId());
            assertThat(JSON.readTree(crackAttributes).path("deviceCode").asText()).isEqualTo("C_censor01");
            assertThat(JSON.readTree(crackAttributes).path("monType").asText()).isEqualTo("mon_crack");
            String campusAttributes = database.jdbc.queryForObject("""
                SELECT config_json FROM config_version
                WHERE project_id = ? AND config_id = 'object-attrs:SPL_088' AND version = '1'
                """, String.class, siping.projectId());
            assertThat(JSON.readTree(campusAttributes).at("/annualElectricityKwh/2023").asLong()).isEqualTo(3699200L);

            var assets = new DataServiceAdapter(database.jdbc, packaged.resolve("files").toString(),
                "sandbox", "", "", "us-east-1", official.toString());
            for (var entry : java.util.Map.of(shatin, "water", bridge, "bridge", siping, "energy").entrySet()) {
                try (var setup = assets.verify(assets.requireAsset(entry.getKey(), "PROJECT-SETUP", "1"))) {
                    assertThat(JSON.readTree(setup.path().toFile()).at("/profile/caseId").asText()).isEqualTo(entry.getValue());
                }
            }
            var asset = assets.requireAsset(bridge, "BRIDGE-FBX", "1");
            var shatinDisplay = assets.requireAsset(shatin, "DISPLAY", "1");
            var bridgeDisplay = assets.requireAsset(bridge, "DISPLAY", "1");
            assertThat(shatinDisplay.sha256()).isNotEqualTo(bridgeDisplay.sha256());
            try (var shatinModel = assets.verify(shatinDisplay); var bridgeModel = assets.verify(bridgeDisplay)) {
                var shatinNodes = JSON.readTree(shatinModel.path().toFile()).required("nodes");
                var bridgeNodes = JSON.readTree(bridgeModel.path().toFile()).required("nodes");
                assertThat(shatinNodes).singleElement().satisfies(node ->
                    assertThat(node.at("/extras/objectId").asText()).isEqualTo("ENT-01"));
                assertThat(bridgeNodes).singleElement().satisfies(node ->
                    assertThat(node.at("/extras/objectId").asText()).isEqualTo("SPAN-01"));
            }
            assertThatThrownBy(() -> assets.requireAsset(siping, "DISPLAY", "1"))
                .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(404));
            assertThatThrownBy(() -> assets.requireAsset(shatin, "BRIDGE-FBX", "1"))
                .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(404));
            assertThatThrownBy(() -> assets.requireAsset(siping, "W15", "1"))
                .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(404));
            assertThatThrownBy(() -> assets.requireAsset(bridge, "ENERGY-OUT", "1"))
                .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(404));
            try (var verified = assets.verify(asset);
                 var stream = verified.asResource(new DataServiceAdapter.Range(0, 17)).getInputStream()) {
                assertThat(new String(stream.readAllBytes(), StandardCharsets.US_ASCII)).isEqualTo("Kaydara FBX Binary");
            }
        }
    }

    @Test
    void readsPublishedDictionaryVersionsWithoutChangingLegacyFieldsOrOtherProjects() {
        try (var database = new StepTwoDatabase()) {
            RegistryService registry = setup(database);
            database.jdbc.update("INSERT INTO project VALUES ('OTHER', '独立项目')");
            String schema = """
                {"dictCode":"demo","version":"1","kind":"general","label":"项目字典",
                 "fields":[{"code":"objectId","name":"标识","dataType":"string"}]}
                """;
            database.jdbc.update("""
                INSERT INTO meta_dict VALUES (?, 'demo', '1', 'general', '项目字典', ?, 'published'),
                (?, 'demo', '2', 'general', '项目字典', '{}', 'draft')
                """, PROJECT, schema, PROJECT);
            assertThat(registry.listPublishedDictionaries(DATA)).singleElement().satisfies(version -> {
                assertThat(version.version()).isEqualTo("1");
                assertThat(version.fields().getFirst().tag().getValue()).isEqualTo("attr");
            });
            assertThat(registry.listPublishedDictionaries(
                new SessionIdentity("OTHER", "reviewer", Set.of("viewer"), Set.of(), true))).isEmpty();
            assertThat(database.jdbc.queryForObject("""
                SELECT schema_json FROM meta_dict WHERE project_id = ? AND dict_code = 'demo' AND version = '1'
                """, String.class, PROJECT)).isEqualTo(schema);
        }
    }

    @Test
    void listsAuthorizedProjectsWithIndependentSpatialReferences() {
        try (var database = new StepTwoDatabase()) {
            new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V6__separate_official_projects.sql"),
                new ClassPathResource("db/migration/V7__account_auth.sql"),
                new ClassPathResource("db/migration/V10__user_creation_and_admin_duty.sql"),
                new ClassPathResource("db/migration/V13__project_setup_publication.sql"))
                .execute(database.manager.getDataSource());
            var request = new MockHttpServletRequest();
            request.setAttribute(SessionIdentity.class.getName(), projectSession(OfficialProjects.BRIDGE));
            var controller = new ProjectController(request, database.jdbc, JSON,
                new ProjectMemberships(database.jdbc, new AuditEventStore(database.jdbc, CLOCK), JSON));
            assertThat(controller.listProjects().getBody().items()).singleElement().satisfies(project -> {
                assertThat(project.projectId()).isEqualTo("PRJ-BRIDGE");
                assertThat(project.spatial().originLon().doubleValue()).isEqualTo(121.5000);
                assertThat(project.spatial().originLat().doubleValue()).isEqualTo(31.2800);
                assertThat(project.spatial().localCrs()).isEqualTo("BRIDGE-ENU");
            });
            request.setAttribute(SessionIdentity.class.getName(), projectSession(OfficialProjects.SHATIN));
            assertThat(controller.listProjects().getBody().items()).singleElement().satisfies(project -> {
                assertThat(project.spatial().originLon().doubleValue()).isEqualTo(114.1917);
                assertThat(project.spatial().originLat().doubleValue()).isEqualTo(22.3819);
                assertThat(project.spatial().cellSizeM().doubleValue()).isEqualTo(5.0);
            });
            request.setAttribute(SessionIdentity.class.getName(), projectSession(OfficialProjects.SIPING));
            assertThat(controller.listProjects().getBody().items()).singleElement().satisfies(project -> {
                assertThat(project.spatial().originLon().doubleValue()).isEqualTo(121.4956);
                assertThat(project.spatial().originLat().doubleValue()).isEqualTo(31.2854);
            });
        }
    }

    private static SessionIdentity projectSession(OfficialProjects project) {
        return new SessionIdentity(project.id(), DATA.principal(), DATA.roles(), Set.of(), true);
    }

    @Test void creatingProjectsRequiresAnExplicitLabelInTheRequestAndDatabase() throws Exception {
        try (var db = new StepTwoDatabase()) {
            new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V6__separate_official_projects.sql"),
                new ClassPathResource("db/migration/V7__account_auth.sql"),
                new ClassPathResource("db/migration/V10__user_creation_and_admin_duty.sql"),
                new ClassPathResource("db/migration/V16__require_project_case_label.sql")).execute(db.manager.getDataSource());
            db.transaction(() -> {
                new ResourceDatabasePopulator(new ClassPathResource("db/migration/V19__consolidate_platform_roles.sql"))
                    .execute(db.manager.getDataSource());
                return true;
            });
            StepTwoDatabase.applyR1Access(db.jdbc);
            var request = new MockHttpServletRequest();
            request.setAttribute(SessionIdentity.class.getName(), new SessionIdentity(PROJECT, "POC-DATA", Set.of("project_admin")));
            var controller = new ProjectController(request, db.jdbc, JSON,
                new ProjectMemberships(db.jdbc, new AuditEventStore(db.jdbc, CLOCK), JSON));
            var body = JSON.readTree("""
                {"projectId":"LABEL-QA","name":"泵站","nameEn":"Pump","originLon":7,"originLat":46,
                 "localCrs":"ENU","verticalDatum":"SITE-Z"}
                """);
            assertThatThrownBy(() -> JSON.treeToValue(body, CreateProjectRequest.class))
                .isInstanceOf(com.fasterxml.jackson.databind.exc.MismatchedInputException.class).hasMessageContaining("caseId");
            for (String label : java.util.Arrays.asList(null, "", "  ", "\t\n", "\u3000", "x".repeat(81))) {
                ((com.fasterxml.jackson.databind.node.ObjectNode) body).put("caseId", label);
                var input = JSON.treeToValue(body, CreateProjectRequest.class);
                assertThatThrownBy(() -> controller.createProject(input)).isInstanceOfSatisfying(PlatformException.class,
                    e -> assertThat(e.fields()).containsExactly("caseId"));
                assertThatThrownBy(() -> db.jdbc.update("INSERT INTO project(project_id,name,case_id) VALUES ('LABEL-QA','泵站',?)", label))
                    .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            }
            assertThatThrownBy(() -> db.jdbc.update("INSERT INTO project(project_id,name) VALUES ('LABEL-QA','泵站')"))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            ((com.fasterxml.jackson.databind.node.ObjectNode) body).put("caseId", "  地热泵站  ");
            var validBody = (com.fasterxml.jackson.databind.node.ObjectNode) body;
            for (String field : List.of("localCrs", "verticalDatum")) {
                var original = validBody.get(field);
                validBody.put(field, "  ");
                assertThatThrownBy(() -> controller.createProject(JSON.treeToValue(body, CreateProjectRequest.class)))
                    .isInstanceOfSatisfying(PlatformException.class, e -> assertThat(e.code()).isEqualTo("INVALID_SPATIAL"));
                validBody.set(field, original);
            }
            var created = controller.createProject(JSON.treeToValue(body, CreateProjectRequest.class));
            var manager = new SessionIdentity("LABEL-QA", "POC-DATA", Set.of("project_admin"));
            var service = new ProjectMemberships(db.jdbc, new AuditEventStore(db.jdbc, CLOCK), JSON);
            assertThat(service.list(manager).members()).extracting(m -> m.accountId()).containsExactly("POC-DATA");
            String official = OfficialProjects.SHATIN.id();
            request.setAttribute(SessionIdentity.class.getName(), new SessionIdentity(official, "POC-INTEGRATOR", Set.of("project_admin")));
            assertThatThrownBy(() -> db.transaction(() -> controller.archiveProject(official)))
                .isInstanceOfSatisfying(PlatformException.class, failure -> {
                    assertThat(failure.status().value()).isEqualTo(403);
                    assertThat(failure.code()).isEqualTo("PROTECTED_PROJECT");
                });
            db.transaction(() -> service.grant(manager, "qian.iot@is3.test"));
            db.transaction(() -> service.grant(manager, "qian.iot@is3.test"));
            assertThat(service.list(manager).members()).hasSize(2);
            db.transaction(() -> service.revoke(manager, "POC-IOT"));
            assertThat(service.list(manager).members()).hasSize(1);
            assertThat(service.list(manager).history()).extracting(e -> e.action())
                .containsExactlyInAnyOrder("grantProjectMember", "grantProjectMember", "revokeProjectMember");
            assertThatThrownBy(() -> service.revoke(manager, "POC-DATA")).isInstanceOf(PlatformException.class);
            assertThatThrownBy(() -> service.list(new SessionIdentity("LABEL-QA", "POC-IOT", Set.of("project_admin"))))
                .isInstanceOf(PlatformException.class);
            assertThat(created.getStatusCode().value()).isEqualTo(201);
            assertThat(created.getBody().caseId()).isEqualTo("地热泵站");
            assertThat(db.jdbc.queryForObject("SELECT case_id FROM project WHERE project_id='LABEL-QA'", String.class)).isEqualTo("地热泵站");
        }
    }

    private static void commit(StepTwoDatabase database, RegistryService registry, List<ObjectRow> rows,
                               OffsetDateTime effectiveAt) {
        var preview = database.transaction(() -> registry.preview(DATA, new PreviewImportRequest(rows, null, null)));
        database.transaction(() -> registry.commit(DATA, preview.previewId(),
            new CommitImportRequest(rows.stream().map(ObjectRow::rowNo).toList(), effectiveAt)));
    }

    private static RegistryService setup(StepTwoDatabase database) {
        database.jdbc.update("INSERT INTO project VALUES (?, '同济')", PROJECT);
        database.jdbc.update("INSERT INTO facility VALUES (?, ?, 'area', '片区')", PROJECT, ROOT);
        return new RegistryService(database.jdbc, JSON, CLOCK, new AuditEventStore(database.jdbc, CLOCK));
    }

    private static List<String> objectIds(RegistryService registry) {
        return registry.listObjects(DATA, null).stream().map(ListedObject::objectId).toList();
    }

    private static ObjectRow facility() {
        return row(2, "FAC-001", ROOT, ObjectRow.KindEnum.FACILITY, "地下通道");
    }

    private static ObjectRow entrance() {
        return row(3, "ENT-01", "FAC-001", ObjectRow.KindEnum.ENTRANCE, "北入口-01");
    }

    private static ObjectRow point() {
        return row(4, "PT-01", "ENT-01", ObjectRow.KindEnum.POINT, "水深点-01");
    }

    private static ObjectRow row(int row, String id, String parent, ObjectRow.KindEnum kind, String name) {
        return new ObjectRow(row, id, parent, kind, name);
    }

    private static HttpServletRequest requestProxy() {
        return (HttpServletRequest) Proxy.newProxyInstance(HttpServletRequest.class.getClassLoader(),
            new Class<?>[]{HttpServletRequest.class}, (proxy, method, args) -> method.invoke(
                ((ServletRequestAttributes) RequestContextHolder.currentRequestAttributes()).getRequest(), args));
    }

    private static final class ExposedInterceptors extends InterceptorRegistry {
        HandlerInterceptor[] handlers() {
            return getInterceptors().stream().map(HandlerInterceptor.class::cast).toArray(HandlerInterceptor[]::new);
        }
    }
}
