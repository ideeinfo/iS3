package com.tongji.is3.poc.adapter.data;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.generated.model.AddUploadSessionFilesRequest;
import com.tongji.is3.poc.generated.model.AssetQuota;
import com.tongji.is3.poc.generated.model.CatalogAsset;
import com.tongji.is3.poc.generated.model.CreateUploadSessionRequest;
import com.tongji.is3.poc.generated.model.UploadFileSpec;
import com.tongji.is3.poc.generated.model.UploadSessionFileState;
import com.tongji.is3.poc.generated.model.UploadSessionState;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
public class UploadSessionService {
    private static final int DEFAULT_CHUNK_SIZE = 1024 * 1024; // 1 MiB
    private static final int MAX_FILES_PER_SESSION = 2000;
    private static final int MAX_PATH_DEPTH = 16;
    private static final long MAX_SINGLE_FILE_BYTES = 512L * 1024 * 1024;
    private static final Pattern SAFE_KEY = Pattern.compile("^[A-Za-z0-9._-]{1,128}$");
    private static final Set<String> ALLOWED_SCOPES = Set.of("shared", "project", "private");

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final DataServiceAdapter assets;
    private final AuditEventStore audit;
    private final long projectQuotaBytes;
    private final Path stagingRoot;

    public UploadSessionService(
        JdbcTemplate jdbc,
        ObjectMapper json,
        DataServiceAdapter assets,
        AuditEventStore audit,
        @Value("${is3.assets.project-quota-bytes:5368709120}") long projectQuotaBytes
    ) {
        this.jdbc = jdbc;
        this.json = json;
        this.assets = assets;
        this.audit = audit;
        this.projectQuotaBytes = projectQuotaBytes;
        this.stagingRoot = assets.uploadRootDir().resolve("chunk-sessions").normalize();
    }

