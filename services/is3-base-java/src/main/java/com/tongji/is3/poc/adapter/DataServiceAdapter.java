package com.tongji.is3.poc.adapter;

import com.tongji.is3.poc.registry.OfficialHistory;

import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.CatalogAsset;
import com.tongji.is3.poc.generated.model.FileMeta;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.AbstractResource;
import org.springframework.core.io.Resource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Service
public class DataServiceAdapter {
    private static final long MAX_UPLOAD_BYTES = 64L * 1024 * 1024;
    private static final Set<String> ALLOWED_SCOPES = Set.of("shared", "project", "private");
    private static final String SELECT_FIELDS = """
        SELECT asset_id, version, media_type, byte_size, sha256, storage_key, scope, source_filename,
               folder_path, tags_json, deleted_at
        FROM asset_version WHERE project_id = ?
        """;
    private static final Pattern BYTE_RANGE = Pattern.compile("^bytes=([0-9]*)-([0-9]*)$");

    private static final ObjectMapper METADATA_JSON = new ObjectMapper();
    private final VerifiedRangeCache rangeCache = new VerifiedRangeCache();
    private final JdbcTemplate jdbc;
    private final Path sampleRoot;
    private final Path officialRoot;
    private final Path uploadRoot;
    private final OfficialHistory history;
    private final String bucket;
    private final S3Client s3;

    public DataServiceAdapter(JdbcTemplate jdbc, String sampleRoot, String mode, String endpoint, String bucket,
                              String region) {
        this(jdbc, sampleRoot, mode, endpoint, bucket, region, "");
    }

    public DataServiceAdapter(JdbcTemplate jdbc, String sampleRoot, String mode, String endpoint, String bucket,
                              String region, String officialRoot) {
        this(jdbc, sampleRoot, endpoint, bucket, region, officialRoot, new OfficialHistory(jdbc, mode, false));
    }

    @Autowired
    public DataServiceAdapter(JdbcTemplate jdbc, @Value("${is3.assets.sample-root:/samples/files}") String sampleRoot,
                              @Value("${is3.assets.s3-endpoint:${S3_ENDPOINT:}}") String endpoint,
                              @Value("${is3.assets.bucket:}") String bucket,
                              @Value("${is3.assets.s3-region:us-east-1}") String region,
                              @Value("${is3.seed.official-case-root:}") String officialRoot, OfficialHistory history) {
        this.jdbc = jdbc;
        this.sampleRoot = Path.of(sampleRoot).toAbsolutePath().normalize();
        this.officialRoot = officialRoot.isBlank() ? null : Path.of(officialRoot).toAbsolutePath().normalize();
        this.uploadRoot = Path.of(System.getProperty("java.io.tmpdir"), "is3-uploaded-assets").toAbsolutePath().normalize();
        this.history = history;
        this.bucket = bucket;
        if (bucket.isBlank()) {
            s3 = null;
        } else {
            var builder = S3Client.builder().httpClientBuilder(UrlConnectionHttpClient.builder()
                    .connectionTimeout(Duration.ofSeconds(5)).socketTimeout(Duration.ofSeconds(60)))
                .region(Region.of(region)).forcePathStyle(true)
                .overrideConfiguration(config -> config.apiCallAttemptTimeout(Duration.ofMinutes(10))
                    .apiCallTimeout(Duration.ofMinutes(20)));
            if (!endpoint.isBlank()) {
                builder.endpointOverride(URI.create(endpoint))
                    .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                    .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                    .serviceConfiguration(config -> config.chunkedEncodingEnabled(false));
            }
            s3 = builder.build();
        }
    }

    @PostConstruct
    void initializeStorage() {
        if (s3 != null) ensureBucket();
    }

    private void ensureBucket() {
        try {
            s3.headBucket(request -> request.bucket(bucket));
        } catch (S3Exception missing) {
            if (missing.statusCode() != 404) throw missing;
            try {
                s3.createBucket(request -> request.bucket(bucket));
            } catch (S3Exception race) {
                if (race.statusCode() != 409) throw race;
            }
            s3.headBucket(request -> request.bucket(bucket));
        }
    }

    public record StorageStatus(String backend, String bucket, boolean healthy, long s3ObjectCount,
                                long legacyLocalCount) {}

