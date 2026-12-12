package com.tongji.is3.poc.registry;

import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

public final class StepTwoDatabase implements AutoCloseable {
    private final JdbcTemplate admin;
    private final String schema;
    public final JdbcTemplate jdbc;
    public final DataSourceTransactionManager manager;

    public StepTwoDatabase() {
        String url = System.getenv("IS3_TEST_JDBC_URL");
        assumeTrue(url != null && !url.isBlank(), "IS3_TEST_JDBC_URL is required for PostgreSQL tests");
        String user = System.getenv("IS3_TEST_DB_USER");
        String password = System.getenv("IS3_TEST_DB_PASSWORD");
        admin = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
        schema = "is3_step2_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + schema);
        try {
            var dataSource = new DriverManagerDataSource(url, user, password);
            dataSource.setSchema(schema);
            var migrations = new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V1__core_schema.sql"),
                new ClassPathResource("db/migration/V3__command_replay_and_utc_leases.sql"),
                new ClassPathResource("db/migration/V14__asset_filename.sql"),
                new ClassPathResource("db/migration/V15__mqtt_listener_feedback.sql"),
                new ClassPathResource("db/migration/V17__binding_revisions_and_directory.sql"),
                new ClassPathResource("db/migration/V18__iot_product_template_reference.sql"),
                new ClassPathResource("db/migration/V19_1__iot_device_channels.sql"),
                new ClassPathResource("db/migration/V19_2__iot_facility_zone_bindings.sql"),
                new ClassPathResource("db/migration/V20_1__project_setup_draft.sql"),
                new ClassPathResource("db/migration/V20_2__facility_zone_objects.sql"),
                new ClassPathResource("db/migration/V24__project_configuration_domains.sql"),
                new ClassPathResource("db/migration/V25__dictionary_business_data.sql"),
                new ClassPathResource("db/migration/V26__spatial_model_registration.sql"),
                new ClassPathResource("db/migration/V29__production_analysis_tasks.sql"));
            migrations.execute(dataSource);
            jdbc = new JdbcTemplate(dataSource);
            applyPublicationMigration(jdbc);
            applyR1Lifecycle(jdbc);
            new ResourceDatabasePopulator(new ClassPathResource("db/migration/V31__draft_revision_and_summary.sql"))
                .execute(dataSource);
            manager = new DataSourceTransactionManager(dataSource);
        } catch (RuntimeException exception) {
            close();
            throw exception;
        }
    }

    public static void applyPublicationMigration(JdbcTemplate jdbc) {
        try {
            var source = new ClassPathResource("db/migration/V11__model_publication_and_run_poll.sql");
            jdbc.execute(source.getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("无法读取模型发布序号迁移", failure);
        }
    }

    public static void applyR1Lifecycle(JdbcTemplate jdbc) {
        // 局部单元测试仅加载文件与台账部分。账号集成测试会执行完整迁移。
        String sql = r1Migration();
        jdbc.execute(sql.substring(sql.indexOf("-- 6. project"), sql.indexOf("CREATE UNIQUE INDEX IF NOT EXISTS idx_org_sibling_name")));
    }

    public static void applyR1Access(JdbcTemplate jdbc) {
        jdbc.execute(r1Migration());
    }

    private static String r1Migration() {
        try {
            return new ClassPathResource("db/migration/V23__rbac_lifecycle_crud_and_s3_storage.sql")
                .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("无法读取 R1 迁移", failure);
        }
    }

    public <T> T transaction(Supplier<T> action) {
        return Objects.requireNonNull(new TransactionTemplate(manager).execute(status -> action.get()));
    }

    @Override
    public void close() {
        admin.execute("DROP SCHEMA " + schema + " CASCADE");
    }
}
