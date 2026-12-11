package com.tongji.is3.poc.registry;

import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.PlatformException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/poc/v1/business-datasets")
class BusinessDataController {
    private final BusinessDataService data;

    BusinessDataController(BusinessDataService data) {
        this.data = data;
    }

    @GetMapping
    List<BusinessDataService.Dataset> listBusinessDatasets(HttpServletRequest request) {
        return data.list(SessionIdentity.require(request));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    BusinessDataService.Dataset createBusinessDataset(HttpServletRequest request, @RequestBody BusinessDataService.Dataset body) {
        return data.createDataset(SessionIdentity.require(request), body);
    }

    @GetMapping("/{datasetId}/rows")
    BusinessDataService.Page listBusinessDataRows(HttpServletRequest request, @PathVariable String datasetId,
                                                   @RequestParam String objectId, @RequestParam(required = false) String q,
                                                   @RequestParam(defaultValue = "0") int offset, @RequestParam(defaultValue = "50") int limit) {
        return data.page(SessionIdentity.require(request), datasetId, objectId, q, offset, limit);
    }

    @PostMapping("/{datasetId}/rows")
    @ResponseStatus(HttpStatus.CREATED)
    BusinessDataService.DataRow createBusinessDataRow(HttpServletRequest request, @PathVariable String datasetId,
                                                       @RequestBody BusinessDataService.Change body) {
        return data.createRow(SessionIdentity.require(request), datasetId, body);
    }

    @PutMapping("/{datasetId}/rows/{rowId}")
    BusinessDataService.DataRow updateBusinessDataRow(HttpServletRequest request, @PathVariable String datasetId,
                                                       @PathVariable UUID rowId, @RequestBody BusinessDataService.Change body) {
        return data.updateRow(SessionIdentity.require(request), datasetId, rowId, body);
    }

    @DeleteMapping("/{datasetId}/rows/{rowId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteBusinessDataRow(HttpServletRequest request, @PathVariable String datasetId, @PathVariable UUID rowId,
                               @RequestParam String objectId, @RequestParam long expectedRevision) {
        data.deleteRow(SessionIdentity.require(request), datasetId, rowId, objectId, expectedRevision);
    }

    @PostMapping(path = "/{datasetId}/imports", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    BusinessDataService.ImportResult importBusinessData(HttpServletRequest request, @PathVariable String datasetId,
                                                         @RequestParam String objectId, @RequestParam String format,
                                                         @RequestParam(defaultValue = "true") boolean dryRun,
                                                         @RequestParam(required = false) String expectedSha256) throws IOException {
        if (request.getContentLengthLong() > BusinessDataFiles.MAX_BYTES)
            throw new PlatformException(413, "DATA_IMPORT_LIMIT", "每次最多导入 2 MiB");
        var bytes = request.getInputStream().readNBytes(BusinessDataFiles.MAX_BYTES + 1);
        return data.importData(SessionIdentity.require(request), datasetId, objectId, format, dryRun, expectedSha256, bytes);
    }

    @GetMapping(path = "/{datasetId}/export", produces = "text/csv")
    ResponseEntity<byte[]> exportBusinessData(HttpServletRequest request, @PathVariable String datasetId,
                                               @RequestParam String objectId, @RequestParam(required = false) String q) {
        var csv = data.exportCsv(SessionIdentity.require(request), datasetId, objectId, q);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("text/csv; charset=UTF-8"))
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(datasetId + ".csv").build().toString())
            .body(csv);
    }
}
