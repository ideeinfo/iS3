package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.databind.*;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.jdbc.core.JdbcTemplate;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Set;

public final class SetupFixtures {
    private static final jakarta.validation.Validator VALIDATOR = jakarta.validation.Validation.buildDefaultValidatorFactory().getValidator();
    private SetupFixtures() {}

    public static ProjectSetupRegistry registry(JdbcTemplate jdbc, DataServiceAdapter assets, ObjectMapper json, Clock clock) {
        return new ProjectSetupRegistry(jdbc,assets,json,new AuditEventStore(jdbc,clock),clock,VALIDATOR, new com.tongji.is3.poc.analysis.SpatialAnalysis(jdbc, json, assets, "", ""));
    }

    public static void install(JdbcTemplate jdbc, DataServiceAdapter assets, ObjectMapper json, String project, String... cases) throws IOException {
        jdbc.update("INSERT INTO project (project_id,name) VALUES (?,?) ON CONFLICT (project_id) DO NOTHING",project,project);
        var doc=json.createObjectNode().put("schemaVersion",2);
        var all=doc.putArray("runs");
        for (String name : cases) {
            if ("replay".equals(name)) {
                all.addObject().putObject("body").put("serviceId","FILE-REPLAY").put("serviceVersion","1");
            } else {
                var setup=json.readTree(Path.of("../../samples/files/case-spatial",name,"project-setup.json").toFile());
                setup.path("runs").forEach(all::add);
                var workflow = Path.of("../../samples/files/case-spatial",name,"project-setup-duty.json");
                if (java.nio.file.Files.isRegularFile(workflow)) doc.set("workflows", json.readTree(workflow.toFile()).path("workflows"));
            }
        }
        assets.uploadAsset(new SessionIdentity(project,"fixture", Set.of("project_admin"),Set.of(),true),"PROJECT-SETUP","1",
            new ByteArrayResource(json.writeValueAsBytes(doc)),"application/json","project");
        ProjectSetupRegistry.adoptSeed(jdbc,project);
        new ProjectConfigurationRows(jdbc, json).importRevision(project, "1", doc);
    }
}
