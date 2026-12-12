package com.tongji.is3.poc.analysis;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.IdempotencyAspect;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.AssetRef;
import com.tongji.is3.poc.generated.model.Event;
import com.tongji.is3.poc.generated.model.FileMeta;
import com.tongji.is3.poc.generated.model.Manifest;
import com.tongji.is3.poc.generated.model.ReplayRun200Response;
import com.tongji.is3.poc.generated.model.ReplayRun200ResponseTimelineInner;
import com.tongji.is3.poc.generated.model.RunRequest;
import com.tongji.is3.poc.generated.model.RunDirectoryPage;
import com.tongji.is3.poc.generated.model.RunDirectoryEntry;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import com.tongji.is3.poc.generated.model.RunState;
import com.tongji.is3.poc.generated.model.Service;
import com.tongji.is3.poc.queue.WorkQueueLeaseWorker;
import com.tongji.is3.poc.registry.ProjectSetupRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

@Component
public class RunOrchestrator {
    private static final Logger LOG = LoggerFactory.getLogger(RunOrchestrator.class);
    private static final String SUBMISSION = "analysis.submit";
    private static final String RUN_COLUMNS = "project_id,run_id,object_id,task_id,compute,ingest,display_state,revision,"
        + "snapshot_json,offered_manifests_json";

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final WorkQueueLeaseWorker queue;
    private final AuditEventStore audit;
    private final AnalysisResultStore results;
    private final ProfessionalAdapter professional;
    private final ProjectSetupRegistry setups;
    private final SpatialAnalysis spatial;
    private final FloodGridAnalysis flood;
    private final String site;

    public RunOrchestrator(JdbcTemplate jdbc, ObjectMapper json, WorkQueueLeaseWorker queue, AuditEventStore audit,
                           AnalysisResultStore results, ProfessionalAdapter professional, ProjectSetupRegistry setups,
                           @Value("${is3.site:fixed}") String site, SpatialAnalysis spatial, FloodGridAnalysis flood) {
        this.jdbc = jdbc;
        this.json = json;
        this.queue = queue;
        this.audit = audit;
        this.results = results;
        this.professional = professional;
        this.site = site;
        this.setups = setups;
        this.spatial = spatial;
        this.flood = flood;
    }

    public List<Service> listServices(String project) {
        return AnalysisCatalog.resolve(setups.effectiveDocument(project));
    }

    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public RunDirectoryPage listRuns(SessionIdentity identity, String after, int limit, String search) {
        return listRuns(identity,after,limit,search,null);
    }

    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public RunDirectoryPage listRuns(SessionIdentity identity, String after, int limit, String search, String runId) {
        if (limit < 1 || limit > 100 || (search != null && search.length() > 200)) {
            throw new PlatformException(422, "INVALID_REQUEST", "每页可读 1 至 100 条，检索词最多 200 个字符");
        }
        if (!identity.allObjects() && identity.objectIds().isEmpty()) return new RunDirectoryPage(List.of(), null);
        var args = new MapSqlParameterSource("project", identity.projectId()).addValue("after", after == null ? "" : after)
            .addValue("search", search == null ? "" : search.strip()).addValue("size", limit + 1)
            .addValue("exact",runId == null ? "" : runId);
        String scope = "";
        if (!identity.allObjects()) {
            args.addValue("objects", identity.objectIds());
            scope = " AND r.object_id IN (:objects) AND e.object_id IN (:objects)";
        }
        var entries = new NamedParameterJdbcTemplate(jdbc).query("""
            SELECT r.*, e.object_id AS event_object,e.source,e.source_time,e.summary,parent.object_id AS parent_object,
                   ARRAY(SELECT result_id FROM result_record x WHERE x.project_id=r.project_id
                         AND x.run_id=r.run_id ORDER BY result_id) AS collected
            FROM business_run r JOIN event_record e ON (e.project_id,e.event_id)=(r.project_id,r.event_id)
            LEFT JOIN business_run parent ON (parent.project_id,parent.run_id)=(r.project_id,r.parent_run_id)
            WHERE r.project_id=:project AND r.run_id>:after
            AND (:exact='' OR r.run_id=:exact)
            AND (strpos(lower(r.run_id),lower(:search))>0 OR strpos(lower(e.summary),lower(:search))>0)
            """ + scope + " ORDER BY r.run_id LIMIT :size", args, (row, index) -> {
                RunRow run = readRun(row, index);
                RunRequest request = run.snapshot().run();
                if (request.parentRunId() != null && !identity.allObjects() && !identity.objectIds().contains(row.getString("parent_object"))) {
                    request = new RunRequest(request.runId(), request.eventId(), request.serviceId(), request.serviceVersion(),
                        request.objectId(), request.scenarioStart(), request.snapshotId(), request.inputs(), null, null, null);
                }
                var event = new Event(request.eventId(), row.getString("event_object"),
                    Event.SourceEnum.fromValue(row.getString("source")), OffsetDateTime.parse(row.getString("source_time")),
                    row.getString("summary"));
                var state = state(run, Arrays.asList((String[]) row.getArray("collected").getArray()));
                List<String> offers = run.offeredManifests() == null ? List.of()
                    : Arrays.stream(decode(run.offeredManifests(), Manifest[].class)).map(Manifest::resultId).toList();
                return new RunDirectoryEntry(event, request, state, run.snapshot().inputFiles(), offers);
            });
        boolean more = entries.size() > limit;
        return new RunDirectoryPage(more ? entries.subList(0, limit) : entries,
            more ? entries.get(limit - 1).request().runId() : null);
    }

