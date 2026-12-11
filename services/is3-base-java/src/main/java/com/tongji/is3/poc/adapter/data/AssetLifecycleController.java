package com.tongji.is3.poc.adapter.data;

import com.fasterxml.jackson.databind.JsonNode;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.generated.model.CatalogAsset;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/poc/v1")
class AssetLifecycleController {
    private final DataServiceAdapter assets;
    private final AssetLifecycle lifecycle;
    private final AssetStorageMigration migration;

    AssetLifecycleController(DataServiceAdapter assets, AssetLifecycle lifecycle, AssetStorageMigration migration) {
        this.assets = assets;
        this.lifecycle = lifecycle;
        this.migration = migration;
    }

    @GetMapping("/assets")
    List<CatalogAsset> listProjectAssets(HttpServletRequest request,
                                        @RequestParam(defaultValue = "false") boolean deletedOnly) {
        return assets.openAssets(SessionIdentity.require(request), null, deletedOnly);
    }

    @GetMapping("/assets/folders")
    Folders listAssetFolders(HttpServletRequest request) {
        return new Folders(lifecycle.folders(SessionIdentity.require(request)));
    }

    @PostMapping("/assets/folders")
    @ResponseStatus(HttpStatus.CREATED)
    AssetLifecycle.Folder createAssetFolder(HttpServletRequest request, @RequestBody AssetLifecycle.FolderInput input) {
        return lifecycle.createFolder(SessionIdentity.require(request), input);
    }

    @PostMapping(value = "/assets", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    CatalogAsset createAsset(HttpServletRequest request, @RequestHeader("X-Asset-Id") String assetId,
                             @RequestHeader("X-Asset-Version") String version,
                             @RequestHeader(value = "X-Asset-Media-Type", required = false) String mediaType,
                             @RequestHeader(value = "X-Asset-Scope", required = false) String scope,
                             @RequestHeader(value = "X-Asset-Filename", required = false) String filename,
                             @RequestBody Resource bytes) {
        return assets.uploadAsset(SessionIdentity.require(request), assetId, version, bytes, mediaType, scope, filename);
    }

    @PatchMapping("/assets/{assetId}/versions/{version}")
    CatalogAsset updateAssetMetadata(HttpServletRequest request, @PathVariable String assetId, @PathVariable String version,
                                     @RequestBody JsonNode input) {
        return lifecycle.update(SessionIdentity.require(request), assetId, version, input);
    }

    @DeleteMapping("/assets/{assetId}/versions/{version}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void recycleAssetVersion(HttpServletRequest request, @PathVariable String assetId, @PathVariable String version,
                             @RequestParam(defaultValue = "false") boolean dryRun) {
        lifecycle.delete(SessionIdentity.require(request), assetId, version, dryRun);
    }

    @PostMapping("/assets/{assetId}/versions/{version}/restore")
    CatalogAsset restoreAssetVersion(HttpServletRequest request, @PathVariable String assetId, @PathVariable String version) {
        return lifecycle.restore(SessionIdentity.require(request), assetId, version);
    }

    @GetMapping("/assets/storage-status")
    DataServiceAdapter.StorageStatus getAssetStorageStatus(HttpServletRequest request) {
        return assets.storageStatus(SessionIdentity.require(request));
    }

    @PostMapping("/admin/storage/migrate-to-s3")
    AssetStorageMigration.Report migrateAssetsToS3(HttpServletRequest request,
                                                  @RequestParam(defaultValue = "false") boolean dryRun) {
        return migration.migrate(SessionIdentity.require(request), dryRun);
    }

    record Folders(List<AssetLifecycle.Folder> items) {}
}
