package com.tongji.is3.poc.contract;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.tongji.is3.poc.generated.api.ImportsApi;
import com.tongji.is3.poc.generated.model.Sample;
import com.tongji.is3.poc.generated.model.UnifyIotTwinBindingRequestConditionRulesInner.OperatorEnum;
import com.tongji.is3.poc.generated.model.VerifyDisplayRequest;
import jakarta.validation.Validation;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.bind.annotation.RequestMapping;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GeneratedPlatformContractTest {
    private final ObjectMapper json = JsonMapper.builder().findAndAddModules().build();

    @Test
    void generatedSpringMappingsMatchAllPlatformOperations() throws Exception {
        JsonNode contract = json.readTree(Path.of("../../platform.openapi.json").toFile());
        String basePath = contract.at("/servers/0/url").asText();
        assertThat(basePath).isEqualTo("/poc/v1");

        Map<String, String> expected = new HashMap<>();
        contract.path("paths").fields().forEachRemaining(path ->
            path.getValue().fields().forEachRemaining(operation -> {
                JsonNode operationId = operation.getValue().path("operationId");
                if (operationId.isTextual()) {
                    String method = operation.getKey().toUpperCase(Locale.ROOT);
                    expected.put(operationId.asText(), method + " " + basePath + path.getKey());
                }
            })
        );
        assertThat(expected).hasSize(202)
            .containsEntry("publishBusinessSetup", "POST /poc/v1/project-setup/business/publications")
            .containsEntry("getHistoryTemplates", "GET /poc/v1/monitoring/series/templates")
            .containsEntry("submitAnalysisTask", "POST /poc/v1/compute/tasks")
            .containsEntry("getAnalysisWorkerStatus", "GET /poc/v1/compute/workers")
            .containsEntry("streamAssistantChat", "POST /poc/v1/assistant/chat")
            .containsEntry("submitAssistantBlueprint", "POST /poc/v1/assistant/blueprints")
            .containsEntry("approveAssistantBlueprint", "POST /poc/v1/assistant/blueprints/{blueprintId}/approval")
            .containsEntry("streamMonitoringAlerts", "GET /poc/v1/monitoring/alerts/stream")
            .containsEntry("createEmergencyPlot", "POST /poc/v1/emergency/events/{eventId}/plots")
            .containsEntry("dispatchEmergencyNotification", "POST /poc/v1/emergency/publications/{publicationId}/versions/{version}/dispatch")
            .containsEntry("getProjectConfigurationRevision", "GET /poc/v1/project-setup/revisions/{version}")
            .containsEntry("importBusinessData", "POST /poc/v1/business-datasets/{datasetId}/imports")
            .containsEntry("getObjectDictionaryAttributes", "GET /poc/v1/objects/{objectId}/attributes")
            .containsEntry("saveSpatialModelRegistration", "PUT /poc/v1/assets/{assetId}/versions/{version}/spatial-registration")
            .containsEntry("listAccessUsers", "GET /poc/v1/admin/users")
            .containsEntry("updateProjectMemberRoles", "PUT /poc/v1/project-members/{accountId}/roles")
            .containsEntry("archiveRegistryObject", "DELETE /poc/v1/objects/{objectId}")
            .containsEntry("getAssetStorageStatus", "GET /poc/v1/assets/storage-status")
            .containsEntry("convertOsgbAsset", "POST /poc/v1/assets/{assetId}/versions/{version}/convert-osgb")
            .containsEntry("listIntegrations", "GET /poc/v1/integrations")
            .containsEntry("saveIntegration", "PUT /poc/v1/integrations/{provider}")
            .containsEntry("testIntegration", "POST /poc/v1/integrations/{provider}/test")
            .containsEntry("searchOnlineGis", "POST /poc/v1/spatial/online-gis/search")
            .containsEntry("fetchOnlineGis", "POST /poc/v1/spatial/online-gis/fetch")
            .containsEntry("getAssetQuota", "GET /poc/v1/assets/quota")
            .containsEntry("createUploadSession", "POST /poc/v1/assets/upload-sessions")
            .containsEntry("getUploadSession", "GET /poc/v1/assets/upload-sessions/{sessionId}")
            .containsEntry("addUploadSessionFiles", "POST /poc/v1/assets/upload-sessions/{sessionId}/files")
            .containsEntry("uploadSessionChunk", "PUT /poc/v1/assets/upload-sessions/{sessionId}/files/{fileKey}/chunks/{chunkIndex}")
            .containsEntry("commitUploadSession", "POST /poc/v1/assets/upload-sessions/{sessionId}/commit")
            .containsEntry("abortUploadSession", "DELETE /poc/v1/assets/upload-sessions/{sessionId}")
            .containsEntry("readAssetBundleEntry", "GET /poc/v1/assets/{assetId}/versions/{version}/entries/{fileKey}")
            .containsEntry("processSpatialAsset", "POST /poc/v1/assets/{assetId}/versions/{version}/process-spatial")
            .containsEntry("listFacilityZones", "GET /poc/v1/objects/zones")
            .containsEntry("saveFacilityZoneProfile", "PUT /poc/v1/objects/zones/{objectId}")
            .containsEntry("getFacilityZoneMappings", "GET /poc/v1/scenes/facility-zone-mappings")
            .containsEntry("publishFacilityZoneMappings", "PUT /poc/v1/scenes/facility-zone-mappings")
            .containsEntry("getObjectSpatialResult", "GET /poc/v1/spatial-results")
            .containsEntry("getProjectSetupDraft", "GET /poc/v1/project-setup/draft")
            .containsEntry("saveProjectSetupDraft", "PUT /poc/v1/project-setup/draft")
            .containsEntry("deleteProjectSetupDraft", "DELETE /poc/v1/project-setup/draft")
            .containsEntry("replayTelemetry", "POST /poc/v1/iot/telemetry-replays")
            .containsEntry("listMeasurementPoints", "GET /poc/v1/measurement-points")
            .containsEntry("listProjectAuditEvents", "GET /poc/v1/project-audit-events")
            .containsEntry("listBindingRevisions", "GET /poc/v1/iot/twin-bindings/{bindingId}/revisions")
            .containsEntry("listProjectMembers", "GET /poc/v1/project-members")
            .containsEntry("grantProjectMember", "POST /poc/v1/project-members")
            .containsEntry("revokeProjectMember", "DELETE /poc/v1/project-members/{accountId}")
            .containsEntry("getProjectSetup","GET /poc/v1/project-setup")
            .containsEntry("previewProjectSetup","POST /poc/v1/project-setup/preview")
            .containsEntry("publishProjectSetup","POST /poc/v1/project-setup/publications")
            .containsEntry("previewFloodGridSetup", "POST /poc/v1/project-setup/flood-grid/preview")
            .containsEntry("publishFloodGridSetup", "POST /poc/v1/project-setup/flood-grid/publications")
            .containsEntry("listRuns", "GET /poc/v1/runs")
            .containsEntry("listModelJobs", "GET /poc/v1/models/jobs")
            .containsEntry("listTwinGroups", "GET /poc/v1/twins/groups")
            .containsEntry("listSceneVersions", "GET /poc/v1/scenes")
            .containsEntry("listReadyResults", "GET /poc/v1/results")
            .containsEntry("listDictionaryVersions", "GET /poc/v1/dictionaries")
            .containsEntry("listIotTasks", "GET /poc/v1/iot/tasks")
            .containsEntry("unifyIotTwinBinding", "POST /poc/v1/iot/twin-bindings:unify")
            .containsEntry("authLogin", "POST /poc/v1/auth/login")
            .containsEntry("authLogout", "POST /poc/v1/auth/logout")
            .containsEntry("getAuthSession", "GET /poc/v1/auth/me")
            .containsEntry("getPublicationDetails", "GET /poc/v1/publications/{publicationId}/versions/{version}/details")
            .containsEntry("listProjects", "GET /poc/v1/projects")
            .containsEntry("createProject", "POST /poc/v1/projects")
            .containsEntry("uploadAsset", "PUT /poc/v1/assets/{assetId}/versions/{version}")
            .containsEntry("createIotProduct", "POST /poc/v1/iot/products")
            .containsEntry("listIotTemplates", "GET /poc/v1/iot/templates")
            .containsEntry("publishIotTemplate", "POST /poc/v1/iot/templates")
            .containsEntry("listPlans", "GET /poc/v1/plans")
            .containsEntry("createPlan", "POST /poc/v1/plans");

        String apiPackage = ImportsApi.class.getPackageName();
        String resourcePattern = "classpath*:" + apiPackage.replace('.', '/') + "/*Api.class";
        var resolver = new PathMatchingResourcePatternResolver();
        var environment = new MockEnvironment();
        Map<String, String> actual = new HashMap<>();
        for (Resource resource : resolver.getResources(resourcePattern)) {
            String filename = resource.getFilename();
            Class<?> api = Class.forName(apiPackage + "." + filename.substring(0, filename.length() - 6));
            RequestMapping prefix = AnnotatedElementUtils.findMergedAnnotation(api, RequestMapping.class);
            assertThat(prefix).as("class-level mapping for %s", api.getSimpleName()).isNotNull();
            assertThat(prefix.path()).hasSize(1);
            String generatedBasePath = environment.resolveRequiredPlaceholders(prefix.path()[0]);
            for (var method : api.getDeclaredMethods()) {
                RequestMapping mapping = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
                if (mapping != null) {
                    assertThat(mapping.method()).hasSize(1);
                    assertThat(mapping.path()).hasSize(1);
                    String route = mapping.method()[0].name() + " " + generatedBasePath + mapping.path()[0];
                    assertThat(actual.put(method.getName(), route)).as("duplicate operation %s", method.getName()).isNull();
                }
            }
        }
        assertThat(actual).containsExactlyInAnyOrderEntriesOf(expected);
    }

    @Test
    void acceptsEachOfTheTwoRegistryPreviewRequestShapes() throws Exception {
        assertThat(ImportsApi.class.getMethod("previewImport", PreviewImportRequest.class)).isNotNull();
        var direct = json.readValue("""
            {"rows":[{"rowNo":3,"objectId":"ENT-01","parentId":"FAC-001","kind":"entrance","name":"北入口"}]}
            """, PreviewImportRequest.class);
        var withTemplate = json.readValue("""
            {"templateRef":{"templateId":"REG-FACILITY","version":"1"},
             "sourceRows":[{"rowNo":3,"values":{"设备或对象编号":"ENT-01"}}]}
            """, PreviewImportRequest.class);

        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            assertThat(validator.validate(direct)).isEmpty();
            assertThat(validator.validate(withTemplate)).isEmpty();
        }
        assertThat(direct.rows()).hasSize(1);
        assertThat(direct.templateRef()).isNull();
        assertThat(direct.sourceRows()).isNull();
        assertThat(withTemplate.rows()).isNull();
        assertThat(withTemplate.templateRef()).isNotNull();
        assertThat(withTemplate.sourceRows()).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{}",
        "{\"rows\":null}",
        "{\"sourceRows\":[]}",
        "{\"templateRef\":{\"templateId\":\"REG-FACILITY\",\"version\":\"1\"}}",
        "{\"rows\":[],\"templateRef\":{\"templateId\":\"REG-FACILITY\",\"version\":\"1\"},\"sourceRows\":[]}",
        "{\"rows\":[],\"sourceRows\":null}",
        "{\"rows\":[],\"extra\":null}"
    })
    void rejectsRequestsOutsideTheRegistryPreviewUnion(String body) {
        assertThatThrownBy(() -> json.readValue(body, PreviewImportRequest.class))
            .isInstanceOf(JsonProcessingException.class);
    }

    @Test
    void displaySampleDistinguishesMissingNullAndZero() throws Exception {
        String request = """
            {"sceneId":"SCN-W","sceneVersion":"1","gridVersion":"G-W1","site":"fixed","resultId":"RES-W01",
             "samples":[{"simulationTime":"2026-11-16T08:30:00+08:00","objectId":"ENT-01","unit":"m"%s}]}
            """;
        assertThatThrownBy(() -> json.readValue(request.formatted(""), VerifyDisplayRequest.class))
            .isInstanceOf(JsonProcessingException.class)
            .hasMessageContaining("displayValue");

        var masked = json.readValue(request.formatted(",\"displayValue\":null"), VerifyDisplayRequest.class);
        var dry = json.readValue(request.formatted(",\"displayValue\":0"), VerifyDisplayRequest.class);

        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            assertThat(validator.validate(masked)).isEmpty();
            assertThat(validator.validate(dry)).isEmpty();
        }
        DisplayCheckSample maskedSample = masked.samples().getFirst();
        assertThat(maskedSample.displayValue()).isNull();
        assertThat(dry.samples().getFirst().displayValue()).isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void generatedResultRecordAllowsExplicitNullButRequiresTheKey() throws Exception {
        String value = """
            {"resultId":"RES-W01","objectId":"ENT-01","simulationTime":"2026-11-16T08:30:00+08:00",
             "gridVersion":"G-W1","quantity":"depth","sourceValue":null,"sourceUnit":"m","displayUnit":"m",
             "quality":"noData","indexLabel":"row=1,col=1"%s}
            """;
        assertThatThrownBy(() -> json.readValue(value.formatted(""), Sample.class))
            .isInstanceOf(JsonProcessingException.class)
            .hasMessageContaining("displayValue");

        var masked = json.readValue(value.formatted(",\"displayValue\":null"), Sample.class);
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            assertThat(factory.getValidator().validate(masked)).isEmpty();
        }
        assertThat(masked.sourceValue()).isNull();
        assertThat(masked.displayValue()).isNull();
    }

    @Test
    void conditionOperatorUsesTheContractSymbol() throws Exception {
        var operator = json.readValue("\">=\"", OperatorEnum.class);
        assertThat(json.writeValueAsString(operator)).isEqualTo("\">=\"");
    }
}
