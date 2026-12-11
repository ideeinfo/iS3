package com.tongji.is3.poc.registry;

import com.fasterxml.jackson.databind.JsonNode;
import com.tongji.is3.poc.auth.SessionIdentity;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/poc/v1/objects")
class ObjectLifecycleController {
    private final ObjectLifecycle objects;

    ObjectLifecycleController(ObjectLifecycle objects) {
        this.objects = objects;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    ObjectLifecycle.Result createRegistryObject(HttpServletRequest request, @RequestBody JsonNode input) {
        return objects.create(SessionIdentity.require(request), input);
    }

    @PutMapping("/{objectId}")
    ObjectLifecycle.Result updateRegistryObject(HttpServletRequest request, @PathVariable String objectId,
                                                 @RequestBody JsonNode input) {
        return objects.update(SessionIdentity.require(request), objectId, input);
    }

    @GetMapping("/{objectId}/attributes")
    ResponseEntity<ObjectLifecycle.AttributeSet> getObjectDictionaryAttributes(HttpServletRequest request,
                                                                                @PathVariable String objectId) {
        return objects.attributes(SessionIdentity.require(request), objectId).map(ResponseEntity::ok)
            .orElseGet(() -> ResponseEntity.noContent().build());
    }

    @DeleteMapping("/{objectId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void archiveRegistryObject(HttpServletRequest request, @PathVariable String objectId,
                               @RequestParam(defaultValue = "false") boolean dryRun) {
        objects.archive(SessionIdentity.require(request), objectId, dryRun);
    }

    @PostMapping("/{objectId}/restore")
    ObjectLifecycle.Result restoreRegistryObject(HttpServletRequest request, @PathVariable String objectId) {
        return objects.restore(SessionIdentity.require(request), objectId);
    }
}
