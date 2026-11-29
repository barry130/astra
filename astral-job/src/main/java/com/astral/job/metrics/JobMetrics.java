package com.astral.job.metrics;

import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.concurrent.TimeUnit;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Bounded event metrics; business transitions are counted only after the owning transaction commits. */
public final class JobMetrics {
    private JobMetrics() {}

    public static void committed(Runnable recording) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    recording.run();
                }
            });
        } else {
            recording.run();
        }
    }

    public static void increment(String name, String... tags) {
        Metrics.counter("astral.job." + name, tags).increment();
    }

    public static void elapsed(String name, long nanos, String... tags) {
        Timer.builder("astral.job." + name)
                .tags(tags)
                .publishPercentiles(0.95)
                .publishPercentileHistogram()
                .minimumExpectedValue(Duration.ofMillis(1))
                .maximumExpectedValue(Duration.ofHours(1))
                .register(Metrics.globalRegistry)
                .record(Math.max(0L, nanos), TimeUnit.NANOSECONDS);
    }

    public static void interval(String name, LocalDateTime from, LocalDateTime to, String... tags) {
        if (from != null && to != null) elapsed(name, Duration.between(from, to).toNanos(), tags);
    }
}
