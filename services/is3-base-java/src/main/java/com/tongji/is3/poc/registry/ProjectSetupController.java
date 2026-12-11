package com.tongji.is3.poc.registry;

import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.generated.api.ProjectSetupApi;
import com.tongji.is3.poc.generated.model.SetupChange;
import com.tongji.is3.poc.generated.model.SetupCheck;
import com.tongji.is3.poc.generated.model.SetupDraftRequest;
import com.tongji.is3.poc.generated.model.SetupDraftState;
import com.tongji.is3.poc.generated.model.SetupState;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ProjectSetupController implements ProjectSetupApi {
    private final HttpServletRequest request;
    private final ProjectSetupRegistry registry;

    public ProjectSetupController(HttpServletRequest request, ProjectSetupRegistry registry) {
        this.request=request;
        this.registry=registry;
    }
    @Override public ResponseEntity<SetupState> getProjectSetup() {
        return ResponseEntity.ok(registry.state(SessionIdentity.require(request)));
    }
    @Override public ResponseEntity<Object> getProjectConfigurationRevision(String version) {
        return ResponseEntity.ok(registry.configurationRevision(SessionIdentity.require(request), version));
    }
    @Override public ResponseEntity<SetupCheck> previewProjectSetup(SetupChange change) {
        return ResponseEntity.ok(registry.preview(SessionIdentity.require(request),change));
    }
    @Override public ResponseEntity<SetupState> publishProjectSetup(SetupChange change) {
        return ResponseEntity.ok(registry.publish(SessionIdentity.require(request),change));
    }
    @Override public ResponseEntity<SetupDraftState> getProjectSetupDraft() {
        return ResponseEntity.ok(registry.getDraft(SessionIdentity.require(request)));
    }
    @Override public ResponseEntity<SetupDraftState> saveProjectSetupDraft(SetupDraftRequest setupDraftRequest) {
        return ResponseEntity.ok(registry.saveDraft(SessionIdentity.require(request), setupDraftRequest));
    }
    @Override public ResponseEntity<SetupDraftState> deleteProjectSetupDraft() {
        return ResponseEntity.ok(registry.deleteDraft(SessionIdentity.require(request)));
    }
}
