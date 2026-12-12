package com.tongji.is3.poc.adapter.data;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.adapter.DataServiceAdapter;
import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.common.AuditEventStore;
import com.tongji.is3.poc.common.PlatformException;
import com.tongji.is3.poc.registry.ProjectSetupRegistry;
import com.tongji.is3.poc.registry.StepTwoDatabase;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;
import software.amazon.awssdk.services.s3.S3Client;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Clock;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class R1StorageTest {
    private static final byte[] CONTENT = "iS3 文件生命周期验收".getBytes(StandardCharsets.UTF_8);

    @Test
    void verifiesAutomaticBucketCreationImmutableBytesAndIdempotentLegacyMigration() throws Exception {
        String endpoint = System.getenv("IS3_TEST_S3_ENDPOINT");
        assumeTrue(endpoint != null && !endpoint.isBlank(), "集成测试需要本地 S3");
        String bucket = "is3-r1-test-" + UUID.randomUUID().toString().substring(0, 12);
        try (var db = fixture()) {
            var actor = admin();
            var legacy = new DataServiceAdapter(db.jdbc, "/samples/files", "sandbox", "", "", "us-east-1");
            var store = new DataServiceAdapter(db.jdbc, "/samples/files", "sandbox", endpoint, bucket, "us-east-1");
            boolean initialized = false;
            try {
                ReflectionTestUtils.invokeMethod(store, "initializeStorage");
                initialized = true;
                legacy.uploadBytes(actor, "LEGACY", "1", CONTENT, "text/plain", "project", "legacy.txt");
                var uploaded = store.uploadBytes(actor, "R1-FILE", "1", CONTENT, "text/plain", "project", "test.txt");
                assertThat(store.requireAsset(actor, "R1-FILE", "1").storageKey())
                    .isEqualTo("s3:projects/PRJ-R1/assets/R1-FILE/1/" + uploaded.sha256());
                var json = new ObjectMapper();
                var move = new AssetStorageMigration(db.jdbc, db.manager, store, json, new AuditEventStore(db.jdbc, Clock.systemUTC()));
                assertThat(move.migrate(actor, true).candidates()).isEqualTo(1);
                assertThat(move.migrate(actor, false).migrated()).isEqualTo(1);
                assertThat(move.migrate(actor, false).candidates()).isZero();
                try (var verified = store.verify(store.requireAsset(actor, "LEGACY", "1"))) {
                    assertThat(Files.readAllBytes(verified.path())).isEqualTo(CONTENT);
                }
                assertThat(store.storageStatus(actor).s3ObjectCount()).isEqualTo(2);
            } finally {
                try {
                    if (initialized) {
                        // SeaweedFS 按桶分配卷，测试结束须释放本次随机桶，避免影响下一组集成测试。
                        var client = (S3Client) ReflectionTestUtils.getField(store, "s3");
                        var objects = client.listObjectsV2(request -> request.bucket(bucket).prefix("projects/PRJ-R1/assets/"));
                        for (var object : objects.contents()) {
                            client.deleteObject(request -> request.bucket(bucket).key(object.key()));
                        }
                        client.deleteBucket(request -> request.bucket(bucket));
                    }
                } finally {
                    store.closeStore();
                    legacy.closeStore();
                }
            }
        }
    }

    @Test
    void showsPublishedSceneReferencesAndRestoresMetadataToOriginalFolder() {
        try (var db = fixture()) {
            var actor = admin();
            var json = new ObjectMapper();
            var clock = Clock.systemUTC();
            var audit = new AuditEventStore(db.jdbc, clock);
            var store = new DataServiceAdapter(db.jdbc, "/samples/files", "sandbox", "", "", "us-east-1");
            try {
                var setup = new ProjectSetupRegistry(db.jdbc, store, json, audit, clock, null, null);
                var lifecycle = new AssetLifecycle(db.jdbc, json, store, audit, setup);
                store.uploadBytes(actor, "R1-FILE", "1", CONTENT, "text/plain", "project", "old.txt");
                db.transaction(() -> lifecycle.createFolder(actor, new AssetLifecycle.FolderInput("/tables/验收", "验收")));
                db.transaction(() -> lifecycle.update(actor, "R1-FILE", "1", json.createObjectNode()
                    .put("filename", "new.txt").put("folderPath", "/tables/验收")));
                db.jdbc.update("""
                    INSERT INTO config_version(project_id,config_id,version,kind,state,config_json)
                    VALUES ('PRJ-R1','SC-R1','1','scene','published','{"model":{"assetId":"R1-FILE","version":"1"}}')
                    """);
                assertThatThrownBy(() -> db.transaction(() -> {
                    lifecycle.delete(actor, "R1-FILE", "1", true);
                    return true;
                })).isInstanceOfSatisfying(PlatformException.class, error -> {
                    assertThat(error.status().value()).isEqualTo(409);
                    assertThat(error.code()).isEqualTo("ASSET_IN_USE");
                    assertThat(error.details().get("references").toString()).contains("SC-R1");
                });
                db.jdbc.update("UPDATE config_version SET state='retired' WHERE project_id='PRJ-R1'");
                db.transaction(() -> { lifecycle.delete(actor, "R1-FILE", "1", false); return true; });
                assertThat(store.openAssets(actor, null)).isEmpty();
                assertThat(store.openAssets(actor, null, true)).hasSize(1);
                var restored = db.transaction(() -> lifecycle.restore(actor, "R1-FILE", "1"));
                assertThat(restored.folderPath()).isEqualTo("/tables/验收");
                assertThat(restored.fileName()).isEqualTo("new.txt");
            } finally {
                store.closeStore();
            }
        }
    }

    private StepTwoDatabase fixture() {
        var db = new StepTwoDatabase();
        try {
            new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V13__project_setup_publication.sql"),
                new ClassPathResource("db/migration/V20__spatial_run_results.sql"),
                new ClassPathResource("db/migration/V20_3__spatial_upload_and_layers.sql"))
                .execute(db.manager.getDataSource());
            db.jdbc.update("INSERT INTO project(project_id,name) VALUES ('PRJ-R1','R1')");
            return db;
        } catch (RuntimeException failure) {
            db.close();
            throw failure;
        }
    }

    private static SessionIdentity admin() {
        return new SessionIdentity("PRJ-R1", "actor", Set.of("project_admin"), Set.of(), true);
    }
}
