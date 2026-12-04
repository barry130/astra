package com.astral.job.execution;

import com.astral.dao.entity.JobNode;
import com.astral.dao.mapper.JobNodeMapper;
import com.astral.job.config.JobPolicyRules;
import com.astral.job.config.JobSettingsService;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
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
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Opt-in workers start only after the application's readiness event; PostgreSQL remains the work source. */
@Component
public final class JobWorkerRuntime implements ApplicationListener<ApplicationReadyEvent>, DisposableBean {
    private static final Logger LOG = LoggerFactory.getLogger(JobWorkerRuntime.class);
    private final String nodeId = UUID.randomUUID().toString();
    private final JobExecutionKernel kernel;
    private final JdbcTemplate jdbc;
    private final JobNodeMapper nodes;
    private final Environment environment;
    private final JsonMapper json;
    private final JobSettingsService settings;
    private volatile Map<String, Object> engine =
            JobPolicyRules.object(JobPolicyRules.defaults().get("engine"));
    private volatile long lastScan;
    private volatile long lastHeartbeat;
    private volatile long lastMaintenance;
    private volatile long lastReconcile;
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean draining = new AtomicBoolean();
    private final Map<Long, JobExecutionKernel.Lease> active = new ConcurrentHashMap<>();
    private final ScheduledExecutorService dispatch =
            Executors.newSingleThreadScheduledExecutor(threads("job-dispatch"));
    private final ScheduledExecutorService heartbeat =
            Executors.newSingleThreadScheduledExecutor(threads("job-heartbeat"));
    private final ScheduledExecutorService maintenance =
            Executors.newSingleThreadScheduledExecutor(threads("job-maintenance"));
    private final ScheduledExecutorService reconciliation =
            Executors.newSingleThreadScheduledExecutor(threads("job-reconcile"));
    private final ThreadPoolExecutor queryHttp = pool(4, "job-query-http");
    private final ThreadPoolExecutor queryBrowser = pool(2, "job-query-browser");
    private volatile ThreadPoolExecutor standard;
    private volatile ThreadPoolExecutor browser;
    private volatile boolean registered;

    public JobWorkerRuntime(
            JobExecutionKernel kernel,
            JdbcTemplate jdbc,
            JobNodeMapper nodes,
            Environment environment,
            JsonMapper json,
            JobSettingsService settings) {
        this.kernel = kernel;
        this.jdbc = jdbc;
        this.nodes = nodes;
        this.environment = environment;
        this.json = json;
        this.settings = settings;
    }

    @Override
    public void onApplicationEvent(ApplicationReadyEvent event) {
        if (!started.compareAndSet(false, true)) return;
        int http = setting("nodeHttpConcurrency", 1, 128);
        int browsers = setting("nodeBrowserConcurrency", 0, 32);
        standard = pool(http, "job-worker");
        browser = browsers == 0 ? null : pool(browsers, "job-browser");
        dispatch.scheduleWithFixedDelay(this::tickSafely, 0, 1, TimeUnit.SECONDS);
        heartbeat.scheduleWithFixedDelay(this::heartbeatSafely, 1, 1, TimeUnit.SECONDS);
        maintenance.scheduleWithFixedDelay(this::maintainSafely, 0, 1, TimeUnit.SECONDS);
        reconciliation.scheduleWithFixedDelay(this::reconcileSafely, 1, 1, TimeUnit.SECONDS);
    }