    public Event createEvent(SessionIdentity identity, Event event) {
        identity.requireObject(identity.projectId(), event.objectId());
        requireFacility(identity.projectId(), event.objectId());
        try {
            jdbc.update("""
                INSERT INTO event_record (project_id,event_id,object_id,source_time,summary,source)
                VALUES (?,?,?,?,?,?)
                """, identity.projectId(), event.eventId(), event.objectId(), time(event.sourceTime()),
                event.summary(), event.source().getValue());
        } catch (DuplicateKeyException duplicate) {
            throw conflict("该事件编号已存在");
        }
        return event;
    }

    public RunState createRun(SessionIdentity identity, String requestKey, RunRequest run) {
        String project = identity.projectId();
        identity.requireObject(project, run.objectId());
        requireFacility(project, run.objectId());
        String eventObject = requireEvent(identity, run.eventId());
        requireRelation(identity, run);

        var revision = setups.effectiveRevision(project);
        Service service = AnalysisCatalog.require(AnalysisCatalog.resolve(revision.document()), run.serviceId(), run.serviceVersion());
        List<FileMeta> available = results.registeredInputs(project, run.inputs());
        var spatialInputs = SpatialAnalysis.SERVICE.equals(run.serviceId())
            ? spatial.prepare(identity, revision.document(), revision.version(), run) : null;
        if (spatialInputs != null && (!eventObject.equals(run.objectId()) || run.parentRunId() != null))
            throw new PlatformException(422, "INVALID_SPATIAL_INPUT", "区域计算必须以同一区域为事件和独立运行对象");
        var floodPlan = FloodGridAnalysis.SERVICE.equals(run.serviceId()) ? flood.admit(identity, revision.document(), run) : null;
        if (floodPlan != null && !eventObject.equals(run.objectId()))
            throw new PlatformException(422, "INVALID_FLOOD_GRID", "栅格分析必须以同一区域为事件和运行对象");
        var context = spatialInputs != null || floodPlan != null || AnalysisCatalog.REPLAY.equals(run.serviceId())
            ? null : admission(project, run, revision);
        List<String> required = spatialInputs == null ? service.requiredInputs() : List.of();
        if (context != null && !context.inputRoles().isEmpty()) {
            required = required.stream().map(role -> context.inputRoles().stream()
                .filter(asset -> role.equals(asset.role())).map(ProfessionalAdapter.AssetRole::assetId)
                .findFirst().orElse(role)).toList();
        }
        List<String> missing = results.missingInputs(required, run.inputs(), available);
        String professionalKey = IdempotencyAspect.canonicalBodySha256(encode(List.of(project, identity.principal(), requestKey))
            .getBytes(StandardCharsets.UTF_8));
        var snapshot = new Snapshot(professionalKey, run, available, missing, context, revision.version(), spatialInputs, floodPlan);
        Manifest replay = missing.isEmpty() && AnalysisCatalog.REPLAY.equals(run.serviceId())
            ? results.registeredReplay(identity, run, available) : null;
        String compute = !missing.isEmpty() ? "needsInput" : replay == null ? "submitting" : "succeeded";
        jdbc.update("""
            INSERT INTO service_version (project_id,service_id,version,mode,descriptor_json) VALUES (?,?,?,?,?)
            ON CONFLICT (project_id,service_id,version) DO NOTHING
            """, project, service.serviceId(), service.serviceVersion(), service.mode().getValue(), encode(service));
        try {
            jdbc.update("""
                INSERT INTO business_run (project_id,run_id,event_id,object_id,service_id,service_ver,snapshot_id,
                 snapshot_json,parent_run_id,relation,trigger_time,scenario_start,origin_node,compute,task_id,
                 offered_manifests_json,ingest,display_state)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'pending','pending')
                """, project, run.runId(), run.eventId(), run.objectId(), run.serviceId(), run.serviceVersion(),
                run.snapshotId(), encode(snapshot), run.parentRunId(), run.relation() == null ? null : run.relation().getValue(),
                time(run.triggerTime()), time(run.scenarioStart()), site, compute,
                replay == null ? null : replay.taskId(), replay == null ? null : encode(List.of(replay)));
        } catch (DuplicateKeyException duplicate) {
            throw conflict("该业务运行或同触发版本的派生运行已存在");
        }

        for (FileMeta input : available) {
            jdbc.update("INSERT INTO run_input (project_id,run_id,asset_id,asset_ver) VALUES (?,?,?,?)",
                project, run.runId(), input.assetId(), input.version());
        }
        if ("submitting".equals(compute)) {
            queue.enqueue(project, "pro:" + run.runId(), SUBMISSION, run.runId(), "{}");
        }
        stage(project, run.runId(), identity.principal(), compute);
        return getRun(identity, run.runId());
    }

