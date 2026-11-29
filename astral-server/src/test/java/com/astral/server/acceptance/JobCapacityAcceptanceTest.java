package com.astral.server.acceptance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.astral.common.util.SqlIdentifiers;
import com.astral.job.api.security.JobCredentialVault;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * T48 capacity acceptance entry: two real application JVMs with distinct pids execute the seeded
 * checkin workload against a loopback-only target. The default run is the 60 second bootstrap
 * sample: it proves the entry boots two nodes and completes both execution kinds, and by design it
 * does not claim steady state or burst acceptance. Full mode
 * ({@code -Dcapacity.full=true -Dcapacity.duration.seconds=1800}) runs the design's steady window,
 * evaluates the fixed SLO set, then runs the burst stage: a same-second 1000-task wave every
 * 5 minutes for 30 minutes, with materialization convergence asserted per wave and queue wait,
 * completion and failures reported separately.
 *
 * <p>Scope stays loopback: PostgreSQL and Redis on the audit ports, the capacity target fixture,
 * two self-started JVMs and Chrome under the fixture profile. No public network traffic is involved;
 * the target host 8.8.8.8 is only ever reached through the fixture's local CONNECT proxy. The
 * fixture certificate pin travels only through the isolated capacity bootstrap launcher's main
 * argument; production code never reads a pin from any property, profile or configuration.
 *
 * <p>Runs only when {@code audit.postgres.port} and {@code audit.redis.port} are set to the local
 * acceptance instances; Maven execution stays with the lead.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "audit.postgres.port", matches = "[0-9]+")
@EnabledIfSystemProperty(named = "audit.redis.port", matches = "[0-9]+")
class JobCapacityAcceptanceTest {
    /** The design's burst stage: one same-second wave every 5 minutes for 30 minutes. */
    private static final int BURST_WAVES = 6;

    private static final int BURST_WAVE_INTERVAL_SECONDS = 300;
    private static final int BURST_MATERIALIZE_BUDGET_SECONDS = 30;

    private static final String CREDENTIAL_KEY_ID = "capacity-fixture";

    private final int durationSeconds = Integer.parseInt(System.getProperty("capacity.duration.seconds", "60"));
    private final boolean fullMode = Boolean.parseBoolean(System.getProperty("capacity.full", "false"));
    private final int redisDatabase = Integer.parseInt(System.getProperty("capacity.redis.database", "15"));
    private final String chromeExecutable =
            System.getProperty("audit.chrome.executable", "C:/Program Files/Google/Chrome/Application/chrome.exe");

    private org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory redis;
    private boolean ownsRedisDatabase;
    private String schema;
    private JdbcTemplate database;
    private Path runtime;
    private CapacityTargetFixture fixture;
    private CapacityTestNode nodeA;
    private CapacityTestNode nodeB;
    private CapacityMetricsRecorder recorder;
    private CapacitySeed capacitySeed;
    private CapacitySeed.Seed seed;
    private Instant baselineStartedAt;

    @BeforeAll
    void bootTwoNodeCapacityCluster() throws Exception {
        assertTrue(
                durationSeconds >= 60 && durationSeconds <= 1800 && durationSeconds % 60 == 0,
                "capacity.duration.seconds must be a multiple of 60 between 60 and 1800");
        assertTrue(!fullMode || durationSeconds >= 1800, "full mode requires capacity.duration.seconds=1800");
        var redisConfig = new org.springframework.data.redis.connection.RedisStandaloneConfiguration(
                "127.0.0.1", Integer.parseInt(System.getProperty("audit.redis.port")));
        redisConfig.setDatabase(redisDatabase);
        redis = new org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory(redisConfig);
        redis.afterPropertiesSet();
        redis.start();
        try (var connection = redis.getConnection()) {
            assertEquals(
                    0L,
                    connection.serverCommands().dbSize(),
                    "capacity acceptance requires an empty Redis database " + redisDatabase);
            ownsRedisDatabase = true;
        }
        schema = "capacity_acceptance_" + UUID.randomUUID().toString().replace("-", "");
        String databaseUrl = "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/postgres";
        var datasource = new DriverManagerDataSource(databaseUrl, "astral_audit", "");
        var bootstrap = new JdbcTemplate(datasource);
        bootstrap.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
        var schemaDatasource =
                new DriverManagerDataSource(databaseUrl + "?currentSchema=" + schema, "astral_audit", "");
        database = new JdbcTemplate(schemaDatasource);
        runtime = Files.createTempDirectory(Path.of("target").toAbsolutePath(), "capacity-acceptance-");
        fixture = new CapacityTargetFixture(runtime.resolve("target"));
        String fixtureKeyMaterial = fixtureCredentialKey();
        JobCredentialVault vault =
                new JobCredentialVault(CREDENTIAL_KEY_ID, Map.of(CREDENTIAL_KEY_ID, fixtureKeyMaterial));
        // Node A boots first and applies the Flyway migrations inside the isolated schema.
        nodeA = CapacityTestNode.start(nodeOptions("node-a", 1, fixtureKeyMaterial));
        assertTrue(awaitReadiness(nodeA), "node-a did not reach readiness in 2 minutes");
        // The seed owns its transaction template; deferred binding triggers resolve at its commit.
        capacitySeed = new CapacitySeed(database, new DataSourceTransactionManager(schemaDatasource), vault, fixture);
        seed = capacitySeed.seed(durationSeconds);
        // Node B joins the same schema; both nodes register distinct worker identities.
        nodeB = CapacityTestNode.start(nodeOptions("node-b", 2, fixtureKeyMaterial));
        assertTrue(awaitReadiness(nodeB), "node-b did not reach readiness in 2 minutes");
        recorder = new CapacityMetricsRecorder(database, List.of(nodeA, nodeB), fixture::observations);
        baselineStartedAt = Instant.now();
        capacitySeed.startBaseline(seed, baselineStartedAt);
        recorder.start(fullMode ? 5 : 2);
    }

