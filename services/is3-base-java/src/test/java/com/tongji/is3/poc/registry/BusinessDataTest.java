package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.MetaDictionary;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;

class BusinessDataTest {
    private static final String PROJECT = "PRJ-R2-DATA";
    private static final String OBJECT = "WORKSHOP-1";
    private final JsonMapper json = JsonMapper.builder().findAndAddModules().build();
    private final Clock clock = Clock.systemUTC();
    private final SessionIdentity admin = new SessionIdentity(PROJECT, "engineer", Set.of("project_admin"), Set.of(), true);

    @Test
    void pinsDictionaryVersionsAndKeepsLegacyMetadataWhenWritingDynamicAttributes() throws Exception {
        try (var db = new StepTwoDatabase()) {
            var fixture = fixture(db);
            JsonNode input = json.readTree("""
                {"objectId":"WORKSHOP-1","kind":"facility","name":"厂房",
                 "metadataJson":{"legacy":"保留"},"attributes":
                 {"dictCode":"SURVEY","dictVersion":"1","values":{"code":"A-1","value":2.1,"checked":false}}}
                """);
            db.transaction(() -> fixture.objects().create(admin, input));
            var attributes = fixture.objects().attributes(admin, OBJECT).orElseThrow();
            assertThat(attributes.dictVersion()).isEqualTo("1");
            assertThat(attributes.values().get("checked").booleanValue()).isFalse();

            JsonNode update = json.readTree("""
                {"name":"修改名称","attributes":{"dictCode":"SURVEY","dictVersion":"1","values":{"value":"bad"}}}
                """);
            assertThatThrownBy(() -> db.transaction(() -> fixture.objects().update(admin, OBJECT, update)))
                .isInstanceOfSatisfying(PlatformException.class, ex -> {
                    assertThat(ex.code()).isEqualTo("DATA_SCHEMA_MISMATCH");
                    assertThat(ex.fields()).contains("code", "value");
                });
            assertThat(db.jdbc.queryForObject("SELECT label FROM facility WHERE project_id=? AND object_id=?", String.class,
                PROJECT, OBJECT)).isEqualTo("厂房");
            db.transaction(() -> fixture.objects().update(admin, OBJECT, json.createObjectNode().put("name", "新名称")));
            assertThat(fixture.objects().attributes(admin, OBJECT)).contains(attributes);
            assertThat(db.jdbc.queryForObject("SELECT metadata_json->>'legacy' FROM facility WHERE project_id=? AND object_id=?",
                String.class, PROJECT, OBJECT)).isEqualTo("保留");
        }
    }

