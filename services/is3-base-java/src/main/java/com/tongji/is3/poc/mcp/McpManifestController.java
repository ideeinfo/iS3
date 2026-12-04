package com.tongji.is3.poc.mcp;

import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.HttpCommandExecutor;
import com.tongji.is3.poc.generated.api.BlueprintsApi;
import com.tongji.is3.poc.generated.api.McpApi;
import com.tongji.is3.poc.generated.model.CommitBlueprint201Response;
import com.tongji.is3.poc.generated.model.CommitBlueprintRequest;
import com.tongji.is3.poc.generated.model.DryRunBlueprint200Response;
import com.tongji.is3.poc.generated.model.McpCapabilityManifest;
import com.tongji.is3.poc.generated.model.TwinBlueprint;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class McpManifestController implements McpApi, BlueprintsApi {
    private final HttpServletRequest request;
    private final McpCatalog catalog;
    private final BlueprintCompiler compiler;
    private final HttpCommandExecutor commands;

    public McpManifestController(HttpServletRequest request, McpCatalog catalog, BlueprintCompiler compiler,
                                  HttpCommandExecutor commands) {
        this.request = request;
        this.catalog = catalog;
        this.compiler = compiler;
        this.commands = commands;
    }

    @Override
    public ResponseEntity<McpCapabilityManifest> getMcpCapabilityManifest() {
        SessionIdentity.require(request);
        return ResponseEntity.ok(catalog.manifest());
    }

    @Override
    public ResponseEntity<DryRunBlueprint200Response> dryRunBlueprint(TwinBlueprint blueprint) {
        return ResponseEntity.ok(compiler.dryRun(SessionIdentity.require(request), blueprint));
    }

    @Override
    public ResponseEntity<CommitBlueprint201Response> commitBlueprint(String blueprintId, String key,
                                                                         CommitBlueprintRequest body) {
        SessionIdentity identity = SessionIdentity.require(request);
        compiler.requireCommitScope(identity, blueprintId, body.version());
        return commands.execute(request, "commitBlueprint", CommitBlueprint201Response.class,
            CommitBlueprint201Response::blueprintId,
            () -> ResponseEntity.status(HttpStatus.CREATED).body(compiler.commit(identity, blueprintId, body)));
    }
}