    private CapacityTestNode.Options nodeOptions(String label, int snowflakeWorkerId, String fixtureKeyMaterial) {
        return new CapacityTestNode.Options(
                label,
                runtime.resolve(label),
                "jdbc:postgresql://127.0.0.1:"
                        + System.getProperty("audit.postgres.port")
                        + "/postgres?currentSchema=" + schema,
                "astral_audit",
                "",
                schema,
                Integer.parseInt(System.getProperty("audit.redis.port")),
                redisDatabase,
                chromeExecutable,
                fixture.chromeSpkiPin(),
                fixture.trustStore(),
                fixture.storePassword(),
                CREDENTIAL_KEY_ID,
                fixtureKeyMaterial,
                snowflakeWorkerId);
    }

    private String fixtureCredentialKey() {
        byte[] material = new byte[32];
        new SecureRandom().nextBytes(material);
        return Base64.getEncoder().encodeToString(material);
    }

    private boolean awaitReadiness(CapacityTestNode node) throws Exception {
        long deadline = System.currentTimeMillis() + 120_000;
        while (System.currentTimeMillis() < deadline) {
            if (node.ready()) return true;
            if (!node.alive()) return false;
            Thread.sleep(1_000);
        }
        return false;
    }

    @Test
    void twoNodesWithDistinctPidsExecuteBothKinds() throws Exception {
        long firstDefinition = seed.baselineFirstDefinition();
        long lastDefinition = seed.baselineLastDefinition();
        long graceSeconds = 90;
        Instant deadline = baselineStartedAt.plusSeconds(durationSeconds + graceSeconds);
        while (Instant.now().isBefore(deadline)) {
            Thread.sleep(2_000);
            if (bothKindsCompleted(firstDefinition, lastDefinition) && recorder.liveNodes() >= 2) break;
        }
        assertNotEquals(nodeA.pid(), nodeB.pid(), "the two capacity nodes must run under distinct pids");
        assertTrue(nodeA.alive() && nodeB.alive(), "both nodes must survive the whole bootstrap window");
        assertEquals(2, recorder.liveNodes(), "two live worker nodes must be registered");
        assertTrue(
                bothKindsCompleted(firstDefinition, lastDefinition),
                "both HTTP and browser executions must finish inside the bootstrap window");
        // A short sample is never throughput acceptance; steady state is proven only in full mode.
        if (!fullMode) {
            writeReport("bootstrap", Map.of("note", "bootstrap sample only; steady state and burst not evaluated"));
            return;
        }
        runSteadyStateAcceptance();
    }

    private boolean bothKindsCompleted(long firstDefinition, long lastDefinition) {
        Map<String, Map<String, Long>> kinds = recorder.executionKinds(firstDefinition, lastDefinition);
        long checkin = kinds.getOrDefault("CHECKIN", Map.of()).getOrDefault("SUCCEEDED", 0L);
        long browser = kinds.getOrDefault("CHECKIN_BROWSER", Map.of()).getOrDefault("SUCCEEDED", 0L);
        return checkin > 0 && browser > 0;
    }

