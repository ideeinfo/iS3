package com.tongji.is3.poc.duty;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.DemoClockProvider;
import com.tongji.is3.poc.common.HttpCommandExecutor;
import com.tongji.is3.poc.generated.api.PublicationsApi;
import com.tongji.is3.poc.generated.model.ApprovePublicationRequest;
import com.tongji.is3.poc.generated.model.DispatchSimulatedRequest;
import com.tongji.is3.poc.generated.model.Publication;
import com.tongji.is3.poc.generated.model.PublicationDetails;
import com.tongji.is3.poc.generated.model.PubState;
import com.tongji.is3.poc.generated.model.Receipt;
import com.tongji.is3.poc.generated.model.RevokePublicationRequest;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.jackson.JsonMixin;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.function.Supplier;

@RestController
public class PublicationController implements PublicationsApi {
    private final PublicationService publications;
    private final HttpCommandExecutor commands;
    private final DemoClockProvider clock;
    private final HttpServletRequest request;

    public PublicationController(PublicationService publications, HttpCommandExecutor commands,
                                 DemoClockProvider clock, HttpServletRequest request) {
        this.publications = publications;
        this.commands = commands;
        this.clock = clock;
        this.request = request;
    }

    @Override
    public ResponseEntity<PubState> draftPublication(String key, Publication input) {
        SessionIdentity session = session();
        session.requireObject(session.projectId(), input.objectId());
        return execute("draftPublication", () -> ResponseEntity.status(HttpStatus.CREATED)
            .body(publications.draft(session, input, exerciseTime())));
    }

    @Override
    public ResponseEntity<PubState> approvePublication(String id, String key, ApprovePublicationRequest input) {
        SessionIdentity session = session();
        publications.requireScope(session, id, input.version());
        return execute("approvePublication", () -> ResponseEntity.ok(publications.approve(session, id, input.version(), exerciseTime())));
    }

    @Override
    public ResponseEntity<PubState> dispatchSimulated(String id, String key, DispatchSimulatedRequest input) {
        SessionIdentity session = session();
        publications.requireScope(session, id, input.version());
        return execute("dispatchSimulated", () -> ResponseEntity.ok(publications.dispatch(session, id, input.version(), exerciseTime())));
    }

    @Override
    public ResponseEntity<PubState> recordReceipt(String id, String key, Receipt input) {
        SessionIdentity session = session();
        publications.requireScope(session, id, null);
        return execute("recordReceipt", () -> ResponseEntity.ok(publications.receipt(session, id, input, exerciseTime())));
    }

    @Override
    public ResponseEntity<PubState> revokePublication(String id, String key, RevokePublicationRequest input) {
        SessionIdentity session = session();
        publications.requireScope(session, id, input.version());
        return execute("revokePublication", () -> ResponseEntity.ok(
            publications.revoke(session, id, input.version(), input.reason(), exerciseTime())));
    }

    @Override
    public ResponseEntity<PubState> getPublication(String id) {
        return ResponseEntity.ok(publications.get(session(), id, exerciseTime()));
    }

    @Override
    public ResponseEntity<PublicationDetails> getPublicationDetails(String id, String version) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(publications.details(session(), id, version, exerciseTime()));
    }

    @JsonMixin({PublicationDetails.class, Receipt.class})
    @JsonInclude(JsonInclude.Include.NON_NULL)
    static class OmitAbsentDetailsFields {}

    private SessionIdentity session() {
        return SessionIdentity.require(request);
    }

    private Instant exerciseTime() {
        return clock.businessTime(request.getHeader(DemoClockProvider.HEADER));
    }

    private ResponseEntity<PubState> execute(String action, Supplier<ResponseEntity<PubState>> operation) {
        return commands.execute(request, action, PubState.class,
            result -> result.publicationId() + ":" + result.version(), operation);
    }
}
