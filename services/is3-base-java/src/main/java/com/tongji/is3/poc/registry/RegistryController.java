package com.tongji.is3.poc.registry;

import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.HttpCommandExecutor;
import com.tongji.is3.poc.contract.PreviewImportRequest;
import com.tongji.is3.poc.generated.api.DictionariesApi;
import com.tongji.is3.poc.generated.api.ImportsApi;
import com.tongji.is3.poc.generated.api.ObjectsApi;
import com.tongji.is3.poc.generated.api.RegistryTemplatesApi;
import com.tongji.is3.poc.generated.model.CommitImport201Response;
import com.tongji.is3.poc.generated.model.CommitImportRequest;
import com.tongji.is3.poc.generated.model.FacilityZoneProfile;
import com.tongji.is3.poc.generated.model.ListedObject;
import com.tongji.is3.poc.generated.model.MetaDictionary;
import com.tongji.is3.poc.generated.model.Preview;
import com.tongji.is3.poc.generated.model.PublishDictionary201Response;
import com.tongji.is3.poc.generated.model.RegistryTemplate;
import com.tongji.is3.poc.generated.model.SaveFacilityZoneProfileRequest;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
public class RegistryController implements ObjectsApi, ImportsApi, RegistryTemplatesApi, DictionariesApi {
    private final HttpServletRequest request;
    private final RegistryService registry;
    private final FacilityZoneService zones;
    private final HttpCommandExecutor commands;

    public RegistryController(HttpServletRequest request, RegistryService registry,
                              FacilityZoneService zones, HttpCommandExecutor commands) {
        this.request = request;
        this.registry = registry;
        this.zones = zones;
        this.commands = commands;
    }

    @Override
    public ResponseEntity<List<ListedObject>> listObjects(String parentId, Boolean includeArchived) {
        return ResponseEntity.ok(registry.listObjects(identity(), parentId, Boolean.TRUE.equals(includeArchived)));
    }

    @Override
    public ResponseEntity<List<FacilityZoneProfile>> listFacilityZones(String facilityId) {
        return ResponseEntity.ok(zones.listZones(identity(), facilityId));
    }

    @Override
    public ResponseEntity<FacilityZoneProfile> saveFacilityZoneProfile(String objectId,
                                                                       SaveFacilityZoneProfileRequest body) {
        return ResponseEntity.ok(zones.saveProfile(identity(), objectId, body));
    }

    @Override
    public ResponseEntity<Preview> previewImport(PreviewImportRequest body) {
        return ResponseEntity.ok(registry.preview(identity(), body));
    }

    @Override
    public ResponseEntity<CommitImport201Response> commitImport(String previewId, String idemKey,
                                                                CommitImportRequest body) {
        SessionIdentity identity = identity();
        registry.requireCommitScope(identity, previewId, body.approvedRows());
        return commands.execute(request, "commitImport", CommitImport201Response.class,
            CommitImport201Response::batchId,
            () -> ResponseEntity.status(HttpStatus.CREATED).body(registry.commit(identity, previewId, body)));
    }

    @Override
    public ResponseEntity<RegistryTemplate> getRegistryTemplate(String templateId, String version) {
        return ResponseEntity.ok(registry.getTemplate(identity(), templateId, version));
    }

    @Override
    public ResponseEntity<RegistryTemplate> saveRegistryTemplate(String templateId, String version, RegistryTemplate body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(registry.saveTemplate(identity(), templateId, version, body));
    }

    @Override
    public ResponseEntity<List<MetaDictionary>> listDictionaryVersions() {
        return ResponseEntity.ok(registry.listPublishedDictionaries(identity()));
    }

    @Override
    public ResponseEntity<PublishDictionary201Response> publishDictionary(String idemKey, MetaDictionary body) {
        SessionIdentity identity = identity();
        return commands.execute(request, "publishDictionary", PublishDictionary201Response.class,
            PublishDictionary201Response::dictCode,
            () -> ResponseEntity.status(HttpStatus.CREATED).body(registry.publishDictionary(identity, body)));
    }

    private SessionIdentity identity() {
        return SessionIdentity.require(request);
    }
}
