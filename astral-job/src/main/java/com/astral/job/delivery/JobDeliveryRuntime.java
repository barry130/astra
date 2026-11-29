package com.astral.job.delivery;

import com.astral.job.config.JobPolicyRules;
import com.astral.job.config.JobSettingsService;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.stereotype.Component;

/**
 * Runs the durable outbox independently from execution claiming.
 * Notification and dependency delivery never share a worker pool; recovery remains active while dispatch is paused.
 */
@Component
public final class JobDeliveryRuntime implements ApplicationListener<ApplicationReadyEvent>, DisposableBean {
    private static final Logger LOG = LoggerFactory.getLogger(JobDeliveryRuntime.class);
    private static final int MAX_BATCH = 100;
    private final JobDeliveryService delivery;
    private final JobSettingsService settings;
    private final JobAlertService alerts;
    private final String ownerId = "delivery-" + UUID.randomUUID();
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean draining = new AtomicBoolean();
    private final ScheduledExecutorService scan =
            Executors.newSingleThreadScheduledExecutor(threadFactory("job-delivery-scan"));
    private final ScheduledExecutorService maintenance =
            Executors.newSingleThreadScheduledExecutor(threadFactory("job-delivery-maintenance"));
    private final ThreadPoolExecutor planner = pool(1, "job-delivery-expand");
    private final ThreadPoolExecutor notify = pool(4, "job-delivery-notify");
    private final ThreadPoolExecutor dependency = pool(2, "job-delivery-dependency");
    private volatile Map<String, Object> engine;
    private volatile long lastScan;
    private volatile long lastMaintenance;
    private volatile long lastAlertScan;
    private boolean dependencyFirst;

    public JobDeliveryRuntime(JobDeliveryService delivery, JobSettingsService settings, JobAlertService alerts) {
        this.delivery = delivery;
        this.settings = settings;
        this.alerts = alerts;
        this.engine = JobPolicyRules.object(JobPolicyRules.defaults().get("engine"));
    }

    @Override
    public void onApplicationEvent(ApplicationReadyEvent event) {
        if (draining.get() || !started.compareAndSet(false, true)) return;
        scan.scheduleWithFixedDelay(this::scanSafely, 0, 1, TimeUnit.SECONDS);
        maintenance.scheduleWithFixedDelay(this::maintenanceSafely, 0, 1, TimeUnit.SECONDS);
    }

    private void scanSafely() {
        if (draining.get()) return;
        try {
            engine = settings.current().group("engine");
            int batch = Math.min(MAX_BATCH, setting("scanBatch", 1, 1000));
            int interval = setting("scanSeconds", 1, 60);
            if (!due(lastScan, interval)) return;
            lastScan = System.nanoTime();
            if (!JobPolicyRules.bool(engine, "dispatcherEnabled")) return;
            submitPlanner(batch);
            int notificationBudget = notify.getMaximumPoolSize();
            int dependencyBudget = dependency.getMaximumPoolSize();
            int admitted = 0;
            boolean preferDependency = dependencyFirst;
            dependencyFirst = !dependencyFirst;
            while (admitted < batch && (notificationBudget > 0 || dependencyBudget > 0) && !draining.get()) {
                boolean selectDependency = dependencyBudget > 0 && (preferDependency || notificationBudget == 0);
                if (selectDependency) {
                    dependencyBudget--;
                    if (submitDelivery(dependency, "DEPENDENCY")) admitted++;
                    else dependencyBudget = 0;
                } else {
                    notificationBudget--;
                    if (submitDelivery(notify, "NOTIFY")) admitted++;
                    else notificationBudget = 0;
                }
                preferDependency = !preferDependency;
            }
        } catch (RuntimeException failure) {
            LOG.warn("Job delivery scan paused: {}", failure.getClass().getSimpleName());
        }
    }

    private void submitPlanner(int batch) {
        try {
            planner.execute(() -> {
                if (!draining.get()) runIsolated("outbox expansion", () -> delivery.expandDue(ownerId, batch));
            });
        } catch (RejectedExecutionException occupied) {
            // The planner is bounded; the next durable scan retries without holding a database lock.
        }
    }

    private boolean submitDelivery(ThreadPoolExecutor pool, String kind) {
        if (draining.get()) return false;
        try {
            pool.execute(() -> {
                if (draining.get()) return;
                runIsolated(kind + " delivery", () -> delivery.deliverDue(ownerId, kind, 1));
            });
            return true;
        } catch (RejectedExecutionException occupied) {
            // A full independent SynchronousQueue pool leaves durable work for the next scan.
            return false;
        }
    }

    private void maintenanceSafely() {
        if (draining.get()) return;
        if (due(lastAlertScan, 5)) {
            lastAlertScan = System.nanoTime();
            runIsolated("alert window closure", () -> alerts.closeDue(MAX_BATCH));
        }
        try {
            engine = settings.current().group("engine");
            int interval = setting("maintenanceSeconds", 1, 60);
            if (!due(lastMaintenance, interval)) return;
            lastMaintenance = System.nanoTime();
            runIsolated("expired delivery recovery", () -> delivery.recoverExpired(MAX_BATCH));
            runIsolated("quota compensation", () -> delivery.settlePendingQuota(MAX_BATCH));
            runIsolated("outbox aggregation", () -> delivery.aggregateDue(MAX_BATCH));
        } catch (RuntimeException failure) {
            LOG.warn("Job delivery maintenance paused: {}", failure.getClass().getSimpleName());
        }
    }

    private void runIsolated(String operation, RunnableAction action) {
        try {
            action.run();
        } catch (RuntimeException failure) {
            LOG.warn(
                    "{} failed and will retry from durable state: {}",
                    operation,
                    failure.getClass().getSimpleName());
        }
    }

    @Override
    public void destroy() {
        draining.set(true);
        scan.shutdownNow();
        maintenance.shutdownNow();
        planner.shutdown();
        notify.shutdown();
        dependency.shutdown();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        boolean interrupted = false;
        try {
            for (ThreadPoolExecutor executor : java.util.List.of(planner, notify, dependency)) {
                if (interrupted) break;
                try {
                    await(executor, deadline);
                } catch (InterruptedException stop) {
                    interrupted = true;
                }
            }
        } finally {
            // One shared drain budget; even an interrupted wait closes every pool.
            scan.shutdownNow();
            maintenance.shutdownNow();
            planner.shutdownNow();
            notify.shutdownNow();
            dependency.shutdownNow();
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private int setting(String key, int min, int max) {
        return JobPolicyRules.integer(engine, key, min, max);
    }

    private static boolean due(long last, int seconds) {
        return last == 0 || System.nanoTime() - last >= TimeUnit.SECONDS.toNanos(seconds);
    }

    private static ThreadPoolExecutor pool(int size, String name) {
        return new ThreadPoolExecutor(
                size,
                size,
                0,
                TimeUnit.MILLISECONDS,
                new SynchronousQueue<>(),
                threadFactory(name),
                new ThreadPoolExecutor.AbortPolicy());
    }

    private static ThreadFactory threadFactory(String name) {
        return Thread.ofPlatform().daemon().name(name + "-", 1).factory();
    }

    private static void await(ThreadPoolExecutor executor, long deadline) throws InterruptedException {
        long remaining = deadline - System.nanoTime();
        if (remaining > 0) executor.awaitTermination(remaining, TimeUnit.NANOSECONDS);
    }

    @FunctionalInterface
    private interface RunnableAction {
        void run();
    }
}
