package com.tongji.is3.poc.offline;

import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.DemoClockProvider;
import com.tongji.is3.poc.common.HttpCommandExecutor;
import com.tongji.is3.poc.generated.api.OfflineApi;
import com.tongji.is3.poc.generated.model.ModelPackage;
import com.tongji.is3.poc.generated.model.PrepareOfflineRequest;
import com.tongji.is3.poc.generated.model.Sync;
import com.tongji.is3.poc.generated.model.SyncState;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

@RestController
public class OfflineController implements OfflineApi {
    private final OfflinePackageService packages;
    private final SyncBatchService batches;
    private final HttpCommandExecutor commands;
    private final DemoClockProvider clock;
    private final HttpServletRequest request;

    public OfflineController(OfflinePackageService packages, SyncBatchService batches, HttpCommandExecutor commands,
                             DemoClockProvider clock, HttpServletRequest request) {
        this.packages = packages;
        this.batches = batches;
        this.commands = commands;
        this.clock = clock;
        this.request = request;
    }

    @Override
    public ResponseEntity<ModelPackage> prepareOffline(String key, PrepareOfflineRequest input) {
        SessionIdentity session = session();
        packages.requireScope(session, input.scope());
        return commands.execute(request, "prepareOffline", ModelPackage.class, ModelPackage::packageId,
            () -> ResponseEntity.status(HttpStatus.CREATED).body(packages.prepare(session, input, businessTime())));
    }

    @Override
    public ResponseEntity<SyncState> syncSelected(String key, Sync input) {
        SessionIdentity session = session();
        session.requireObject(session.projectId(), input.objectId());
        return commands.execute(request, "syncSelected", SyncState.class, SyncState::batchId,
            () -> ResponseEntity.accepted().body(batches.begin(session, input, businessTime())));
    }

    @Override
    public ResponseEntity<SyncState> putOfflineFile(String batchId, String assetId, String version, Resource body) {
        return ResponseEntity.ok(batches.put(session(), batchId, assetId, version, body, businessTime()));
    }

    @Override
    public ResponseEntity<SyncState> getOfflineStatus(String batchId) {
        return ResponseEntity.ok(batches.status(session(), batchId));
    }

    private SessionIdentity session() {
        return SessionIdentity.require(request);
    }

    private Instant businessTime() {
        return clock.businessTime(request.getHeader(DemoClockProvider.HEADER));
    }
}