    public AssetQuota quota(SessionIdentity identity) {
        if (!identity.allObjects()) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "资产配额查询需要工程级授权");
        }
        long used = assets.projectUsedBytes(identity.projectId());
        Integer open = jdbc.queryForObject(
            "SELECT COUNT(*) FROM upload_session WHERE project_id = ? AND state = 'open' AND expires_at > now()",
            Integer.class, identity.projectId());
        return new AssetQuota(
            identity.projectId(),
            used,
            projectQuotaBytes,
            assets.projectAssetCount(identity.projectId()),
            open == null ? 0 : open
        );
    }

    @Transactional
    public UploadSessionState createSession(SessionIdentity identity, CreateUploadSessionRequest req) {
        requireAdminProjectGrant(identity);
        String assetId = req.assetId().strip();
        String version = req.version().strip();
        String kind = req.kind().getValue();
        String scope = req.scope() == null ? "shared" : req.scope().getValue();
        if (!ALLOWED_SCOPES.contains(scope)) {
            throw new PlatformException(422, "INVALID_ASSET", "不支持的资产访问范围：" + scope);
        }
        if (assetExists(identity.projectId(), assetId, version)) {
            throw new PlatformException(409, "VERSION_CONFLICT", "资产版本 " + assetId + " v" + version + " 已存在，请递增版本号");
        }
        int chunkSize = req.chunkSize() == null ? DEFAULT_CHUNK_SIZE : req.chunkSize();
        if (req.files().isEmpty() || req.files().size() > MAX_FILES_PER_SESSION) {
            throw new PlatformException(422, "INVALID_REQUEST", "单次上传文件数量须在 1 至 " + MAX_FILES_PER_SESSION + " 之间");
        }

        List<NormalizedFile> normalized = normalizeFiles(req.files(), Set.of(), 0, chunkSize);
        long totalBytes = normalized.stream().mapToLong(NormalizedFile::byteSize).sum();
        enforceQuota(identity.projectId(), totalBytes);

        String entryPath = resolveEntryPath(kind, req.entryPath(), normalized);
        String sessionId = "UPS-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16).toUpperCase(Locale.ROOT);
        OffsetDateTime expiresAt = OffsetDateTime.now(ZoneOffset.UTC).plusHours(24);

        jdbc.update("""
            INSERT INTO upload_session (session_id, project_id, asset_id, version, kind, scope, entry_path,
                                        chunk_size, total_files, total_bytes, state, created_by, expires_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'open', ?, ?)
            """, sessionId, identity.projectId(), assetId, version, kind, scope, entryPath,
            chunkSize, normalized.size(), totalBytes, identity.principal(), expiresAt);

        for (NormalizedFile file : normalized) {
            jdbc.update("""
                INSERT INTO upload_session_file (session_id, file_key, logical_path, display_name, media_type,
                                                 byte_size, received_bytes, total_chunks, uploaded_chunks_json, state)
                VALUES (?, ?, ?, ?, ?, ?, 0, ?, '[]'::jsonb, ?)
                """, sessionId, file.fileKey(), file.logicalPath(), file.displayName(), file.mediaType(),
                file.byteSize(), file.totalChunks(), file.byteSize() == 0 ? "uploaded" : "pending");
        }
        return loadSessionState(identity.projectId(), sessionId, null);
    }

    public UploadSessionState getSession(SessionIdentity identity, String sessionId) {
        requireAdminProjectGrant(identity);
        return loadSessionState(identity.projectId(), sessionId, null);
    }

    @Transactional
    public UploadSessionState addFiles(SessionIdentity identity, String sessionId, AddUploadSessionFilesRequest req) {
        requireAdminProjectGrant(identity);
        SessionHeader header = requireOpenSession(identity.projectId(), sessionId);
        List<FileRow> existing = loadFileRows(sessionId);
        Set<String> existingPaths = new HashSet<>();
        for (FileRow r : existing) existingPaths.add(r.logicalPath());
        if (existing.size() + req.files().size() > MAX_FILES_PER_SESSION) {
            throw new PlatformException(422, "INVALID_REQUEST", "会话文件总数超出上限 " + MAX_FILES_PER_SESSION);
        }
        List<NormalizedFile> added = normalizeFiles(req.files(), existingPaths, existing.size(), header.chunkSize());
        long addedBytes = added.stream().mapToLong(NormalizedFile::byteSize).sum();
        enforceQuota(identity.projectId(), header.totalBytes() + addedBytes);

        for (NormalizedFile file : added) {
            jdbc.update("""
                INSERT INTO upload_session_file (session_id, file_key, logical_path, display_name, media_type,
                                                 byte_size, received_bytes, total_chunks, uploaded_chunks_json, state)
                VALUES (?, ?, ?, ?, ?, ?, 0, ?, '[]'::jsonb, ?)
                """, sessionId, file.fileKey(), file.logicalPath(), file.displayName(), file.mediaType(),
                file.byteSize(), file.totalChunks(), file.byteSize() == 0 ? "uploaded" : "pending");
        }
        jdbc.update("""
            UPDATE upload_session SET total_files = total_files + ?, total_bytes = total_bytes + ?
            WHERE session_id = ?
            """, added.size(), addedBytes, sessionId);
        return loadSessionState(identity.projectId(), sessionId, null);
    }

    @Transactional
    public UploadSessionFileState uploadChunk(
        SessionIdentity identity, String sessionId, String fileKey, Integer chunkIndex, Resource body, String expectedSha256
    ) {
        requireAdminProjectGrant(identity);
        if (fileKey == null || !SAFE_KEY.matcher(fileKey).matches()) {
            throw new PlatformException(422, "INVALID_REQUEST", "文件键格式无效");
        }
        SessionHeader header = requireOpenSession(identity.projectId(), sessionId);
        FileRow file = loadFileRows(sessionId).stream()
            .filter(r -> r.fileKey().equals(fileKey))
            .findFirst()
            .orElseThrow(() -> new PlatformException(404, "NOT_FOUND", "上传会话中不存在该文件：" + fileKey));
        if (chunkIndex == null || chunkIndex < 0 || chunkIndex >= file.totalChunks()) {
            throw new PlatformException(422, "INVALID_REQUEST", "分片序号超出范围");
        }
        long expectedLen = expectedChunkLength(file.byteSize(), header.chunkSize(), chunkIndex, file.totalChunks());
        Path chunkDir = stagingRoot.resolve(sessionId).resolve(fileKey);
        Path chunkPath = chunkDir.resolve("chunk-" + chunkIndex + ".part");
        try {
            Files.createDirectories(chunkDir);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            long written = 0;
            Path temp = Files.createTempFile(chunkDir, ".part-", ".tmp");
            try {
                try (InputStream in = new DigestInputStream(body.getInputStream(), md);
                     OutputStream out = Files.newOutputStream(temp)) {
                    byte[] buf = new byte[64 * 1024];
                    for (int n; (n = in.read(buf)) != -1;) {
                        written += n;
                        if (written > header.chunkSize()) {
                            throw new PlatformException(422, "INVALID_REQUEST", "分片大小超出声明的分片上限");
                        }
                        out.write(buf, 0, n);
                    }
                }
                if (written != expectedLen) {
                    throw new PlatformException(422, "INVALID_REQUEST",
                        "分片大小不匹配，期望 " + expectedLen + " 字节，实际 " + written + " 字节");
                }
                String actualSha = HexFormat.of().formatHex(md.digest());
                if (expectedSha256 != null && !expectedSha256.isBlank() && !expectedSha256.equalsIgnoreCase(actualSha)) {
                    throw new PlatformException(422, "ASSET_INTEGRITY_MISMATCH", "分片 SHA-256 校验失败");
                }
                Files.move(temp, chunkPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (PlatformException e) {
            throw e;
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "分片写入失败");
        }

        TreeSet<Integer> chunks = new TreeSet<>(file.uploadedChunks());
        chunks.add(chunkIndex);
        long receivedBytes = 0;
        for (int idx : chunks) {
            receivedBytes += expectedChunkLength(file.byteSize(), header.chunkSize(), idx, file.totalChunks());
        }
        String newState = chunks.size() >= file.totalChunks() ? "uploaded" : "uploading";
        jdbc.update("""
            UPDATE upload_session_file
               SET uploaded_chunks_json = CAST(? AS jsonb), received_bytes = ?, state = ?
             WHERE session_id = ? AND file_key = ?
            """, writeJson(List.copyOf(chunks)), receivedBytes, newState, sessionId, fileKey);

        return new UploadSessionFileState(
            file.fileKey(), file.logicalPath(), file.displayName(), file.mediaType(),
            file.byteSize(), receivedBytes, file.totalChunks(), List.copyOf(chunks), file.sha256(),
            UploadSessionFileState.StateEnum.fromValue(newState)
        );
    }

    @Transactional
    public UploadSessionState commitSession(SessionIdentity identity, String sessionId) {
        requireAdminProjectGrant(identity);
        SessionHeader header = requireOpenSession(identity.projectId(), sessionId);
        if (assetExists(identity.projectId(), header.assetId(), header.version())) {
            throw new PlatformException(409, "VERSION_CONFLICT",
                "资产版本 " + header.assetId() + " v" + header.version() + " 已存在");
        }
        List<FileRow> files = loadFileRows(sessionId);
        List<String> incomplete = new ArrayList<>();
        for (FileRow f : files) {
            if (f.totalChunks() > 0 && f.uploadedChunks().size() < f.totalChunks()) {
                incomplete.add(f.logicalPath());
            }
        }
        if (!incomplete.isEmpty()) {
            throw new PlatformException(422, "INCOMPLETE_UPLOAD",
                "以下文件尚未传完分片：" + String.join("、", incomplete.subList(0, Math.min(5, incomplete.size()))),
                incomplete);
        }

        Path assembleDir = null;
        try {
            assembleDir = Files.createTempDirectory("is3-commit-" + sessionId + "-");
            Map<String, Path> byLogical = new LinkedHashMap<>();
            Map<String, FileRow> rowByLogical = new LinkedHashMap<>();
            for (FileRow f : files) {
                Path merged = assembleDir.resolve(f.fileKey());
                assembleFile(sessionId, f, merged);
                byLogical.put(f.logicalPath(), merged);
                rowByLogical.put(f.logicalPath(), f);
            }

            // Domain dependency validation & safe ASCII entry rewriting for gltf_bundle and tileset_3d
            Map<String, byte[]> rewrittenBytes = new LinkedHashMap<>();
            if ("gltf_bundle".equals(header.kind())) {
                validateAndRewriteGltf(header.entryPath(), byLogical, rowByLogical, rewrittenBytes);
            } else if ("tileset_3d".equals(header.kind())) {
                validateAndRewriteTileset(header.entryPath(), byLogical, rowByLogical, rewrittenBytes);
            }

            // Store all bundle entries to durable S3 / upload volume
            Map<String, DataServiceAdapter.StoredBlob> storedEntries = new LinkedHashMap<>();
            for (FileRow f : files) {
                Path targetPath = byLogical.get(f.logicalPath());
                if (rewrittenBytes.containsKey(f.logicalPath())) {
                    Path rewrittenFile = assembleDir.resolve("rewritten-" + f.fileKey());
                    Files.write(rewrittenFile, rewrittenBytes.get(f.logicalPath()));
                    targetPath = rewrittenFile;
                }
                DataServiceAdapter.StoredBlob blob = assets.storeBlob(identity, header.assetId(), header.version(), targetPath, f.mediaType());
                storedEntries.put(f.fileKey(), blob);
            }

            // Register primary asset_version
            CatalogAsset catalogAsset;
            String entryFileKey = header.entryPath() != null && rowByLogical.containsKey(header.entryPath())
                ? rowByLogical.get(header.entryPath()).fileKey()
                : files.getFirst().fileKey();

            boolean singleRaw = files.size() == 1 && !Set.of("gltf_bundle", "tileset_3d").contains(header.kind());
            if (singleRaw) {
                FileRow only = files.getFirst();
                byte[] rawBytes = Files.readAllBytes(byLogical.get(only.logicalPath()));
                catalogAsset = assets.uploadBytes(identity, header.assetId(), header.version(), rawBytes,
                    only.mediaType(), header.scope(), only.displayName());
            } else {
                ObjectNode manifest = json.createObjectNode();
                manifest.put("schemaVersion", 1);
                manifest.put("kind", header.kind());
                manifest.put("assetId", header.assetId());
                manifest.put("version", header.version());
                manifest.put("entryPath", header.entryPath());
                manifest.put("entryFileKey", entryFileKey);
                manifest.put("entryUrl", "/poc/v1/assets/" + header.assetId() + "/versions/" + header.version() + "/entries/" + entryFileKey);
                ArrayNode fileArr = manifest.putArray("files");
                for (FileRow f : files) {
                    var blob = storedEntries.get(f.fileKey());
                    ObjectNode fn = fileArr.addObject();
                    fn.put("fileKey", f.fileKey());
                    fn.put("logicalPath", f.logicalPath());
                    fn.put("displayName", f.displayName());
                    fn.put("mediaType", f.mediaType());
                    fn.put("byteSize", blob.byteSize());
                    fn.put("sha256", blob.sha256());
                }
                byte[] manifestBytes = json.writerWithDefaultPrettyPrinter().writeValueAsBytes(manifest);
                String manifestName = header.kind() + "-manifest.json";
                catalogAsset = assets.uploadBytes(identity, header.assetId(), header.version(), manifestBytes,
                    "application/vnd.is3.spatial-bundle+json", header.scope(), manifestName);
            }

            // Record immutable bundle entries
            for (FileRow f : files) {
                var blob = storedEntries.get(f.fileKey());
                jdbc.update("""
                    INSERT INTO asset_bundle_entry (project_id, asset_id, version, file_key, logical_path,
                                                    display_name, media_type, byte_size, sha256, storage_key)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (project_id, asset_id, version, file_key) DO NOTHING
                    """, identity.projectId(), header.assetId(), header.version(), f.fileKey(),
                    f.logicalPath(), f.displayName(), f.mediaType(), blob.byteSize(), blob.sha256(), blob.storageKey());
                jdbc.update("""
                    UPDATE upload_session_file
                       SET sha256 = ?, storage_key = ?, state = 'committed'
                     WHERE session_id = ? AND file_key = ?
                    """, blob.sha256(), blob.storageKey(), sessionId, f.fileKey());
            }

            jdbc.update("""
                UPDATE upload_session SET state = 'committed', metadata_json = CAST(? AS jsonb)
                WHERE session_id = ?
                """, writeJson(Map.of("entryFileKey", entryFileKey)), sessionId);

            audit.append(identity.projectId(), header.assetId() + "@" + header.version(), identity.principal(),
                "assets.commitUploadSession", json.createObjectNode()
                    .put("sessionId", sessionId)
                    .put("kind", header.kind())
                    .put("fileCount", files.size())
                    .put("entryFileKey", entryFileKey));

            cleanupSessionDir(sessionId);
            return loadSessionState(identity.projectId(), sessionId, catalogAsset);
        } catch (PlatformException e) {
            throw e;
        } catch (IOException e) {
            throw new PlatformException(503, "DEPENDENCY_UNAVAILABLE", "合并或归档上传文件失败");
        } finally {
            deleteRecursively(assembleDir);
        }
    }

    @Transactional
    public UploadSessionState abortSession(SessionIdentity identity, String sessionId) {
        requireAdminProjectGrant(identity);
        requireSessionHeader(identity.projectId(), sessionId);
        jdbc.update("UPDATE upload_session SET state = 'aborted' WHERE session_id = ? AND state = 'open'", sessionId);
        cleanupSessionDir(sessionId);
        return loadSessionState(identity.projectId(), sessionId, null);
    }

    public record BundleEntryResource(DataServiceAdapter.VerifiedAsset verified, MediaType mediaType, long byteSize) {}

    public BundleEntryResource readBundleEntry(SessionIdentity identity, String assetId, String version, String fileKey) {
        if (fileKey == null || !SAFE_KEY.matcher(fileKey).matches()) {
            throw new PlatformException(422, "INVALID_REQUEST", "文件键格式非法");
        }
        // Validate project & scope access via parent asset_version
        DataServiceAdapter.Asset parent = assets.requireAsset(identity, assetId, version);
        var entry = jdbc.query("""
            SELECT media_type, byte_size, sha256, storage_key
              FROM asset_bundle_entry
             WHERE project_id = ? AND asset_id = ? AND version = ? AND file_key = ?
            """, (rs, i) -> new EntryRow(
                rs.getString("media_type"), rs.getLong("byte_size"),
                rs.getString("sha256"), rs.getString("storage_key")),
            identity.projectId(), assetId, version, fileKey
        ).stream().findFirst().orElseThrow(() -> new PlatformException(404, "NOT_FOUND", "文件集合中不存在子文件：" + fileKey));

        var verified = assets.verifyBlob(assetId, version, entry.mediaType(), entry.byteSize(),
            entry.sha256(), entry.storageKey(), parent.scope());
        MediaType mt;
        try {
            mt = MediaType.parseMediaType(entry.mediaType());
        } catch (IllegalArgumentException ignored) {
            mt = MediaType.APPLICATION_OCTET_STREAM;
        }
        return new BundleEntryResource(verified, mt, entry.byteSize());
    }

    @Scheduled(fixedDelay = 3_600_000L)
    public void cleanupExpiredSessions() {
        List<String> expired = jdbc.queryForList(
            "SELECT session_id FROM upload_session WHERE state = 'open' AND expires_at <= now()", String.class);
        for (String id : expired) {
            jdbc.update("UPDATE upload_session SET state = 'expired' WHERE session_id = ? AND state = 'open'", id);
            cleanupSessionDir(id);
        }
    }

    private void validateAndRewriteGltf(
        String entryPath, Map<String, Path> byLogical, Map<String, FileRow> rowByLogical, Map<String, byte[]> rewritten
    ) throws IOException {
        if (entryPath == null || !byLogical.containsKey(entryPath)) {
            throw new PlatformException(422, "INVALID_REQUEST", "缺少 glTF 入口文件");
        }
        if (entryPath.toLowerCase(Locale.ROOT).endsWith(".glb")) {
            return;
        }
        JsonNode root = json.readTree(byLogical.get(entryPath).toFile());
        if (!root.isObject()) {
            throw new PlatformException(422, "INVALID_REQUEST", "glTF 入口不是合法的 JSON 对象");
        }
        ObjectNode copy = (ObjectNode) root.deepCopy();
        Set<String> missing = new LinkedHashSet<>();
        String baseDir = parentDir(entryPath);

        for (String arrayName : List.of("buffers", "images")) {
            JsonNode arr = copy.path(arrayName);
            if (!arr.isArray()) continue;
            for (JsonNode item : arr) {
                if (!item.isObject() || !item.hasNonNull("uri")) continue;
                String uri = item.path("uri").asText();
                if (uri.startsWith("data:")) continue;
                String resolved = resolveSafeRelativeUri(baseDir, uri);
                FileRow target = rowByLogical.get(resolved);
                if (target == null) {
                    missing.add(resolved);
                } else {
                    ((ObjectNode) item).put("uri", target.fileKey());
                }
            }
        }
        if (!missing.isEmpty()) {
            throw new PlatformException(422, "MISSING_DEPENDENCY",
                "glTF 缺少相对依赖文件：" + String.join("、", missing), List.copyOf(missing));
        }
        rewritten.put(entryPath, json.writeValueAsBytes(copy));
    }

    private void validateAndRewriteTileset(
        String entryPath, Map<String, Path> byLogical, Map<String, FileRow> rowByLogical, Map<String, byte[]> rewritten
    ) throws IOException {
        if (entryPath == null || !byLogical.containsKey(entryPath)) {
            throw new PlatformException(422, "INVALID_REQUEST", "缺少 3D Tiles 根清单 tileset.json");
        }
        Set<String> missing = new LinkedHashSet<>();
        Set<String> visitedTilesets = new HashSet<>();
        rewriteTilesetRecursive(entryPath, byLogical, rowByLogical, rewritten, missing, visitedTilesets);
        if (!missing.isEmpty()) {
            throw new PlatformException(422, "MISSING_DEPENDENCY",
                "3D Tiles 缺少以下瓦片或子清单：" + String.join("、", missing), List.copyOf(missing));
        }
    }

    private void rewriteTilesetRecursive(
        String tilesetPath, Map<String, Path> byLogical, Map<String, FileRow> rowByLogical,
        Map<String, byte[]> rewritten, Set<String> missing, Set<String> visited
    ) throws IOException {
        if (!visited.add(tilesetPath)) return;
        JsonNode root = json.readTree(byLogical.get(tilesetPath).toFile());
        if (!root.isObject() || !root.has("root")) {
            throw new PlatformException(422, "INVALID_REQUEST", "3D Tiles 清单 " + tilesetPath + " 缺少 root 节点");
        }
        ObjectNode copy = (ObjectNode) root.deepCopy();
        String baseDir = parentDir(tilesetPath);
        List<String> subTilesets = new ArrayList<>();
        rewriteTileNode(copy.path("root"), baseDir, rowByLogical, missing, subTilesets);
        rewritten.put(tilesetPath, json.writeValueAsBytes(copy));
        for (String sub : subTilesets) {
            if (byLogical.containsKey(sub)) {
                rewriteTilesetRecursive(sub, byLogical, rowByLogical, rewritten, missing, visited);
            }
        }
    }

    private void rewriteTileNode(
        JsonNode tile, String baseDir, Map<String, FileRow> rowByLogical,
        Set<String> missing, List<String> subTilesets
    ) {
        if (!tile.isObject()) return;
        rewriteContentRef(tile.path("content"), baseDir, rowByLogical, missing, subTilesets);
        JsonNode contents = tile.path("contents");
        if (contents.isArray()) {
            for (JsonNode c : contents) {
                rewriteContentRef(c, baseDir, rowByLogical, missing, subTilesets);
            }
        }
        JsonNode children = tile.path("children");
        if (children.isArray()) {
            for (JsonNode child : children) {
                rewriteTileNode(child, baseDir, rowByLogical, missing, subTilesets);
            }
        }
    }

    private void rewriteContentRef(
        JsonNode content, String baseDir, Map<String, FileRow> rowByLogical,
        Set<String> missing, List<String> subTilesets
    ) {
        if (!content.isObject()) return;
        String field = content.hasNonNull("uri") ? "uri" : content.hasNonNull("url") ? "url" : null;
        if (field == null) return;
        String uri = content.path(field).asText();
        String resolved = resolveSafeRelativeUri(baseDir, uri);
        FileRow target = rowByLogical.get(resolved);
        if (target == null) {
            missing.add(resolved);
            return;
        }
        ((ObjectNode) content).put(field, target.fileKey());
        if (resolved.toLowerCase(Locale.ROOT).endsWith(".json")) {
            subTilesets.add(resolved);
        }
    }

    private static String resolveSafeRelativeUri(String baseDir, String rawUri) {
        String uri = rawUri == null ? "" : rawUri.strip();
        String lower = uri.toLowerCase(Locale.ROOT);
        if (uri.isEmpty() || lower.startsWith("http://") || lower.startsWith("https://")
            || lower.startsWith("file://") || lower.startsWith("//") || uri.startsWith("/") || uri.contains("\\")) {
            throw new PlatformException(422, "UNSAFE_URI", "禁止外部 URL 或绝对路径引用：" + rawUri);
        }
        int q = uri.indexOf('?');
        if (q >= 0) uri = uri.substring(0, q);
        int h = uri.indexOf('#');
        if (h >= 0) uri = uri.substring(0, h);
        String combined = baseDir.isEmpty() ? uri : baseDir + "/" + uri;
        List<String> parts = new ArrayList<>();
        for (String seg : combined.split("/")) {
            if (seg.isEmpty() || ".".equals(seg)) continue;
            if ("..".equals(seg)) {
                if (parts.isEmpty()) {
                    throw new PlatformException(422, "UNSAFE_URI", "相对路径越界：" + rawUri);
                }
                parts.removeLast();
            } else {
                parts.add(seg);
            }
        }
        if (parts.isEmpty() || parts.size() > MAX_PATH_DEPTH) {
            throw new PlatformException(422, "UNSAFE_URI", "相对路径层级非法：" + rawUri);
        }
        return String.join("/", parts);
    }

    private static String parentDir(String logicalPath) {
        int idx = logicalPath.lastIndexOf('/');
        return idx < 0 ? "" : logicalPath.substring(0, idx);
    }

    private void assembleFile(String sessionId, FileRow file, Path destination) throws IOException {
        Path chunkDir = stagingRoot.resolve(sessionId).resolve(file.fileKey());
        try (OutputStream out = Files.newOutputStream(destination)) {
            for (int i = 0; i < file.totalChunks(); i++) {
                Path part = chunkDir.resolve("chunk-" + i + ".part");
                if (!Files.isRegularFile(part)) {
                    throw new PlatformException(422, "INCOMPLETE_UPLOAD",
                        "文件 " + file.logicalPath() + " 缺少第 " + i + " 个分片");
                }
                Files.copy(part, out);
            }
        }
        long actualSize = Files.size(destination);
        if (actualSize != file.byteSize()) {
            throw new PlatformException(422, "ASSET_INTEGRITY_MISMATCH",
                "文件 " + file.logicalPath() + " 合并后大小不一致");
        }
    }

    private List<NormalizedFile> normalizeFiles(
        List<UploadFileSpec> specs, Set<String> existingPaths, int startIndex, int chunkSize
    ) {
        Set<String> seen = new HashSet<>(existingPaths);
        List<NormalizedFile> out = new ArrayList<>(specs.size());
        int idx = startIndex;
        for (UploadFileSpec spec : specs) {
            String clean = normalizeLogicalPath(spec.logicalPath());
            if (!seen.add(clean)) {
                throw new PlatformException(422, "INVALID_REQUEST", "文件路径重复：" + clean);
            }
            if (spec.byteSize() == null || spec.byteSize() < 0 || spec.byteSize() > MAX_SINGLE_FILE_BYTES) {
                throw new PlatformException(422, "ASSET_TOO_LARGE", "单文件大小超出 512 MiB 上限：" + clean);
            }
            String displayName = clean.substring(clean.lastIndexOf('/') + 1);
            String fileKey = buildAsciiFileKey(idx++, clean, displayName);
            String mediaType = (spec.mediaType() == null || spec.mediaType().isBlank())
                ? guessMediaType(displayName) : spec.mediaType().strip();
            int totalChunks = spec.byteSize() == 0 ? 0 : (int) ((spec.byteSize() + chunkSize - 1) / chunkSize);
            out.add(new NormalizedFile(fileKey, clean, displayName, mediaType, spec.byteSize(), totalChunks));
        }
        return out;
    }

    private static String normalizeLogicalPath(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new PlatformException(422, "INVALID_REQUEST", "文件路径不能为空");
        }
        String s = raw.strip();
        if (s.startsWith("/") || s.contains("\\") || s.contains("\0")
            || s.codePoints().anyMatch(Character::isISOControl)) {
            throw new PlatformException(422, "UNSAFE_PATH", "文件路径包含非法字符或绝对路径：" + raw);
        }
        String[] segments = s.split("/");
        if (segments.length > MAX_PATH_DEPTH) {
            throw new PlatformException(422, "UNSAFE_PATH", "目录嵌套深度超出上限：" + raw);
        }
        List<String> clean = new ArrayList<>(segments.length);
        for (String seg : segments) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                throw new PlatformException(422, "UNSAFE_PATH", "文件路径禁止路径穿越或空段：" + raw);
            }
            clean.add(seg);
        }
        return String.join("/", clean);
    }

    private static String buildAsciiFileKey(int index, String logicalPath, String displayName) {
        String ext = "";
        int dot = displayName.lastIndexOf('.');
        if (dot > 0 && dot < displayName.length() - 1) {
            String rawExt = displayName.substring(dot + 1).replaceAll("[^A-Za-z0-9]", "");
            if (!rawExt.isEmpty() && rawExt.length() <= 12) {
                ext = "." + rawExt.toLowerCase(Locale.ROOT);
            }
        }
        String stem = dot > 0 ? displayName.substring(0, dot) : displayName;
        String safeStem = stem.replaceAll("[^A-Za-z0-9_-]+", "_").replaceAll("^_+|_+$", "");
        if (safeStem.length() > 32) safeStem = safeStem.substring(0, 32);
        if (safeStem.isEmpty()) safeStem = "file";
        String shortHash;
        try {
            shortHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(logicalPath.getBytes(StandardCharsets.UTF_8))).substring(0, 8);
        } catch (NoSuchAlgorithmException e) {
            shortHash = Integer.toHexString(logicalPath.hashCode());
        }
        return String.format("e%03d_%s_%s%s", index, safeStem, shortHash, ext);
    }

    private static String resolveEntryPath(String kind, String requestedEntry, List<NormalizedFile> files) {
        if (requestedEntry != null && !requestedEntry.isBlank()) {
            String norm = normalizeLogicalPath(requestedEntry);
            if (files.stream().noneMatch(f -> f.logicalPath().equals(norm))) {
                throw new PlatformException(422, "INVALID_REQUEST", "指定的入口文件不在上传清单中：" + norm);
            }
            return norm;
        }
        if ("tileset_3d".equals(kind)) {
            var candidates = files.stream()
                .filter(f -> f.displayName().equalsIgnoreCase("tileset.json"))
                .sorted(Comparator.comparingInt(f -> f.logicalPath().split("/").length))
                .toList();
            if (candidates.isEmpty()) {
                throw new PlatformException(422, "INVALID_REQUEST", "3D Tiles 目录须包含 tileset.json 或显式指定入口");
            }
            return candidates.getFirst().logicalPath();
        }
        if ("gltf_bundle".equals(kind)) {
            return files.stream()
                .filter(f -> f.displayName().toLowerCase(Locale.ROOT).endsWith(".gltf")
                    || f.displayName().toLowerCase(Locale.ROOT).endsWith(".glb"))
                .findFirst()
                .map(NormalizedFile::logicalPath)
                .orElseThrow(() -> new PlatformException(422, "INVALID_REQUEST", "模型目录缺少 .gltf 或 .glb 入口文件"));
        }
        return files.getFirst().logicalPath();
    }

    private static String guessMediaType(String filename) {
        String lower = filename.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".json")) return "application/json";
        if (lower.endsWith(".gltf")) return "model/gltf+json";
        if (lower.endsWith(".glb")) return "model/gltf-binary";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".tif") || lower.endsWith(".tiff")) return "image/tiff";
        if (lower.endsWith(".geojson")) return "application/geo+json";
        return "application/octet-stream";
    }

    private static long expectedChunkLength(long fileSize, int chunkSize, int chunkIndex, int totalChunks) {
        if (fileSize == 0) return 0;
        if (chunkIndex < totalChunks - 1) return chunkSize;
        long rem = fileSize % chunkSize;
        return rem == 0 ? chunkSize : rem;
    }

    private void enforceQuota(String projectId, long incomingBytes) {
        long used = assets.projectUsedBytes(projectId);
        if (used + incomingBytes > projectQuotaBytes) {
            throw new PlatformException(422, "QUOTA_EXCEEDED",
                "工程存储配额不足（已用 " + (used / (1024 * 1024)) + " MiB，配额 " + (projectQuotaBytes / (1024 * 1024)) + " MiB）");
        }
    }

    private boolean assetExists(String projectId, String assetId, String version) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM asset_version WHERE project_id = ? AND asset_id = ? AND version = ?)",
            Boolean.class, projectId, assetId, version));
    }

    private SessionHeader requireSessionHeader(String projectId, String sessionId) {
        return jdbc.query("""
            SELECT session_id, project_id, asset_id, version, kind, scope, entry_path,
                   chunk_size, total_files, total_bytes, state, expires_at, metadata_json::text AS meta
              FROM upload_session WHERE project_id = ? AND session_id = ?
            """, (rs, i) -> new SessionHeader(
                rs.getString("session_id"), rs.getString("project_id"), rs.getString("asset_id"),
                rs.getString("version"), rs.getString("kind"), rs.getString("scope"),
                rs.getString("entry_path"), rs.getInt("chunk_size"), rs.getInt("total_files"),
                rs.getLong("total_bytes"), rs.getString("state"),
                rs.getObject("expires_at", OffsetDateTime.class), rs.getString("meta")),
            projectId, sessionId
        ).stream().findFirst().orElseThrow(() -> new PlatformException(404, "NOT_FOUND", "上传会话不存在"));
    }

    private SessionHeader requireOpenSession(String projectId, String sessionId) {
        SessionHeader header = requireSessionHeader(projectId, sessionId);
        if (!"open".equals(header.state())) {
            throw new PlatformException(409, "INVALID_STATE", "上传会话当前状态不允许修改：" + header.state());
        }
        if (header.expiresAt().isBefore(OffsetDateTime.now(ZoneOffset.UTC))) {
            jdbc.update("UPDATE upload_session SET state = 'expired' WHERE session_id = ?", sessionId);
            cleanupSessionDir(sessionId);
            throw new PlatformException(409, "SESSION_EXPIRED", "上传会话已超过 24 小时有效期，请重新发起");
        }
        return header;
    }

    private List<FileRow> loadFileRows(String sessionId) {
        return jdbc.query("""
            SELECT file_key, logical_path, display_name, media_type, byte_size, received_bytes,
                   total_chunks, uploaded_chunks_json::text AS chunks, sha256, state
              FROM upload_session_file
             WHERE session_id = ?
             ORDER BY file_key
            """, (rs, i) -> new FileRow(
                rs.getString("file_key"), rs.getString("logical_path"), rs.getString("display_name"),
                rs.getString("media_type"), rs.getLong("byte_size"), rs.getLong("received_bytes"),
                rs.getInt("total_chunks"), readIntList(rs.getString("chunks")),
                rs.getString("sha256"), rs.getString("state")),
            sessionId);
    }

    private UploadSessionState loadSessionState(String projectId, String sessionId, CatalogAsset committedAsset) {
        SessionHeader h = requireSessionHeader(projectId, sessionId);
        List<FileRow> rows = loadFileRows(sessionId);
        String entryFileKey = null;
        if (h.entryPath() != null) {
            entryFileKey = rows.stream()
                .filter(r -> r.logicalPath().equals(h.entryPath()))
                .map(FileRow::fileKey)
                .findFirst().orElse(null);
        }
        List<UploadSessionFileState> files = rows.stream().map(r -> new UploadSessionFileState(
            r.fileKey(), r.logicalPath(), r.displayName(), r.mediaType(),
            r.byteSize(), r.receivedBytes(), r.totalChunks(), r.uploadedChunks(), r.sha256(),
            UploadSessionFileState.StateEnum.fromValue(r.state())
        )).toList();

        return new UploadSessionState(
            h.sessionId(), h.projectId(), h.assetId(), h.version(),
            UploadSessionState.KindEnum.fromValue(h.kind()),
            UploadSessionState.ScopeEnum.fromValue(h.scope()),
            h.entryPath(), entryFileKey, h.chunkSize(), h.totalFiles(), h.totalBytes(),
            UploadSessionState.StateEnum.fromValue(h.state()),
            h.expiresAt(), files, committedAsset
        );
    }

    private List<Integer> readIntList(String raw) {
        try {
            return json.readValue(raw == null ? "[]" : raw, new TypeReference<>() {});
        } catch (IOException e) {
            return List.of();
        }
    }

    private String writeJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public record GeneratedBundleFile(String relativePath, String mediaType, byte[] content) {}
    public record RegisteredBundleResult(CatalogAsset catalogAsset, String entryFileKey, int entryCount) {}

    @Transactional
    public RegisteredBundleResult registerGeneratedTilesetBundle(
        SessionIdentity identity, String assetId, String version, String scope, List<GeneratedBundleFile> generatedFiles
    ) {
        requireAdminProjectGrant(identity);
        if (assetExists(identity.projectId(), assetId, version)) {
            throw new PlatformException(409, "VERSION_CONFLICT", "资产版本 " + assetId + " v" + version + " 已存在");
        }
        if (generatedFiles == null || generatedFiles.isEmpty()) {
            throw new PlatformException(422, "EMPTY_BUNDLE", "生成的 3D Tiles 资产包不能为空");
        }
        Path workDir = null;
        try {
            workDir = Files.createTempDirectory("is3-osgb-bundle-");
            List<FileRow> rows = new ArrayList<>();
            Map<String, Path> byLogical = new LinkedHashMap<>();
            Map<String, FileRow> rowByLogical = new LinkedHashMap<>();
            int idx = 0;
            for (GeneratedBundleFile gf : generatedFiles) {
                String logical = gf.relativePath().replace('\\', '/').replaceAll("^/+", "");
                String ext = logical.contains(".") ? logical.substring(logical.lastIndexOf('.')).toLowerCase(Locale.ROOT) : ".bin";
                String fileKey = String.format(Locale.ROOT, "f%04d%s", idx++, ext.replaceAll("[^a-z0-9.]", ""));
                String displayName = logical.contains("/") ? logical.substring(logical.lastIndexOf('/') + 1) : logical;
                Path diskFile = workDir.resolve(fileKey);
                Files.write(diskFile, gf.content());
                FileRow row = new FileRow(fileKey, logical, displayName, gf.mediaType(), gf.content().length,
                    gf.content().length, 1, List.of(0), null, "ready");
                rows.add(row);
                byLogical.put(logical, diskFile);
                rowByLogical.put(logical, row);
            }
            String entryPath = rowByLogical.containsKey("tileset.json") ? "tileset.json" : rows.getFirst().logicalPath();
            Map<String, byte[]> rewrittenBytes = new LinkedHashMap<>();
            validateAndRewriteTileset(entryPath, byLogical, rowByLogical, rewrittenBytes);

            Map<String, DataServiceAdapter.StoredBlob> storedEntries = new LinkedHashMap<>();
            for (FileRow f : rows) {
                Path targetPath = byLogical.get(f.logicalPath());
                if (rewrittenBytes.containsKey(f.logicalPath())) {
                    Path rewrittenFile = workDir.resolve("rewritten-" + f.fileKey());
                    Files.write(rewrittenFile, rewrittenBytes.get(f.logicalPath()));
                    targetPath = rewrittenFile;
                }
                storedEntries.put(f.fileKey(), assets.storeBlob(identity, assetId, version, targetPath, f.mediaType()));
            }

            String entryFileKey = rowByLogical.get(entryPath).fileKey();
            ObjectNode manifest = json.createObjectNode();
            manifest.put("schemaVersion", 1);
            manifest.put("kind", "tileset_3d");
            manifest.put("assetId", assetId);
            manifest.put("version", version);
            manifest.put("entryPath", entryPath);
            manifest.put("entryFileKey", entryFileKey);
            manifest.put("entryUrl", "/poc/v1/assets/" + assetId + "/versions/" + version + "/entries/" + entryFileKey);
            ArrayNode fileArr = manifest.putArray("files");
            for (FileRow f : rows) {
                var blob = storedEntries.get(f.fileKey());
                ObjectNode fn = fileArr.addObject();
                fn.put("fileKey", f.fileKey());
                fn.put("logicalPath", f.logicalPath());
                fn.put("displayName", f.displayName());
                fn.put("mediaType", f.mediaType());
                fn.put("byteSize", blob.byteSize());
                fn.put("sha256", blob.sha256());
            }
            byte[] manifestBytes = json.writerWithDefaultPrettyPrinter().writeValueAsBytes(manifest);
            CatalogAsset catalogAsset = assets.uploadBytes(identity, assetId, version, manifestBytes,
                "application/vnd.is3.spatial-bundle+json", scope, "tileset_3d-manifest.json");

            for (FileRow f : rows) {
                var blob = storedEntries.get(f.fileKey());
                jdbc.update("""
                    INSERT INTO asset_bundle_entry (project_id, asset_id, version, file_key, logical_path,
                                                    display_name, media_type, byte_size, sha256, storage_key)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (project_id, asset_id, version, file_key) DO NOTHING
                    """, identity.projectId(), assetId, version, f.fileKey(),
                    f.logicalPath(), f.displayName(), f.mediaType(), blob.byteSize(), blob.sha256(), blob.storageKey());
            }
            return new RegisteredBundleResult(catalogAsset, entryFileKey, rows.size());
        } catch (IOException error) {
            throw new PlatformException(500, "INTERNAL_ERROR", "3D Tiles 资产包写入失败");
        } finally {
            deleteRecursively(workDir);
        }
    }

    private void cleanupSessionDir(String sessionId) {
        deleteRecursively(stagingRoot.resolve(sessionId));
    }

    private static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(path -> {
                try { Files.deleteIfExists(path); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    private static void requireAdminProjectGrant(SessionIdentity identity) {
        if (!identity.allObjects()) {
            throw new PlatformException(403, "FORBIDDEN_SCOPE", "大目录上传需要工程级管理员授权");
        }
    }

    private record NormalizedFile(String fileKey, String logicalPath, String displayName, String mediaType,
                                  long byteSize, int totalChunks) {}
    private record SessionHeader(String sessionId, String projectId, String assetId, String version, String kind,
                                 String scope, String entryPath, int chunkSize, int totalFiles, long totalBytes,
                                 String state, OffsetDateTime expiresAt, String metaJson) {}
    private record FileRow(String fileKey, String logicalPath, String displayName, String mediaType,
                           long byteSize, long receivedBytes, int totalChunks, List<Integer> uploadedChunks,
                           String sha256, String state) {}
    private record EntryRow(String mediaType, long byteSize, String sha256, String storageKey) {}
}
