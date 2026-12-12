package com.tongji.is3.poc.adapter.data;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.CasbinRoleGuard;
import com.tongji.is3.poc.auth.PlatformAuthMvcConfiguration;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.auth.SessionTokens;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformErrorAdvice;
import com.tongji.is3.poc.generated.model.CreateModelJob202Response;
import com.tongji.is3.poc.generated.model.ModelJobRequest;
import com.tongji.is3.poc.generated.model.TwinGroupRequest;
import com.tongji.is3.poc.queue.WorkQueueLeaseWorker;
import com.tongji.is3.poc.registry.RegistryService;
import com.tongji.is3.poc.registry.StepTwoDatabase;
import com.tongji.is3.poc.twin.TwinGroupService;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Set;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AssetRangeTest {
    private static final String PROJECT = "TJ-DEMO";
    private static final String FILE = "/poc/v1/assets/W15/versions/1/content";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-25T04:00:00Z"), ZoneOffset.UTC);
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private static final SessionIdentity USER = new SessionIdentity(PROJECT, "dataset-viewer",
        Set.of("viewer", "project_admin"), Set.of(), true);

    @TempDir
    Path samples;

    @Test
    void encodesVerifiedAsciiOnlyForNegotiatedFullReads() throws Exception {
        try (var database = new StepTwoDatabase()) {
            database.jdbc.update("INSERT INTO project VALUES (?, '训练')", PROJECT);
            String grid = "ncols 64\nnrows 32\nxllcorner 0\nyllcorner 0\ncellsize 1\nnodata_value -9999\n"
                + ("0.140 ".repeat(63) + "0.310\n").repeat(32);
            saveAsset(database, "W15", "depth.asc", grid, "sandbox", "application/octet-stream");
            saveAsset(database, "OTHER", "other.txt", "x".repeat(8192), "sandbox", "text/plain");
            var store = store(database);
            var tokens = new SessionTokens(Base64.getEncoder().encodeToString(new byte[32]), CLOCK);
            var registry = new ExposedInterceptors();
            new PlatformAuthMvcConfiguration(tokens, new CasbinRoleGuard(JSON, "/poc/v1")).addInterceptors(registry);
            var mvc = MockMvcBuilders.standaloneSetup(new AssetController(requestProxy(), store, null, null))
                .setControllerAdvice(new PlatformErrorAdvice()).addInterceptors(registry.handlers()).build();
            String userToken = "Bearer " + tokens.issue(USER, Duration.ofMinutes(5));
            String accept = "text/plain, application/octet-stream, application/json;q=0.5";
            var result = mvc.perform(get(FILE).header("Authorization", userToken).header("Accept", accept)
                    .header("Accept-Encoding", "br, GZip; q=0.8"))
                .andExpect(status().isOk()).andExpect(header().string("Content-Encoding", "gzip"))
                .andReturn().getResponse();
            byte[] encoded = result.getContentAsByteArray();
            assertThat(result.getContentLengthLong()).isEqualTo(encoded.length);
            assertThat(encoded.length).isLessThan(grid.length());
            assertThat(String.join(",", result.getHeaders("Vary"))).contains("Accept-Encoding");
            try (var gzip = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(encoded))) {
                assertThat(gzip.readAllBytes()).isEqualTo(grid.getBytes(StandardCharsets.UTF_8));
            }
            for (String encoding : List.of("gzip;q=0", "gzip;q=0.000, *", "gzip;q=bad", "br", "*")) {
                mvc.perform(get(FILE).header("Authorization", userToken).header("Accept", accept)
                        .header("Accept-Encoding", encoding))
                    .andExpect(status().isOk()).andExpect(header().doesNotExist("Content-Encoding"))
                    .andExpect(content().bytes(grid.getBytes(StandardCharsets.UTF_8)));
            }
            mvc.perform(get(FILE).header("Authorization", userToken).header("Accept-Encoding", "gzip")
                    .header("Accept", "application/octet-stream, text/plain;q=0"))
                .andExpect(header().doesNotExist("Content-Encoding"));
            mvc.perform(get(FILE).header("Authorization", userToken).header("Accept-Encoding", "gzip"))
                .andExpect(header().doesNotExist("Content-Encoding")).andExpect(content().bytes(grid.getBytes(StandardCharsets.UTF_8)));
            mvc.perform(get(FILE).header("Authorization", userToken).header("Accept", accept)
                    .header("Range", "bytes=0-4").header("Accept-Encoding", "gzip"))
                .andExpect(status().isPartialContent()).andExpect(header().doesNotExist("Content-Encoding"))
                .andExpect(content().bytes("ncols".getBytes(StandardCharsets.UTF_8)));
            mvc.perform(get(FILE.replace("/W15/", "/OTHER/")).header("Authorization", userToken)
                    .header("Accept", accept).header("Accept-Encoding", "gzip"))
                .andExpect(status().isOk()).andExpect(header().doesNotExist("Content-Encoding"));
            mvc.perform(get(FILE).header("Accept", accept).header("Accept-Encoding", "gzip"))
                .andExpect(status().isUnauthorized()).andExpect(header().doesNotExist("Content-Encoding"));
            store.closeStore();
        }
    }

    @Test
    void negotiatesSceneModelAndRechecksOriginalBeforeReuse() throws Exception {
        try (var database = new StepTwoDatabase()) {
            database.jdbc.update("INSERT INTO project VALUES (?, '训练')", PROJECT);
            String accept = "model/gltf-binary, application/octet-stream;q=0.8";
            String glb = "model/gltf-binary";
            byte[] body = new byte[8192];
            var file = java.nio.ByteBuffer.wrap(body).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            file.putInt(0x46546c67).putInt(2).putInt(body.length).putInt(body.length - 20).putInt(0x4e4f534a);
            file.put("{\"asset\":{\"version\":\"2.0\"}}".getBytes(StandardCharsets.US_ASCII));
            java.util.Arrays.fill(body, file.position(), body.length, (byte) ' ');
            String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
            Files.write(samples.resolve("model.glb"), body);
            database.jdbc.update("INSERT INTO asset_version VALUES (?, ?, '1', ?, ?, ?, ?, ?)", PROJECT, "W15", glb,
                body.length, sha, "sample:model.glb", "sandbox");
            saveAsset(database, "MALFORMED", "fake.glb", "glTF" + "a".repeat(8200), "sandbox", glb);
            var store = store(database);
            var tokens = new SessionTokens(Base64.getEncoder().encodeToString(new byte[32]), CLOCK);
            var registry = new ExposedInterceptors();
            new PlatformAuthMvcConfiguration(tokens, new CasbinRoleGuard(JSON, "/poc/v1")).addInterceptors(registry);
            var mvc = MockMvcBuilders.standaloneSetup(new AssetController(requestProxy(), store, null, null))
                .setControllerAdvice(new PlatformErrorAdvice()).addInterceptors(registry.handlers()).build();
            String userToken = "Bearer " + tokens.issue(USER, Duration.ofMinutes(5));
            String tag = "W/\"is3-" + sha + "\"";
            var zipped = mvc.perform(get(FILE).header("Authorization", userToken)
                    .header("Accept", accept).header("Accept-Encoding", "br, gzip"))
                .andExpect(status().isOk()).andExpect(header().string("ETag", tag))
                .andExpect(header().string("Content-Encoding", "gzip")).andReturn().getResponse();
            assertThat(zipped.getContentLengthLong()).isLessThan((long) body.length);
            try (var gzip = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(zipped.getContentAsByteArray()))) {
                assertThat(gzip.readAllBytes()).isEqualTo(body);
            }
            mvc.perform(get(FILE).header("Authorization", userToken).header("Accept", accept)
                    .header("If-None-Match", tag).header("Accept-Encoding", "gzip"))
                .andExpect(status().isNotModified()).andExpect(header().string("ETag", tag))
                .andExpect(content().bytes(new byte[0]));
            mvc.perform(get(FILE).header("Authorization", userToken).header("If-None-Match", "\"obsolete\"")
                    .header("Accept-Encoding", "gzip"))
                .andExpect(status().isOk()).andExpect(header().doesNotExist("Content-Encoding"))
                .andExpect(content().bytes(body));
            mvc.perform(get(FILE).header("Authorization", userToken).header("Accept", accept).header("Accept-Encoding", "gzip;q=0"))
                .andExpect(status().isOk()).andExpect(header().doesNotExist("Content-Encoding")).andExpect(content().bytes(body));
            mvc.perform(get(FILE).header("Authorization", userToken).header("Accept", glb + ";q=0, application/octet-stream")
                    .header("Accept-Encoding", "gzip")).andExpect(header().doesNotExist("Content-Encoding"));
            mvc.perform(get(FILE).header("Authorization", userToken).header("Accept", accept).header("Accept-Encoding", "gzip")
                    .header("Range", "bytes=0-3").header("If-None-Match", tag))
                .andExpect(status().isPartialContent()).andExpect(header().doesNotExist("Content-Encoding"))
                .andExpect(content().bytes("glTF".getBytes(StandardCharsets.US_ASCII)));
            mvc.perform(get(FILE.replace("W15", "MALFORMED")).header("Authorization", userToken)
                    .header("Accept", accept).header("Accept-Encoding", "gzip"))
                .andExpect(status().isOk()).andExpect(header().doesNotExist("Content-Encoding"));
            mvc.perform(get(FILE).header("If-None-Match", tag)).andExpect(status().isUnauthorized());
            var restricted = new SessionIdentity(PROJECT, "scoped", Set.of("viewer"), Set.of("ENT-01"), false);
            mvc.perform(get(FILE).header("Authorization", "Bearer " + tokens.issue(restricted, Duration.ofMinutes(5)))
                    .header("If-None-Match", tag)).andExpect(status().isForbidden());
            body[42] ^= 1;
            Files.write(samples.resolve("model.glb"), body);
            mvc.perform(get(FILE).header("Authorization", userToken).header("If-None-Match", tag))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("ASSET_INTEGRITY_MISMATCH"));
            store.closeStore();
        }
    }

    @Test
    void retryRestoresMissingUploadedBodyWithoutReplacingADifferentVersion() throws Exception {
        try (var database = new StepTwoDatabase()) {
            database.jdbc.update("INSERT INTO project VALUES (?, '训练')", PROJECT);
            var store = store(database);
            var payload = new org.springframework.core.io.ByteArrayResource("project configuration".getBytes(StandardCharsets.UTF_8));
            var original = store.uploadAsset(USER, "PROJECT-SETUP", "1", payload, "application/json", "project");
            var asset = store.requireAsset(USER, "PROJECT-SETUP", "1");
            Path object = Path.of(System.getProperty("java.io.tmpdir"), "is3-uploaded-assets",
                asset.storageKey().substring("upload:".length()));
            try {
                Files.delete(object);
                var different = new org.springframework.core.io.ByteArrayResource(new byte[]{42});
                org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    store.uploadAsset(USER, asset.id(), asset.version(), different, "application/json", "shared"))
                    .isInstanceOf(com.tongji.is3.poc.common.PlatformException.class);
                assertThat(object).doesNotExist();
                assertThat(store.uploadAsset(USER, asset.id(), asset.version(), payload, "application/json", "shared"))
                    .isEqualTo(original);
                assertThat(Files.readAllBytes(object)).isEqualTo(payload.getByteArray());
                assertThat(store.requireAsset(USER, asset.id(), asset.version()).scope()).isEqualTo("project");
            } finally {
                Files.deleteIfExists(object);
                store.closeStore();
            }
        }
    }

    @Test
    void registersOriginalFileNamesPerVersionWithoutExposingStorageKeys() throws Exception {
        try (var database = new StepTwoDatabase()) {
            database.jdbc.update("INSERT INTO project VALUES (?, '训练')", PROJECT);
            saveAsset(database, "SURVEY-PREVIOUS", "legacy-grid.json", "{}", "sandbox", "application/json");
            var store = store(database);
            var data = new org.springframework.core.io.ByteArrayResource(new byte[]{10, 22});
            try {
                var first = store.uploadAsset(USER, "QUAY-AUDIT", "r7", data, "text/csv", "project", "堤岸观测.csv");
                var second = store.uploadAsset(USER, "QUAY-AUDIT", "r8", data, "text/csv", "project", "堤岸复测.csv");
                assertThat(first.fileName()).isEqualTo("堤岸观测.csv");
                assertThat(second.fileName()).isEqualTo("堤岸复测.csv");
                assertThat(store.uploadAsset(USER, "QUAY-AUDIT", "r7", data, "text/csv", "project", "again.csv"))
                    .isEqualTo(first);
                assertThat(store.openAssets(USER, null)).extracting(item -> item.fileName())
                    .containsExactly("堤岸观测.csv", "堤岸复测.csv", "legacy-grid.json");
                org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    store.uploadAsset(USER, "QUAY-AUDIT", "r9", data, "text/csv", "project", "../path.csv"))
                    .isInstanceOf(com.tongji.is3.poc.common.PlatformException.class);
            } finally {
                store.closeStore();
            }
        }
    }

    @Test
    void validatesWholeAssetAndStreamsAuthorizedRanges() throws Exception {
        try (var database = new StepTwoDatabase()) {
            database.jdbc.update("INSERT INTO project VALUES (?, '训练')", PROJECT);
            saveAsset(database, "W15", "depth.asc", "0123456789", "sandbox", "text/plain");
            saveAsset(database, "PRIVATE", "private.asc", "protected", "private", "text/plain");
            database.jdbc.update("INSERT INTO project VALUES ('OTHER', '其他项目')");
            var store = store(database);
            var tokens = new SessionTokens(Base64.getEncoder().encodeToString(new byte[32]), CLOCK);
            var registry = new ExposedInterceptors();
            new PlatformAuthMvcConfiguration(tokens, new CasbinRoleGuard(JSON, "/poc/v1")).addInterceptors(registry);
            var mvc = MockMvcBuilders.standaloneSetup(new AssetController(requestProxy(), store, null, null))
                .setControllerAdvice(new PlatformErrorAdvice()).addInterceptors(registry.handlers()).build();
            String userToken = "Bearer " + tokens.issue(USER, Duration.ofMinutes(5));
            mvc.perform(get(FILE).header("Authorization", userToken))
                .andExpect(status().isOk()).andExpect(header().string("Accept-Ranges", "bytes"))
                .andExpect(content().bytes("0123456789".getBytes(StandardCharsets.UTF_8)));
            mvc.perform(get(FILE).header("Authorization", userToken).header("Range", "bytes=2-4"))
                .andExpect(status().isPartialContent()).andExpect(header().string("Content-Range", "bytes 2-4/10"))
                .andExpect(header().string("Content-Length", "3"))
                .andExpect(content().bytes("234".getBytes(StandardCharsets.UTF_8)));
            mvc.perform(get(FILE).header("Authorization", userToken).header("Range", "bytes=-2"))
                .andExpect(status().isPartialContent()).andExpect(content().bytes("89".getBytes(StandardCharsets.UTF_8)));
            assertThat(store.rangeCacheHits()).isOne();
            assertThat(store.rangeVerifiedBytes()).isEqualTo(10);
            mvc.perform(get(FILE).header("Authorization", userToken).header("Range", "bytes=20-24"))
                .andExpect(status().isRequestedRangeNotSatisfiable()).andExpect(header().string("Content-Range", "bytes */10"));
            mvc.perform(get("/poc/v1/open/assets").header("Authorization", userToken).param("assetId", "W15"))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].assetId").value("W15"))
                .andExpect(jsonPath("$[0].byteSize").value(10));
            mvc.perform(get("/poc/v1/open/assets").header("Authorization", userToken).param("assetId", "PRIVATE"))
                .andExpect(status().isForbidden());

            var other = new SessionIdentity("OTHER", "dataset-viewer", Set.of("viewer"), Set.of(), true);
            mvc.perform(get(FILE).header("Authorization", "Bearer " + tokens.issue(other, Duration.ofMinutes(5))))
                .andExpect(status().isNotFound());
            var scoped = new SessionIdentity(PROJECT, "scoped", Set.of("viewer"), Set.of("ENT-01"), false);
            mvc.perform(get(FILE).header("Authorization", "Bearer " + tokens.issue(scoped, Duration.ofMinutes(5))))
                .andExpect(status().isForbidden());

            Files.writeString(samples.resolve("depth.asc"), "012345678X"); // byte outside requested range changed
            mvc.perform(get(FILE).header("Authorization", userToken).header("Range", "bytes=0-2"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("ASSET_INTEGRITY_MISMATCH"));
        }
    }

    @Test
    void verifiesRealS3ObjectBeforeServingPartialBytes() throws Exception {
        String endpoint = System.getenv("IS3_TEST_S3_ENDPOINT");
        assumeTrue(endpoint != null && !endpoint.isBlank(), "IS3_TEST_S3_ENDPOINT is required for the S3 integration");
        URI uri = URI.create(endpoint);
        assertThat(uri.getHost()).isIn("localhost", "127.0.0.1", "::1", "[::1]");
        String bucket = "is3-range-test-" + UUID.randomUUID().toString().replace("-", "");
        String key = "case/depth.asc";
        String original = "0123456789";
        try (var database = new StepTwoDatabase();
             var client = S3Client.builder().region(Region.US_EAST_1).endpointOverride(uri).forcePathStyle(true)
                 .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                 .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                 .serviceConfiguration(configuration -> configuration.chunkedEncodingEnabled(false))
                 .httpClientBuilder(UrlConnectionHttpClient.builder()).build()) {
            client.createBucket(builder -> builder.bucket(bucket));
            try {
                client.putObject(builder -> builder.bucket(bucket).key(key), RequestBody.fromString(original));
                assertThat(client.getObjectAsBytes(builder -> builder.bucket(bucket).key(key)).asUtf8String())
                    .isEqualTo(original);
                database.jdbc.update("INSERT INTO project VALUES (?, '训练')", PROJECT);
                database.jdbc.update("INSERT INTO asset_version VALUES (?, 'W15', '1', 'text/plain', ?, ?, ?, 'sandbox')",
                    PROJECT, original.length(), digest(original), "s3:" + key);
                var store = new DataServiceAdapter(database.jdbc, samples.toString(), "sandbox", endpoint, bucket, "us-east-1");
                try {
                    var tokens = new SessionTokens(Base64.getEncoder().encodeToString(new byte[32]), CLOCK);
                    var registry = new ExposedInterceptors();
                    new PlatformAuthMvcConfiguration(tokens, new CasbinRoleGuard(JSON, "/poc/v1")).addInterceptors(registry);
                    var mvc = MockMvcBuilders.standaloneSetup(new AssetController(requestProxy(), store, null, null))
                        .setControllerAdvice(new PlatformErrorAdvice()).addInterceptors(registry.handlers()).build();
                    String token = "Bearer " + tokens.issue(USER, Duration.ofMinutes(5));
                    mvc.perform(get(FILE).header("Authorization", token).header("Range", "bytes=3-5"))
                        .andExpect(status().isPartialContent()).andExpect(header().string("Content-Range", "bytes 3-5/10"))
                        .andExpect(content().bytes("345".getBytes(StandardCharsets.UTF_8)));
                    client.putObject(builder -> builder.bucket(bucket).key(key), RequestBody.fromString("012345678X"));
                    mvc.perform(get(FILE).header("Authorization", token).header("Range", "bytes=3-5"))
                        .andExpect(status().isUnprocessableEntity())
                        .andExpect(jsonPath("$.code").value("ASSET_INTEGRITY_MISMATCH"));
                } finally {
                    store.closeStore();
                }
            } finally {
                client.deleteObject(builder -> builder.bucket(bucket).key(key));
                client.deleteBucket(builder -> builder.bucket(bucket));
            }
        }
    }

    @Test
    void publishesVerifiedBuiltinModelAndBuildsScopedTwinInstances() throws Exception {
        try (var database = new StepTwoDatabase()) {
            database.jdbc.update("INSERT INTO project VALUES (?, '训练')", PROJECT);
            database.jdbc.update("INSERT INTO facility VALUES (?, 'ENT-01', 'entrance', '北入口')", PROJECT);
            database.jdbc.update("INSERT INTO facility VALUES (?, 'ENT-02', 'entrance', '南入口')", PROJECT);
            database.jdbc.update("INSERT INTO facility VALUES (?, 'PT-01', 'point', '水深测点')", PROJECT);
            database.jdbc.update("INSERT INTO meta_dict VALUES (?, 'facility_entrance', '1', 'general', '入口', '{}', 'published')", PROJECT);
            saveAsset(database, "DISPLAY", "display.gltf", """
                {"asset":{"version":"2.0"},"nodes":[{"extras":{"objectId":"ENT-01","customModelId":"mesh-entrance-north"}}]}
                """, "sandbox", "model/gltf+json");
            var audit = new AuditEventStore(database.jdbc, CLOCK);
            var twins = new TwinGroupService(database.jdbc, JSON, store(database),
                new RegistryService(database.jdbc, JSON, CLOCK, audit),
                new WorkQueueLeaseWorker(database.jdbc, database.manager, CLOCK, 3), audit);
            var gltf = JSON.readValue("""
                {"jobId":"JOB-1","modelId":"DISPLAY","version":"1","layerRole":"interactive",
                 "sourceFormat":"gltf","engineMode":"builtin","sourceAsset":{"assetId":"DISPLAY","version":"1"},
                 "spatialTransform":{"crs":"DEMO-ENU","originLonLat":[114.1917,22.3819]}}
                """, ModelJobRequest.class);
            assertThat(database.transaction(() -> twins.createModelJob(USER, gltf)).state())
                .isEqualTo(CreateModelJob202Response.StateEnum.PUBLISHED);
            var group = JSON.readValue("""
                {"groupId":"G1","templateCode":"TPL-FLOOD-ENTRANCE","label":"入口孪生组","modelId":"DISPLAY",
                 "mainDictCode":"facility_entrance","mainDictVersion":"1","filter":{"kind":"entrance"},
                 "subBindings":[{"subName":"实时水深","subType":"mon_water_depth","category":"telemetry"}]}
                """, TwinGroupRequest.class);
            assertThat(database.transaction(() -> twins.createTwinGroup(USER, group)).instanceCount()).isEqualTo(2);
            var scoped = new SessionIdentity(PROJECT, "viewer", Set.of("viewer"), Set.of("ENT-01"), false);
            assertThat(twins.listTwinInstances(scoped, "G1").instances()).singleElement().satisfies(instance -> {
                assertThat(instance.objectId()).isEqualTo("ENT-01");
                assertThat(instance.customModelId()).isEqualTo("mesh-entrance-north");
                assertThat(instance.subTypes()).containsExactly("mon_water_depth");
            });
            for (String version : List.of("9", "10", "survey-a")) {
                var model = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.valueToTree(gltf);
                model.put("version", version).put("jobId", "V-" + version);
                var job = JSON.treeToValue(model, ModelJobRequest.class);
                twins.createModelJob(USER, job);
                var copy = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.valueToTree(group);
                copy.put("groupId", "GROUP-" + version);
                twins.createTwinGroup(USER, JSON.treeToValue(copy, TwinGroupRequest.class));
                assertThat(twins.listTwinGroups(USER)).filteredOn(g -> g.groupId().equals("GROUP-" + version))
                    .singleElement().satisfies(g -> {
                        assertThat(g.modelVersion()).isEqualTo(version);
                        assertThat(g.sourceSha256()).hasSize(64);
                    });
            }
            var old = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.valueToTree(group);
            old.put("groupId", "PINNED").put("modelVersion", "9");
            twins.createTwinGroup(USER, JSON.treeToValue(old, TwinGroupRequest.class));
            assertThat(twins.listTwinGroups(USER)).filteredOn(g -> g.groupId().equals("PINNED"))
                .singleElement().satisfies(g -> assertThat(g.modelVersion()).isEqualTo("9"));
            assertThat(twins.listTwinGroups(new SessionIdentity("other", "viewer", Set.of("viewer"), Set.of(), true))).isEmpty();
            var external = JSON.readValue("""
                {"jobId":"JOB-2","modelId":"SUITGP-DEMO","version":"1","layerRole":"interactive",
                 "sourceFormat":"fbx","engineMode":"suitgp","suitgpProjectId":"configured-demo-project",
                 "spatialTransform":{"crs":"DEMO-ENU","originLonLat":[114.1917,22.3819]}}
                """, ModelJobRequest.class);
            assertThat(database.transaction(() -> twins.createModelJob(USER, external)).state())
                .isEqualTo(CreateModelJob202Response.StateEnum.QUEUED);
            assertThat(database.jdbc.queryForObject("SELECT kind FROM work_queue WHERE project_id = ? AND job_id = 'JOB-2'",
                String.class, PROJECT)).isEqualTo("model.convert");
        }
    }

    @Test
    void rejectsDamagedFbxAndRetriesOnlyTheSameRegisteredInput() throws Exception {
        try (var database = new StepTwoDatabase()) {
            database.jdbc.update("INSERT INTO project VALUES (?, '模型转换测试')", PROJECT);
            saveAsset(database,"SOURCE","damaged.fbx","无效的工程模型","sandbox","application/octet-stream");
            var store = store(database);
            var clock = Clock.systemUTC();
            var audit = new AuditEventStore(database.jdbc,clock);
            var queue = new WorkQueueLeaseWorker(database.jdbc,database.manager,clock,2);
            var twins = new TwinGroupService(database.jdbc,JSON,store,new RegistryService(database.jdbc,JSON,clock,audit),queue,audit);
            var worker = new com.tongji.is3.poc.twin.ModelConversionWorker(database.jdbc,JSON,store,queue,audit,"/bin/false");
            var request = JSON.readValue("""
                {"jobId":"F1","modelId":"M1","version":"2","layerRole":"interactive","sourceFormat":"fbx",
                 "engineMode":"builtin","sourceAsset":{"assetId":"SOURCE","version":"1"},
                 "spatialTransform":{"crs":"ENU","originLonLat":[121,31]}}
                """, ModelJobRequest.class);
            assertThat(database.transaction(() -> twins.createModelJob(USER,request)).state().getValue()).isEqualTo("queued");
            worker.processOne();
            assertThat(twins.listModelJobs(USER)).singleElement().satisfies(job -> {
                assertThat(job.state()).isEqualTo("failed");
                assertThat(job.message()).contains("转换");
                assertThat(job.outputAsset()).isNull();
            });
            assertThat(database.transaction(() -> twins.createModelJob(USER,request)).state().getValue()).isEqualTo("queued");
            assertThat(database.jdbc.queryForObject("SELECT attempts FROM work_queue WHERE job_id='F1'",Integer.class)).isZero();
            worker.stop();
            store.closeStore();
        }
    }

    private DataServiceAdapter store(StepTwoDatabase database) {
        return new DataServiceAdapter(database.jdbc, samples.toString(), "sandbox", "", "", "us-east-1");
    }

    private void saveAsset(StepTwoDatabase database, String id, String file, String content, String scope,
                           String mediaType) throws Exception {
        Files.writeString(samples.resolve(file), content);
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        database.jdbc.update("INSERT INTO asset_version VALUES (?, ?, '1', ?, ?, ?, ?, ?)", PROJECT, id, mediaType,
            bytes.length, digest(content), "sample:" + file, scope);
    }

    private static String digest(String content) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8)));
    }

    private static HttpServletRequest requestProxy() {
        return (HttpServletRequest) Proxy.newProxyInstance(HttpServletRequest.class.getClassLoader(),
            new Class<?>[]{HttpServletRequest.class}, (proxy, method, args) -> method.invoke(
                ((ServletRequestAttributes) RequestContextHolder.currentRequestAttributes()).getRequest(), args));
    }

    private static final class ExposedInterceptors extends InterceptorRegistry {
        HandlerInterceptor[] handlers() {
            return getInterceptors().stream().map(HandlerInterceptor.class::cast).toArray(HandlerInterceptor[]::new);
        }
    }
}
