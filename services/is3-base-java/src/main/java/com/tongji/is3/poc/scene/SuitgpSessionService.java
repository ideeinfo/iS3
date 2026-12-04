package com.tongji.is3.poc.scene;

import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.IssueSuitgpToken200Response;
import com.tongji.is3.poc.generated.model.SuitgpSessionRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.time.Clock;
import java.util.Objects;

@Service
public class SuitgpSessionService {
    private final SceneConfigurationStore scenes;
    private final ObjectProvider<AuthorizedIssuer> issuers;
    private final Clock clock;

    public SuitgpSessionService(SceneConfigurationStore scenes, ObjectProvider<AuthorizedIssuer> issuers, Clock clock) {
        this.scenes = scenes;
        this.issuers = issuers;
        this.clock = clock;
    }

    public IssueSuitgpToken200Response issue(SessionIdentity identity, SuitgpSessionRequest request) {
        var scene = scenes.loadPublishedOrEditDraft(identity, request.sceneId(), request.sceneVersion());
        var project = scene.suitgp();
        if (!"suitgp".equals(SceneConfigurationStore.engine(scene)) || project == null
            || !project.suitgpProjectId().equals(request.suitgpProjectId())) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "此场景版本未授权打开该 SUITGP 工程");
        }
        if (request.useUE() != null && !Objects.equals(request.useUE(), project.useUE())) {
            throw SceneConfigurationStore.invalid("渲染模式与场景工程配置不符", "useUE");
        }
        AuthorizedIssuer issuer = issuers.getIfAvailable();
        if (issuer == null) {
            throw unavailable();
        }
        IssueSuitgpToken200Response issued = issuer.issue(identity.projectId(), project.suitgpProjectId(),
            Boolean.TRUE.equals(project.useUE()));
        if (issued == null || !project.suitgpProjectId().equals(issued.suitgpProjectId()) || issued.accessToken() == null
            || issued.accessToken().isBlank() || issued.expiresAt() == null || !issued.expiresAt().toInstant().isAfter(clock.instant())
            || !secureEndpoint(issued.sdkEndpoint())) {
            throw unavailable();
        }
        return issued;
    }

    private static boolean secureEndpoint(String endpoint) {
        try {
            URI uri = URI.create(endpoint == null ? "" : endpoint);
            return "https".equals(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static PlatformException unavailable() {
        return new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "SUITGP 令牌签发或工程许可尚未接通，请使用内置引擎核对");
    }

    /** Installed only with the approved vendor protocol, authorized projects and server-side credentials. */
    public interface AuthorizedIssuer {
        IssueSuitgpToken200Response issue(String platformProject, String suitgpProject, boolean useUE);
    }
}
