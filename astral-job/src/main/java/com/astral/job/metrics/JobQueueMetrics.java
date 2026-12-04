package com.astral.job.metrics;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Samples bounded aggregates in the background. A metrics scrape never opens a database connection. */
@Component
public final class JobQueueMetrics implements ApplicationListener<ApplicationReadyEvent>, DisposableBean {
    private static final List<String> ACTIVE_STATES =
            List.of("READY", "RUNNING", "SCHEDULED", "BLOCKED", "RETRY_WAIT", "WAITING_AUTH", "UNKNOWN");
    private static final List<String> OUTBOX_STATES = List.of("PENDING", "PARTIAL", "PENDING_MANUAL");
    private final JdbcTemplate jdbc;
    private final AtomicBoolean started = new AtomicBoolean();
    private final ScheduledExecutorService sampler = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("job-metrics").factory());
    private volatile Map<String, Double> values = Map.of();
    private volatile long sampledAt;

    public JobQueueMetrics(JdbcTemplate jdbc, MeterRegistry registry) {
        this.jdbc = new JdbcTemplate(Objects.requireNonNull(jdbc.getDataSource()));
        this.jdbc.setQueryTimeout(1);
        for (String state : ACTIVE_STATES) {
            Gauge.builder("astral.job.queue.size", this, metric -> metric.value("queue." + state))
                    .tag("state", state)
                    .register(registry);
        }
        for (String state : OUTBOX_STATES) {
            Gauge.builder("astral.job.outbox.size", this, metric -> metric.value("outbox." + state))
                    .tag("state", state)
                    .register(registry);
        }
        for (String key : List.of(
                "queue.oldest.seconds",
                "unknown.oldest.seconds",
                "trigger.due",
                "permit.quarantined",
                "resource.rate.waiting")) {
            Gauge.builder("astral.job." + key, this, metric -> metric.value(key))
                    .register(registry);
        }
        Gauge.builder(
                        "astral.job.metrics.sample.age.seconds",
                        this,
                        metric -> metric.sampledAt == 0
                                ? Double.NaN
                                : (System.nanoTime() - metric.sampledAt) / 1_000_000_000.0)
                .register(registry);
    }

    private double value(String key) {
        return values.getOrDefault(key, Double.NaN);
    }

    @Override
    public void onApplicationEvent(ApplicationReadyEvent event) {
        if (started.compareAndSet(false, true)) sampler.scheduleWithFixedDelay(this::sample, 0, 5, TimeUnit.SECONDS);
    }

    private void sample() {
        try {
            Map<String, Double> next = new HashMap<>();
            ACTIVE_STATES.forEach(state -> next.put("queue." + state, 0.0));
            OUTBOX_STATES.forEach(state -> next.put("outbox." + state, 0.0));
            jdbc.query("""
                    SELECT state,COUNT(*) FROM job_execution
                    WHERE state IN ('READY','RUNNING','SCHEDULED','BLOCKED','RETRY_WAIT','WAITING_AUTH','UNKNOWN')
                    GROUP BY state
                    """, row -> {
                next.put("queue." + row.getString(1), row.getDouble(2));
            });
            jdbc.query("""
                    SELECT state,COUNT(*) FROM job_outbox
                    WHERE state IN ('PENDING','PARTIAL','PENDING_MANUAL')
                    GROUP BY state
                    """, row -> {
                next.put("outbox." + row.getString(1), row.getDouble(2));
            });
            next.put("queue.oldest.seconds", number("""
                            SELECT GREATEST(0,COALESCE(EXTRACT(EPOCH FROM (
                                CURRENT_TIMESTAMP AT TIME ZONE 'UTC' - MIN(ready_since))),0))
                            FROM job_execution
                            WHERE state='READY'
                              AND available_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                            """));
            // The oldest UNKNOWN attempt has an immutable completion time; reconciliation updates do not reset it.
            next.put("unknown.oldest.seconds", number("""
                            SELECT GREATEST(0,COALESCE(EXTRACT(EPOCH FROM (
                                CURRENT_TIMESTAMP AT TIME ZONE 'UTC' - MIN(a.finished_at))),0))
                            FROM job_attempt a
                            JOIN job_execution e ON e.id=a.execution_id
                            WHERE e.state='UNKNOWN' AND a.state IN ('UNKNOWN','LOST')
                            """));
            next.put("trigger.due", number("""
                            SELECT COUNT(*) FROM job_trigger t
                            JOIN job_definition d ON d.id=t.definition_id
                            WHERE t.status='ACTIVE' AND d.status='ACTIVE'
                              AND t.next_fire_at<=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                            """));
            next.put("permit.quarantined", number("SELECT COUNT(*) FROM job_permit WHERE state='QUARANTINED'"));
            next.put("resource.rate.waiting", number("""
                            SELECT COUNT(*) FROM job_execution
                            WHERE state='BLOCKED' AND reason_code='RATE_LIMITED'
                            """));
            values = Map.copyOf(next);
            sampledAt = System.nanoTime();
        } catch (RuntimeException unavailable) {
            // Stale measurements are exposed as unavailable, never as healthy zeros.
            values = Map.of();
            JobMetrics.increment("metrics.sample.failure");
        }
    }

    private double number(String sql) {
        Number value = jdbc.queryForObject(sql, Number.class);
        return value == null ? Double.NaN : value.doubleValue();
    }

    @Override
    public void destroy() {
        sampler.shutdownNow();
    }
}