    @Test
    void importsCsvAndExcelAtomicallyAndChecksObjectScopeRevisionAndReferences() throws Exception {
        try (var db = new StepTwoDatabase()) {
            var fixture = fixture(db);
            var data = fixture.data();
            db.transaction(() -> fixture.objects().create(admin,
                json.createObjectNode().put("objectId", OBJECT).put("kind", "facility").put("name", "厂房")));
            db.transaction(() -> data.createDataset(admin, new BusinessDataService.Dataset("checks", "巡检", "Checks", "SURVEY", "1")));
            var row = db.transaction(() -> data.createRow(admin, "checks",
                new BusinessDataService.Change(OBJECT, null, json.createObjectNode().put("code", "A-01").put("value", 1.2))));
            var updated = db.transaction(() -> data.updateRow(admin, "checks", row.rowId(), new BusinessDataService.Change(
                OBJECT, row.revision(), json.createObjectNode().put("code", "A-01").put("value", -1.5))));
            assertThat(updated.revision()).isEqualTo(2);
            assertThatThrownBy(() -> db.transaction(() -> data.updateRow(admin, "checks", row.rowId(),
                new BusinessDataService.Change(OBJECT, row.revision(), row.values()))))
                .isInstanceOfSatisfying(PlatformException.class, e -> assertThat(e.code()).isEqualTo("VERSION_CONFLICT"));
            var scoped = new SessionIdentity(PROJECT, "viewer", Set.of("viewer"), Set.of("OTHER"), false);
            assertThatThrownBy(() -> data.page(scoped, "checks", OBJECT, "", 0, 10))
                .isInstanceOfSatisfying(PlatformException.class, e -> assertThat(e.status().value()).isEqualTo(403));

            byte[] invalid = "code,value,checked\r\nA-02,bad,true\r\n".getBytes(StandardCharsets.UTF_8);
            var bad = data.importData(admin, "checks", OBJECT, "csv", true, null, invalid);
            assertThat(bad.issues()).singleElement().satisfies(issue -> assertThat(issue.fields()).containsExactly("value"));
            assertThatThrownBy(() -> db.transaction(() -> data.importData(admin, "checks", OBJECT,
                "csv", false, bad.sha256(), invalid))).isInstanceOf(PlatformException.class);
            assertThat(data.page(admin, "checks", OBJECT, null, 0, 10).total()).isEqualTo(1);
            byte[] csv = "code,value,checked\r\n\"=巡检,复核\",2.5,true\r\n".getBytes(StandardCharsets.UTF_8);
            var preview = data.importData(admin, "checks", OBJECT, "csv", true, null, csv);
            assertThat(preview.issues()).isEmpty();
            for (int attempt = 0; attempt < 2; attempt++) {
                assertThat(db.transaction(() -> data.importData(admin, "checks", OBJECT, "csv", false,
                    preview.sha256(), csv)).importedRows()).isEqualTo(1);
            }

            byte[] xlsx;
            try (var book = new XSSFWorkbook(); var buffer = new ByteArrayOutputStream()) {
                var sheet = book.createSheet();
                var header = sheet.createRow(0);
                header.createCell(0).setCellValue("code");
                header.createCell(1).setCellValue("value");
                header.createCell(2).setCellValue("checked");
                var item = sheet.createRow(1);
                item.createCell(0).setCellValue("B-01");
                item.createCell(1).setCellValue(3.2);
                item.createCell(2).setCellValue(true);
                book.write(buffer);
                xlsx = buffer.toByteArray();
            }
            var sheetPreview = data.importData(admin, "checks", OBJECT, "xlsx", true, null, xlsx);
            assertThat(sheetPreview.issues()).isEmpty();
            db.transaction(() -> data.importData(admin, "checks", OBJECT, "xlsx", false, sheetPreview.sha256(), xlsx));
            var page = data.page(admin, "checks", OBJECT, null, 0, 2);
            assertThat(page.total()).isEqualTo(3);
            assertThat(page.items()).hasSize(2);
            assertThat(data.page(admin, "checks", OBJECT, "B-01", 0, 2).total()).isEqualTo(1);
            assertThat(new String(data.exportCsv(admin, "checks", OBJECT, null), StandardCharsets.UTF_8))
                .contains("\"'=巡检,复核\"", "\"-1.5\"");
            assertThatThrownBy(() -> db.transaction(() -> {
                fixture.objects().archive(admin, OBJECT, true);
                return null;
            })).isInstanceOfSatisfying(PlatformException.class, e -> {
                assertThat(e.code()).isEqualTo("REFERENCED_OBJECT");
                assertThat(e.details().get("references").toString()).contains("businessData");
            });
            db.transaction(() -> {
                data.deleteRow(admin, "checks", row.rowId(), OBJECT, updated.revision());
                return true;
            });
            assertThat(data.page(admin, "checks", OBJECT, "A-01", 0, 2).total()).isZero();
        }
    }

    private Fixture fixture(StepTwoDatabase db) throws Exception {
        db.jdbc.update("INSERT INTO project(project_id,name) VALUES (?,?)", PROJECT, "材料试验");
        var audit = new AuditEventStore(db.jdbc, clock);
        var registry = new RegistryService(db.jdbc, json, clock, audit);
        var metadata = json.readValue("""
            {"dictCode":"SURVEY","version":"1","kind":"general","label":"巡检","fields":[
             {"code":"code","name":"编号","nameEn":"Code","dataType":"string","tag":"attr","required":true},
             {"code":"value","name":"数值","dataType":"double","tag":"attr","required":true},
             {"code":"checked","name":"复核","dataType":"boolean","tag":"attr"}]}
            """, MetaDictionary.class);
        db.transaction(() -> registry.publishDictionary(admin, metadata));
        return new Fixture(new ObjectLifecycle(db.jdbc, registry, json, clock, audit),
            new BusinessDataService(db.jdbc, registry, json, audit));
    }

    private record Fixture(ObjectLifecycle objects, BusinessDataService data) {}
}