    private void tickSafely() {
        if (draining.get()) return;
        try {
            Map<String, Object> latest = settings.current().group("engine");
            if (!latest.equals(engine)) {
                engine = latest;
                lastHeartbeat = 0; // Renew promptly before adopting a longer heartbeat interval.
            }
            resize(standard, setting("nodeHttpConcurrency", 1, 128));
            int browserLimit = setting("nodeBrowserConcurrency", 0, 32);
            if (browser == null && browserLimit > 0) browser = pool(browserLimit, "job-browser");
            if (browser != null && browserLimit > 0) resize(browser, browserLimit);
            if (!registered) register();
            if (!JobPolicyRules.bool(engine, "dispatcherEnabled") || !due(lastScan, setting("scanSeconds", 1, 60)))
                return;
            lastScan = System.nanoTime();
            kernel.materializeDue(setting("scanBatch", 1, 1000));
            offer(standard, JobExecutionKernel.ExecutionClass.STANDARD);
            if (browser != null && browserLimit > 0) offer(browser, JobExecutionKernel.ExecutionClass.BROWSER);
        } catch (RuntimeException failure) {
            LOG.warn("Job dispatcher paused: {}", failure.getClass().getSimpleName());
        }
    }

    private void offer(ThreadPoolExecutor pool, JobExecutionKernel.ExecutionClass executionClass) {
        for (int i = 0; i < pool.getMaximumPoolSize() && !draining.get(); i++) {
            try {
                pool.execute(() -> runCandidate(executionClass));
            } catch (RejectedExecutionException occupied) {
                return; // SynchronousQueue stores no recoverable work; the database retains every queued execution.
            }
        }
    }

    private void runCandidate(JobExecutionKernel.ExecutionClass executionClass) {
        JobExecutionKernel.Lease lease = null;
        try {
            if (draining.get()) return;
            var claimed = kernel.claim(nodeId, executionClass);
            if (claimed.isEmpty()) return;
            lease = claimed.get();
            active.put(lease.executionId(), lease);
            kernel.execute(lease);
        } catch (RuntimeException failure) {
            LOG.warn(
                    "Job worker stopped its local attempt: {}",
                    failure.getClass().getSimpleName());
            if (lease != null) {
                try {
                    kernel.abandon(lease);
                } catch (RuntimeException unavailable) {
                    LOG.warn("Job owner revocation awaits maintenance");
                }
            }
        } finally {
            if (lease != null) active.remove(lease.executionId(), lease);
        }
    }

    private void heartbeatSafely() {
        if (!registered || !due(lastHeartbeat, setting("heartbeatSeconds", 5, 60))) return;
        lastHeartbeat = System.nanoTime();
        try {
            jdbc.update("""
                    UPDATE job_node
                    SET heartbeat_at=CURRENT_TIMESTAMP AT TIME ZONE 'UTC', state=?,
                        update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC', version=version+1
                    WHERE node_id=?
                    """, draining.get() ? "DRAINING" : "ACTIVE", nodeId);
        } catch (RuntimeException failure) {
            LOG.warn("Job node heartbeat unavailable");
        }
        for (JobExecutionKernel.Lease lease : active.values()) {
            try {
                kernel.heartbeat(lease);
            } catch (RuntimeException failure) {
                LOG.warn("Job lease could not renew; new remote actions remain fenced");
            }
        }
    }

    private void maintainSafely() {
        if (!registered || draining.get() || !due(lastMaintenance, setting("maintenanceSeconds", 1, 60))) return;
        lastMaintenance = System.nanoTime();
        try {
            kernel.maintain(setting("scanBatch", 1, 1000));
        } catch (RuntimeException failure) {
            LOG.warn("Job maintenance will retry: {}", failure.getClass().getSimpleName());
        }
    }

    private void reconcileSafely() {
        if (!registered || draining.get() || !due(lastReconcile, setting("reconcileSeconds", 1, 60))) return;
        lastReconcile = System.nanoTime();
        offerQueries(queryHttp, JobExecutionKernel.ExecutionClass.STANDARD);
        if (setting("nodeBrowserConcurrency", 0, 32) > 0)
            offerQueries(queryBrowser, JobExecutionKernel.ExecutionClass.BROWSER);
    }