    public RunState getRun(SessionIdentity identity, String runId) {
        return state(authorizedRun(identity, runId));
    }

    com.fasterxml.jackson.databind.JsonNode spatialResult(SessionIdentity identity, String objectId, String runId) {
        return spatial.result(identity, objectId, runId);
    }

    public String requireEvent(SessionIdentity identity, String eventId) {
        String object = jdbc.query("SELECT object_id FROM event_record WHERE project_id=? AND event_id=?",
            (row, ignored) -> row.getString(1), identity.projectId(), eventId).stream().findFirst()
            .orElseThrow(() -> new PlatformException(422, "MISSING_INPUT", "当前项目中没有该事件", List.of("eventId")));
        identity.requireObject(identity.projectId(), object);
        return object;
    }

    public void requireRun(SessionIdentity identity, String runId) {
        authorizedRun(identity, runId);
    }

    public RunState collectResult(SessionIdentity identity, String runId, String requestedResult) {
        RunRow run = authorizedRun(identity, runId);
        if (!"succeeded".equals(run.compute())) {
            throw new PlatformException(422, "MISSING_INPUT", "专业计算尚未成功，不能接收成果");
        }
        List<Manifest> offers = Arrays.asList(decode(run.offeredManifests(), Manifest[].class));
        if (requestedResult != null && offers.stream().noneMatch(offer -> offer.resultId().equals(requestedResult))) {
            throw new PlatformException(422, "MISSING_INPUT", "专业任务没有该成果", List.of("resultId"));
        }
        if ("ready".equals(run.ingest())) {
            return state(run);
        }

        advanceIngest(run, "receiving");
        try {
            results.verifyOffers(run.project(), run.runId(), run.objectId(), run.taskId(), offers);
        } catch (AnalysisResultStore.DigestMismatch mismatch) {
            jdbc.update("UPDATE business_run SET ingest='failed',revision=revision+1 WHERE project_id=? AND run_id=? AND ingest='receiving'",
                run.project(), runId);
            audit.append(run.project(), runId, identity.principal(), "analysis.ingestFailed",
                json.createObjectNode().put("assetId", mismatch.assetId()).put("reason", "SHA256_MISMATCH"));
            return getRun(identity, runId);
        }
        results.persistOffers(run.project(), runId, offers);
        jdbc.update("UPDATE business_run SET ingest='ready',revision=revision+1 WHERE project_id=? AND run_id=? AND ingest='receiving'",
            run.project(), runId);
        stage(run.project(), runId, identity.principal(), "ingestReady");
        return getRun(identity, runId);
    }

