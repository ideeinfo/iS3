package com.tongji.is3.poc.analysis;

import com.tongji.is3.poc.generated.model.ReadyResultEntry;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.DemoClockProvider;
import com.tongji.is3.poc.common.HttpCommandExecutor;
import com.tongji.is3.poc.generated.api.EventsApi;
import com.tongji.is3.poc.generated.api.PlansApi;
import com.tongji.is3.poc.generated.api.ResultsApi;
import com.tongji.is3.poc.generated.api.ServicesApi;
import com.tongji.is3.poc.generated.model.CreatePlanRequest;
import com.tongji.is3.poc.generated.model.EmergencyPlanRecord;
import com.tongji.is3.poc.generated.model.Event;
import com.tongji.is3.poc.generated.model.Manifest;
import com.tongji.is3.poc.generated.model.PlanMatches;
import com.tongji.is3.poc.generated.model.PlanQuery;
import com.tongji.is3.poc.generated.model.Sample;
import com.tongji.is3.poc.generated.model.Service;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.List;

@RestController
public class AnalysisController implements EventsApi, ServicesApi, ResultsApi, PlansApi {
    private final HttpServletRequest request;
    private final HttpCommandExecutor commands;
    private final RunOrchestrator runs;
    private final AnalysisResultStore results;
    private final PlanSearchService plans;

    public AnalysisController(HttpServletRequest request, HttpCommandExecutor commands, RunOrchestrator runs,
                              AnalysisResultStore results, PlanSearchService plans) {
        this.request = request;
        this.commands = commands;
        this.runs = runs;
        this.results = results;
        this.plans = plans;
    }

    @Override
    public ResponseEntity<Event> createEvent(String idempotencyKey, Event event) {
        var identity = SessionIdentity.require(request);
        identity.requireObject(identity.projectId(), event.objectId());
        return commands.execute(request, "createEvent", Event.class, Event::eventId,
            () -> ResponseEntity.status(HttpStatus.CREATED).body(runs.createEvent(identity, event)));
    }

    @Override
    public ResponseEntity<List<Service>> listServices() {
        return ResponseEntity.ok(runs.listServices(SessionIdentity.require(request).projectId()));
    }

    @Override
    public ResponseEntity<List<ReadyResultEntry>> listReadyResults(String resultId) {
        return ResponseEntity.ok(results.listReady(SessionIdentity.require(request), resultId));
    }

    @Override
    public ResponseEntity<Manifest> getManifest(String resultId) {
        return ResponseEntity.ok(results.manifestWithFileNames(SessionIdentity.require(request), resultId));
    }

    @Override
    public ResponseEntity<Sample> sampleResult(String resultId, OffsetDateTime simulationTime, String objectId,
                                               String gridVersion, Integer row, Integer col, Integer node) {
        return ResponseEntity.ok(results.sample(SessionIdentity.require(request), resultId, simulationTime, objectId,
            gridVersion, row, col, node));
    }

    @Override
    public ResponseEntity<List<EmergencyPlanRecord>> listPlans() {
        return ResponseEntity.ok(plans.listPlans(SessionIdentity.require(request)));
    }

    @Override
    public ResponseEntity<EmergencyPlanRecord> createPlan(CreatePlanRequest createPlanRequest) {
        return ResponseEntity.status(HttpStatus.CREATED)
            .body(plans.createPlan(SessionIdentity.require(request), createPlanRequest));
    }

    @Override
    public ResponseEntity<PlanMatches> searchPlans(PlanQuery planQuery) {
        return ResponseEntity.ok(plans.search(SessionIdentity.require(request), planQuery, request.getHeader(DemoClockProvider.HEADER)));
    }
}
