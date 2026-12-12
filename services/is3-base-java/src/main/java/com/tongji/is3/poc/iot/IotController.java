package com.tongji.is3.poc.iot;

import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.HttpCommandExecutor;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.api.IotApi;
import com.tongji.is3.poc.generated.api.ObservationsApi;
import com.tongji.is3.poc.generated.model.ActivateBindings201Response;
import com.tongji.is3.poc.generated.model.ActivateBindingsRequest;
import com.tongji.is3.poc.generated.model.CreateIotProductRequest;
import com.tongji.is3.poc.generated.model.IngestObservation200Response;
import com.tongji.is3.poc.generated.model.IotTaskRecord;
import com.tongji.is3.poc.generated.model.IotTaskRequest;
import com.tongji.is3.poc.generated.model.IotTwinProduct;
import com.tongji.is3.poc.generated.model.IotTwinWorkspace;
import com.tongji.is3.poc.generated.model.Observation;
import com.tongji.is3.poc.generated.model.PreviewTelemetry200Response;
import com.tongji.is3.poc.generated.model.PreviewTelemetryRequest;
import com.tongji.is3.poc.generated.model.Raw;
import com.tongji.is3.poc.generated.model.Template;
import com.tongji.is3.poc.generated.model.UnifyIotTwinBindingRequest;
import com.tongji.is3.poc.generated.model.UnifyIotTwinBindingResult;
import com.tongji.is3.poc.generated.model.UpsertIotTask200Response;
import com.tongji.is3.poc.generated.model.IotMeasurementVersion;
import com.tongji.is3.poc.generated.model.IotProductDefinition;
import com.tongji.is3.poc.generated.model.RegisterIotDevice;
import com.tongji.is3.poc.generated.model.IotDevice;
import com.tongji.is3.poc.generated.model.IotDeviceChannel;
import com.tongji.is3.poc.generated.model.IotChannelCommandResult;
import com.tongji.is3.poc.generated.model.ChangeIotDeviceSource;
import com.tongji.is3.poc.generated.model.SetIotWireChannel;
import com.tongji.is3.poc.generated.model.SaveIotChannelDraft;
import com.tongji.is3.poc.generated.model.IotTrialBatch;
import com.tongji.is3.poc.generated.model.IotTrialResults;
import com.tongji.is3.poc.generated.model.ActivateIotChannel;
import com.tongji.is3.poc.generated.model.IotChannelChange;
import com.tongji.is3.poc.generated.model.FacilityZoneBindingState;
import com.tongji.is3.poc.generated.model.SaveFacilityZoneBindings;
import com.tongji.is3.poc.generated.model.LegacyDeviceChannel;
import com.tongji.is3.poc.generated.model.PointLocation;
import com.tongji.is3.poc.generated.model.SavePointLocation;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;

@RestController
public class IotController implements IotApi, ObservationsApi {
    private final TwinIotUnifyService service;
    private final IotDefinitions definitions;
    private final IotDeviceChannels channels;
    private final IotFacilityZoneBindings facilityBindings;
    private final PointLocationStore pointLocations;
    private final HttpCommandExecutor commands;
    private final HttpServletRequest request;
    private final com.tongji.is3.poc.registry.ProjectAuditQueries audit;

    public IotController(TwinIotUnifyService service, IotDefinitions definitions, IotDeviceChannels channels,
                         IotFacilityZoneBindings facilityBindings, PointLocationStore pointLocations,
                         HttpCommandExecutor commands, HttpServletRequest request, com.tongji.is3.poc.registry.ProjectAuditQueries audit) {
        this.definitions = definitions;
        this.channels = channels;
        this.facilityBindings = facilityBindings;
        this.pointLocations = pointLocations;
        this.audit = audit;
        this.service = service;
        this.commands = commands;
        this.request = request;
    }

    @Override
    public ResponseEntity<com.tongji.is3.poc.generated.model.BindingRevisionPage> listBindingRevisions(String bindingId, Integer offset, Integer limit) {
        return ResponseEntity.ok(audit.revisions(SessionIdentity.require(request), bindingId, offset, limit));
    }

    @Override
    public ResponseEntity<PreviewTelemetry200Response> previewTelemetry(PreviewTelemetryRequest input) {
        return ResponseEntity.ok(service.preview(SessionIdentity.require(request), input));
    }