    public ReplayRun200Response replayRun(SessionIdentity identity, String runId) {
        RunRow run = authorizedRun(identity, runId);
        RunState current = state(run);
        var timeline = jdbc.query("""
            SELECT occurred_at,action FROM audit_event WHERE project_id=? AND business_ref=? AND action LIKE 'analysis.%'
            ORDER BY occurred_at,entry_id
            """, (row, ignored) -> new ReplayRun200ResponseTimelineInner(row.getObject(1, OffsetDateTime.class), row.getString(2)),
            run.project(), runId);
        List<SceneRef> verified = jdbc.query("""
            SELECT scene_id,scene_ver FROM scene_check WHERE project_id=? AND run_id=? AND outcome='verified'
            AND sample_json::jsonb ->> 'ready'='true'
            ORDER BY checked_at DESC LIMIT 1
            """, (row, ignored) -> new SceneRef(row.getString(1), row.getString(2)), run.project(), runId);
        RunRequest input = run.snapshot().run();
        SceneRef ref = verified.stream().findFirst().orElseGet(() -> "A04-M-01".equals(input.serviceId())
            ? new SceneRef("SC-W", "1") : new SceneRef("未关联场景", "0"));
        return new ReplayRun200Response(input, current, ref.id(), ref.version(), current.resultIds(), timeline);
    }

    @Scheduled(fixedDelayString = "${is3.analysis.poll-ms:350}")
    public void process() {
        for (String project : jdbc.queryForList("""
            SELECT DISTINCT project_id FROM work_queue WHERE kind=? AND state IN ('queued','leased')
            """, String.class, SUBMISSION)) {
            queue.claim(project, SUBMISSION, Duration.ofSeconds(20)).ifPresent(this::submit);
        }
        for (PollClaim claim : claimDueRuns()) poll(claim);
    }

    List<PollClaim> claimDueRuns() {
        return jdbc.query("""
            WITH ranked AS (
                SELECT project_id,run_id,next_poll_at,
                    row_number() OVER (PARTITION BY project_id ORDER BY next_poll_at,run_id) AS turn
                FROM business_run WHERE compute IN ('accepted','running') AND next_poll_at<=statement_timestamp()
            ), due AS (
                SELECT r.project_id,r.run_id FROM business_run r
                JOIN ranked x USING (project_id,run_id)
                WHERE r.compute IN ('accepted','running') AND r.next_poll_at<=statement_timestamp()
                ORDER BY x.turn,x.next_poll_at,r.project_id,r.run_id LIMIT 25 FOR UPDATE OF r SKIP LOCKED
            )
            UPDATE business_run r SET next_poll_at=clock_timestamp()+interval '3 minutes' FROM due
            WHERE (r.project_id,r.run_id)=(due.project_id,due.run_id)
            RETURNING r.*
            """, (row, index) -> new PollClaim(readRun(row, index), row.getObject("next_poll_at", OffsetDateTime.class)));
    }

