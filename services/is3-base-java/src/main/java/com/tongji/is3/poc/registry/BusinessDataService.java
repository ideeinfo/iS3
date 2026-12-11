package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.MetaDictionary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
class BusinessDataService {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._~-]{0,63}");
    private static final int EXPORT_LIMIT = 10_000;
    private static final String ROW_FILTER = """
        FROM business_data_row r WHERE r.project_id=? AND r.dataset_id=? AND r.object_id=? AND r.deleted_at IS NULL
        AND (?='' OR EXISTS (
            SELECT 1 FROM jsonb_each_text(r.values_json) f WHERE strpos(lower(f.value),lower(?)) > 0
        ))
        """;
    private static final String ROW_FIELDS = "SELECT row_id,object_id,revision,values_json::text,updated_at ";

    private final JdbcTemplate jdbc;
    private final RegistryService registry;
    private final ObjectMapper json;
    private final AuditEventStore audit;
    private final BusinessDataFiles files;

    BusinessDataService(JdbcTemplate jdbc, RegistryService registry, ObjectMapper json, AuditEventStore audit) {
        this.jdbc = jdbc;
        this.registry = registry;
        this.json = json;
        this.audit = audit;
        this.files = new BusinessDataFiles(json);
    }

    @Transactional(readOnly = true)
    public List<Dataset> list(SessionIdentity identity) {
        requireProject(identity);
        return jdbc.query("""
            SELECT dataset_id,label,label_en,dict_code,dict_version FROM business_dataset
            WHERE project_id=? ORDER BY label, dataset_id
            """, (row, index) -> new Dataset(row.getString(1), row.getString(2), row.getString(3),
            row.getString(4), row.getString(5)), identity.projectId());
    }

    @Transactional
    public Dataset createDataset(SessionIdentity identity, Dataset input) {
        requireProject(identity);
        if (input == null || input.datasetId() == null || !ID.matcher(input.datasetId()).matches()) throw invalid("datasetId");
        String project = identity.projectId();
        String name = required(input.label(), "label");
        String nameEn = input.labelEn() == null || input.labelEn().isBlank() ? null : required(input.labelEn(), "labelEn");
        String code = required(input.dictCode(), "dictCode");
        String version = required(input.dictVersion(), "dictVersion");
        registry.lockProject(project);
        registry.requirePublishedDictionary(project, code, version);
        int added = jdbc.update("""
            INSERT INTO business_dataset(project_id,dataset_id,label,label_en,dict_code,dict_version,created_by)
            VALUES (?,?,?,?,?,?,?) ON CONFLICT DO NOTHING
            """, project, input.datasetId(), name, nameEn, code, version, identity.principal());
        if (added == 0) throw new PlatformException(409, "DATASET_ALREADY_EXISTS", "当前工程已存在同编号数据集");
        audit.append(project, input.datasetId(), identity.principal(), "createBusinessDataset", json.createObjectNode());
        return new Dataset(input.datasetId(), name, nameEn, code, version);
    }

    @Transactional(readOnly = true)
    public Page page(SessionIdentity identity, String datasetId, String objectId, String text, int offset, int limit) {
        if (offset < 0 || limit < 1 || limit > 200) throw invalid("limit");
        Dataset dataset = requireDataset(identity, datasetId, objectId, false);
        String query = search(text);
        String project = identity.projectId();
        long total = Objects.requireNonNull(jdbc.queryForObject("SELECT count(*) " + ROW_FILTER, Long.class,
            project, datasetId, objectId, query, query));
        var items = jdbc.query(ROW_FIELDS + ROW_FILTER + "ORDER BY r.created_at DESC,r.row_id LIMIT ? OFFSET ?",
            (row, index) -> readRow(row), project, datasetId, objectId, query, query, limit, offset);
        var dictionary = registry.requirePublishedDictionary(project, dataset.dictCode(), dataset.dictVersion());
        return new Page(dataset, dictionary, items, total);
    }

    @Transactional
    public DataRow createRow(SessionIdentity identity, String datasetId, Change input) {
        if (input == null) throw invalid("values");
        String project = identity.projectId();
        registry.lockProject(project);
        var dataset = requireDataset(identity, datasetId, input.objectId(), true);
        DictionaryValues.requireValid(registry.requirePublishedDictionary(project, dataset.dictCode(), dataset.dictVersion()), input.values());
        var id = UUID.randomUUID();
        jdbc.update("""
            INSERT INTO business_data_row(project_id,dataset_id,row_id,object_id,values_json)
            VALUES (?,?,?,?,?::jsonb)
            """, project, datasetId, id, input.objectId(), input.values().toString());
        record(identity, datasetId, id, "createBusinessDataRow");
        return requireRow(project, datasetId, input.objectId(), id);
    }

    @Transactional
    public DataRow updateRow(SessionIdentity identity, String datasetId, UUID rowId, Change input) {
        if (input == null || input.expectedRevision() == null || input.expectedRevision() < 1) throw invalid("expectedRevision");
        String project = identity.projectId();
        registry.lockProject(project);
        var dataset = requireDataset(identity, datasetId, input.objectId(), true);
        checkRevision(requireRow(project, datasetId, input.objectId(), rowId), input.expectedRevision());
        DictionaryValues.requireValid(registry.requirePublishedDictionary(project, dataset.dictCode(), dataset.dictVersion()), input.values());
        jdbc.update("""
            UPDATE business_data_row SET values_json=?::jsonb,revision=revision+1,updated_at=now()
            WHERE project_id=? AND dataset_id=? AND row_id=?
            """, input.values().toString(), project, datasetId, rowId);
        record(identity, datasetId, rowId, "updateBusinessDataRow");
        return requireRow(project, datasetId, input.objectId(), rowId);
    }

    @Transactional
    public void deleteRow(SessionIdentity identity, String datasetId, UUID rowId, String objectId, long expectedRevision) {
        String project = identity.projectId();
        registry.lockProject(project);
        requireDataset(identity, datasetId, objectId, true);
        checkRevision(requireRow(project, datasetId, objectId, rowId), expectedRevision);
        jdbc.update("""
            UPDATE business_data_row SET deleted_at=now(),updated_at=now(),revision=revision+1
            WHERE project_id=? AND dataset_id=? AND row_id=?
            """, project, datasetId, rowId);
        record(identity, datasetId, rowId, "deleteBusinessDataRow");
    }

    @Transactional
    public ImportResult importData(SessionIdentity identity, String datasetId, String objectId, String format,
                                   boolean dryRun, String expectedSha256, byte[] source) {
        String project = identity.projectId();
        if (!dryRun) registry.lockProject(project);
        var dataset = requireDataset(identity, datasetId, objectId, true);
        var dictionary = registry.requirePublishedDictionary(project, dataset.dictCode(), dataset.dictVersion());
        var checked = files.inspect(dictionary, format, source);
        if (dryRun) return new ImportResult(checked.sha256(), checked.values().size(), checked.issues(), 0);
        if (!checked.sha256().equals(expectedSha256))
            throw new PlatformException(409, "IMPORT_CONTENT_CHANGED", "文件已变化，请重新预检");
        if (!checked.issues().isEmpty())
            throw new PlatformException(422, "DATA_SCHEMA_MISMATCH", "文件含未通过校验的记录", List.of(), Map.of("issues", checked.issues()));
        int count = checked.values().size();
        int added = jdbc.update("""
            INSERT INTO business_dataset_import(project_id,dataset_id,object_id,input_sha256,accepted_rows)
            VALUES (?,?,?,?,?) ON CONFLICT DO NOTHING
            """, project, datasetId, objectId, checked.sha256(), count);
        if (added == 1) {
            var values = new ArrayList<Object[]>(count);
            for (JsonNode row : checked.values()) values.add(new Object[] {project, datasetId, UUID.randomUUID(), objectId, row.toString()});
            jdbc.batchUpdate("""
                INSERT INTO business_data_row(project_id,dataset_id,row_id,object_id,values_json)
                VALUES (?,?,?,?,?::jsonb)
                """, values);
            audit.append(project, datasetId, identity.principal(), "importBusinessData",
                json.createObjectNode().put("objectId", objectId).put("rowCount", count));
        }
        return new ImportResult(checked.sha256(), count, List.of(), count);
    }

    @Transactional(readOnly = true)
    public byte[] exportCsv(SessionIdentity identity, String datasetId, String objectId, String text) {
        var dataset = requireDataset(identity, datasetId, objectId, false);
        String query = search(text);
        String project = identity.projectId();
        var entries = jdbc.query(ROW_FIELDS + ROW_FILTER + "ORDER BY r.created_at DESC,r.row_id LIMIT ?",
            (row, index) -> readRow(row).values(), project, datasetId, objectId, query, query, EXPORT_LIMIT + 1);
        if (entries.size() > EXPORT_LIMIT)
            throw new PlatformException(422, "EXPORT_LIMIT", "筛选结果超过一万条，请缩小导出范围");
        return files.csv(registry.requirePublishedDictionary(project, dataset.dictCode(), dataset.dictVersion()), entries);
    }

    private Dataset requireDataset(SessionIdentity identity, String datasetId, String objectId, boolean writable) {
        if (objectId == null || objectId.isBlank() || objectId.length() > 128) throw invalid("objectId");
        String project = identity.projectId();
        identity.requireObject(project, objectId);
        boolean available = Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM facility WHERE project_id=? AND object_id=? AND (?=false OR archived_at IS NULL))
            """, Boolean.class, project, objectId, writable));
        if (!available) throw new PlatformException(404, "OBJECT_NOT_FOUND", "当前工程对象不可用");
        return jdbc.query("""
            SELECT dataset_id,label,label_en,dict_code,dict_version FROM business_dataset WHERE project_id=? AND dataset_id=?
            """, (row, index) -> new Dataset(row.getString(1), row.getString(2), row.getString(3),
            row.getString(4), row.getString(5)), project, datasetId).stream().findFirst()
            .orElseThrow(() -> new PlatformException(404, "DATASET_NOT_FOUND", "当前工程不存在此数据集"));
    }

    private DataRow requireRow(String project, String datasetId, String objectId, UUID id) {
        return jdbc.query(ROW_FIELDS + """
            FROM business_data_row WHERE project_id=? AND dataset_id=? AND object_id=? AND row_id=? AND deleted_at IS NULL
            """, (row, index) -> readRow(row), project, datasetId, objectId, id).stream().findFirst()
            .orElseThrow(() -> new PlatformException(404, "DATA_ROW_NOT_FOUND", "当前对象不存在此业务记录"));
    }

    private DataRow readRow(java.sql.ResultSet row) throws java.sql.SQLException {
        try {
            return new DataRow(row.getObject(1, UUID.class), row.getString(2), row.getLong(3), json.readTree(row.getString(4)),
                row.getObject(5, OffsetDateTime.class));
        } catch (JsonProcessingException malformed) {
            throw new IllegalStateException("已登记的业务记录无法读取", malformed);
        }
    }

    private static void checkRevision(DataRow current, long expected) {
        if (current.revision() != expected)
            throw new PlatformException(409, "VERSION_CONFLICT", "业务记录已变更，请刷新后重试");
    }

    private void record(SessionIdentity identity, String datasetId, UUID rowId, String action) {
        audit.append(identity.projectId(), datasetId, identity.principal(), action, json.createObjectNode().put("rowId", rowId.toString()));
    }

    private static void requireProject(SessionIdentity identity) {
        if (!identity.allObjects()) throw new PlatformException(403, "FORBIDDEN_SCOPE", "数据集管理需要工程级授权");
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank() || value.strip().length() > 160) throw invalid(field);
        return value.strip();
    }

    private static String search(String value) {
        if (value == null) return "";
        if (value.length() > 160) throw invalid("q");
        return value.strip();
    }

    private static PlatformException invalid(String field) {
        return new PlatformException(400, "INVALID_BUSINESS_DATA", "请检查业务数据参数", List.of(field));
    }

    record Dataset(String datasetId, String label, String labelEn, String dictCode, String dictVersion) {}
    record DataRow(UUID rowId, String objectId, long revision, JsonNode values, OffsetDateTime updatedAt) {}
    record Page(Dataset dataset, MetaDictionary dictionary, List<DataRow> items, long total) {}
    record Change(String objectId, Long expectedRevision, JsonNode values) {}
    record ImportResult(String sha256, int validRows, List<BusinessDataFiles.RowIssue> issues, int importedRows) {}
}