    @Override
    public ResponseEntity<ActivateBindings201Response> activateBindings(String key, ActivateBindingsRequest input) {
        SessionIdentity identity = SessionIdentity.require(request);
        service.requirePreviewScope(identity, input.previewId());
        return commands.execute(request, "activateBindings", ActivateBindings201Response.class,
            result -> result.templateId() + ":" + result.version(),
            () -> ResponseEntity.status(HttpStatus.CREATED).body(service.activate(identity, input.previewId())));
    }

    @Override
    public ResponseEntity<IngestObservation200Response> ingestObservation(Raw input) {
        SessionIdentity session = SessionIdentity.require(request);
        String receipt = request.getHeader("X-Is3-Gateway-Received-At");
        try {
            OffsetDateTime received = receipt == null ? null : OffsetDateTime.parse(receipt);
            return ResponseEntity.ok(service.ingest(session, input, received));
        } catch (DateTimeParseException error) {
            throw new PlatformException(422, "INVALID_TELEMETRY", "网关接收时间格式有误");
        }
    }

    @Override
    public ResponseEntity<IngestObservation200Response> replayTelemetry(Raw input) {
        return ResponseEntity.ok(service.ingest(SessionIdentity.require(request), input, null));
    }

    @Override
    public ResponseEntity<List<Observation>> queryObservations(String pointId, OffsetDateTime from, OffsetDateTime to,
            String deviceId, String channel, Boolean includeExcluded) {
        return ResponseEntity.ok(service.query(SessionIdentity.require(request), pointId, from, to, deviceId, channel, Boolean.TRUE.equals(includeExcluded)));
    }

    @Override
    public ResponseEntity<List<IotTaskRecord>> listIotTasks() {
        return ResponseEntity.ok(service.listTasks(SessionIdentity.require(request)));
    }

    @Override
    public ResponseEntity<UpsertIotTask200Response> upsertIotTask(String key, IotTaskRequest input) {
        return commands.execute(request, "upsertIotTask", UpsertIotTask200Response.class,
            UpsertIotTask200Response::taskCode,
            () -> ResponseEntity.ok(service.upsertTask(SessionIdentity.require(request), input)));
    }

    @Override
    public ResponseEntity<List<Template>> listIotTemplates() {
        return ResponseEntity.ok(service.listTemplates(SessionIdentity.require(request)));
    }

