package com.tongji.is3.poc.registry;

import com.tongji.is3.poc.auth.SessionIdentity;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/poc/v1/assets/{assetId}/versions/{version}/spatial-registration")
class SpatialModelRegistrationController {
    private final SpatialModelRegistration registrations;

    SpatialModelRegistrationController(SpatialModelRegistration registrations) {
        this.registrations = registrations;
    }

    @GetMapping
    SpatialModelRegistration.Pose getSpatialModelRegistration(HttpServletRequest request, @PathVariable String assetId,
                                                               @PathVariable String version) {
        return registrations.get(SessionIdentity.require(request), assetId, version);
    }

    @PutMapping
    SpatialModelRegistration.Pose saveSpatialModelRegistration(HttpServletRequest request, @PathVariable String assetId,
                                                                @PathVariable String version,
                                                                @RequestBody SpatialModelRegistration.Change body) {
        return registrations.save(SessionIdentity.require(request), assetId, version, body);
    }
}