    private void submit(WorkQueueLeaseWorker.Lease lease) {
        RunRow run = findRun(lease.projectId(), lease.businessRef());
        Snapshot snapshot = run.snapshot();
        if (!List.of("submitting", "uncertain").contains(run.compute())) {
            queue.complete(lease);
            return;
        }
        if (snapshot.floodPlan() != null) {
            calculateFlood(lease, run);
            return;
        }
        if (snapshot.spatialInputs() != null) {
            calculateRegion(lease, run);
            return;
        }
        try {
            var status = professional.find(run.project(), snapshot.requestKey()).orElseGet(() ->
                professional.submit(run.project(), snapshot.requestKey(), snapshot.run(), snapshot.inputFiles(), snapshot.executionContext()));
            requireCorrespondence(snapshot, status);
            var offers = "succeeded".equals(status.status()) ? professional.results(run.project(), status.taskId()) : null;
            queue.complete(lease, () -> advanceCompute(run, status.taskId(), status.status(), offers));
        } catch (PlatformException failure) {
            if (failure.status().value() == 503) {
                advanceCompute(run, run.taskId(), "uncertain", null);
                // Check a lost response quickly, then give a restarting provider time to become ready.
                queue.retry(lease, Duration.ofSeconds(lease.attempt() == 1 ? 1 : 15));
            } else {
                queue.complete(lease, () -> advanceCompute(run, run.taskId(), "failed", null));
            }
        }
    }

    private void calculateFlood(WorkQueueLeaseWorker.Lease lease, RunRow run) {
        var snapshot = run.snapshot();
        try {
            var outcome = flood.calculate(run.project(), snapshot.run(), snapshot.floodPlan(), snapshot.inputFiles());
            queue.complete(lease, () -> {
                flood.saveSummary(run.project(), run.runId(), outcome);
                jdbc.update("""
                    INSERT INTO flood_run_summary(project_id,run_id,asset_id,version) VALUES (?,?,?,?)
                    ON CONFLICT (project_id,run_id) DO NOTHING
                    """, run.project(), run.runId(), run.runId() + "-SUMMARY", FloodGridAnalysis.VERSION);
                advanceCompute(run, FloodGridAnalysis.taskId(snapshot.run()), "succeeded", List.of(outcome.manifest()));
            });
        } catch (PlatformException failure) {
            if (failure.status().is5xxServerError() && !queue.isLastAttempt(lease)) {
                queue.retry(lease, Duration.ofSeconds(3));
            } else {
                queue.complete(lease, () -> {
                    audit.append(run.project(), run.runId(), "analysis-worker", "analysis.floodInputFailed",
                        json.createObjectNode().put("code", failure.code()).put("reason", failure.getMessage()));
                    advanceCompute(run, null, "failed", null);
                });
            }
        }
    }

    private void calculateRegion(WorkQueueLeaseWorker.Lease lease, RunRow run) {
        var snapshot = run.snapshot();
        try {
            var outcome = spatial.calculate(snapshot.spatialInputs(), false);
            queue.complete(lease, () -> {
                spatial.persist(run.project(), snapshot.run(), snapshot.spatialInputs(), outcome, snapshot.inputFiles());
                int changed = jdbc.update("""
                    UPDATE business_run SET compute='succeeded',ingest='ready',revision=revision+1
                    WHERE project_id=? AND run_id=? AND revision=?
                    """, run.project(), run.runId(), run.revision());
                if (changed != 1) throw conflict("区域计算的运行状态已更新");
                stage(run.project(), run.runId(), "analysis-worker", "spatialReady");
            });
        } catch (PlatformException failure) {
            if (failure.status().value() == 503 && !queue.isLastAttempt(lease)) {
                queue.retry(lease, Duration.ofSeconds(3));
            } else {
                queue.complete(lease, () -> advanceCompute(run, null, "failed", null));
            }
        }
    }

    private void poll(PollClaim claim) {
        RunRow run = claim.run();
        boolean available = false;
        try {
            var status = professional.status(run.project(), run.taskId());
            requireCorrespondence(run.snapshot(), status);
            available = true;
            if (run.compute().equals(status.status()) || ("running".equals(run.compute()) && "accepted".equals(status.status()))) {
                return;
            }
            var offers = "succeeded".equals(status.status()) ? professional.results(run.project(), run.taskId()) : null;
            advanceCompute(run, run.taskId(), status.status(), offers, claim.until());
        } catch (PlatformException failure) {
            available = false;
            LOG.debug("推演状态暂不可读 {}: {}", run.runId(), failure.code());
        } finally {
            jdbc.update("""
                UPDATE business_run SET poll_failures=CASE WHEN ? THEN 0 ELSE least(poll_failures+1,6) END,
                    next_poll_at=clock_timestamp() + CASE WHEN ? THEN interval '0'
                        ELSE interval '1 second' * power(2,least(poll_failures,6)) END
                WHERE project_id=? AND run_id=? AND next_poll_at=?
                """, available, available, run.project(), run.runId(), claim.until());
        }
    }

