package com.astral.server.acceptance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;

import com.astral.common.util.SqlIdentifiers;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.json.JsonMapper;

class CapacityMetricsRecorderTest {
    @Test
    void timerMaximaConvertSecondsToMillisecondsAndKeepMissingMeasurementsAbsent() {
        var json = JsonMapper.builder().build();
        assertEquals(
                250.0,
                CapacityTestNode.timerMaxMillis(json.readTree(
                        "{\"baseUnit\":\"seconds\",\"measurements\":[{\"statistic\":\"MAX\",\"value\":0.25}]}")));
        assertNull(CapacityTestNode.timerMaxMillis(
                json.readTree("{\"baseUnit\":\"seconds\",\"measurements\":[{\"statistic\":\"COUNT\",\"value\":3}]}")));
        assertNull(CapacityTestNode.timerMaxMillis(
                json.readTree("{\"baseUnit\":\"unknown\",\"measurements\":[{\"statistic\":\"MAX\",\"value\":0.25}]}")));
    }

    @Test
    void samplesIncludeTargetFailuresThatArriveAfterTheRecorderStarts() {
        var observations = new CopyOnWriteArrayList<CapacityTargetFixture.Observation>();
        try (var recorder =
                new CapacityMetricsRecorder(mock(JdbcTemplate.class), List.of(), () -> List.copyOf(observations))) {
            recorder.start(1);
            Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                assertFalse(recorder.samples().isEmpty());
                assertEquals(0L, recorder.samples().getLast().get("fixtureTunnelFailures"));
            });
            observations.add(
                    new CapacityTargetFixture.Observation("HTTP", "/checkin", Instant.now(), Instant.now(), 503));
            Awaitility.await()
                    .atMost(Duration.ofSeconds(5))
                    .untilAsserted(
                            () -> assertEquals(1L, recorder.samples().getLast().get("fixtureTunnelFailures")));
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "audit.postgres.port", matches = "[0-9]+")
    void nodeLivenessAndLatencyUseThePersistedHeartbeatAndExecutionSchedule() {
        String schema = "capacity_metrics_" + UUID.randomUUID().toString().replace("-", "");
        String url = "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/postgres";
        var admin = new JdbcTemplate(new DriverManagerDataSource(url, "astral_audit", ""));
        admin.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
        try {
            var jdbc =
                    new JdbcTemplate(new DriverManagerDataSource(url + "?currentSchema=" + schema, "astral_audit", ""));
            jdbc.execute("CREATE TABLE job_node(state TEXT,heartbeat_at TIMESTAMP)");
            jdbc.execute("""
                    INSERT INTO job_node
                    VALUES
                        ('ACTIVE',(CURRENT_TIMESTAMP AT TIME ZONE 'UTC')-INTERVAL '15 seconds'),
                        ('ACTIVE',(CURRENT_TIMESTAMP AT TIME ZONE 'UTC')-INTERVAL '31 seconds'),
                        ('STOPPED',CURRENT_TIMESTAMP AT TIME ZONE 'UTC')
                    """);
            jdbc.execute("""
                    CREATE TABLE job_execution(
                        definition_id BIGINT,
                        trigger_id BIGINT,
                        scheduled_for TIMESTAMP,
                        create_time TIMESTAMP)
                    """);
            jdbc.execute("""
                    INSERT INTO job_execution
                    VALUES
                        (10,1,'2026-01-01 00:00:00','2026-01-01 00:00:02'),
                        (10,NULL,'2026-01-01 00:00:00','2026-01-01 01:00:00')
                    """);
            try (var recorder = new CapacityMetricsRecorder(jdbc, List.of(), List::of)) {
                assertEquals(1, recorder.liveNodes());
                assertEquals(2.0, recorder.materializationLatency(10, 10).get("p95"));
            }
        } finally {
            admin.execute(String.format("DROP SCHEMA %s CASCADE", SqlIdentifiers.requireSafe(schema)));
        }
    }
}
