package com.tongji.is3.poc.offline;

import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.adapter.DataServiceAdapter.Asset;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.FileMeta;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

@Component
public class OfflineFileStore {
    static final int MAX_FILE_BYTES = 8 * 1024 * 1024;
    private final JdbcTemplate jdbc;
    private final DataServiceAdapter assets;
    private final String bucket;
    private final S3Client s3;

    public OfflineFileStore(JdbcTemplate jdbc, DataServiceAdapter assets,
                            @Value("${is3.assets.s3-endpoint:${S3_ENDPOINT:}}") String endpoint,
                            @Value("${is3.assets.bucket:}") String bucket,
                            @Value("${is3.assets.s3-region:us-east-1}") String region) {
        this.jdbc = jdbc;
        this.assets = assets;
        this.bucket = bucket;
        if (bucket.isBlank()) {
            s3 = null;
        } else {
            var builder = S3Client.builder().httpClientBuilder(UrlConnectionHttpClient.builder())
                .region(Region.of(region)).forcePathStyle(true);
            if (!endpoint.isBlank()) {
                builder.endpointOverride(URI.create(endpoint))
                    .requestChecksumCalculation(software.amazon.awssdk.core.checksums.RequestChecksumCalculation.WHEN_REQUIRED)
                    .responseChecksumValidation(software.amazon.awssdk.core.checksums.ResponseChecksumValidation.WHEN_REQUIRED)
                    .serviceConfiguration(config -> config.chunkedEncodingEnabled(false));
            }
            s3 = builder.build();
        }
    }

    String verifyAndStore(String project, FileMeta meta, Resource body, String priorKey) {
        if (meta.byteSize() > MAX_FILE_BYTES) {
            throw tooLarge();
        }
        Path temp = null;
        try {
            var digest = digest();
            temp = Files.createTempFile("is3-vehicle-upload-", ".part");
            long bytes = 0;
            try (var input = new DigestInputStream(body.getInputStream(), digest); var output = Files.newOutputStream(temp)) {
                byte[] buffer = new byte[64 * 1024];
                for (int count; (count = input.read(buffer)) >= 0;) {
                    bytes += count;
                    if (bytes > meta.byteSize() || bytes > MAX_FILE_BYTES) {
                        throw integrity();
                    }
                    output.write(buffer, 0, count);
                }
            }
            if (bytes != meta.byteSize() || !HexFormat.of().formatHex(digest.digest()).equals(meta.sha256())) {
                throw integrity();
            }
            if (priorKey != null) {
                return priorKey;
            }
            var existing = asset(project, meta);
            if (existing != null) {
                requireSameVersion(existing, meta);
                try (var verified = assets.verify(existing)) {
                    if (Files.isRegularFile(verified.path())) {
                        return existing.storageKey();
                    }
                    throw integrity();
                }
            }
            if (s3 == null) {
                throw unavailable();
            }
            String projectDigest = HexFormat.of().formatHex(digest().digest(project.getBytes(StandardCharsets.UTF_8)));
            String key = "offline/" + projectDigest + "/" + meta.sha256();
            s3.putObject(request -> request.bucket(bucket).key(key).contentType(meta.mediaType()), RequestBody.fromFile(temp));
            return "s3:" + key;
        } catch (IOException | SdkException error) {
            throw unavailable();
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    temp.toFile().deleteOnExit();
                }
            }
        }
    }

    void register(String project, FileMeta meta, String storageKey, String scope) {
        jdbc.update("""
            INSERT INTO asset_version (project_id,asset_id,version,media_type,byte_size,sha256,storage_key,scope)
            VALUES (?,?,?,?,?,?,?,?) ON CONFLICT (project_id,asset_id,version) DO NOTHING
            """, project, meta.assetId(), meta.version(), meta.mediaType(), meta.byteSize(), meta.sha256(), storageKey, scope);
        Asset registered = asset(project, meta);
        if (registered == null) {
            throw unavailable();
        }
        requireSameVersion(registered, meta);
        try (var verified = assets.verify(registered)) {
            if (!Files.isRegularFile(verified.path())) {
                throw integrity();
            }
        }
    }

    private Asset asset(String project, FileMeta input) {
        return jdbc.query("""
            SELECT asset_id,version,media_type,byte_size,sha256,storage_key,scope FROM asset_version
            WHERE project_id=? AND asset_id=? AND version=?
            """, (result, index) -> new Asset(result.getString(1), result.getString(2), result.getString(3), result.getLong(4),
            result.getString(5), result.getString(6), result.getString(7)), project, input.assetId(), input.version())
            .stream().findFirst().orElse(null);
    }

    private static void requireSameVersion(Asset existing, FileMeta input) {
        if (existing.bytes() != input.byteSize() || !existing.sha256().equals(input.sha256())
            || !existing.mediaType().equals(input.mediaType())) {
            throw new PlatformException(409, "VERSION_CONFLICT", "同名资产版本已经登记不同内容");
        }
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    static PlatformException tooLarge() {
        return new PlatformException(422, "ASSET_TOO_LARGE", "单件模拟文件不能超过 8 MiB");
    }

    private static PlatformException integrity() {
        return new PlatformException(422, "ASSET_INTEGRITY_MISMATCH", "文件长度或 SHA-256 与申报清单不符");
    }

    private static PlatformException unavailable() {
        return new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "车载文件存储暂不可访问");
    }

    @PreDestroy
    public void closeStore() {
        if (s3 != null) {
            s3.close();
        }
    }
}