    private void runSteadyStateAcceptance() throws Exception {
        Thread.sleep(Duration.ofSeconds(Math.max(0, durationSeconds + 30 - elapsedSeconds()))
                .toMillis());
        long firstDefinition = seed.baselineFirstDefinition();
        long lastDefinition = seed.baselineLastDefinition();
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("environment", recorder.environment(durationSeconds, true));
        report.put("samples", recorder.samples());
        Map<String, Double> materialization = recorder.materializationLatency(firstDefinition, lastDefinition);
        Map<String, Double> queueWait = recorder.queueWait(firstDefinition, lastDefinition);
        Map<String, Double> executionDuration = recorder.executionDuration(firstDefinition, lastDefinition);
        Map<String, Double> poolAcquire = recorder.poolAcquireMillis();
        Map<String, Double> attemptDuration = recorder.attemptDurationMillis(firstDefinition, lastDefinition);
        Map<String, Double> transactionDuration = recorder.transactionMillis();
        Map<String, Double> memoryRatios = recorder.maxMemoryRatio();
        // Missing evidence never passes: each SLO needs its recorded series present.
        List<String> gaps = recorder.evidenceGaps();
        assertTrue(gaps.isEmpty(), "steady state is not accepted with missing evidence: " + gaps);
        assertTrue(
                materialization.getOrDefault("p95", Double.MAX_VALUE) < 3.0,
                "materialization p95 must stay under 3 seconds");
        assertTrue(
                queueWait.getOrDefault("p95", Double.MAX_VALUE) < 15.0,
                "enqueue-to-start p95 must stay under 15 seconds");
        assertTrue(readyQueueNotGrowing(), "ready queue must show no sustained growth over the steady window");
        assertTrue(
                poolAcquire.getOrDefault("max", Double.MAX_VALUE) < 100.0,
                "sampled connection pool acquire maxima must stay under 100 milliseconds");
        assertTrue(
                transactionDuration.getOrDefault("max", Double.MAX_VALUE) < 100.0,
                "sampled database transaction maxima must stay under 100 milliseconds");
        assertTrue(
                recorder.maxJobTransactions() <= 8,
                "job-table transaction concurrency must stay within the budget of 8");
        for (var entry : memoryRatios.entrySet()) {
            assertTrue(
                    entry.getValue() <= 0.7,
                    entry.getKey() + " must keep at least 30% memory headroom, observed " + entry.getValue());
        }
        report.put("materialization", materialization);
        report.put("queueWait", queueWait);
        report.put("executionDuration", executionDuration);
        report.put("poolAcquireMillis", poolAcquire);
        report.put("attemptDurationMillis", attemptDuration);
        report.put("transactionMaximaMillis", transactionDuration);
        report.put("maxMemoryRatio", memoryRatios);
        report.put("maxJobTransactions", recorder.maxJobTransactions());
        report.put("attempts", Map.of("total", recorder.attemptCount()));
        report.put("failures", recorder.failureClassification(firstDefinition, lastDefinition));
        report.put("arrivalRatePerMinute", arrivalRatePerMinute(firstDefinition, lastDefinition));
        runBurstStage(report);
        writeReport("full", report);
    }

    /**
     * The burst stage: one same-second 1000-task wave every 5 minutes for 30 minutes. Materialization
     * convergence is asserted per wave; queue wait, completion and failures are reported separately
     * per wave and never measured against the steady-load SLOs.
     */
    private void runBurstStage(Map<String, Object> report) throws Exception {
        List<Map<String, Object>> waves = new ArrayList<>();
        long perWave = seed.burstTasks();
        for (int wave = 1; wave <= BURST_WAVES; wave++) {
            Instant waveStart = Instant.now();
            Instant burstAt = capacitySeed.startBurst(seed);
            long waveFirst = seed.burstFirstDefinition();
            long waveLast = seed.burstLastDefinition();
            // Materialization budget plus sampling grace; start wait and completion are reported, not asserted here.
            Thread.sleep(BURST_MATERIALIZE_BUDGET_SECONDS * 1_000L + 15_000L);
            Map<String, Object> convergence = recorder.burstConvergence(waveFirst, waveLast, burstAt);
            assertEquals(
                    perWave,
                    ((Number) convergence.get("executions")).longValue(),
                    "burst wave " + wave + " must materialize every planned task");
            assertTrue(
                    ((Number) convergence.get("maxMaterializationSeconds")).doubleValue()
                            <= BURST_MATERIALIZE_BUDGET_SECONDS,
                    "burst wave " + wave + " must fully materialize within 30 seconds");
            Map<String, Object> waveReport = new LinkedHashMap<>();
            waveReport.put("wave", wave);
            waveReport.put("burstAt", burstAt.toString());
            waveReport.put("convergence", convergence);
            waveReport.put("queueWait", recorder.queueWait(waveFirst, waveLast));
            waveReport.put("executionDuration", recorder.executionDuration(waveFirst, waveLast));
            waveReport.put("failures", recorder.failureClassification(waveFirst, waveLast));
            waves.add(waveReport);
            long waveElapsed = Duration.between(waveStart, Instant.now()).toSeconds();
            long wait = BURST_WAVE_INTERVAL_SECONDS - waveElapsed;
            if (wait > 0 && wave < BURST_WAVES) Thread.sleep(wait * 1_000L);
        }
        report.put("burstWaves", waves);
    }

