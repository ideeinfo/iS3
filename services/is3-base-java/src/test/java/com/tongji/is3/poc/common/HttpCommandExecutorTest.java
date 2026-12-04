package com.tongji.is3.poc.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.auth.SessionIdentity;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.http.MockHttpInputMessage;
import org.springframework.mock.web.MockHttpServletRequest;

class HttpCommandExecutorTest {
    private static final String TARGET = "/poc/v1/runs/R-W01/collect";

    @Test
    void authenticatedCommandUsesTheOriginalJsonAndWritesOneAuditEvent() throws Exception {
        String jdbcUrl = System.getenv("IS3_TEST_JDBC_URL");
        assumeTrue(jdbcUrl != null && !jdbcUrl.isBlank(), "Requires a local PostgreSQL test database");
        var db = new DriverManagerDataSource(jdbcUrl,
            System.getenv("IS3_TEST_DB_USER"), System.getenv("IS3_TEST_DB_PASSWORD"));
        var jdbc = new JdbcTemplate(db);
        String schema = "is3_http_command_" + UUID.randomUUID().toString().replace("-", "");
        jdbc.execute("CREATE SCHEMA " + schema);
        try {
            db.setSchema(schema);
            new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V1__core_schema.sql"),
                new ClassPathResource("db/migration/V3__command_replay_and_utc_leases.sql")
            ).execute(db);
            jdbc.update("INSERT INTO project (project_id, name) VALUES (?, ?)", "poc", "iS3");
            var json = new ObjectMapper();
            var http = new HttpCommandExecutor(new IdempotencyAspect(jdbc, json, new DataSourceTransactionManager(db)),
                new AuditEventStore(jdbc, Clock.systemUTC()), json);
            var calls = new AtomicInteger();

            var first = http.execute(command("{\"amount\":0.120,\"note\":\"水尺\"}"), "collectResult",
                Result.class, Result::runId, () -> ResponseEntity.accepted().body(new Result("R-W01", calls.incrementAndGet())));
            var retry = http.execute(command(" {\"note\":\"水尺\",\"amount\":0.12} "), "collectResult",
                Result.class, Result::runId, () -> ResponseEntity.ok(new Result("R-W01", calls.incrementAndGet())));

            assertThat(first.getStatusCode().value()).isEqualTo(202);
            assertThat(retry).isEqualTo(first);
            assertThat(calls).hasValue(1);
            assertThatThrownBy(() -> http.execute(command("{\"amount\":null,\"amount\":0.12}"), "collectResult",
                Result.class, Result::runId, () -> ResponseEntity.ok(new Result("R-W01", calls.incrementAndGet()))))
                .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(400));
            assertThatThrownBy(() -> http.execute(command("{\"amount\":0.121,\"note\":\"水尺\"}"), "collectResult",
                Result.class, Result::runId, () -> ResponseEntity.ok(new Result("R-W01", calls.incrementAndGet()))))
                .isInstanceOfSatisfying(PlatformException.class, error -> assertThat(error.status().value()).isEqualTo(409));
            assertThat(calls).hasValue(1);
            assertThat(jdbc.queryForList("SELECT business_ref FROM audit_event", String.class)).containsExactly("R-W01");
        } finally {
            db.setSchema("public");
            jdbc.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    private MockHttpServletRequest command(String json) throws Exception {
        var request = new MockHttpServletRequest("POST", TARGET);
        request.setAttribute(SessionIdentity.class.getName(), new SessionIdentity("poc", "researcher", Set.of("research")));
        request.addHeader("Idempotency-Key", "collect-1");
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        var input = new MockHttpInputMessage(bytes);
        input.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        var bodyAdvice = new OriginalCommandBody(request);
        assertThat(bodyAdvice.supports(null, Result.class, MappingJackson2HttpMessageConverter.class)).isTrue();
        assertThat(bodyAdvice.beforeBodyRead(input, null, Result.class, MappingJackson2HttpMessageConverter.class)
            .getBody().readAllBytes()).isEqualTo(bytes);
        return request;
    }

    record Result(String runId, int effects) {}
}
