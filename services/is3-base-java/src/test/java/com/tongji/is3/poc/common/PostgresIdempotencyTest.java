package com.tongji.is3.poc.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.common.IdempotencyAspect.CommandKey;
import com.tongji.is3.poc.common.IdempotencyAspect.Outcome;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledIfEnvironmentVariable(named = "IS3_TEST_JDBC_URL", matches = ".+")
class PostgresIdempotencyTest {
    private final ObjectMapper json = new ObjectMapper();
    private final CommandKey key = new CommandKey("P01", "researcher", "collectResult", "test-1",
        "/poc/v1/runs/R-W01/collect");
    private JdbcTemplate admin;
    private JdbcTemplate jdbc;
    private String schema;
    private IdempotencyAspect commands;

    @BeforeEach
    void createIndependentSchema() {
        admin = new JdbcTemplate(dataSource());
        schema = "idem_test_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + schema);
        var dataSource = dataSource();
        dataSource.setSchema(schema);
        var scripts = new ResourceDatabasePopulator(
            new ClassPathResource("db/migration/V1__core_schema.sql"),
            new ClassPathResource("db/migration/V3__command_replay_and_utc_leases.sql"));
        scripts.execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO project (project_id, name) VALUES ('P01', '第一项目'), ('P02', '第二项目')");
        commands = new IdempotencyAspect(jdbc, json, new DataSourceTransactionManager(dataSource));
    }

    @AfterEach
    void dropTestSchema() {
        if (schema != null) {
            admin.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @Test
    void storesOneResponseDuringConcurrentDuplicateAndPreservesDecimalOnReplay() throws Exception {
        var firstStarted = new CountDownLatch(1);
        var allowFirstToComplete = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> commands.execute(key, body("{\"depth\":0.120,\"id\":\"R-W01\"}"), () -> {
                enqueueWork();
                firstStarted.countDown();
                await(allowFirstToComplete);
                return success();
            }));
            try {
                assertThat(firstStarted.await(5, TimeUnit.SECONDS)).isTrue();
                var repeated = executor.submit(() -> commands.execute(key, body("{\"id\":\"R-W01\",\"depth\":0.12}"),
                    () -> { throw new AssertionError("The duplicate must not run the command"); }));
                assertThatThrownBy(() -> repeated.get(200, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                allowFirstToComplete.countDown();
                Outcome initial = first.get(5, TimeUnit.SECONDS);
                Outcome replay = repeated.get(5, TimeUnit.SECONDS);
                assertThat(replay).isEqualTo(initial);
                assertThat(json.writeValueAsString(replay.body())).contains("\"depth\":0.120");
                assertThat(jdbc.queryForObject("SELECT count(*) FROM command_log", Integer.class)).isEqualTo(1);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM work_queue", Integer.class)).isEqualTo(1);
            } finally {
                allowFirstToComplete.countDown();
            }
        }
    }

    @Test
    void rejectsDifferentBodyOrTargetAndKeepsOriginalResult() {
        commands.execute(key, body("{\"version\":1}"), this::success);
        var otherTarget = new CommandKey("P01", "researcher", "collectResult", "test-1",
            "/poc/v1/runs/R-W02/collect");

        assertThatThrownBy(() -> commands.execute(key, body("{\"version\":2}"), this::success))
            .isInstanceOfSatisfying(PlatformException.class, this::assertConflict);
        assertThatThrownBy(() -> commands.execute(otherTarget, body("{\"version\":1}"), this::success))
            .isInstanceOfSatisfying(PlatformException.class, this::assertConflict);
        assertThat(commands.execute(key, body("{\"version\":1}"),
            () -> { throw new AssertionError("Must replay the original"); })).isEqualTo(success());
    }

    @Test
    void rollbackReleasesKeyAndRollsBackWorkQueueSideEffect() {
        assertThatThrownBy(() -> commands.execute(key, body("{\"version\":1}"), () -> {
            enqueueWork();
            throw new IllegalStateException("Execution failed");
        })).isInstanceOf(IllegalStateException.class).hasMessage("Execution failed");

        assertThat(jdbc.queryForObject("SELECT count(*) FROM command_log", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM work_queue", Integer.class)).isZero();
        assertThat(commands.execute(key, body("{\"version\":2}"), this::success)).isEqualTo(success());
    }

    @Test
    void isolatesKeysByProjectPrincipalAndOperation() {
        var otherProject = new CommandKey("P02", "researcher", "collectResult", "test-1", key.targetPath());
        var otherPrincipal = new CommandKey("P01", "reviewer", "collectResult", "test-1", key.targetPath());
        var otherOperation = new CommandKey("P01", "researcher", "verifyDisplay", "test-1",
            "/poc/v1/runs/R-W01/display-checks");

        commands.execute(key, body("{}"), this::success);
        commands.execute(otherProject, body("{\"project\":2}"), this::success);
        commands.execute(otherPrincipal, body("{\"principal\":2}"), this::success);
        commands.execute(otherOperation, body("{\"operation\":2}"), this::success);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM command_log", Integer.class)).isEqualTo(4);
    }

    private void enqueueWork() {
        jdbc.update("""
            INSERT INTO work_queue (project_id, job_id, kind, business_ref, payload_json, state)
            VALUES ('P01', 'JOB-01', 'collect', 'R-W01', '{}', 'queued')
            """);
    }

    private Outcome success() {
        var response = json.createObjectNode().put("runId", "R-W01").put("depth", new BigDecimal("0.120"));
        return new Outcome(202, response, "R-W01");
    }

    private void assertConflict(PlatformException failure) {
        assertThat(failure.status().value()).isEqualTo(409);
        assertThat(failure.code()).isEqualTo("IDEMPOTENCY_CONFLICT");
    }

    private static byte[] body(String json) {
        return json.getBytes(StandardCharsets.UTF_8);
    }

    private static DriverManagerDataSource dataSource() {
        return new DriverManagerDataSource(System.getenv("IS3_TEST_JDBC_URL"),
            System.getenv("IS3_TEST_DB_USER"), System.getenv("IS3_TEST_DB_PASSWORD"));
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("The first request did not resume");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError("The request was interrupted", exception);
        }
    }
}
