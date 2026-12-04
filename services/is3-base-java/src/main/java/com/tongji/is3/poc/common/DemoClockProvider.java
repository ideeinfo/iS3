package com.tongji.is3.poc.common;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public final class DemoClockProvider {
    public static final String HEADER = "X-Demo-Clock";

    private final Clock serverClock;
    private final boolean sandbox;
    private final Instant configuredDemoTime;

    public DemoClockProvider(Clock serverClock, @Value("${is3.mode:local}") String mode,
                             @Value("${is3.demo-clock:}") String configuredDemoTime) {
        this.serverClock = serverClock;
        this.sandbox = "sandbox".equals(mode);
        this.configuredDemoTime = sandbox && !configuredDemoTime.isBlank()
            ? OffsetDateTime.parse(configuredDemoTime).toInstant() : null;
    }

    public Instant businessTime(String demoClockHeader) {
        if (!sandbox) {
            return serverClock.instant();
        }
        if (demoClockHeader == null) {
            return configuredDemoTime == null ? serverClock.instant() : configuredDemoTime;
        }
        try {
            return OffsetDateTime.parse(demoClockHeader).toInstant();
        } catch (DateTimeParseException invalidClock) {
            throw new PlatformException(400, "INVALID_REQUEST", "X-Demo-Clock must include a UTC offset", List.of(HEADER));
        }
    }
}
