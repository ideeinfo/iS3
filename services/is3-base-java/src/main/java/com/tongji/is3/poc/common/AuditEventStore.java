package com.tongji.is3.poc.common;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class AuditEventStore {
    private final JdbcTemplate jdbc;
    private final Clock serverClock;

    public AuditEventStore(JdbcTemplate jdbc, Clock serverClock) {
        this.jdbc = jdbc;
        this.serverClock = serverClock;
    }

    public String append(String projectId, String businessRef, String actor, String action, JsonNode details) {
        String entryId = UUID.randomUUID().toString();
        jdbc.update("""
            INSERT INTO audit_event (project_id, entry_id, business_ref, actor, action, occurred_at, detail_json)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """, projectId, entryId, businessRef, actor, action,
            serverClock.instant().atOffset(ZoneOffset.UTC), details.toString());
        return entryId;
    }
}
