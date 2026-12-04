package com.astral.server.acceptance;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Samples the fixed-input evidence the design asks for: per-interval database and node state,
 * node pool pressure, PostgreSQL activity and lock waits, process resources, node-owned file
 * budget and the test-side reference transaction, plus end-of-run percentile computation. Raw
 * samples are persisted; nothing is simulated, and any probe failure is recorded as absent data
 * so the acceptance can fail on missing evidence instead of guessing.
 */
final class CapacityMetricsRecorder implements AutoCloseable {
    private final JdbcTemplate jdbc;
    private final List<CapacityTestNode> nodes;
    private final Supplier<List<CapacityTargetFixture.Observation>> fixtureObservations;
    private final JsonMapper json = JsonMapper.builder().build();
    private final List<Map<String, Object>> samples = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService sampler = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("capacity-sampler").factory());
    private final AtomicLong ticks = new AtomicLong();

    CapacityMetricsRecorder(
            JdbcTemplate jdbc,
            List<CapacityTestNode> nodes,
            Supplier<List<CapacityTargetFixture.Observation>> fixtureObservations) {
        this.jdbc = jdbc;
        this.nodes = List.copyOf(nodes);
        this.fixtureObservations = fixtureObservations;
    }

    void start(int intervalSeconds) {
        sampler.scheduleWithFixedDelay(this::sampleSafely, intervalSeconds, intervalSeconds, TimeUnit.SECONDS);
    }

    List<Map<String, Object>> samples() {
        return List.copyOf(samples);
    }

    /** One observation tick; every probe failure is recorded as absent data, never as a simulated value. */
    private void sampleSafely() {
        try {
            long tick = ticks.incrementAndGet();
            Map<String, Object> sample = new LinkedHashMap<>();
            sample.put("at", Instant.now().toString());
            sample.put("database", databaseState());
            Map<String, Object> nodeStates = new LinkedHashMap<>();
            for (CapacityTestNode node : nodes) {
                nodeStates.put(node.label(), nodeState(node));
            }
            sample.put("nodes", nodeStates);
            if (tick % 10 == 1) {
                sample.put("fileBudget", fileBudget());
            }
            long tunnelFailures = fixtureObservations.get().stream()
                    .filter(observation -> observation.status() >= 500)
                    .count();
            sample.put("fixtureTunnelFailures", tunnelFailures);
            samples.add(sample);
        } catch (RuntimeException failure) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("at", Instant.now().toString());
            error.put("sampleError", failure.getClass().getSimpleName());
            samples.add(error);
        }
    }

    private Map<String, Object> databaseState() {
        Map<String, Object> state = new LinkedHashMap<>();
        jdbc.query("SELECT state, COUNT(*) FROM job_execution GROUP BY state", row -> {
            state.put("executions_" + row.getString(1), row.getLong(2));
        });
        state.put("executions_readyOldestSeconds", jdbc.queryForObject("""
                        SELECT COALESCE(
                            EXTRACT(EPOCH FROM ((CURRENT_TIMESTAMP AT TIME ZONE 'UTC') - MIN(create_time))), 0)
                        FROM job_execution
                        WHERE state='READY'
                        """, Double.class));
        state.put(
                "outbox_pending",
                jdbc.queryForObject("SELECT COUNT(*) FROM job_outbox WHERE state='PENDING'", Long.class));
        state.put(
                "attempts_running",
                jdbc.queryForObject("SELECT COUNT(*) FROM job_attempt WHERE state='RUNNING'", Integer.class));
        state.put("attempts_total", jdbc.queryForObject("SELECT COUNT(*) FROM job_attempt", Long.class));
        // In-flight executions per kind: the real per-pool occupancy evidence.
        jdbc.query("""
                SELECT d.handler_type, COUNT(*)
                FROM job_attempt a
                JOIN job_execution e ON e.id=a.execution_id
                JOIN job_definition d ON d.id=e.definition_id
                WHERE a.state='RUNNING'
                GROUP BY d.handler_type
                """, row -> {
            state.put("running_" + row.getString(1), row.getLong(2));
        });
        postgresActivity(state);
        // Test-side reference transaction: how fast a single small transaction completes right now.
        long begin = System.nanoTime();
        jdbc.queryForObject("SELECT COUNT(*) FROM job_definition", Integer.class);
        state.put("dbProbeMillis", (System.nanoTime() - begin) / 1_000_000.0);
        return state;
    }

    private void postgresActivity(Map<String, Object> state) {
        state.put(
                "pgActive",
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM pg_stat_activity WHERE pid<>pg_backend_pid() AND state='active'",
                        Integer.class));
        state.put("pgIdleInTransaction", jdbc.queryForObject("""
                        SELECT COUNT(*)
                        FROM pg_stat_activity
                        WHERE pid<>pg_backend_pid() AND state='idle in transaction'
                        """, Integer.class));
        jdbc.query("""
                SELECT COALESCE(wait_event_type,'none'), COUNT(*)
                FROM pg_stat_activity
                WHERE pid<>pg_backend_pid()
                GROUP BY wait_event_type
                """, row -> {
            state.put("pgWait_" + row.getString(1), row.getLong(2));
        });
        // Concurrency of job-table transactions is the <=8 database transaction budget.
        state.put("pgJobTransactions", jdbc.queryForObject("""
                        SELECT COUNT(*)
                        FROM pg_stat_activity
                        WHERE pid<>pg_backend_pid()
                          AND state IN ('active','idle in transaction')
                          AND query ILIKE '%job_%'
                        """, Integer.class));
    }

    private Map<String, Object> nodeState(CapacityTestNode node) {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("alive", node.alive());
        state.put("pid", node.pid());
        addMetric(state, node, "process.cpu.usage", "cpuUsage");
        addMetric(state, node, "jvm.memory.used", "jvmMemoryUsed");
        addMetric(state, node, "jvm.memory.max", "jvmMemoryMax");
        addMetric(state, node, "hikaricp.connections.pending", "poolPending");
        addMetric(state, node, "hikaricp.connections.acquire", "poolAcquireMax");
        addMetric(state, node, "astral.job.database.transaction", "transactionMax");
        addMetric(state, node, "hikaricp.connections.active", "poolActive");
        return state;
    }

    private Map<String, Object> fileBudget() {
        Map<String, Object> budget = new LinkedHashMap<>();
        for (CapacityTestNode node : nodes) {
            long files = 0;
            long bytes = 0;
            try (var walk = Files.walk(node.runtimeDirectory())) {
                var iterator = walk.iterator();
                while (iterator.hasNext()) {
                    var path = iterator.next();
                    try {
                        var attributes = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class);
                        if (attributes.isRegularFile()) {
                            files++;
                            bytes += attributes.size();
                        }
                    } catch (java.io.IOException ignored) {
                        // A file created or removed during the walk is not evidence loss.
                    }
                }
            } catch (java.io.IOException unavailable) {
                budget.put(node.label(), "unavailable");
                continue;
            }
            budget.put(node.label(), Map.of("files", files, "bytes", bytes));
        }
        return budget;
    }

    private void addMetric(Map<String, Object> state, CapacityTestNode node, String name, String key) {
        try {
            Double value = name.endsWith(".acquire") || name.endsWith(".transaction")
                    ? node.metricMaxMillis(name)
                    : node.metricValue(name);
            if (value != null) state.put(key, value);
        } catch (Exception unavailable) {
            state.put(key, "unavailable");
        }
    }

    /** Completion histogram per execution kind (CHECKIN versus CHECKIN_BROWSER) over the planned range. */
    Map<String, Map<String, Long>> executionKinds(long firstDefinition, long lastDefinition) {
        Map<String, Map<String, Long>> kinds = new LinkedHashMap<>();
        jdbc.query(
                """
                SELECT d.handler_type, e.state, COUNT(*)
                FROM job_execution e
                JOIN job_definition d ON d.id=e.definition_id
                WHERE e.definition_id BETWEEN ? AND ?
                GROUP BY d.handler_type, e.state
                """,
                row -> {
                    kinds.computeIfAbsent(row.getString(1), ignored -> new LinkedHashMap<>())
                            .put(row.getString(2), row.getLong(3));
                },
                firstDefinition,
                lastDefinition);
        return kinds;
    }

    /** Registered live worker nodes; the acceptance needs two distinct node identities. */
    int liveNodes() {
        Integer live = jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM job_node
                WHERE state='ACTIVE'
                  AND heartbeat_at > (CURRENT_TIMESTAMP AT TIME ZONE 'UTC') - INTERVAL '30 seconds'
                """, Integer.class);
        return live == null ? 0 : live;
    }

    long attemptCount() {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM job_attempt", Long.class);
        return count == null ? 0 : count;
    }

    /** Materialization latency: execution creation minus scheduled fire time, in seconds percentiles. */
    Map<String, Double> materializationLatency(long firstDefinition, long lastDefinition) {
        return percentiles("""
                SELECT EXTRACT(EPOCH FROM (e.create_time - e.scheduled_for))
                FROM job_execution e
                WHERE e.trigger_id IS NOT NULL AND e.definition_id BETWEEN ? AND ?
                """, firstDefinition, lastDefinition);
    }

    /** Queue wait: first execute attempt start minus execution creation, in seconds percentiles. */
    Map<String, Double> queueWait(long firstDefinition, long lastDefinition) {
        return percentiles("""
                SELECT EXTRACT(EPOCH FROM (a.started_at - e.create_time))
                FROM job_attempt a
                JOIN job_execution e ON e.id=a.execution_id
                WHERE a.kind='EXECUTE' AND a.attempt_no=1 AND e.definition_id BETWEEN ? AND ?
                """, firstDefinition, lastDefinition);
    }

    /** End-to-end execution duration, in seconds percentiles. */
    Map<String, Double> executionDuration(long firstDefinition, long lastDefinition) {
        return percentiles("""
                SELECT EXTRACT(EPOCH FROM (e.finished_at - e.create_time))
                FROM job_execution e
                WHERE e.finished_at IS NOT NULL AND e.definition_id BETWEEN ? AND ?
                """, firstDefinition, lastDefinition);
    }

    /** Execute-attempt duration including external I/O, in milliseconds. */
    Map<String, Double> attemptDurationMillis(long firstDefinition, long lastDefinition) {
        return percentiles("""
                SELECT EXTRACT(EPOCH FROM (a.finished_at - a.started_at)) * 1000
                FROM job_attempt a
                JOIN job_execution e ON e.id=a.execution_id
                WHERE a.kind='EXECUTE' AND a.finished_at IS NOT NULL AND e.definition_id BETWEEN ? AND ?
                """, firstDefinition, lastDefinition);
    }

    private Map<String, Double> percentiles(String sql, Object... arguments) {
        List<Double> values = new ArrayList<>();
        jdbc.query(
                sql,
                row -> {
                    double value = row.getDouble(1);
                    if (!row.wasNull()) values.add(value);
                },
                arguments);
        return distribution(values);
    }

    static Map<String, Double> distribution(List<Double> values) {
        List<Double> sorted = new ArrayList<>(values);
        sorted.sort(Double::compare);
        Map<String, Double> result = new LinkedHashMap<>();
        result.put("count", (double) sorted.size());
        if (sorted.isEmpty()) return result;
        result.put(
                "average",
                sorted.stream().mapToDouble(Double::doubleValue).average().orElse(0));
        result.put("p50", sorted.get((int) Math.min(sorted.size() - 1, Math.round(sorted.size() * 0.5))));
        result.put("p95", sorted.get((int) Math.min(sorted.size() - 1, Math.round(sorted.size() * 0.95))));
        result.put("max", sorted.get(sorted.size() - 1));
        return result;
    }

    Map<String, Map<String, Long>> failureClassification(long firstDefinition, long lastDefinition) {
        Map<String, Map<String, Long>> failures = new LinkedHashMap<>();
        jdbc.query(
                """
                SELECT e.state, e.reason_code, COUNT(*)
                FROM job_execution e
                WHERE e.definition_id BETWEEN ? AND ?
                  AND e.state NOT IN ('SUCCEEDED','SKIPPED')
                GROUP BY e.state, e.reason_code
                """,
                row -> {
                    failures.computeIfAbsent(row.getString(1), ignored -> new LinkedHashMap<>())
                            .put(String.valueOf(row.getString(2)), row.getLong(3));
                },
                firstDefinition,
                lastDefinition);
        return failures;
    }

    /** Burst convergence: executions created for the burst range with their creation offsets. */
    Map<String, Object> burstConvergence(long firstDefinition, long lastDefinition, Instant burstAt) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(
                "executions",
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM job_execution WHERE definition_id BETWEEN ? AND ? AND scheduled_for=?",
                        Long.class,
                        firstDefinition,
                        lastDefinition,
                        Timestamp.from(burstAt)));
        Double maxOffsetSeconds = jdbc.queryForObject(
                """
                SELECT COALESCE(MAX(EXTRACT(EPOCH FROM (create_time - ?))), 0)
                FROM job_execution
                WHERE definition_id BETWEEN ? AND ? AND scheduled_for=?
                """, Double.class, Timestamp.from(burstAt), firstDefinition, lastDefinition, Timestamp.from(burstAt));
        result.put("maxMaterializationSeconds", maxOffsetSeconds == null ? 0 : maxOffsetSeconds);
        return result;
    }

    /** Pool acquire-time series p95, in milliseconds, from the recorded per-tick hikari maxima. */
    Map<String, Double> poolAcquireMillis() {
        return sampledTimerMaxima("poolAcquireMax");
    }

    Map<String, Double> transactionMillis() {
        return sampledTimerMaxima("transactionMax");
    }

    private Map<String, Double> sampledTimerMaxima(String key) {
        List<Double> series = new ArrayList<>();
        for (Map<String, Object> sample : samples) {
            Object nodesSample = sample.get("nodes");
            if (!(nodesSample instanceof Map<?, ?> nodeStates)) continue;
            for (var entry : nodeStates.entrySet()) {
                Object acquire = ((Map<?, ?>) entry.getValue()).get(key);
                if (acquire instanceof Number number) series.add(number.doubleValue());
            }
        }
        return distribution(series);
    }

    /** Highest observed job-table transaction concurrency across the run. */
    int maxJobTransactions() {
        int max = 0;
        for (Map<String, Object> sample : samples) {
            Object count = ((Map<?, ?>) sample.get("database")).get("pgJobTransactions");
            if (count instanceof Number number) max = Math.max(max, number.intValue());
        }
        return max;
    }

    /** Highest observed JVM memory utilization ratio per node (used over max). */
    Map<String, Double> maxMemoryRatio() {
        Map<String, Double> ratios = new LinkedHashMap<>();
        for (Map<String, Object> sample : samples) {
            Object nodesSample = sample.get("nodes");
            if (!(nodesSample instanceof Map<?, ?> nodeStates)) continue;
            for (var entry : nodeStates.entrySet()) {
                Map<?, ?> state = (Map<?, ?>) entry.getValue();
                Object used = state.get("jvmMemoryUsed");
                Object max = state.get("jvmMemoryMax");
                if (used instanceof Number usedValue && max instanceof Number maxValue) {
                    double ratio = usedValue.doubleValue() / Math.max(1.0, maxValue.doubleValue());
                    ratios.merge(entry.getKey().toString(), ratio, Math::max);
                }
            }
        }
        return ratios;
    }

    /** Names the evidence fields the acceptance still needs but the run never recorded. */
    List<String> evidenceGaps() {
        List<String> gaps = new ArrayList<>();
        int poolSamples = 0;
        int transactionSamples = 0;
        int memorySamples = 0;
        int pgSamples = 0;
        int sampleErrors = 0;
        for (Map<String, Object> sample : samples) {
            if (sample.containsKey("sampleError")) {
                sampleErrors++;
                continue;
            }
            if (((Map<?, ?>) sample.get("database")).get("pgJobTransactions") instanceof Number) pgSamples++;
            Object nodesSample = sample.get("nodes");
            if (nodesSample instanceof Map<?, ?> nodeStates) {
                for (var entry : nodeStates.entrySet()) {
                    if (((Map<?, ?>) entry.getValue()).get("poolAcquireMax") instanceof Number) poolSamples++;
                    if (((Map<?, ?>) entry.getValue()).get("transactionMax") instanceof Number) transactionSamples++;
                    if (((Map<?, ?>) entry.getValue()).get("jvmMemoryUsed") instanceof Number) memorySamples++;
                }
            }
        }
        if (sampleErrors > 0) gaps.add("sampleErrors=" + sampleErrors);
        if (poolSamples == 0) gaps.add("poolAcquireMax");
        if (transactionSamples == 0) gaps.add("transactionMax");
        if (memorySamples == 0) gaps.add("jvmMemoryUsed");
        if (pgSamples == 0) gaps.add("pgJobTransactions");
        if (attemptCount() == 0) gaps.add("jobAttempt rows");
        return gaps;
    }

    /** Persists the raw sample series plus the final computed report for post-run inspection. */
    Path writeReport(Path directory, String name, Map<String, Object> report) throws Exception {
        Files.createDirectories(directory);
        Path file = directory.resolve(name);
        Files.writeString(file, json.writeValueAsString(report), java.nio.charset.StandardCharsets.UTF_8);
        return file;
    }

    Map<String, Object> environment(long durationSeconds, boolean fullMode) {
        Map<String, Object> environment = new LinkedHashMap<>();
        environment.put("durationSeconds", durationSeconds);
        environment.put("fullMode", fullMode);
        List<Map<String, Object>> nodeEnvironment = new ArrayList<>();
        for (CapacityTestNode node : nodes) {
            nodeEnvironment.add(Map.of(
                    "label", node.label(),
                    "pid", node.pid(),
                    "port", node.port(),
                    "log", node.log().toString()));
        }
        environment.put("nodes", nodeEnvironment);
        return environment;
    }

    @Override
    public void close() {
        sampler.shutdownNow();
    }
}