    private void offerQueries(ThreadPoolExecutor pool, JobExecutionKernel.ExecutionClass executionClass) {
        for (int index = 0; index < pool.getMaximumPoolSize() && !draining.get(); index++) {
            try {
                pool.execute(() -> {
                    try {
                        kernel.reconcileOne(nodeId, executionClass);
                    } catch (RuntimeException failed) {
                        LOG.warn(
                                "Job query attempt stopped: {}",
                                failed.getClass().getSimpleName());
                    }
                });
            } catch (RejectedExecutionException full) {
                return;
            }
        }
    }

    private void register() {
        Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM job_node WHERE node_id=?", Integer.class, nodeId);
        if (exists != null && exists == 1) {
            registered = true;
            return;
        }
        LocalDateTime now = jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
        JobNode node = new JobNode();
        node.setNodeId(nodeId);
        node.setHostLabel(environment.getProperty("astral.job.host-label", "local"));
        node.setProcessId(Long.toString(ProcessHandle.current().pid()));
        node.setStartedAt(now);
        node.setHeartbeatAt(now);
        node.setState("ACTIVE");
        node.setCapabilitiesJson(json.writeValueAsString(Map.of(
                "http",
                standard.getMaximumPoolSize(),
                "browser",
                browser == null ? 0 : browser.getMaximumPoolSize(),
                "protocol",
                1)));
        node.setBuildVersion(environment.getProperty("astral.build-version", "development"));
        nodes.insert(node);
        registered = true;
    }

    @Override
    public void destroy() throws InterruptedException {
        draining.set(true);
        dispatch.shutdownNow();
        maintenance.shutdownNow();
        reconciliation.shutdownNow();
        queryHttp.shutdownNow();
        queryBrowser.shutdownNow();
        if (standard != null) standard.shutdown();
        if (browser != null) browser.shutdown();
        long stopDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        try {
            if (standard != null)
                standard.awaitTermination(Math.max(0, stopDeadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            if (browser != null)
                browser.awaitTermination(Math.max(0, stopDeadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            LOG.warn("Job shutdown drain was interrupted; remaining attempts will be quarantined");
        }
        for (JobExecutionKernel.Lease lease : active.values()) {
            try {
                kernel.abandon(lease);
            } catch (RuntimeException failure) {
                LOG.warn("Job shutdown state awaits persistent recovery");
            }
        }
        if (standard != null) standard.shutdownNow();
        if (browser != null) browser.shutdownNow();
        heartbeat.shutdownNow();
        if (registered) {
            try {
                boolean stopped = active.isEmpty()
                        && (standard == null || standard.isTerminated())
                        && (browser == null || browser.isTerminated());
                jdbc.update("""
                        UPDATE job_node
                        SET state=?, heartbeat_at=CURRENT_TIMESTAMP AT TIME ZONE 'UTC',
                            update_time=CURRENT_TIMESTAMP AT TIME ZONE 'UTC', version=version+1
                        WHERE node_id=?
                        """, stopped ? "STOPPED" : "DRAINING", nodeId);
            } catch (RuntimeException failure) {
                LOG.warn("Job node stop marker unavailable");
            }
        }
    }

    private int setting(String key, int min, int max) {
        return JobPolicyRules.integer(engine, key, min, max);
    }

    private static boolean due(long last, int seconds) {
        return last == 0 || System.nanoTime() - last >= TimeUnit.SECONDS.toNanos(seconds);
    }

    private static void resize(ThreadPoolExecutor pool, int target) {
        if (pool.getMaximumPoolSize() == target) return;
        if (target < pool.getCorePoolSize()) pool.setCorePoolSize(target);
        pool.setMaximumPoolSize(target);
        pool.setCorePoolSize(target);
    }

    private static ThreadPoolExecutor pool(int size, String name) {
        return new ThreadPoolExecutor(
                size,
                size,
                0,
                TimeUnit.MILLISECONDS,
                new SynchronousQueue<>(),
                threads(name),
                new ThreadPoolExecutor.AbortPolicy());
    }

    private static ThreadFactory threads(String name) {
        return Thread.ofPlatform().daemon().name(name + "-", 1).factory();
    }
}
