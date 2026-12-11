package com.tongji.is3.poc.registry;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public final class OfficialHistory {
    private final JdbcTemplate jdbc;
    private final boolean sandbox;
    private final boolean compatibility;

    public OfficialHistory(JdbcTemplate jdbc, @Value("${is3.mode:local}") String mode,
                           @Value("${IS3_LEGACY_OFFICIAL_COMPATIBILITY:false}") boolean compatibility) {
        this.jdbc = jdbc;
        this.sandbox = "sandbox".equals(mode);
        this.compatibility = "production".equals(mode) && compatibility;
    }

    public boolean allows(String projectId) {
        return sandbox || compatibility && Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM project WHERE project_id=? AND is_protected)
            """, Boolean.class, projectId));
    }

    public boolean hasLocalLibrary() {
        return sandbox || compatibility;
    }
}