    @Override
    public ResponseEntity<Template> publishIotTemplate(Template input) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.registerTemplate(SessionIdentity.require(request), input));
    }

    @Override
    public ResponseEntity<IotTwinProduct> createIotProduct(CreateIotProductRequest input) {
        return ResponseEntity.status(HttpStatus.CREATED)
            .body(service.createProduct(SessionIdentity.require(request), input));
    }

    @Override
    public ResponseEntity<IotTwinWorkspace> getIotTwinWorkspace() {
        var identity = SessionIdentity.require(request);
        var workspace = service.readWorkspace(identity);
        return ResponseEntity.ok(new IotTwinWorkspace(workspace.products(), workspace.bindings(),
            workspace.channelBindings(), pointLocations.list(identity)));
    }

    @Override
    public ResponseEntity<PointLocation> savePointLocation(String pointId, SavePointLocation input) {
        return ResponseEntity.ok(pointLocations.save(SessionIdentity.require(request), pointId, input));
    }

    @Override
    public ResponseEntity<UnifyIotTwinBindingResult> unifyIotTwinBinding(UnifyIotTwinBindingRequest input) {
        return ResponseEntity.ok(service.unify(SessionIdentity.require(request), input));
    }

    @Override
    public ResponseEntity<List<IotMeasurementVersion>> listMeasurementVersions() {
        return ResponseEntity.ok(definitions.measurements(SessionIdentity.require(request)));
    }

    @Override
    public ResponseEntity<IotMeasurementVersion> publishMeasurementVersion(String key, IotMeasurementVersion input) {
        return commands.execute(request, "publishMeasurementVersion", IotMeasurementVersion.class,
            result -> result.measurementCode() + ":" + result.version(),
            () -> ResponseEntity.status(HttpStatus.CREATED).body(definitions.publishMeasurement(SessionIdentity.require(request), input)));
    }

    @Override
    public ResponseEntity<List<IotProductDefinition>> listProductVersions() {
        return ResponseEntity.ok(definitions.products(SessionIdentity.require(request)));
    }

    @Override
    public ResponseEntity<IotProductDefinition> publishProductVersion(String key, IotProductDefinition input) {
        return commands.execute(request, "publishProductVersion", IotProductDefinition.class,
            result -> result.productId() + ":" + result.version(),
            () -> ResponseEntity.status(HttpStatus.CREATED).body(definitions.publishProduct(SessionIdentity.require(request), input)));
    }

    @Override
    public ResponseEntity<List<IotDevice>> listIotDevices() {
        return ResponseEntity.ok(channels.devices(SessionIdentity.require(request)));
    }

    @Override
    public ResponseEntity<IotDevice> registerDevice(String key, RegisterIotDevice input) {
        return commands.execute(request, "registerDevice", IotDevice.class, IotDevice::deviceId,
            () -> ResponseEntity.status(HttpStatus.CREATED).body(channels.register(SessionIdentity.require(request), input)));
    }

    @Override
    public ResponseEntity<List<LegacyDeviceChannel>> listLegacyDeviceChannels() {
        return ResponseEntity.ok(channels.legacyChannels(SessionIdentity.require(request)));
    }

    @Override
    public ResponseEntity<FacilityZoneBindingState> getFacilityZoneBindings() {
        return ResponseEntity.ok(facilityBindings.read(SessionIdentity.require(request)));
    }

    @Override
    public ResponseEntity<FacilityZoneBindingState> saveFacilityZoneBindings(String key, SaveFacilityZoneBindings input) {
        return commands.execute(request, "saveFacilityZoneBindings", FacilityZoneBindingState.class,
            FacilityZoneBindingState::facilityId,
            () -> ResponseEntity.ok(facilityBindings.save(SessionIdentity.require(request), input)));
    }

    @Override
    public ResponseEntity<List<IotDeviceChannel>> listDeviceChannels(String device, String point, String measurement) {
        return ResponseEntity.ok(channels.channels(SessionIdentity.require(request), device, point, measurement));
    }

    @Override
    public ResponseEntity<IotChannelCommandResult> configureDeviceSource(String deviceId, String key, ChangeIotDeviceSource input) {
        return commands.execute(request, "configureDeviceSource", IotChannelCommandResult.class,
            IotChannelCommandResult::resourceId,
            () -> ResponseEntity.ok(channels.configureSource(SessionIdentity.require(request), deviceId, input)));
    }

    @Override
    public ResponseEntity<IotChannelCommandResult> assignWireChannel(UUID id, String key, SetIotWireChannel input) {
        return commands.execute(request, "assignWireChannel", IotChannelCommandResult.class,
            IotChannelCommandResult::resourceId,
            () -> ResponseEntity.ok(channels.assignWire(SessionIdentity.require(request), id, input)));
    }

    @Override
    public ResponseEntity<IotChannelCommandResult> saveChannelDraft(UUID id, String key, SaveIotChannelDraft input) {
        return commands.execute(request, "saveChannelDraft", IotChannelCommandResult.class,
            IotChannelCommandResult::resourceId,
            () -> ResponseEntity.ok(channels.saveDraft(SessionIdentity.require(request), id, input)));
    }

    @Override
    public ResponseEntity<IotTrialResults> trialChannelGroups(String key, IotTrialBatch input) {
        return commands.execute(request, "trialChannelGroups", IotTrialResults.class,
            result -> "iot-channel-trial:" + input.inputSHA256(),
            () -> ResponseEntity.ok(channels.trial(SessionIdentity.require(request), input)));
    }

    @Override
    public ResponseEntity<IotChannelCommandResult> activateChannelRevision(UUID id, String key, ActivateIotChannel input) {
        return commands.execute(request, "activateChannelRevision", IotChannelCommandResult.class,
            IotChannelCommandResult::resourceId,
            () -> ResponseEntity.ok(channels.activate(SessionIdentity.require(request), id, input)));
    }

    @Override
    public ResponseEntity<IotChannelCommandResult> stopChannelCollection(UUID id, String key, IotChannelChange input) {
        return commands.execute(request, "stopChannelCollection", IotChannelCommandResult.class,
            IotChannelCommandResult::resourceId,
            () -> ResponseEntity.ok(channels.stop(SessionIdentity.require(request), id, input)));
    }
}
