package com.tongji.is3.poc.adapter.data;

import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.generated.api.AssetsApi;
import com.tongji.is3.poc.generated.api.OpenApi;
import com.tongji.is3.poc.generated.model.AddUploadSessionFilesRequest;
import com.tongji.is3.poc.generated.model.AssetQuota;
import com.tongji.is3.poc.generated.model.CatalogAsset;
import com.tongji.is3.poc.generated.model.ConvertOsgbAssetRequest;
import com.tongji.is3.poc.generated.model.ConvertOsgbAssetResponse;
import com.tongji.is3.poc.generated.model.CreateUploadSessionRequest;
import com.tongji.is3.poc.generated.model.ProcessSpatialAssetRequest;
import com.tongji.is3.poc.generated.model.ProcessSpatialAssetResponse;
import com.tongji.is3.poc.generated.model.UploadSessionFileState;
import com.tongji.is3.poc.generated.model.UploadSessionState;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.zip.GZIPOutputStream;

@RestController
public class AssetController implements AssetsApi, OpenApi {
    private final HttpServletRequest request;
    private final DataServiceAdapter assets;
    private final UploadSessionService uploads;
    private final SpatialAssetProcessor spatialProcessor;
    private final OsgbConversionService osgbConverter;

    public AssetController(HttpServletRequest request, DataServiceAdapter assets,
                           UploadSessionService uploads, SpatialAssetProcessor spatialProcessor) {
        this(request, assets, uploads, spatialProcessor, null);
    }

    @Autowired
    public AssetController(HttpServletRequest request, DataServiceAdapter assets,
                           UploadSessionService uploads, SpatialAssetProcessor spatialProcessor,
                           OsgbConversionService osgbConverter) {
        this.request = request;
        this.assets = assets;
        this.uploads = uploads;
        this.spatialProcessor = spatialProcessor;
        this.osgbConverter = osgbConverter;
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
            .varyBy(HttpHeaders.ACCEPT, HttpHeaders.ACCEPT_ENCODING)
            .contentType(MediaType.APPLICATION_OCTET_STREAM)
            .contentLength(range.length());
        if (header != null) {
            response.header(HttpHeaders.CONTENT_RANGE, "bytes " + range.start() + "-" + range.end() + "/" + asset.bytes());
        }
        if (preview != null) response.contentType(MediaType.parseMediaType("model/gltf-binary"))
            .header(HttpHeaders.CONTENT_ENCODING, "gzip")
            .header("X-IS3-Model-Bytes", Long.toString(preview.decodedBytes()));
        if (header == null && preview == null && acceptsGzip(request.getHeader(HttpHeaders.ACCEPT_ENCODING))
            && acceptsGrid(accept)) {
            byte[] encoded = compressGrid(verified);
            if (encoded != null) {
                return response.header(HttpHeaders.CONTENT_ENCODING, "gzip").contentLength(encoded.length)
                    .body(new ByteArrayResource(encoded));
            }
        }
        return response.body(verified.asResource(range));
    }