    private long elapsedSeconds() {
        return Duration.between(baselineStartedAt, Instant.now()).toSeconds();
    }

    private double arrivalRatePerMinute(long firstDefinition, long lastDefinition) {
        Double arrival = database.queryForObject(
                "SELECT COUNT(*)::double / (" + durationSeconds + " / 60.0) FROM job_execution"
                        + " WHERE definition_id BETWEEN ? AND ?",
                Double.class,
                firstDefinition,
                lastDefinition);
        return arrival == null ? 0 : arrival;
    }

    private boolean readyQueueNotGrowing() {
        List<Double> readySeries = new ArrayList<>();
        for (Map<String, Object> sample : recorder.samples()) {
            Object ready = ((Map<?, ?>) sample.get("database")).get("executions_READY");
            if (ready instanceof Number number) readySeries.add(number.doubleValue());
        }
        if (readySeries.size() < 6) return true;
        int third = readySeries.size() / 3;
        double early = readySeries.subList(0, third).stream()
                .mapToDouble(Double::doubleValue)
                .average()
                .orElse(0);
        double late = readySeries.subList(readySeries.size() - third, readySeries.size()).stream()
                .mapToDouble(Double::doubleValue)
                .average()
                .orElse(0);
        return late <= Math.max(early, 1.0) + 5.0;
    }

    private void writeReport(String name, Map<String, Object> extra) throws Exception {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("environment", recorder.environment(durationSeconds, fullMode));
        report.put("samples", recorder.samples());
        if (seed != null) {
            report.put(
                    "executionKinds",
                    recorder.executionKinds(seed.baselineFirstDefinition(), seed.baselineLastDefinition()));
            report.put(
                    "executionFailures",
                    database.queryForList(
                            "SELECT e.state,e.reason_code,COUNT(*) FROM job_execution e"
                                    + " WHERE e.definition_id BETWEEN ? AND ?"
                                    + " GROUP BY e.state,e.reason_code",
                            seed.baselineFirstDefinition(),
                            seed.baselineLastDefinition()));
            report.put(
                    "executionErrorTypes",
                    database.queryForList(
                            "SELECT l.event_code,l.detail_json,COUNT(*) FROM job_run_log l"
                                    + " JOIN job_execution e ON e.id=l.execution_id"
                                    + " WHERE e.definition_id BETWEEN ? AND ?"
                                    + " AND l.event_code='CHECKIN_EXECUTION_ERROR'"
                                    + " GROUP BY l.event_code,l.detail_json",
                            seed.baselineFirstDefinition(),
                            seed.baselineLastDefinition()));
        }
        report.putAll(extra);
        Path file = recorder.writeReport(runtime.resolve("report"), name + "-report.json", report);
        Files.writeString(runtime.resolve("report").resolve("report-path.txt"), file.toString());
    }

    @AfterAll
    void stopTwoNodeCapacityCluster() {
        // Stop the nodes before touching storage; a destroy failure must not leak a second node process.
        for (CapacityTestNode node : new CapacityTestNode[] {nodeA, nodeB}) {
            if (node != null) node.close();
        }
        if (recorder != null) recorder.close();
        if (fixture != null) fixture.close();
        if (database != null) {
            try {
                database.execute(String.format("DROP SCHEMA IF EXISTS %s CASCADE", SqlIdentifiers.requireSafe(schema)));
            } catch (DataAccessException cleanupFailure) {
                // Schema drops fail only when the local acceptance PostgreSQL is already gone.
            }
        }
        if (redis != null) {
            try (var connection = redis.getConnection()) {
                if (ownsRedisDatabase) {
                    connection.serverCommands().flushDb();
                }
            } finally {
                redis.destroy();
            }
        }
    }
}
