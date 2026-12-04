package com.tongji.is3.poc.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.auth.SessionIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

@Component
public final class HttpCommandExecutor {
    private final IdempotencyAspect idempotency;
    private final AuditEventStore audit;
    private final ObjectMapper json;

    public HttpCommandExecutor(IdempotencyAspect idempotency, AuditEventStore audit, ObjectMapper json) {
        this.idempotency = idempotency;
        this.audit = audit;
        this.json = json;
    }

    public <T> ResponseEntity<T> execute(HttpServletRequest request, String operation, Class<T> responseType,
                                         Function<T, String> resourceReference, Supplier<ResponseEntity<T>> action) {
        SessionIdentity session = SessionIdentity.require(request);
        var keys = Collections.list(request.getHeaders(OriginalCommandBody.KEY_HEADER));
        if (keys.size() != 1) {
            throw new PlatformException(400, "INVALID_REQUEST", "A single Idempotency-Key header is required");
        }
        String targetPath = request.getRequestURI().substring(request.getContextPath().length());
        var key = new IdempotencyAspect.CommandKey(session.projectId(), session.principal(), operation,
            keys.getFirst(), targetPath);
        byte[] original = (byte[]) request.getAttribute(OriginalCommandBody.REQUEST_ATTRIBUTE);
        var outcome = idempotency.execute(key, original, () -> {
            long started = System.nanoTime();
            ResponseEntity<T> response = action.get();
            T body = response.getBody();
            if (body == null || !response.getStatusCode().is2xxSuccessful()) {
                throw new IllegalStateException("Platform commands must return a successful JSON response or throw");
            }
            String reference = resourceReference.apply(body);
            int code = response.getStatusCode().value();
            var details = json.createObjectNode()
                .put("path", key.targetPath())
                .put("idemKey", key.idempotencyKey())
                .put("status", code)
                .put("elapsedMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            audit.append(key.projectId(), reference == null ? key.targetPath() : reference, key.principal(), operation, details);
            return new IdempotencyAspect.Outcome(code, json.valueToTree(body), reference);
        });
        return ResponseEntity.status(outcome.status()).contentType(MediaType.APPLICATION_JSON)
            .body(json.convertValue(outcome.body(), responseType));
    }
}
