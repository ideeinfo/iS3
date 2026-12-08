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
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;

@RestController
public class IotController implements IotApi, ObservationsApi {
    private final TwinIotUnifyService service;
    private final HttpCommandExecutor commands;
    private final HttpServletRequest request;
    private final com.tongji.is3.poc.registry.ProjectAuditQueries audit;

    public IotController(TwinIotUnifyService service, HttpCommandExecutor commands, HttpServletRequest request, com.tongji.is3.poc.registry.ProjectAuditQueries audit) {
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
    public ResponseEntity<List<Observation>> queryObservations(String pointId, OffsetDateTime from, OffsetDateTime to) {
        return ResponseEntity.ok(service.query(SessionIdentity.require(request), pointId, from, to));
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
        return ResponseEntity.ok(service.readWorkspace(SessionIdentity.require(request)));
    }

    @Override
    public ResponseEntity<UnifyIotTwinBindingResult> unifyIotTwinBinding(UnifyIotTwinBindingRequest input) {
        return ResponseEntity.ok(service.unify(SessionIdentity.require(request), input));
    }
}
