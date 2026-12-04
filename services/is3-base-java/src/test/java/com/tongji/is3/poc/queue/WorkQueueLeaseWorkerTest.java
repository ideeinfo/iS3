package com.tongji.is3.poc.queue;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class WorkQueueLeaseWorkerTest {
    private static final String PROJECT = "SHATIN";
    private static final String OTHER_PROJECT = "BRIDGE";
    private static final String KIND = "SUBMIT";
    private static final Duration LEASE_TIME = Duration.ofSeconds(20);
    private static final Instant INITIAL_TIME = Instant.parse("2026-11-25T05:00:00.123456Z");
    private static JdbcTemplate admin;
    private static JdbcTemplate jdbc;
    private static String schema;
    private static DataSourceTransactionManager transactions;

    private MutableClock clock;
    private WorkQueueLeaseWorker worker;

    @BeforeAll
    static void prepareSchema() {
        String url = System.getenv("IS3_TEST_JDBC_URL");
        assumeTrue(url != null && !url.isBlank(), "IS3_TEST_JDBC_URL is required for PostgreSQL tests");
        String user = System.getenv("IS3_TEST_DB_USER");
        String password = System.getenv("IS3_TEST_DB_PASSWORD");
        admin = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
        schema = "is3_queue_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + schema);

        var datasource = new DriverManagerDataSource(url, user, password);
        datasource.setSchema(schema);
        var migrations = new ResourceDatabasePopulator(
            new ClassPathResource("db/migration/V1__core_schema.sql"),
            new ClassPathResource("db/migration/V3__command_replay_and_utc_leases.sql"));
        migrations.execute(datasource);
        jdbc = new JdbcTemplate(datasource);
        jdbc.setQueryTimeout(4);
        transactions = new DataSourceTransactionManager(datasource);
        jdbc.update("INSERT INTO project (project_id, name) VALUES (?, ?), (?, ?)",
            PROJECT, "沙田", OTHER_PROJECT, "桥梁");
    }

    @AfterAll
    static void removeSchema() {
        if (schema != null) {
            admin.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM work_queue");
        clock = new MutableClock(INITIAL_TIME);
        worker = new WorkQueueLeaseWorker(jdbc, transactions, clock, 2);
    }

    @Test
    void concurrentWorkersClaimExactlyOneCopy() throws Exception {
        enqueue("submit-1");
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var start = new CountDownLatch(1);
            List<Future<Optional<WorkQueueLeaseWorker.Lease>>> contenders = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                contenders.add(executor.submit(() -> {
                    start.await();
                    return worker.claim(PROJECT, KIND, LEASE_TIME);
                }));
            }
            start.countDown();
            var claims = new ArrayList<WorkQueueLeaseWorker.Lease>();
            for (var contender : contenders) {
                contender.get(5, TimeUnit.SECONDS).ifPresent(claims::add);
            }
            assertThat(claims).singleElement().satisfies(lease -> {
                assertThat(lease.jobId()).isEqualTo("submit-1");
                assertThat(lease.attempt()).isEqualTo(1);
                assertThat(lease.expiresAt()).isEqualTo(INITIAL_TIME.plus(LEASE_TIME));
            });
        }
    }

    @Test
    void claimSkipsLockedRowsAndKeepsProjectAndKindBoundaries() {
        enqueue("submit-a");
        enqueue("submit-b");
        worker.enqueue(PROJECT, "collect-a", "COLLECT", "R-W01", "{}");
        worker.enqueue(OTHER_PROJECT, "submit-a", KIND, "R-B01", "{}");

        var transaction = new TransactionTemplate(transactions);
        transaction.executeWithoutResult(status -> {
            jdbc.queryForObject("""
                SELECT job_id FROM work_queue
                 WHERE project_id = ? AND job_id = 'submit-a' FOR UPDATE
                """, String.class, PROJECT);
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var future = executor.submit(() -> worker.claim(PROJECT, KIND, LEASE_TIME));
                var otherLease = future.get(5, TimeUnit.SECONDS).orElseThrow();
                assertThat(otherLease.jobId()).isEqualTo("submit-b");
                assertThat(otherLease.projectId()).isEqualTo(PROJECT);
                assertThat(otherLease.kind()).isEqualTo(KIND);
            } catch (Exception error) {
                throw new AssertionError("claim did not skip the locked row", error);
            }
        });
        assertThat(state(PROJECT, "collect-a")).isEqualTo("queued");
        assertThat(state(OTHER_PROJECT, "submit-a")).isEqualTo("queued");
    }

    @Test
    void renewalExtendsTheLeaseAndTakeoverFencesStaleWorkers() {
        enqueue("submit-1");
        var original = claim();
        clock.advance(Duration.ofSeconds(5));
        var renewed = worker.renew(original, LEASE_TIME).orElseThrow();
        assertThat(renewed.attempt()).isEqualTo(original.attempt());
        assertThat(renewed.expiresAt()).isEqualTo(INITIAL_TIME.plusSeconds(25));
        clock.advance(Duration.ofSeconds(16));
        assertThat(worker.claim(PROJECT, KIND, LEASE_TIME)).isEmpty();
        clock.advance(Duration.ofSeconds(4));
        assertThat(worker.renew(original, LEASE_TIME)).isEmpty();
        assertThat(worker.complete(original)).isFalse();

        var next = claim();
        assertThat(next.attempt()).isEqualTo(2);
        assertThat(next.businessRef()).isEqualTo(original.businessRef());
        assertThat(next.payloadJson()).isEqualTo(original.payloadJson());
        assertThat(worker.renew(original, LEASE_TIME)).isEmpty();
        assertThat(worker.retry(original, Duration.ZERO)).isFalse();
        assertThat(worker.complete(original, () -> {
            throw new AssertionError("stale worker was allowed to save its result");
        })).isFalse();
        assertThat(worker.complete(next)).isTrue();
        assertThat(state(PROJECT, next.jobId())).isEqualTo("done");
    }

    @Test
    void retryBackoffDelaysClaimAndStopsAtMaxAttempts() {
        enqueue("submit-1");
        assertThat(worker.retry(claim(), Duration.ofSeconds(10))).isTrue();
        assertThat(state(PROJECT, "submit-1")).isEqualTo("queued");
        clock.advance(Duration.ofSeconds(9));
        assertThat(worker.claim(PROJECT, KIND, LEASE_TIME)).isEmpty();
        clock.advance(Duration.ofSeconds(1));
        var next = claim();
        assertThat(next.attempt()).isEqualTo(2);
        assertThat(worker.retry(next, Duration.ZERO)).isTrue();
        assertThat(state(PROJECT, "submit-1")).isEqualTo("held");
        assertThat(worker.claim(PROJECT, KIND, LEASE_TIME)).isEmpty();
    }

    @Test
    void exhaustedCrashedJobMovesToHeldAndDoesNotBlockNextJob() {
        enqueue("submit-1");
        claim();
        clock.advance(LEASE_TIME);
        assertThat(claim().attempt()).isEqualTo(2);
        clock.advance(LEASE_TIME);
        enqueue("submit-2");
        assertThat(claim().jobId()).isEqualTo("submit-2");
        assertThat(state(PROJECT, "submit-1")).isEqualTo("held");
    }

    @Test
    void enqueuingAndSavingResultParticipateInTheDatabaseTransaction() {
        var transaction = new TransactionTemplate(transactions);
        transaction.executeWithoutResult(status -> {
            enqueue("rolled-back-submit");
            status.setRollbackOnly();
        });
        assertThat(worker.claim(PROJECT, KIND, LEASE_TIME)).isEmpty();

        enqueue("submit-1");
        var lease = claim();
        Runnable persist = () -> jdbc.update("UPDATE project SET name = ? WHERE project_id = ?", "已保存", PROJECT);
        assertThatThrownBy(() -> worker.complete(lease, () -> {
            persist.run();
            throw new IllegalStateException("simulated database failure");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(state(PROJECT, lease.jobId())).isEqualTo("leased");
        assertThat(projectName()).isEqualTo("沙田");

        assertThat(worker.complete(lease, persist)).isTrue();
        assertThat(state(PROJECT, lease.jobId())).isEqualTo("done");
        assertThat(projectName()).isEqualTo("已保存");
    }

    private void enqueue(String jobId) {
        worker.enqueue(PROJECT, jobId, KIND, "R-W01", "{\"requestKey\":\"W01-v1\"}");
    }

    private WorkQueueLeaseWorker.Lease claim() {
        return worker.claim(PROJECT, KIND, LEASE_TIME).orElseThrow();
    }

    private String state(String project, String job) {
        return jdbc.queryForObject("SELECT state FROM work_queue WHERE project_id = ? AND job_id = ?",
            String.class, project, job);
    }

    private String projectName() {
        return jdbc.queryForObject("SELECT name FROM project WHERE project_id = ?", String.class, PROJECT);
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        private MutableClock(Instant current) {
            this.current = new AtomicReference<>(current);
        }

        private void advance(Duration elapsed) {
            current.updateAndGet(instant -> instant.plus(elapsed));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(instant(), zone);
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
