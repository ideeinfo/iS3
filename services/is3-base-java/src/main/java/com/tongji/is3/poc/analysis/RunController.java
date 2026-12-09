package com.tongji.is3.poc.analysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.HttpCommandExecutor;
import com.tongji.is3.poc.generated.api.RunsApi;
import com.tongji.is3.poc.generated.model.CollectResultRequest;
import com.tongji.is3.poc.generated.model.ReplayRun200Response;
import com.tongji.is3.poc.generated.model.RunRequest;
import com.tongji.is3.poc.generated.model.RunState;
import com.tongji.is3.poc.generated.model.RunDirectoryPage;
import org.springframework.web.bind.annotation.RequestParam;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(path = "/poc/v1", produces = MediaType.APPLICATION_JSON_VALUE)
public class RunController {
    private final HttpServletRequest request;
    private final HttpCommandExecutor commands;
    private final RunOrchestrator runs;

    public RunController(HttpServletRequest request, HttpCommandExecutor commands, RunOrchestrator runs) {
        this.request = request;
        this.commands = commands;
        this.runs = runs;
    }

    @PostMapping(path = RunsApi.PATH_CREATE_RUN, consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<RunState> createRun(@RequestHeader("Idempotency-Key") @Size(min = 1) String key,
                                              @Valid @RequestBody RunRequest body) {
        var identity = SessionIdentity.require(request);
        identity.requireObject(identity.projectId(), body.objectId());
        runs.requireEvent(identity, body.eventId());
        if (body.parentRunId() != null) {
            runs.requireRun(identity, body.parentRunId());
        }
        return commands.execute(request, "createRun", RunState.class, RunState::runId,
            () -> ResponseEntity.accepted().body(runs.createRun(identity, key, body)));
    }

    @GetMapping(RunsApi.PATH_LIST_RUNS)
    public ResponseEntity<RunDirectoryPage> listRuns(@RequestParam(required = false) String after,
            @RequestParam(defaultValue = "50") int limit, @RequestParam(required = false) String search,
            @RequestParam(required = false) String runId) {
        return ResponseEntity.ok(runs.listRuns(SessionIdentity.require(request), after, limit, search, runId));
    }

    @GetMapping(RunsApi.PATH_GET_RUN)
    public ResponseEntity<RunState> getRun(@PathVariable("runId") @Size(min = 1) String runId) {
        return ResponseEntity.ok(runs.getRun(SessionIdentity.require(request), runId));
    }

    @GetMapping("/spatial-results")
    public ResponseEntity<JsonNode> getObjectSpatialResult(@RequestParam @Size(min = 1, max = 128) String objectId,
            @RequestParam(required = false) @Size(min = 1, max = 128) String runId) {
        return ResponseEntity.ok(runs.spatialResult(SessionIdentity.require(request), objectId, runId));
    }

    @PostMapping(path = RunsApi.PATH_COLLECT_RESULT, consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<RunState> collectResult(@PathVariable("runId") @Size(min = 1) String runId,
                                                   @RequestHeader("Idempotency-Key") @Size(min = 1) String key,
                                                   @Valid @RequestBody CollectResultRequest body) {
        var identity = SessionIdentity.require(request);
        runs.requireRun(identity, runId);
        return commands.execute(request, "collectResult", RunState.class, RunState::runId,
            () -> ResponseEntity.ok(runs.collectResult(identity, runId, body.resultId())));
    }

    @GetMapping(RunsApi.PATH_REPLAY_RUN)
    public ResponseEntity<ReplayRun200Response> replayRun(@PathVariable("runId") @Size(min = 1) String runId) {
        return ResponseEntity.ok(runs.replayRun(SessionIdentity.require(request), runId));
    }
}
