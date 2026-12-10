package com.tongji.is3.poc.scene;

import com.tongji.is3.poc.generated.model.SceneVersionEntry;
import java.util.List;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.HttpCommandExecutor;
import com.tongji.is3.poc.generated.api.RunsApi;
import com.tongji.is3.poc.generated.api.ScenesApi;
import com.tongji.is3.poc.generated.api.SuitgpApi;
import com.tongji.is3.poc.generated.model.DisplayCheckResult;
import com.tongji.is3.poc.generated.model.FacilityZoneMappingState;
import com.tongji.is3.poc.generated.model.IssueSuitgpToken200Response;
import com.tongji.is3.poc.generated.model.PublishFacilityZoneMappingsRequest;
import com.tongji.is3.poc.generated.model.PublishScene200Response;
import com.tongji.is3.poc.generated.model.PublishSceneRequest;
import com.tongji.is3.poc.generated.model.SaveScene201Response;
import com.tongji.is3.poc.generated.model.Scene;
import com.tongji.is3.poc.generated.model.SuitgpSessionRequest;
import com.tongji.is3.poc.generated.model.VerifyDisplayRequest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/poc/v1")
public class SceneController implements ScenesApi, SuitgpApi {
    private final HttpServletRequest request;
    private final HttpCommandExecutor commands;
    private final SceneConfigurationStore scenes;
    private final SceneDisplayVerification display;
    private final SuitgpSessionService sessions;
    private final FacilityZoneMappingService zoneMappings;

    public SceneController(HttpServletRequest request, HttpCommandExecutor commands, SceneConfigurationStore scenes,
                           SceneDisplayVerification display, SuitgpSessionService sessions,
                           FacilityZoneMappingService zoneMappings) {
        this.request = request;
        this.commands = commands;
        this.scenes = scenes;
        this.display = display;
        this.sessions = sessions;
        this.zoneMappings = zoneMappings;
    }

    @Override
    public ResponseEntity<FacilityZoneMappingState> getFacilityZoneMappings() {
        return ResponseEntity.ok(zoneMappings.read(SessionIdentity.require(request)));
    }

    @Override
    public ResponseEntity<FacilityZoneMappingState> publishFacilityZoneMappings(PublishFacilityZoneMappingsRequest body) {
        return ResponseEntity.ok(zoneMappings.publish(SessionIdentity.require(request), body));
    }

    @Override
    public ResponseEntity<SaveScene201Response> saveScene(String sceneId, String key, Scene scene) {
        var identity = SessionIdentity.require(request);
        scenes.requireSceneScope(identity, scene);
        return commands.execute(request, "saveScene", SaveScene201Response.class, saved -> sceneId + ":" + saved.version(),
            () -> ResponseEntity.status(HttpStatus.CREATED).body(scenes.save(identity, sceneId, scene)));
    }

    @Override
    public ResponseEntity<List<SceneVersionEntry>> listSceneVersions(String sceneId) {
        return ResponseEntity.ok(scenes.listVersions(SessionIdentity.require(request), sceneId));
    }

    @Override
    public ResponseEntity<Scene> loadScene(String sceneId, String version) {
        return ResponseEntity.ok(scenes.loadPublishedOrEditDraft(SessionIdentity.require(request), sceneId, version));
    }

    @PostMapping(path = RunsApi.PATH_VERIFY_DISPLAY, produces = MediaType.APPLICATION_JSON_VALUE,
        consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<DisplayCheckResult> verifyDisplay(@PathVariable("runId") @Size(min = 1) String runId,
                                                            @RequestHeader("Idempotency-Key") @Size(min = 1) String key,
                                                            @Valid @RequestBody VerifyDisplayRequest body) {
        var identity = SessionIdentity.require(request);
        display.requireVerificationScope(identity, runId, body);
        return commands.execute(request, "verifyDisplay", DisplayCheckResult.class, checked -> checked.runState().runId(),
            () -> ResponseEntity.ok(display.verify(identity, runId, body)));
    }

    @Override
    public ResponseEntity<PublishScene200Response> publishScene(String sceneId, String version, String key,
                                                               PublishSceneRequest body) {
        var identity = SessionIdentity.require(request);
        scenes.require(identity, sceneId, version, false);
        identity.requireObject(identity.projectId(), body.checkObjectId());
        return commands.execute(request, "publishScene", PublishScene200Response.class, published -> sceneId + ":" + published.version(),
            () -> ResponseEntity.ok(display.publish(identity, sceneId, version, body)));
    }

    @Override
    public ResponseEntity<IssueSuitgpToken200Response> issueSuitgpToken(SuitgpSessionRequest body) {
        var result = sessions.issue(SessionIdentity.require(request), body);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }
}