    private void requireCorrespondence(Snapshot snapshot, ProfessionalAdapter.TaskStatus status) {
        if (status.taskId() == null || status.taskId().isBlank() || !snapshot.requestKey().equals(status.requestKey())
            || !snapshot.run().serviceVersion().equals(status.serviceVersion()) || status.status() == null
            || !List.of("accepted", "running", "succeeded", "failed").contains(status.status())) {
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "专业响应与原请求不一致");
        }
    }

    private void advanceCompute(RunRow run, String taskId, String next, List<Manifest> offers) {
        advanceCompute(run, taskId, next, offers, null);
    }

    private void advanceCompute(RunRow run, String taskId, String next, List<Manifest> offers, OffsetDateTime lease) {
        if (run.compute().equals(next) && Objects.equals(taskId, run.taskId())) {
            return;
        }
        if ("succeeded".equals(next) && (offers == null || offers.isEmpty())) {
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "专业任务没有可接收的成果清单");
        }
        if (jdbc.update("""
            UPDATE business_run SET task_id=?,compute=?,offered_manifests_json=?,revision=revision+1
            WHERE project_id=? AND run_id=? AND revision=? AND (CAST(? AS timestamptz) IS NULL OR next_poll_at=?)
            """, taskId, next, offers == null ? null : encode(offers), run.project(), run.runId(), run.revision(), lease, lease) == 1) {
            stage(run.project(), run.runId(), "analysis-worker", next);
        }
    }

    private void advanceIngest(RunRow run, String state) {
        int updated = jdbc.update("""
            UPDATE business_run SET ingest=?,revision=revision+1 WHERE project_id=? AND run_id=? AND revision=?
            """, state, run.project(), run.runId(), run.revision());
        if (updated == 0) {
            throw conflict("运行状态已更新，请重新取件");
        }
    }

    private void requireRelation(SessionIdentity identity, RunRequest run) {
        boolean derived = run.parentRunId() != null;
        if (derived != (run.relation() != null) || (derived && run.parentRunId().equals(run.runId()))
            || (RunRequest.RelationEnum.SECONDARY.equals(run.relation()) && run.triggerTime() == null)) {
            throw new PlatformException(422, "MISSING_INPUT", "派生运行须给出上游任务、关系，次生运行须有触发时间");
        }
        if (derived) {
            authorizedRun(identity, run.parentRunId());
        }
    }

    private void requireFacility(String project, String object) {
        if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM facility WHERE project_id=? AND object_id=?)",
            Boolean.class, project, object))) {
            throw new PlatformException(422, "MISSING_INPUT", "当前项目中没有该对象", List.of("objectId"));
        }
    }

    private RunState state(RunRow run) {
        return state(run, results.resultIds(run.project(), run.runId()));
    }

    private RunState state(RunRow run, List<String> resultIds) {
        return new RunState(run.runId(), run.taskId(), RunState.ComputeEnum.fromValue(run.compute()),
            RunState.IngestEnum.fromValue(run.ingest()), RunState.DisplayEnum.fromValue(run.display()),
            run.snapshot().missing(), resultIds);
    }

    private RunRow authorizedRun(SessionIdentity identity, String runId) {
        RunRow run = findRun(identity.projectId(), runId);
        identity.requireObject(run.project(), run.objectId());
        return run;
    }

    private RunRow findRun(String project, String runId) {
        return jdbc.query("SELECT " + RUN_COLUMNS + " FROM business_run WHERE project_id=? AND run_id=?", this::readRun,
            project, runId).stream().findFirst().orElseThrow(() -> new PlatformException(404, "NOT_FOUND", "找不到业务运行"));
    }

    private RunRow readRun(ResultSet row, int ignored) throws SQLException {
        return new RunRow(row.getString("project_id"), row.getString("run_id"), row.getString("object_id"),
            row.getString("task_id"), row.getString("compute"), row.getString("ingest"), row.getString("display_state"),
            row.getInt("revision"), decode(row.getString("snapshot_json"), Snapshot.class), row.getString("offered_manifests_json"));
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot encode analysis record", failure);
        }
    }

    private <T> T decode(String value, Class<T> type) {
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot decode analysis record", failure);
        }
    }

    private void stage(String project, String runId, String actor, String state) {
        audit.append(project, runId, actor, "analysis." + state, json.createObjectNode().put("state", state));
    }

    private static PlatformException conflict(String message) {
        return new PlatformException(409, "VERSION_CONFLICT", message);
    }

    private static String time(OffsetDateTime value) {
        return value == null ? null : value.withOffsetSameInstant(ZoneOffset.UTC).toString();
    }

    private ProfessionalAdapter.ExecutionContext admission(String project, RunRequest run, ProjectSetupRegistry.EffectiveRevision revision) {
        var refs = new java.util.LinkedHashSet<AssetRef>();
        List<ProfessionalAdapter.AssetRole> inputs = List.of();
        List<ProfessionalAdapter.AssetRole> outputs = List.of();
        String resultId = null;
        for (var plan : revision.document().path("runs")) {
            var body = plan.path("body");
            if (!run.runId().equals(body.path("runId").asText()) || !run.objectId().equals(body.path("objectId").asText())
                || !run.serviceId().equals(body.path("serviceId").asText()) || !run.serviceVersion().equals(body.path("serviceVersion").asText())) continue;
            resultId = plan.path("result").asText(null);
            inputs = assetRoles(plan.path("inputRoles"));
            outputs = assetRoles(plan.path("outputRoles"));
            for (var file : plan.path("outputAssets")) refs.add(new AssetRef(file.path("assetId").asText(), file.path("version").asText()));
            for (var file : outputs) refs.add(new AssetRef(file.assetId(), file.version()));
            break;
        }
        int schema = revision.document().path("schemaVersion").asInt();
        if (schema == 1) {
            for (var file : revision.document().path("referencedAssets"))
                refs.add(new AssetRef(file.path("assetId").asText(), file.path("version").asText()));
        }
        for (var input : inputs) {
            if (!run.inputs().contains(new AssetRef(input.assetId(), input.version())))
                throw new PlatformException(422, "MISSING_INPUT", "运行缺少配置指定的输入版本", List.of(input.role()));
        }
        return new ProfessionalAdapter.ExecutionContext(project, revision.version(), run.serviceId(), run.serviceVersion(),
            run.objectId(), resultId, results.registeredInputs(project, List.copyOf(refs)), schema, inputs, outputs);
    }

    private static List<ProfessionalAdapter.AssetRole> assetRoles(com.fasterxml.jackson.databind.JsonNode rows) {
        var result = new java.util.ArrayList<ProfessionalAdapter.AssetRole>();
        for (var row : rows) {
            result.add(new ProfessionalAdapter.AssetRole(row.path("role").asText(), row.path("assetId").asText(),
                row.path("version").asText(), row.path("simulationTime").asText(null)));
        }
        return List.copyOf(result);
    }

    record Snapshot(String requestKey, RunRequest run, List<FileMeta> inputFiles, List<String> missing,
                    ProfessionalAdapter.ExecutionContext executionContext, String configurationVersion,
                    SpatialAnalysis.Inputs spatialInputs, FloodGridAnalysis.Plan floodPlan) {}

    record PollClaim(RunRow run, OffsetDateTime until) {}

    record RunRow(String project, String runId, String objectId, String taskId, String compute, String ingest,
                          String display, int revision, Snapshot snapshot, String offeredManifests) {}

    private record SceneRef(String id, String version) {}
}