    public StorageStatus storageStatus(SessionIdentity identity) {
        requireProjectAssetGrant(identity);
        boolean healthy = true;
        if (s3 != null) {
            try {
                s3.headBucket(request -> request.bucket(bucket));
            } catch (SdkException unavailable) {
                healthy = false;
            }
        }
        var counts = jdbc.queryForObject("""
            SELECT count(DISTINCT storage_key) FILTER (WHERE storage_key LIKE 's3:%'),
                   count(*) FILTER (WHERE storage_key LIKE 'upload:%')
            FROM (
                SELECT storage_key FROM asset_version WHERE project_id=?
                UNION ALL SELECT storage_key FROM asset_bundle_entry WHERE project_id=?
            ) assets
            """, (row, index) -> new long[]{row.getLong(1), row.getLong(2)},
            identity.projectId(), identity.projectId());
        return new StorageStatus(s3 == null ? "local" : "s3", s3 == null ? null : bucket, healthy, counts[0], counts[1]);
    }

    public void requireS3Storage() {
        if (s3 == null) throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "尚未配置 S3 资产存储");
    }

    public String migrateLocalAsset(String projectId, Asset asset) {
        requireS3Storage();
        String key = objectKey(projectId, asset.id(), asset.version(), asset.sha256());
        try (var verified = verify(asset)) {
            putS3(key, verified.path(), asset.mediaType(), asset.sha256());
            return "s3:" + key;
        } catch (IOException | SdkException failure) {
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "资产迁移写入暂不可用");
        }
    }

    @PreDestroy
    public void closeStore() {
        rangeCache.close();
        if (s3 != null) {
            s3.close();
        }
    }

    public Asset requireAsset(SessionIdentity identity, String assetId, String version) {
        return requireCatalogRow(identity, assetId, version).asset();
    }

    public CatalogAsset catalogAsset(SessionIdentity identity, String assetId, String version) {
        return requireCatalogRow(identity, assetId, version).metadata();
    }

    public record ScenePreview(Asset compressed, long decodedBytes) {}

    /** Derivatives inherit the source scope and are addressed by its immutable digest. */
    public Optional<ScenePreview> scenePreview(Asset source) {
        if (!source.sha256().matches("[a-f0-9]{64}")) return Optional.empty();
        String relative = "model-previews/" + source.sha256();
        Path receipt = sampleRoot.resolve(relative + ".json");
        if (!Files.isRegularFile(receipt)) return Optional.empty();
        try {
            var metadata = new com.fasterxml.jackson.databind.ObjectMapper().readTree(receipt.toFile());
            String digest = metadata.path("sha256").asText();
            long bytes = metadata.path("bytes").asLong(), decoded = metadata.path("modelBytes").asLong();
            if (!source.sha256().equals(metadata.path("sourceSha256").asText()) || !digest.matches("[a-f0-9]{64}")
                || bytes < 1 || bytes >= source.bytes() || decoded < 20 || decoded > MAX_UPLOAD_BYTES) return Optional.empty();
            return Optional.of(new ScenePreview(new Asset(source.id(),source.version(),"model/gltf-binary",bytes,digest,
                "sample:"+relative+".glb.gz",source.scope()),decoded));
        } catch (IOException malformed) {
            return Optional.empty();
        }
    }

    public Optional<String> readableFilename(SessionIdentity identity, String assetId, String version) {
        try {
            return Optional.ofNullable(requireCatalogRow(identity, assetId, version).metadata().fileName());
        } catch (PlatformException error) {
            int status = error.status().value();
            if (status == 403 || status == 404) return Optional.empty();
            throw error;
        }
    }

    private CatalogRow requireCatalogRow(SessionIdentity identity, String assetId, String version) {
        requireProjectAssetGrant(identity);
        var row = jdbc.query(SELECT_FIELDS + " AND deleted_at IS NULL AND asset_id = ? AND version = ?", DataServiceAdapter::mapCatalogRow,
            identity.projectId(), assetId, version).stream().findFirst().orElseThrow(DataServiceAdapter::notFound);
        if (!readable(row.asset(), history.allows(identity.projectId()))) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "资产范围与当前访问会话不符");
        }
        return row;
    }

    /** Fixed registry entry used by the platform to resolve capability metadata within a project. */
    public Optional<Asset> projectSetup(String projectId, String version) {
        boolean allowHistory = history.allows(projectId);
        return jdbc.query(SELECT_FIELDS + " AND deleted_at IS NULL AND asset_id = 'PROJECT-SETUP' AND version = ?",
            DataServiceAdapter::mapAsset, projectId, version).stream().filter(asset -> readable(asset, allowHistory)).findFirst();
    }

    public List<CatalogAsset> openAssets(SessionIdentity identity, String assetId) {
        return openAssets(identity, assetId, false);
    }

    public List<CatalogAsset> openAssets(SessionIdentity identity, String assetId, boolean deletedOnly) {
        requireProjectAssetGrant(identity);
        if (deletedOnly && !identity.roles().contains("project_admin")) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "只有工程管理员可以查看回收站");
        }
        String filter = deletedOnly ? " AND deleted_at IS NOT NULL" : " AND deleted_at IS NULL";
        boolean allowHistory = history.allows(identity.projectId());
        if (assetId == null) {
            return jdbc.query(SELECT_FIELDS + filter + " ORDER BY asset_id, version", DataServiceAdapter::mapCatalogRow,
                    identity.projectId()).stream().filter(row -> readable(row.asset(), allowHistory))
                .map(CatalogRow::metadata).toList();
        }
        List<CatalogRow> candidates = jdbc.query(SELECT_FIELDS + filter + " AND asset_id = ? ORDER BY version", DataServiceAdapter::mapCatalogRow,
            identity.projectId(), assetId);
        if (candidates.isEmpty()) {
            throw notFound();
        }
        List<CatalogAsset> shared = candidates.stream()
            .filter(row -> readable(row.asset(), allowHistory)
                && ("shared".equals(row.asset().scope()) || "sandbox".equals(row.asset().scope())))
            .map(CatalogRow::metadata).toList();
        if (shared.isEmpty()) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "该资产未授予共享访问");
        }
        return shared;
    }

    public VerifiedAsset verify(Asset asset) {
        Path temp = null;
        try {
            temp = Files.createTempFile("is3-verified-asset-", ".bin");
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long written = 0;
            try (var input = new DigestInputStream(source(asset), digest); var output = Files.newOutputStream(temp)) {
                byte[] buffer = new byte[64 * 1024];
                for (int count; (count = input.read(buffer)) != -1;) {
                    written += count;
                    if (written > asset.bytes()) {
                        throw integrity();
                    }
                    output.write(buffer, 0, count);
                }
            }
            if (written != asset.bytes()
                || !HexFormat.of().formatHex(digest.digest()).equalsIgnoreCase(asset.sha256())) {
                throw integrity();
            }
            return new VerifiedAsset(asset, temp);
        } catch (PlatformException exception) {
            delete(temp);
            throw exception;
        } catch (IOException | software.amazon.awssdk.core.exception.SdkException exception) {
            delete(temp);
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "资产存储暂不可访问");
        } catch (NoSuchAlgorithmException error) {
            delete(temp);
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    public FileMeta uploadAsset(SessionIdentity identity, String assetId, String version, Resource body,
                                String mediaType, String scope) {
        return storeAsset(identity, assetId, version, body, mediaType, scope, null, false).asset().metadata();
    }

    public CatalogAsset uploadAsset(SessionIdentity identity, String assetId, String version, Resource body,
                                    String mediaType, String scope, String filename) {
        return storeAsset(identity, assetId, version, body, mediaType, scope, filename, false).metadata();
    }

    public CatalogAsset uploadBytes(SessionIdentity identity, String assetId, String version, byte[] bytes,
                                    String mediaType, String scope, String filename) {
        return storeAsset(identity, assetId, version, new org.springframework.core.io.ByteArrayResource(bytes),
            mediaType, scope, filename, false).metadata();
    }

    public record StoredBlob(String storageKey, long byteSize, String sha256) {}

    public StoredBlob storeBlob(SessionIdentity identity, String assetId, String version, Path verifiedFile, String mediaType) {
        requireProjectAssetGrant(identity);
        String cleanType = (mediaType == null || mediaType.isBlank()) ? "application/octet-stream" : mediaType.strip();
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long written = 0;
            try (var input = new DigestInputStream(Files.newInputStream(verifiedFile), digest)) {
                byte[] buffer = new byte[64 * 1024];
                for (int count; (count = input.read(buffer)) != -1;) {
                    written += count;
                }
            }
            String sha256 = HexFormat.of().formatHex(digest.digest());
            String projectDigest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(identity.projectId().getBytes(StandardCharsets.UTF_8))).substring(0, 16);
            String relativeKey = projectDigest + "/" + sha256;
            String storageKey;
            if (s3 != null) {
                String key = objectKey(identity.projectId(), assetId, version, sha256);
                putS3(key, verifiedFile, cleanType, sha256);
                storageKey = "s3:" + key;
            } else {
                writeUploadedFile(relativeKey, verifiedFile);
                storageKey = "upload:" + relativeKey;
            }
            return new StoredBlob(storageKey, written, sha256);
        } catch (IOException | software.amazon.awssdk.core.exception.SdkException exception) {
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "资产存储写入暂不可用");
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    public VerifiedAsset verifyBlob(String assetId, String version, String mediaType, long bytes,
                                    String sha256, String storageKey, String scope) {
        return verify(new Asset(assetId, version, mediaType, bytes, sha256, storageKey, scope));
    }

    public long projectUsedBytes(String projectId) {
        Long assetBytes = jdbc.queryForObject(
            "SELECT COALESCE(SUM(byte_size), 0) FROM asset_version WHERE project_id = ?", Long.class, projectId);
        Long entryBytes = jdbc.queryForObject(
            "SELECT COALESCE(SUM(byte_size), 0) FROM asset_bundle_entry WHERE project_id = ?", Long.class, projectId);
        return (assetBytes == null ? 0L : assetBytes) + (entryBytes == null ? 0L : entryBytes);
    }

    public int projectAssetCount(String projectId) {
        Integer count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM asset_version WHERE project_id = ?", Integer.class, projectId);
        return count == null ? 0 : count;
    }

    public Path uploadRootDir() {
        return uploadRoot;
    }

    public FileMeta storeModelOutput(SessionIdentity identity, String assetId, String version, Resource body, Asset source) {
        Asset current = requireAsset(identity, source.id(), source.version());
        if (!current.equals(source)) throw integrity();
        return storeAsset(identity, assetId, version, body, "model/gltf-binary", current.scope(), null, true).asset().metadata();
    }

    private CatalogRow storeAsset(SessionIdentity identity, String assetId, String version, Resource body,
                                  String mediaType, String scope, String filename, boolean derived) {
        requireProjectAssetGrant(identity);
        if (assetId == null || assetId.isBlank() || version == null || version.isBlank() || body == null) {
            throw new PlatformException(422, "INVALID_ASSET", "资产编号、版本号与文件内容均为必填项");
        }
        String cleanId = assetId.strip();
        String cleanVer = version.strip();
        String cleanType = (mediaType == null || mediaType.isBlank()) ? "application/octet-stream" : mediaType.strip();
        String cleanScope = (scope == null || scope.isBlank()) ? "shared" : scope.strip();
        String cleanFilename = filename == null ? null : filename.strip();
        if (cleanFilename != null && !validFilename(cleanFilename)) {
            throw new PlatformException(422, "INVALID_ASSET", "请填写不含路径的原文件名", List.of("fileName"));
        }
        if (!ALLOWED_SCOPES.contains(cleanScope) && !(derived && "sandbox".equals(cleanScope))) {
            throw new PlatformException(422, "INVALID_ASSET", "不支持的资产访问范围：" + cleanScope);
        }
        Path temp = null;
        try {
            temp = Files.createTempFile("is3-upload-asset-", ".bin");
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long written = 0;
            try (var input = new DigestInputStream(body.getInputStream(), digest); var output = Files.newOutputStream(temp)) {
                byte[] buffer = new byte[64 * 1024];
                for (int count; (count = input.read(buffer)) != -1;) {
                    written += count;
                    if (written > MAX_UPLOAD_BYTES) {
                        throw new PlatformException(422, "ASSET_TOO_LARGE", "单文件大小超出 64 MiB 限制");
                    }
                    output.write(buffer, 0, count);
                }
            }
            String sha256 = HexFormat.of().formatHex(digest.digest());
            String projectDigest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(identity.projectId().getBytes(StandardCharsets.UTF_8))).substring(0, 16);
            String relativeKey = projectDigest + "/" + sha256;
            var existing = jdbc.query(SELECT_FIELDS + " AND asset_id = ? AND version = ?", DataServiceAdapter::mapCatalogRow,
                identity.projectId(), cleanId, cleanVer).stream().findFirst();
            if (existing.isPresent()) {
                Asset current = existing.get().asset();
                if (existing.get().deletedAt() != null) {
                    throw new PlatformException(409, "ASSET_DELETED", "此文件版本在回收站中，请先恢复");
                }
                if (current.bytes() == written && current.sha256().equalsIgnoreCase(sha256)
                    && (!derived || current.scope().equals(cleanScope) && current.mediaType().equals(cleanType))) {
                    if (current.storageKey().equals("upload:" + relativeKey)) {
                        writeUploadedFile(relativeKey, temp);
                    } else if (current.storageKey().startsWith("s3:")) {
                        putS3(current.storageKey().substring(3), temp, current.mediaType(), sha256);
                    }
                    return existing.get();
                }
                throw new PlatformException(409, "VERSION_CONFLICT", "同名资产版本已存在且内容不一致，请递增版本号");
            }
            String storageKey;
            if (s3 != null) {
                String key = objectKey(identity.projectId(), cleanId, cleanVer, sha256);
                putS3(key, temp, cleanType, sha256);
                storageKey = "s3:" + key;
            } else {
                writeUploadedFile(relativeKey, temp);
                storageKey = "upload:" + relativeKey;
            }
            int inserted = jdbc.update("""
                INSERT INTO asset_version (project_id, asset_id, version, media_type, byte_size, sha256, storage_key, scope, source_filename)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (project_id, asset_id, version) DO NOTHING
                """, identity.projectId(), cleanId, cleanVer, cleanType, written, sha256, storageKey, cleanScope, cleanFilename);
            if (inserted == 0) {
                var record = requireCatalogRow(identity, cleanId, cleanVer);
                Asset winner = record.asset();
                if (winner.bytes() == written && winner.sha256().equalsIgnoreCase(sha256)
                    && (!derived || winner.scope().equals(cleanScope) && winner.mediaType().equals(cleanType))) {
                    return record;
                }
                throw new PlatformException(409, "VERSION_CONFLICT", "同名资产版本已存在且内容不一致，请递增版本号");
            }
            var asset = new Asset(cleanId, cleanVer, cleanType, written, sha256, storageKey, cleanScope);
            return new CatalogRow(asset, cleanFilename, "/", List.of(), null);
        } catch (IOException | software.amazon.awssdk.core.exception.SdkException exception) {
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "资产存储写入暂不可用");
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        } finally {
            delete(temp);
        }
    }

    private void writeUploadedFile(String relativeKey, Path verified) throws IOException {
        Path target = uploadRoot.resolve(relativeKey);
        Files.createDirectories(target.getParent());
        // 在目标卷内准备完整文件，再替换目录项，读取方不会看到半写入的内容。
        Path staged = Files.createTempFile(target.getParent(), ".upload-", ".part");
        try {
            Files.copy(verified, staged, StandardCopyOption.REPLACE_EXISTING);
            Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            delete(staged);
        }
    }

    private static String objectKey(String project, String id, String version, String sha256) {
        return "projects/" + keySegment(project) + "/assets/" + keySegment(id) + "/"
            + keySegment(version) + "/" + sha256;
    }

    private static String keySegment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private void putS3(String key, Path verified, String mediaType, String sha256) throws IOException {
        requireS3Storage();
        long bytes = Files.size(verified);
        byte[] digest;
        try {
            var md5 = MessageDigest.getInstance("MD5");
            try (var in = new DigestInputStream(Files.newInputStream(verified), md5)) {
                in.transferTo(java.io.OutputStream.nullOutputStream());
            }
            digest = md5.digest();
        } catch (NoSuchAlgorithmException disabled) {
            throw new IllegalStateException("MD5 不可用，无法核对 S3 单次写入", disabled);
        }
        var expectedETag = HexFormat.of().formatHex(digest);
        var response = s3.putObject(req -> req.bucket(bucket).key(key).contentType(mediaType)
            .contentMD5(Base64.getEncoder().encodeToString(digest)).metadata(Map.of("sha256", sha256)),
            RequestBody.fromFile(verified));
        var head = s3.headObject(req -> req.bucket(bucket).key(key));
        if (head.contentLength() != bytes || !sha256.equals(head.metadata().get("sha256"))
            || response.eTag() == null || !response.eTag().replace("\"", "").equalsIgnoreCase(expectedETag)
            || !response.eTag().equals(head.eTag())) {
            throw integrity();
        }
    }

    public VerifiedAsset verifyRange(String project, Asset asset) {
        return rangeCache.acquire(project, asset, () -> fingerprint(asset), () -> verify(asset));
    }

    public long rangeCacheHits() { return rangeCache.stats().hits(); }
    public long rangeVerifiedBytes() { return rangeCache.stats().verifiedBytes(); }

    private Path localSource(Asset asset) throws IOException {
        String storage = asset.storageKey();
        Path base;
        if (storage.startsWith("upload:")) {
            base = uploadRoot;
        } else if (storage.startsWith("sample:") || storage.startsWith("official:")) {
            if (!history.hasLocalLibrary()) throw new PlatformException(403, "FORBIDDEN_SCOPE", "未开启历史样板库");
            base = storage.startsWith("sample:") ? sampleRoot : officialRoot;
        } else return null;
        if (base == null || !Files.isDirectory(base)) throw notFound();
        Path root = base.toRealPath();
        Path file = root.resolve(storage.substring(storage.indexOf(':') + 1)).normalize();
        if (!file.startsWith(root) || !Files.isRegularFile(file)) throw notFound();
        Path real = file.toRealPath();
        if (!real.startsWith(root)) throw notFound();
        return real;
    }

    private String fingerprint(Asset asset) {
        try {
            Path local = localSource(asset);
            if (local != null) {
                try {
                    var a = Files.readAttributes(local, "unix:dev,ino,size,ctime,lastModifiedTime");
                    return local + "|" + a.get("dev") + "|" + a.get("ino") + "|" + a.get("size")
                        + "|" + a.get("ctime") + "|" + a.get("lastModifiedTime");
                } catch (UnsupportedOperationException ignored) {
                    return null;
                }
            }
            if (s3 == null) return null;
            String storage = asset.storageKey();
            String key = storage.startsWith("s3:") ? storage.substring(3) : storage;
            var head = s3.headObject(req -> req.bucket(bucket).key(key));
            return head.eTag() == null ? null : head.eTag() + "|" + head.versionId() + "|" + head.contentLength() + "|" + head.lastModified();
        } catch (S3Exception error) {
            if (error.statusCode() == 404) throw notFound();
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "暂时无法核对资产版本");
        } catch (IOException | software.amazon.awssdk.core.exception.SdkException error) {
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "暂时无法核对资产版本");
        }
    }

    private InputStream source(Asset asset) throws IOException {
        Path local = localSource(asset);
        if (local != null) return Files.newInputStream(local);
        String storage = asset.storageKey();
        if (s3 == null) {
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "尚未配置资产存储");
        }
        String key = storage.startsWith("s3:") ? storage.substring(3) : storage;
        try {
            return s3.getObject(request -> request.bucket(bucket).key(key));
        } catch (S3Exception error) {
            if (error.statusCode() == 404) {
                throw notFound();
            }
            throw error;
        }
    }

    private static boolean readable(Asset asset, boolean allowHistory) {
        if (!allowHistory && (asset.storageKey().startsWith("sample:") || asset.storageKey().startsWith("official:"))) {
            return false;
        }
        return switch (asset.scope()) {
            case "shared", "project", "private" -> true;
            case "sandbox" -> allowHistory;
            default -> false;
        };
    }

    private static void requireProjectAssetGrant(SessionIdentity identity) {
        // Current asset metadata has no object-link column, so access requires the full project grant.
        if (!identity.allObjects()) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "资产需要项目级授权");
        }
    }

    private static Asset mapAsset(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        return new Asset(row.getString("asset_id"), row.getString("version"), row.getString("media_type"),
            row.getLong("byte_size"), row.getString("sha256"), row.getString("storage_key"), row.getString("scope"));
    }

    private static CatalogRow mapCatalogRow(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        try {
            List<String> tags = METADATA_JSON.readValue(row.getString("tags_json"), new com.fasterxml.jackson.core.type.TypeReference<>() {});
            return new CatalogRow(mapAsset(row, index), row.getString("source_filename"), row.getString("folder_path"),
                tags, row.getObject("deleted_at", OffsetDateTime.class));
        } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
            throw new IllegalStateException("资产标签数据格式无效", malformed);
        }
    }

    public static boolean validFilename(String name) {
        return !name.isBlank() && name.codePointCount(0, name.length()) <= 255
            && !name.equals(".") && !name.equals("..") && name.indexOf('/') < 0 && name.indexOf('\\') < 0
            && name.codePoints().noneMatch(Character::isISOControl);
    }

    private record CatalogRow(Asset asset, String originalName, String folderPath, List<String> tags, OffsetDateTime deletedAt) {
        private CatalogAsset metadata() {
            var name = originalName;
            String key = asset.storageKey();
            if (name == null && (key.startsWith("sample:") || key.startsWith("official:"))) {
                String basename = key.substring(Math.max(key.indexOf(':'), key.lastIndexOf('/')) + 1);
                if (validFilename(basename)) name = basename;
            }
            var metadata = asset.metadata();
            return new CatalogAsset(metadata.assetId(), metadata.version(), metadata.byteSize(), metadata.sha256(),
                metadata.mediaType(), name, folderPath, tags, deletedAt);
        }
    }

    public record Asset(String id, String version, String mediaType, long bytes, String sha256, String storageKey,
                        String scope) {
        private FileMeta metadata() {
            if (bytes > Integer.MAX_VALUE) {
                throw new PlatformException(422, "ASSET_TOO_LARGE", "资产长度超出目录契约支持的范围");
            }
            return new FileMeta(id, version, (int) bytes, sha256, mediaType);
        }
    }

    public record Range(long start, long end) {
        public long length() {
            return end - start + 1;
        }
    }

    public static Optional<Range> range(String header, long size) {
        if (header == null) {
            return Optional.of(new Range(0, size - 1));
        }
        var match = BYTE_RANGE.matcher(header.strip());
        if (!match.matches() || size == 0) {
            return Optional.empty();
        }
        try {
            if (match.group(1).isEmpty()) {
                long suffixLength = Long.parseLong(match.group(2));
                return suffixLength == 0 ? Optional.empty()
                    : Optional.of(new Range(size - Math.min(suffixLength, size), size - 1));
            }
            long start = Long.parseLong(match.group(1));
            long end = match.group(2).isEmpty() ? size - 1 : Math.min(Long.parseLong(match.group(2)), size - 1);
            return end < start ? Optional.empty() : Optional.of(new Range(start, end));
        } catch (NumberFormatException error) {
            return Optional.empty();
        }
    }

    public static final class VerifiedAsset implements AutoCloseable {
        private final Asset asset;
        private final Path path;
        private final Runnable release;
        private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
        VerifiedAsset(Asset asset, Path path) { this(asset, path, () -> delete(path)); }
        VerifiedAsset(Asset asset, Path path, Runnable release) {
            this.asset = asset;
            this.path = path;
            this.release = release;
        }
        public Asset asset() { return asset; }
        public Path path() { return path; }

        public Resource asResource(Range range) {
            return new AbstractResource() {
                @Override
                public String getDescription() {
                    return asset.id() + " version " + asset.version();
                }

                @Override
                public long contentLength() {
                    return range.length();
                }

                @Override
                public InputStream getInputStream() throws IOException {
                    InputStream stream = Files.newInputStream(path);
                    try {
                        stream.skipNBytes(range.start());
                        return new SliceStream(stream, range.length());
                    } catch (IOException error) {
                        stream.close();
                        throw error;
                    }
                }
            };
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) release.run();
        }
    }

    private static final class SliceStream extends FilterInputStream {
        private long remaining;

        private SliceStream(InputStream stream, long remaining) {
            super(stream);
            this.remaining = remaining;
        }

        @Override
        public int read() throws IOException {
            if (remaining == 0) {
                return -1;
            }
            int value = in.read();
            if (value != -1) {
                remaining--;
            }
            return value;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            if (remaining == 0) {
                return -1;
            }
            int read = in.read(bytes, offset, (int) Math.min(length, remaining));
            if (read != -1) {
                remaining -= read;
            }
            return read;
        }
    }

    private static void delete(Path file) {
        if (file != null) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException cleanupFailure) {
                file.toFile().deleteOnExit();
            }
        }
    }

    private static PlatformException notFound() {
        return new PlatformException(404, "NOT_FOUND", "未找到指定资产版本");
    }

    private static PlatformException integrity() {
        return new PlatformException(422, "ASSET_INTEGRITY_MISMATCH", "资产字节数或 SHA-256 不匹配");
    }
}
