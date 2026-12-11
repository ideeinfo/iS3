package com.tongji.is3.poc.analysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.queue.WorkQueueLeaseWorker;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Files;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
class AnalysisTasks {
    static final String QUEUE_KIND = "analysis.compute";
    static final String RESULT_VERSION = "1";
    private static final String TASKS = """
        SELECT t.*, CASE q.state WHEN 'queued' THEN 'queued' WHEN 'leased' THEN 'running'
                WHEN 'held' THEN 'failed' ELSE CASE WHEN t.result_asset_id IS NULL THEN 'failed' ELSE 'succeeded' END END AS status,
               q.available_at, q.attempts,
               (SELECT a.error_code FROM analysis_task_attempt a
                 WHERE a.project_id=t.project_id AND a.queue_job_id=t.queue_job_id AND a.attempt=q.attempts) AS error_code
        FROM analysis_task t JOIN work_queue q ON (q.project_id,q.job_id)=(t.project_id,t.queue_job_id)
        WHERE t.project_id=?
        """;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final DataServiceAdapter files;
    private final AuditEventStore audit;
    private final WorkQueueLeaseWorker queue;
    private final AnalysisWorkerClient worker;
    private final List<Operator> builtins;

    AnalysisTasks(JdbcTemplate jdbc, ObjectMapper mapper, DataServiceAdapter files, AuditEventStore audit,
                  WorkQueueLeaseWorker queue, AnalysisWorkerClient worker) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.files = files;
        this.audit = audit;
        this.queue = queue;
        this.worker = worker;
        try (var input = new ClassPathResource("analysis/operators.json").getInputStream()) {
            builtins = List.copyOf(mapper.readerForListOf(Operator.class).readValue(input));
            builtins.forEach(operator -> AnalysisInputSchema.checkDefinition(operator.inputSchema()));
        } catch (IOException error) {
            throw new IllegalStateException("无法载入内置算子目录", error);
        }
    }

    List<Operator> operators(SessionIdentity identity) {
        var all = new ArrayList<>(builtins);
        all.addAll(jdbc.query("""
            SELECT * FROM analysis_operator WHERE project_id=? ORDER BY operator_id, created_at DESC
            """, this::operator, identity.projectId()));
        return all;
    }

    List<AnalysisWorkerClient.Profile> profiles() {
        return worker.profiles();
    }

    @Transactional
    Operator register(SessionIdentity identity, Registration request) {
        String project = identity.projectId();
        lockActiveProject(project);
        if (request == null || !matches(request.operatorId(), "[A-Z][A-Z0-9_-]{1,79}")
            || request.operatorId().startsWith("IS3-") || !matches(request.version(), "[A-Za-z0-9][A-Za-z0-9._~-]{0,39}")
            || !label(request.title()) || !label(request.titleEn()) || !label(request.profileId())) {
            throw new PlatformException(422, "INVALID_OPERATOR", "算子编号、版本、名称或执行配置有误");
        }
        AnalysisInputSchema.checkDefinition(request.inputSchema());
        var profile = profiles().stream().filter(row -> row.profileId().equals(request.profileId())).findFirst()
            .orElseThrow(() -> new PlatformException(422, "SOLVER_PROFILE_NOT_FOUND", "执行配置未在计算节点登记"));
        try {
            jdbc.update("""
                INSERT INTO analysis_operator (project_id,operator_id,version,title,title_en,profile_id,transport,input_schema,created_by)
                VALUES (?,?,?,?,?,?,?,?::jsonb,?)
                """, project, request.operatorId(), request.version(), request.title().strip(), request.titleEn().strip(),
                profile.profileId(), profile.transport(), request.inputSchema().toString(), identity.principal());
        } catch (DuplicateKeyException existing) {
            throw new PlatformException(409, "OPERATOR_VERSION_EXISTS", "算子版本已经登记");
        }
        audit.append(project, request.operatorId() + "/" + request.version(), identity.principal(),
            "analysis.operator.register", mapper.valueToTree(Map.of("profileId", profile.profileId(), "transport", profile.transport())));
        return new Operator(request.operatorId(), request.version(), request.title().strip(), request.titleEn().strip(),
            profile.transport(), profile.profileId(), null, null, request.inputSchema());
    }

    @Transactional
    Task submit(SessionIdentity identity, Submission body) {
        requireDataScope(identity);
        String project = identity.projectId();
        lockActiveProject(project);
        if (body == null || body.requestId() == null || body.objectId() == null || body.input() == null
            || body.input().assetId() == null || body.input().version() == null) {
            throw new PlatformException(422, "INVALID_ANALYSIS_TASK", "任务需要请求编号、目标对象和输入文件版本");
        }
        identity.requireObject(project, body.objectId());
        var previous = jdbc.query(TASKS + " AND t.created_by=? AND t.request_id=?", this::task,
            project, identity.principal(), body.requestId()).stream().findFirst();
        if (previous.isPresent()) {
            Task task = previous.get();
            if (task.objectId().equals(body.objectId()) && task.operatorId().equals(body.operatorId())
                && task.operatorVersion().equals(body.operatorVersion()) && task.input().equals(body.input())
                && task.parameters().equals(body.parameters())) return task;
            throw new PlatformException(409, "ANALYSIS_REQUEST_CONFLICT", "该请求编号已用于不同的输入");
        }
        requireActiveObject(project, body.objectId());
        Operator definition = operators(identity).stream().filter(item -> item.operatorId().equals(body.operatorId())
            && item.version().equals(body.operatorVersion())).findFirst()
            .orElseThrow(() -> new PlatformException(404, "ANALYSIS_OPERATOR_NOT_FOUND", "未找到指定的算子版本"));
        JsonNode parameters = AnalysisInputSchema.validate(definition.inputSchema(), body.parameters());
        var asset = files.requireAsset(identity, body.input().assetId(), body.input().version());
        if (asset.bytes() < 1 || asset.bytes() > AnalysisWorkerClient.MAX_INPUT_BYTES) {
            throw new PlatformException(422, "ANALYSIS_INPUT_SIZE", "输入文件大小须在 1 字节至 2 MiB");
        }
        if (!worker.configured()) throw new PlatformException(503, "ANALYSIS_WORKER_UNAVAILABLE", "计算节点暂不可用");
        UUID id = UUID.randomUUID();
        String job = enqueue(project, id);
        jdbc.update("""
            INSERT INTO analysis_task (project_id,task_id,queue_job_id,object_id,operator_id,operator_version,profile_id,
                input_asset_id,input_version,input_sha256,parameters,created_by,request_id)
            VALUES (?,?,?,?,?,?,?,?,?,?,?::jsonb,?,?)
            """, project, id, job, body.objectId(), definition.operatorId(), definition.version(), definition.profileId(),
            asset.id(), asset.version(), asset.sha256(), parameters.toString(), identity.principal(), body.requestId());
        audit.append(project, id.toString(), identity.principal(), "analysis.task.submit",
            mapper.valueToTree(Map.of("operatorId", definition.operatorId(), "inputSha256", asset.sha256())));
        return get(identity, id);
    }

    List<Task> list(SessionIdentity identity) {
        requireDataScope(identity);
        return jdbc.query(TASKS + " ORDER BY t.created_at DESC,t.task_id LIMIT 100", this::task, identity.projectId());
    }

    Task get(SessionIdentity identity, UUID id) {
        requireDataScope(identity);
        return find(identity.projectId(), id);
    }

    Task find(String project, UUID id) {
        return jdbc.query(TASKS + " AND t.task_id=?", this::task, project, id).stream().findFirst()
            .orElseThrow(() -> new PlatformException(404, "ANALYSIS_TASK_NOT_FOUND", "计算任务不存在"));
    }

    @Transactional
    Task retry(SessionIdentity identity, UUID id) {
        requireDataScope(identity);
        String project = identity.projectId();
        lockActiveProject(project);
        Task current = get(identity, id);
        requireActiveObject(project, current.objectId());
        if (current.status().equals("queued") || current.status().equals("running")) return current;
        if (!current.status().equals("failed")) {
            throw new PlatformException(409, "ANALYSIS_TASK_ALREADY_SUCCEEDED", "该任务已有成果");
        }
        String job = enqueue(project, id);
        jdbc.update("UPDATE analysis_task SET queue_job_id=?,finished_at=NULL WHERE project_id=? AND task_id=?", job, project, id);
        audit.append(project, id.toString(), identity.principal(), "analysis.task.retry", mapper.createObjectNode());
        return get(identity, id);
    }

    List<Attempt> attempts(SessionIdentity identity, UUID id) {
        get(identity, id);
        return jdbc.query("""
            SELECT attempt,started_at,finished_at,outcome,error_code FROM analysis_task_attempt
            WHERE project_id=? AND task_id=? ORDER BY started_at DESC,attempt DESC LIMIT 100
            """, (row, index) -> new Attempt(row.getInt(1), row.getObject(2, OffsetDateTime.class),
                row.getObject(3, OffsetDateTime.class), row.getString(4), row.getString(5)), identity.projectId(), id);
    }

    JsonNode result(SessionIdentity identity, UUID id) {
        Task task = get(identity, id);
        if (task.result() == null) throw new PlatformException(409, "ANALYSIS_RESULT_NOT_READY", "计算成果尚未入库");
        var asset = files.requireAsset(identity, task.result().assetId(), task.result().version());
        try (var verified = files.verify(asset); var stream = Files.newInputStream(verified.path())) {
            return mapper.readTree(stream);
        } catch (IOException failed) {
            throw new PlatformException(503, "ANALYSIS_RESULT_UNAVAILABLE", "计算成果暂不可读");
        }
    }

    QueueStatus queueStatus(SessionIdentity identity) {
        requireDataScope(identity);
        var counts = jdbc.query("""
            SELECT q.state,t.result_asset_id IS NOT NULL,COUNT(*)
            FROM analysis_task t JOIN work_queue q ON (q.project_id,q.job_id)=(t.project_id,t.queue_job_id)
            WHERE t.project_id=? GROUP BY q.state,t.result_asset_id IS NOT NULL
            """, (row, index) -> new QueueCount(taskStatus(row.getString(1), row.getBoolean(2)), row.getLong(3)), identity.projectId());
        return new QueueStatus(worker.status(), counts);
    }

    private String enqueue(String project, UUID id) {
        String job = "ANALYSIS-" + UUID.randomUUID();
        queue.enqueue(project, job, QUEUE_KIND, id.toString(), "{}");
        return job;
    }

    private static String taskStatus(String state, boolean result) {
        return switch (state) {
            case "queued" -> "queued";
            case "leased" -> "running";
            case "done" -> result ? "succeeded" : "failed";
            default -> "failed";
        };
    }

    private static void requireDataScope(SessionIdentity identity) {
        if (!identity.allObjects()) throw new PlatformException(403, "FORBIDDEN_SCOPE", "计算数据文件需要工程级授权");
    }

    private void lockActiveProject(String project) {
        var state = jdbc.query("SELECT status FROM project WHERE project_id=? FOR NO KEY UPDATE",
            (row, index) -> row.getString(1), project).stream().findFirst().orElse("missing");
        if (!state.equals("active")) throw new PlatformException(409, "PROJECT_INACTIVE", "归档工程不能修改计算任务");
    }

    private void requireActiveObject(String project, String id) {
        if (!Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM facility WHERE project_id=? AND object_id=? AND archived_at IS NULL)
            """, Boolean.class, project, id))) throw new PlatformException(404, "ANALYSIS_TARGET_NOT_FOUND", "目标对象不存在或已归档");
    }

    private Task task(ResultSet row, int index) throws SQLException {
        String resultId = row.getString("result_asset_id");
        return new Task(row.getObject("task_id", UUID.class), row.getString("project_id"), row.getString("queue_job_id"),
            row.getString("object_id"), row.getString("operator_id"), row.getString("operator_version"), row.getString("profile_id"),
            new AssetRef(row.getString("input_asset_id"), row.getString("input_version")), row.getString("input_sha256"),
            json(row.getString("parameters")), resultId == null ? null : new AssetRef(resultId, row.getString("result_version")),
            row.getString("status"), row.getString("error_code"), row.getInt("attempts"), row.getString("created_by"),
            row.getObject("created_at", OffsetDateTime.class), row.getObject("available_at", OffsetDateTime.class),
            row.getObject("finished_at", OffsetDateTime.class));
    }

    private Operator operator(ResultSet row, int index) throws SQLException {
        return new Operator(row.getString("operator_id"), row.getString("version"), row.getString("title"), row.getString("title_en"),
            row.getString("transport"), row.getString("profile_id"), null, null, json(row.getString("input_schema")));
    }

    private JsonNode json(String text) {
        try {
            return mapper.readTree(text);
        } catch (IOException error) {
            throw new IllegalStateException("分析任务或算子数据格式无效", error);
        }
    }

    private static boolean label(String value) {
        return value != null && !value.isBlank() && value.length() <= 160 && value.chars().noneMatch(Character::isISOControl);
    }

    private static boolean matches(String value, String expression) {
        return value != null && value.matches(expression);
    }

    record Operator(String operatorId, String version, String title, String titleEn, String transport, String profileId,
                    String description, String descriptionEn, JsonNode inputSchema) {}
    record Registration(String operatorId, String version, String title, String titleEn, String profileId, JsonNode inputSchema) {}
    record Submission(UUID requestId, String objectId, String operatorId, String operatorVersion, AssetRef input, JsonNode parameters) {}
    record AssetRef(String assetId, String version) {}
    record Task(UUID taskId, String projectId, @com.fasterxml.jackson.annotation.JsonIgnore String queueJobId,
                String objectId, String operatorId, String operatorVersion, String profileId, AssetRef input, String inputSha256,
                JsonNode parameters, AssetRef result, String status, String errorCode, int attempts, String createdBy,
                OffsetDateTime createdAt, OffsetDateTime availableAt, OffsetDateTime finishedAt) {}
    record Attempt(int attempt, OffsetDateTime startedAt, OffsetDateTime finishedAt, String outcome, String errorCode) {}
    record QueueCount(String state, long count) {}
    record QueueStatus(JsonNode worker, List<QueueCount> counts) {}
}
