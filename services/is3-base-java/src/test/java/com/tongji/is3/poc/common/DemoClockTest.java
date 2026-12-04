package com.tongji.is3.poc.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class DemoClockTest {
    private static final Instant SERVER_TIME = Instant.parse("2026-11-25T05:12:09Z");
    private static final String DEMO_HEADER = "2026-11-16T08:30:00+08:00";
    private static final Clock SERVER_CLOCK = Clock.fixed(SERVER_TIME, ZoneOffset.UTC);

    @Test
    void sandboxUsesTheRequestClockAndFallsBackToConfiguration() {
        var provider = new DemoClockProvider(SERVER_CLOCK, "sandbox", "2026-11-16T08:15:00+08:00");
        assertThat(provider.businessTime(DEMO_HEADER)).isEqualTo(Instant.parse("2026-11-16T00:30:00Z"));
        assertThat(provider.businessTime(null)).isEqualTo(Instant.parse("2026-11-16T00:15:00Z"));
        assertThatThrownBy(() -> provider.businessTime("2026-11-16T08:30:00"))
            .isInstanceOfSatisfying(PlatformException.class, error -> {
                assertThat(error.status().value()).isEqualTo(400);
                assertThat(error.fields()).containsExactly(DemoClockProvider.HEADER);
            });
    }

    @Test
    void productionAndTheHttpResponseDateUseTheRealUtcClock() throws Exception {
        var provider = new DemoClockProvider(SERVER_CLOCK, "production", "ignored");
        assertThat(provider.businessTime(DEMO_HEADER)).isEqualTo(SERVER_TIME);
        assertThat(provider.businessTime("ignored")).isEqualTo(SERVER_TIME);

        var request = new MockHttpServletRequest();
        request.addHeader(DemoClockProvider.HEADER, DEMO_HEADER);
        var response = new MockHttpServletResponse();
        new ServerDateFilter(SERVER_CLOCK).doFilter(request, response, (req, res) -> {});
        assertThat(response.getHeader(HttpHeaders.DATE)).isEqualTo("Wed, 25 Nov 2026 05:12:09 GMT");
    }

    @Test
    void theAuditRowRetainsUtcTimeInPostgresDuringSandbox() {
        String jdbcUrl = System.getenv("IS3_TEST_JDBC_URL");
        assumeTrue(jdbcUrl != null && !jdbcUrl.isBlank(), "Requires a local PostgreSQL test database");
        var datasource = new DriverManagerDataSource(jdbcUrl,
            System.getenv("IS3_TEST_DB_USER"), System.getenv("IS3_TEST_DB_PASSWORD"));
        var admin = new JdbcTemplate(datasource);
        String schema = "is3_demo_clock_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + schema);
        try {
            datasource.setSchema(schema);
            new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V1__core_schema.sql"),
                new ClassPathResource("db/migration/V3__command_replay_and_utc_leases.sql")
            ).execute(datasource);
            var jdbc = new JdbcTemplate(datasource);
            jdbc.update("INSERT INTO project (project_id, name) VALUES (?, ?)", "poc", "iS3");

            var demoClock = new DemoClockProvider(SERVER_CLOCK, "sandbox", "");
            var details = JsonNodeFactory.instance.objectNode().put("businessTime", demoClock.businessTime(DEMO_HEADER).toString());
            String entry = new AuditEventStore(jdbc, SERVER_CLOCK).append("poc", "PUB-01", "operator", "approve", details);
            OffsetDateTime stored = jdbc.queryForObject("SELECT occurred_at FROM audit_event WHERE entry_id = ?",
                (row, i) -> row.getObject(1, OffsetDateTime.class), entry);
            assertThat(stored).isNotNull();
            assertThat(stored.toInstant()).isEqualTo(SERVER_TIME);
            assertThat(stored.toInstant()).isNotEqualTo(demoClock.businessTime(DEMO_HEADER));
        } finally {
            datasource.setSchema("public");
            admin.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }
}
