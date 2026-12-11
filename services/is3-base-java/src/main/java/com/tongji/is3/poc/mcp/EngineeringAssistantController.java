package com.tongji.is3.poc.mcp;

import com.tongji.is3.poc.adapter.data.IntegrationConfigService;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.HttpCommandExecutor;
import com.tongji.is3.poc.generated.model.CommitBlueprint201Response;
import com.tongji.is3.poc.generated.model.CommitBlueprintRequest;
import com.tongji.is3.poc.generated.model.DryRunBlueprint200Response;
import com.tongji.is3.poc.generated.model.TwinBlueprint;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;

@RestController
@RequestMapping("/poc/v1/assistant")
class EngineeringAssistantController {
    private final EngineeringAssistant assistant;
    private final AssistantKnowledge knowledge;
    private final AssistantBlueprints blueprints;
    private final IntegrationConfigService integrations;
    private final HttpCommandExecutor commands;

    EngineeringAssistantController(EngineeringAssistant assistant, AssistantKnowledge knowledge, AssistantBlueprints blueprints,
                                   IntegrationConfigService integrations, HttpCommandExecutor commands) {
        this.assistant = assistant;
        this.knowledge = knowledge;
        this.blueprints = blueprints;
        this.integrations = integrations;
        this.commands = commands;
    }

    @GetMapping("/models")
    List<Model> listAssistantModels(HttpServletRequest request) {
        return integrations.list(SessionIdentity.require(request), "ai_provider").items().stream()
            .map(item -> new Model(item.provider().getValue(), item.config().get("model"), item.configured(), item.enabled(), item.isDefault())).toList();
    }

    @PostMapping(path = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    ResponseEntity<SseEmitter> streamAssistantChat(HttpServletRequest request, @RequestBody EngineeringAssistant.ChatRequest body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("X-Accel-Buffering", "no")
            .body(assistant.start(SessionIdentity.require(request), body));
    }

    @GetMapping("/knowledge")
    AssistantKnowledge.Status getAssistantKnowledgeStatus(HttpServletRequest request) {
        return knowledge.status(SessionIdentity.require(request));
    }

    @PostMapping("/knowledge/index")
    AssistantKnowledge.IndexResult indexAssistantKnowledge(HttpServletRequest request, @RequestBody AssistantKnowledge.IndexRequest input) {
        return knowledge.index(SessionIdentity.require(request), input);
    }

    @PostMapping("/blueprints/preview")
    DryRunBlueprint200Response previewAssistantBlueprint(HttpServletRequest request, @Valid @RequestBody TwinBlueprint input) {
        return blueprints.preview(SessionIdentity.require(request), input);
    }

    @PostMapping("/blueprints")
    @ResponseStatus(HttpStatus.CREATED)
    DryRunBlueprint200Response submitAssistantBlueprint(HttpServletRequest request, @Valid @RequestBody TwinBlueprint input) {
        return blueprints.submit(SessionIdentity.require(request), input);
    }

    @GetMapping("/blueprints")
    List<AssistantBlueprints.Entry> listAssistantBlueprints(HttpServletRequest request) {
        return blueprints.queue(SessionIdentity.require(request));
    }

    @GetMapping("/blueprints/{blueprintId}/review")
    DryRunBlueprint200Response reviewAssistantBlueprint(HttpServletRequest request, @PathVariable String blueprintId) {
        return blueprints.review(SessionIdentity.require(request), blueprintId);
    }

    @PostMapping("/blueprints/{blueprintId}/approval")
    ResponseEntity<CommitBlueprint201Response> approveAssistantBlueprint(HttpServletRequest request, @PathVariable String blueprintId,
                                                                         @Valid @RequestBody CommitBlueprintRequest input) {
        var reviewer = SessionIdentity.require(request);
        blueprints.requireApprovalScope(reviewer, blueprintId, input.version());
        return commands.execute(request, "approveAssistantBlueprint", CommitBlueprint201Response.class,
            CommitBlueprint201Response::blueprintId, () -> ResponseEntity.status(HttpStatus.CREATED)
                .body(blueprints.approve(reviewer, blueprintId, input)));
    }

    record Model(String provider, String model, boolean configured, boolean enabled, boolean preferred) {}
}
