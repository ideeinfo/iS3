package com.tongji.is3.poc.duty;

import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.DemoClockProvider;
import com.tongji.is3.poc.generated.model.PubState;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/poc/v1/emergency")
class EmergencyController {
    private final EmergencyCases cases;
    private final PublicationService publications;
    private final NotificationChannels channels;
    private final DemoClockProvider clock;

    EmergencyController(EmergencyCases cases, PublicationService publications, NotificationChannels channels,
                        DemoClockProvider clock) {
        this.cases = cases;
        this.publications = publications;
        this.channels = channels;
        this.clock = clock;
    }

    @GetMapping("/events")
    List<EmergencyCases.Event> listEmergencyEvents(HttpServletRequest request, @RequestParam(defaultValue = "operational") String mode) {
        return cases.list(SessionIdentity.require(request), mode);
    }

    @GetMapping("/analysis-sources")
    List<EmergencyCases.AnalysisSource> listEmergencyAnalysisSources(HttpServletRequest request,
                                                                    @RequestParam(defaultValue = "operational") String mode) {
        return cases.analysisSources(SessionIdentity.require(request), mode);
    }

    @PostMapping("/events")
    @ResponseStatus(HttpStatus.CREATED)
    EmergencyCases.Event createEmergencyEvent(HttpServletRequest request, @RequestBody EmergencyCases.NewEvent body) {
        return cases.create(SessionIdentity.require(request), body);
    }

    @GetMapping("/events/{eventId}/plots")
    List<EmergencyCases.Plot> listEmergencyPlots(HttpServletRequest request, @PathVariable String eventId,
                                                 @RequestParam(defaultValue = "operational") String mode) {
        return cases.plots(SessionIdentity.require(request), eventId, mode);
    }

    @PostMapping("/events/{eventId}/plots")
    @ResponseStatus(HttpStatus.CREATED)
    EmergencyCases.Plot createEmergencyPlot(HttpServletRequest request, @PathVariable String eventId,
                                             @RequestBody EmergencyCases.NewPlot body) {
        return cases.addPlot(SessionIdentity.require(request), eventId, body);
    }

    @GetMapping("/channels")
    List<NotificationChannels.Available> listEmergencyChannels(HttpServletRequest request) {
        return channels.available(SessionIdentity.require(request).projectId());
    }

    @GetMapping("/events/{eventId}/publications")
    List<PubState> listEmergencyPublications(HttpServletRequest request, @PathVariable String eventId,
                                            @RequestParam(defaultValue = "operational") String mode) {
        return publications.forEvent(SessionIdentity.require(request),eventId,mode,
            clock.businessTime(request.getHeader(DemoClockProvider.HEADER)));
    }

    @PostMapping("/publications/{publicationId}/versions/{version}/dispatch")
    @ResponseStatus(HttpStatus.ACCEPTED)
    NotificationOutbox.Delivery dispatchEmergencyNotification(HttpServletRequest request,
                                                               @PathVariable String publicationId, @PathVariable String version) {
        return publications.dispatchOperational(SessionIdentity.require(request),publicationId,version);
    }

    @PostMapping("/publications/{publicationId}/versions/{version}/exercise")
    PubState dispatchEmergencyExercise(HttpServletRequest request, @PathVariable String publicationId,
                                       @PathVariable String version) {
        return publications.dispatchExercise(SessionIdentity.require(request),publicationId,version,
            clock.businessTime(request.getHeader(DemoClockProvider.HEADER)));
    }

    @GetMapping("/publications/{publicationId}/versions/{version}/delivery")
    PublicationService.OperationalReceipt getEmergencyNotificationDelivery(HttpServletRequest request,
                                                                          @PathVariable String publicationId,
                                                                          @PathVariable String version) {
        return publications.operationalReceipt(SessionIdentity.require(request),publicationId,version);
    }

    @PutMapping("/publications/{publicationId}/versions/{version}/confirmation")
    NotificationOutbox.Delivery confirmEmergencyNotification(HttpServletRequest request,
                                                              @PathVariable String publicationId, @PathVariable String version,
                                                              @RequestBody Confirmation body) {
        return publications.confirmOperational(SessionIdentity.require(request),publicationId,version,body.reference());
    }

    record Confirmation(String reference) {}
}
