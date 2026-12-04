package com.tongji.is3.poc.adapter.data;

import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.generated.api.AssetsApi;
import com.tongji.is3.poc.generated.api.OpenApi;
import com.tongji.is3.poc.generated.model.CatalogAsset;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

import java.util.List;

@RestController
public class AssetController implements AssetsApi, OpenApi {
    private final HttpServletRequest request;
    private final DataServiceAdapter assets;

    public AssetController(HttpServletRequest request, DataServiceAdapter assets) {
        this.request = request;
        this.assets = assets;
    }

    @Override
    public ResponseEntity<List<CatalogAsset>> openAssets(String assetId) {
        return ResponseEntity.ok(assets.openAssets(SessionIdentity.require(request), assetId));
    }

    @Override
    public ResponseEntity<Resource> readFile(String assetId, String version, String header) {
        var identity = SessionIdentity.require(request);
        var asset = assets.requireAsset(identity, assetId, version);
        String accept = request.getHeader(HttpHeaders.ACCEPT);
        var preview = header == null && accept != null && accept.contains("model/gltf-binary")
            ? assets.scenePreview(asset).orElse(null) : null;
        if (preview != null) asset = preview.compressed();
        var range = DataServiceAdapter.range(header, asset.bytes()).orElse(null);
        if (range == null) {
            return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                .header(HttpHeaders.CONTENT_RANGE, "bytes */" + asset.bytes()).build();
        }
        var verified = header == null ? assets.verify(asset) : assets.verifyRange(identity.projectId(), asset);
        RequestContextHolder.currentRequestAttributes().registerDestructionCallback(
            "verified-is3-asset-" + verified.path(), verified::close, RequestAttributes.SCOPE_REQUEST);
        var response = ResponseEntity.status(header == null ? HttpStatus.OK : HttpStatus.PARTIAL_CONTENT)
            .header(HttpHeaders.ACCEPT_RANGES, "bytes")
            .header(HttpHeaders.VARY,HttpHeaders.ACCEPT)
            .contentType(MediaType.APPLICATION_OCTET_STREAM)
            .contentLength(range.length());
        if (header != null) {
            response.header(HttpHeaders.CONTENT_RANGE, "bytes " + range.start() + "-" + range.end() + "/" + asset.bytes());
        }
        if (preview != null) response.contentType(MediaType.parseMediaType("model/gltf-binary"))
            .header(HttpHeaders.CONTENT_ENCODING,"gzip")
            .header("X-IS3-Model-Bytes",Long.toString(preview.decodedBytes()));
        return response.body(verified.asResource(range));
    }

    @Override
    public ResponseEntity<CatalogAsset> uploadAsset(String assetId, String version, Resource body, String mediaType, String scope, String fileName) {
        return ResponseEntity.status(HttpStatus.CREATED)
            .body(assets.uploadAsset(SessionIdentity.require(request), assetId, version, body, mediaType, scope, fileName));
    }
}