    private static boolean acceptsGrid(String accept) {
        if (accept == null) return false;
        try {
            return MediaType.parseMediaTypes(accept).stream().anyMatch(type ->
                type.equalsTypeAndSubtype(MediaType.TEXT_PLAIN) && type.getQualityValue() > 0);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static boolean acceptsGzip(String encodings) {
        if (encodings == null) return false;
        for (String entry : encodings.split(",")) {
            String[] parts = entry.strip().split("\\s*;\\s*", -1);
            if (!"gzip".equalsIgnoreCase(parts[0])) continue;
            if (parts.length == 1) return true;
            if (parts.length != 2 || !parts[1].matches("(?i)q=(0(\\.[0-9]{0,3})?|1(\\.0{0,3})?)")) return false;
            return Double.parseDouble(parts[1].substring(2)) > 0;
        }
        return false;
    }

    // 仅压缩校验过的完整 ASC，大小上限与洪涝算子相同。压缩收益不足时直接读取原件。
    private static byte[] compressGrid(DataServiceAdapter.VerifiedAsset verified) {
        var asset = verified.asset();
        if (asset.bytes() < 4096 || asset.bytes() > 8L * 1024 * 1024
            || !("text/plain".equals(asset.mediaType()) || "application/octet-stream".equals(asset.mediaType()))) return null;
        try (var input = Files.newInputStream(verified.path())) {
            byte[] head = input.readNBytes(128);
            if (!new String(head, StandardCharsets.US_ASCII).stripLeading()
                .matches("(?is)ncols\\s+\\d+\\s+nrows\\s+\\d+\\s+.*")) return null;
            var bytes = new ByteArrayOutputStream();
            try (var gzip = new GZIPOutputStream(bytes, 16384)) {
                gzip.write(head);
                byte[] block = new byte[16384];
                for (int n; (n = input.read(block)) >= 0;) {
                    gzip.write(block, 0, n);
                    if (bytes.size() > 1024 * 1024) return null;
                }
            }
            return bytes.size() < asset.bytes() ? bytes.toByteArray() : null;
        } catch (IOException unavailable) {
            return null;
        }
    }

    @Override
    public ResponseEntity<CatalogAsset> uploadAsset(String assetId, String version, Resource body, String mediaType, String scope, String fileName) {
        return ResponseEntity.status(HttpStatus.CREATED)
            .body(assets.uploadAsset(SessionIdentity.require(request), assetId, version, body, mediaType, scope, fileName));
    }

    @Override
    public ResponseEntity<AssetQuota> getAssetQuota() {
        return ResponseEntity.ok(uploads.quota(SessionIdentity.require(request)));
    }

    @Override
    public ResponseEntity<UploadSessionState> createUploadSession(CreateUploadSessionRequest body) {
        return ResponseEntity.status(HttpStatus.CREATED)
            .body(uploads.createSession(SessionIdentity.require(request), body));
    }

    @Override
    public ResponseEntity<UploadSessionState> getUploadSession(String sessionId) {
        return ResponseEntity.ok(uploads.getSession(SessionIdentity.require(request), sessionId));
    }

    @Override
    public ResponseEntity<UploadSessionState> addUploadSessionFiles(String sessionId, AddUploadSessionFilesRequest body) {
        return ResponseEntity.ok(uploads.addFiles(SessionIdentity.require(request), sessionId, body));
    }

    @Override
    public ResponseEntity<UploadSessionFileState> uploadSessionChunk(
        String sessionId, String fileKey, Integer chunkIndex, Resource body, String xIS3ChunkSha256
    ) {
        return ResponseEntity.ok(uploads.uploadChunk(
            SessionIdentity.require(request), sessionId, fileKey, chunkIndex, body, xIS3ChunkSha256));
    }

    @Override
    public ResponseEntity<UploadSessionState> commitUploadSession(String sessionId) {
        return ResponseEntity.ok(uploads.commitSession(SessionIdentity.require(request), sessionId));
    }

    @Override
    public ResponseEntity<UploadSessionState> abortUploadSession(String sessionId) {
        return ResponseEntity.ok(uploads.abortSession(SessionIdentity.require(request), sessionId));
    }

    @Override
    public ResponseEntity<Resource> readAssetBundleEntry(String assetId, String version, String fileKey) {
        var entry = uploads.readBundleEntry(SessionIdentity.require(request), assetId, version, fileKey);
        var verified = entry.verified();
        RequestContextHolder.currentRequestAttributes().registerDestructionCallback(
            "verified-is3-bundle-entry-" + verified.path(), verified::close, RequestAttributes.SCOPE_REQUEST);
        var range = new DataServiceAdapter.Range(0, entry.byteSize() - 1);
        return ResponseEntity.ok()
            .cacheControl(CacheControl.maxAge(Duration.ofHours(1)).cachePrivate().immutable())
            .contentType(entry.mediaType())
            .contentLength(entry.byteSize())
            .body(verified.asResource(range));
    }

    @Override
    public ResponseEntity<ProcessSpatialAssetResponse> processSpatialAsset(
        String assetId, String version, ProcessSpatialAssetRequest body
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
            .body(spatialProcessor.process(SessionIdentity.require(request), assetId, version, body));
    }

    @Override
    public ResponseEntity<ConvertOsgbAssetResponse> convertOsgbAsset(
        String assetId, String version, ConvertOsgbAssetRequest body
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
            .body(osgbConverter.convert(SessionIdentity.require(request), assetId, version, body));
    }
}
