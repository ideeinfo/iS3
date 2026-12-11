package com.tongji.is3.poc.analysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.tongji.is3.poc.auth.SessionIdentity;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/poc/v1/compute")
class AnalysisEngineController {
    private final AnalysisTasks tasks;

    AnalysisEngineController(AnalysisTasks tasks) {
        this.tasks = tasks;
    }

    @GetMapping("/operators")
    List<AnalysisTasks.Operator> listAnalysisOperators(HttpServletRequest request) {
        return tasks.operators(SessionIdentity.require(request));
    }

    @PostMapping("/operators")
    @ResponseStatus(HttpStatus.CREATED)
    AnalysisTasks.Operator registerAnalysisOperator(HttpServletRequest request, @RequestBody AnalysisTasks.Registration body) {
        return tasks.register(SessionIdentity.require(request), body);
    }

    @GetMapping("/profiles")
    List<AnalysisWorkerClient.Profile> listAnalysisProfiles() {
        return tasks.profiles();
    }

    @GetMapping("/tasks")
    List<AnalysisTasks.Task> listAnalysisTasks(HttpServletRequest request) {
        return tasks.list(SessionIdentity.require(request));
    }

    @PostMapping("/tasks")
    @ResponseStatus(HttpStatus.ACCEPTED)
    AnalysisTasks.Task submitAnalysisTask(HttpServletRequest request, @RequestBody AnalysisTasks.Submission body) {
        return tasks.submit(SessionIdentity.require(request), body);
    }

    @GetMapping("/tasks/{taskId}")
    AnalysisTasks.Task getAnalysisTask(HttpServletRequest request, @PathVariable UUID taskId) {
        return tasks.get(SessionIdentity.require(request), taskId);
    }

    @PostMapping("/tasks/{taskId}/retry")
    @ResponseStatus(HttpStatus.ACCEPTED)
    AnalysisTasks.Task retryAnalysisTask(HttpServletRequest request, @PathVariable UUID taskId) {
        return tasks.retry(SessionIdentity.require(request), taskId);
    }

    @GetMapping("/tasks/{taskId}/attempts")
    List<AnalysisTasks.Attempt> listAnalysisAttempts(HttpServletRequest request, @PathVariable UUID taskId) {
        return tasks.attempts(SessionIdentity.require(request), taskId);
    }

    @GetMapping("/tasks/{taskId}/result")
    ResponseEntity<JsonNode> getAnalysisTaskResult(HttpServletRequest request, @PathVariable UUID taskId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(tasks.result(SessionIdentity.require(request), taskId));
    }

    @GetMapping("/workers")
    AnalysisTasks.QueueStatus getAnalysisWorkerStatus(HttpServletRequest request) {
        return tasks.queueStatus(SessionIdentity.require(request));
    }
}
