package com.tongji.is3.poc.adapter.data;

import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.generated.api.IntegrationsApi;
import com.tongji.is3.poc.generated.model.IntegrationConfigItem;
import com.tongji.is3.poc.generated.model.IntegrationConfigList;
import com.tongji.is3.poc.generated.model.IntegrationTestResult;
import com.tongji.is3.poc.generated.model.SaveIntegrationRequest;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class IntegrationController implements IntegrationsApi {
    private final HttpServletRequest request;
    private final IntegrationConfigService integrations;

    public IntegrationController(HttpServletRequest request, IntegrationConfigService integrations) {
        this.request = request;
        this.integrations = integrations;
    }

    @Override
    public ResponseEntity<IntegrationConfigList> listIntegrations(String category) {
        return ResponseEntity.ok(integrations.list(SessionIdentity.require(request), category));
    }

    @Override
    public ResponseEntity<IntegrationConfigItem> saveIntegration(String provider, SaveIntegrationRequest body) {
        return ResponseEntity.ok(integrations.save(SessionIdentity.require(request), provider, body));
    }

    @Override
    public ResponseEntity<IntegrationTestResult> testIntegration(String provider) {
        return ResponseEntity.ok(integrations.test(SessionIdentity.require(request), provider));
    }
}
