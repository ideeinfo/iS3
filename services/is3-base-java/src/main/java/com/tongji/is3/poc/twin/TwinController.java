package com.tongji.is3.poc.twin;

import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.HttpCommandExecutor;
import com.tongji.is3.poc.generated.api.ModelsApi;
import com.tongji.is3.poc.generated.api.TwinsApi;
import com.tongji.is3.poc.generated.model.CreateModelJob202Response;
import com.tongji.is3.poc.generated.model.CreateTwinGroup201Response;
import com.tongji.is3.poc.generated.model.ModelJobRequest;
import com.tongji.is3.poc.generated.model.TwinGroupRequest;
import com.tongji.is3.poc.generated.model.TwinInstanceList;
import com.tongji.is3.poc.generated.model.PublishedTwinGroup;
import com.tongji.is3.poc.generated.model.ModelJobSummary;
import java.util.List;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class TwinController implements ModelsApi, TwinsApi {
    private final HttpServletRequest request;
    private final TwinGroupService twins;
    private final HttpCommandExecutor commands;

    public TwinController(HttpServletRequest request, TwinGroupService twins, HttpCommandExecutor commands) {
        this.request = request;
        this.twins = twins;
        this.commands = commands;
    }

    @Override
    public ResponseEntity<List<ModelJobSummary>> listModelJobs() {
        return ResponseEntity.ok(twins.listModelJobs(SessionIdentity.require(request)));
    }

    @Override
    public ResponseEntity<List<PublishedTwinGroup>> listTwinGroups() {
        return ResponseEntity.ok(twins.listTwinGroups(SessionIdentity.require(request)));
    }

    @Override
    public ResponseEntity<CreateModelJob202Response> createModelJob(String key, ModelJobRequest body) {
        SessionIdentity identity = SessionIdentity.require(request);
        TwinGroupService.requireProjectWide(identity);
        return commands.execute(request, "createModelJob", CreateModelJob202Response.class,
            CreateModelJob202Response::jobId,
            () -> ResponseEntity.accepted().body(twins.createModelJob(identity, body)));
    }

    @Override
    public ResponseEntity<CreateTwinGroup201Response> createTwinGroup(String key, TwinGroupRequest body) {
        SessionIdentity identity = SessionIdentity.require(request);
        TwinGroupService.requireProjectWide(identity);
        return commands.execute(request, "createTwinGroup", CreateTwinGroup201Response.class,
            CreateTwinGroup201Response::groupId,
            () -> ResponseEntity.status(HttpStatus.CREATED).body(twins.createTwinGroup(identity, body)));
    }

    @Override
    public ResponseEntity<TwinInstanceList> listTwinInstances(String groupId) {
        return ResponseEntity.ok(twins.listTwinInstances(SessionIdentity.require(request), groupId));
    }
}
