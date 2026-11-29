package com.astral.job.schedule;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Objects;

/** Immutable, validated schedule input. Runtime state is persisted separately on the trigger. */
public record JobSchedule(
        TriggerType type,
        String expression,
        ZoneId zone,
        long intervalSeconds,
        Instant anchor,
        LocalTime windowStart,
        LocalTime windowEnd,
        Instant onceAt,
        long jitterSeconds) {
    public JobSchedule {
        Objects.requireNonNull(type, "type");
        if (jitterSeconds < 0 || jitterSeconds > 86_400) {
            throw new IllegalArgumentException("jitterSeconds must be in [0,86400]");
        }
        switch (type) {
            case CRON -> {
                Objects.requireNonNull(zone, "zone");
                if (expression == null || expression.isBlank() || expression.length() > 256) {
                    throw new IllegalArgumentException("CRON expression is required");
                }
            }
            case FIXED_RATE -> {
                if (intervalSeconds <= 0 || intervalSeconds > 31_536_000) {
                    throw new IllegalArgumentException("intervalSeconds must be in [1,31536000]");
                }
                Objects.requireNonNull(anchor, "anchor");
            }
            case FIXED_DELAY -> {
                if (intervalSeconds <= 0 || intervalSeconds > 31_536_000) {
                    throw new IllegalArgumentException("delaySeconds must be in [1,31536000]");
                }
                Objects.requireNonNull(zone, "zone");
            }
            case DAILY_WINDOW -> {
                Objects.requireNonNull(zone, "zone");
                Objects.requireNonNull(windowStart, "windowStart");
                Objects.requireNonNull(windowEnd, "windowEnd");
                if (!windowStart.isBefore(windowEnd)) {
                    throw new IllegalArgumentException("DAILY_WINDOW must not cross midnight");
                }
            }
            case ONCE -> Objects.requireNonNull(onceAt, "onceAt");
            case DEPENDENCY -> {
                // Dependency delivery is event-driven and has no time expression.
            }
        }
    }
}
