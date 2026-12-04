package com.astral.job.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.astral.common.util.SqlIdentifiers;
import com.astral.dao.entity.JobDefinition;
import com.astral.dao.mapper.JobAlertBucketMapper;
import com.astral.dao.mapper.JobAttemptMapper;
import com.astral.dao.mapper.JobAuditEventMapper;
import com.astral.dao.mapper.JobCalendarDateMapper;
import com.astral.dao.mapper.JobCalendarMapper;
import com.astral.dao.mapper.JobCircuitMapper;
import com.astral.dao.mapper.JobCommandReceiptMapper;
import com.astral.dao.mapper.JobDedupMapper;
import com.astral.dao.mapper.JobDefinitionMapper;
import com.astral.dao.mapper.JobDependencySubscriptionMapper;
import com.astral.dao.mapper.JobExecutionMapper;
import com.astral.dao.mapper.JobOutboxMapper;
import com.astral.dao.mapper.JobPermitMapper;
import com.astral.dao.mapper.JobResourceMapper;
import com.astral.dao.mapper.JobRunLogMapper;
import com.astral.dao.mapper.JobTriggerMapper;
import com.astral.dao.mapper.SysConfigMapper;
import com.astral.job.api.JobContext;
import com.astral.job.api.JobGateException;
import com.astral.job.api.JobHandler;
import com.astral.job.api.JobHandlerRegistry;
import com.astral.job.api.JobOwnerPolicy;
import com.astral.job.api.JobResult;
import com.astral.job.audit.JobAuditService;
import com.astral.job.circuit.JobCircuitService;
import com.astral.job.config.JobSettingsService;
import com.astral.job.definition.JobDefinitionService;
import com.astral.job.delivery.JobAlertService;
import com.astral.job.schedule.JobScheduleService;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.reflection.MetaObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Real PostgreSQL acceptance-matrix regression for the remaining design clauses: the SERIAL
 * queue-front rule holds while the head waits for authorization (T58), SKIP_IF_RUNNING skips
 * every late enqueue with the same terminal outcome (T58), the three-node REPLACE chain
 * cancels the queued replacer and inherits the unfired predecessor set (T13/T58), an UNKNOWN
 * predecessor is never bypassed and the reconciler cannot attest the prior stop (T13),
 * aging promotes across rounds, caps at nine and never bypasses the SERIAL head (T51), and
 * the dependency recipient snapshot is version-bound: late events for a closed subscription
 * version never requeue, duplicate delivery is idempotent, and both cycle interleavings are
 * rejected at trigger creation (T49).
 */
@EnabledIfSystemProperty(named = "audit.postgres.port", matches = "[0-9]+")
class JobAcceptanceMatrixPostgresTest {

    @Test
    void serialQueueFrontHoldsWhileTheHeadWaitsForAuthorizationAndOrdersTheQueue() {
        try (Fixture f = new Fixture()) {
            long definition = f.definition("matrix-serial", "SERIAL", 5);
            long first = f.execution(definition, "serial-1");
            var head = f.kernel.claim("matrix-worker-1").orElseThrow();
            assertEquals(first, head.executionId());
            f.kernel.complete(
                    head,
                    new JobResult(
                            JobResult.Outcome.AUTH_REQUIRED, "MATRIX_AUTH_REQUIRED", null, null, Map.of(), Map.of()));
            assertEquals("WAITING_AUTH", f.state(first));

            long second = f.execution(definition, "serial-2");
            assertEquals("READY", f.state(second));
            // A successor must not bypass the head while it waits for authorization.
            assertTrue(f.kernel.claim("matrix-worker-2").isEmpty());

            f.makeDue(first);
            f.kernel.maintain(10);
            assertEquals("READY", f.state(first));
            var restored = f.kernel.claim("matrix-worker-3").orElseThrow();
            assertEquals(first, restored.executionId());
            f.kernel.complete(
                    restored,
                    new JobResult(
                            JobResult.Outcome.SUCCESS, "VERIFIED", null, null, Map.of(), Map.of("verified", true)));
            assertEquals("SUCCEEDED", f.state(first));

            var tail = f.kernel.claim("matrix-worker-4").orElseThrow();
            assertEquals(second, tail.executionId());
        }
    }

    @Test
    void skipIfRunningSkipsEveryLateEnqueueWithTheSameTerminalOutcome() {
        try (Fixture f = new Fixture()) {
            long definition = f.definition("matrix-skip", "SKIP_IF_RUNNING", 5);
            long first = f.execution(definition, "skip-1");
            assertEquals("READY", f.state(first));

            long second = f.execution(definition, "skip-2");
            assertEquals("SKIPPED", f.state(second));
            assertEquals("CONCURRENCY", f.reason(second));
            long third = f.execution(definition, "skip-3");
            assertEquals("SKIPPED", f.state(third));
            assertEquals("CONCURRENCY", f.reason(third));

            var running = f.kernel.claim("matrix-skip-worker").orElseThrow();
            assertEquals(first, running.executionId());
            long fourth = f.execution(definition, "skip-4");
            assertEquals("SKIPPED", f.state(fourth));
            assertEquals("CONCURRENCY", f.reason(fourth));
            assertEquals(
                    1,
                    f.number(
                            "SELECT COUNT(*) FROM job_execution WHERE definition_id=? AND state<>'SKIPPED'",
                            definition));
        }
    }

    @Test
    void thirdReplacementCancelsTheQueuedReplacerAndTheChainCompletesAfterConfirmation() {
        try (Fixture f = new Fixture()) {
            long definition = f.definition("matrix-replace", "REPLACE", 5);
            long a = f.execution(definition, "replace-a");
            var worker = f.kernel.claim("matrix-replace-worker-a").orElseThrow();
            assertEquals(a, worker.executionId());

            long b = f.execution(definition, "replace-b");
            assertEquals("READY", f.state(b));
            assertTrue(f.text("SELECT replaces_execution_ids FROM job_execution WHERE id=?", b)
                    .contains(Long.toString(a)));
            assertNotNull(f.time("SELECT cancel_requested_at FROM job_execution WHERE id=?", a));
            // The replacement waits for the in-flight predecessor's confirmation.
            assertTrue(f.kernel.claim("matrix-replace-worker-b").isEmpty());

            // The third replacement cancels the still-queued replacer and inherits the
            // unfired predecessor set.
            long c = f.execution(definition, "replace-c");
            assertEquals("CANCELLED", f.state(b));
            assertEquals("REPLACED", f.reason(b));
            assertTrue(f.text("SELECT replaces_execution_ids FROM job_execution WHERE id=?", c)
                    .contains(Long.toString(a)));
            assertTrue(f.kernel.claim("matrix-replace-worker-c").isEmpty());

            // One verified success converges the outcome: the predecessor terminalizes and
            // the surviving replacement takes over.
            f.kernel.complete(
                    worker,
                    new JobResult(
                            JobResult.Outcome.SUCCESS, "VERIFIED", null, null, Map.of(), Map.of("verified", true)));
            assertEquals("SUCCEEDED", f.state(a));
            assertNotNull(f.time("SELECT stopped_at FROM job_execution WHERE id=?", a));
            var successor = f.kernel.claim("matrix-replace-worker-c2").orElseThrow();
            assertEquals(c, successor.executionId());
        }
    }

    @Test
    void anUnknownPredecessorIsNeverBypassedAndTheReconcilerCannotAttestThePriorStop() {
        try (Fixture f = new Fixture()) {
            long definition = f.definition("matrix-unknown", "REPLACE", 5);
            long a = f.execution(definition, "unknown-a");
            var worker = f.kernel.claim("matrix-unknown-worker").orElseThrow();
            assertEquals(a, worker.executionId());
            long b = f.execution(definition, "unknown-b");

            // The worker loses its lease before attesting a stop.
            f.jdbc.update("""
                    UPDATE job_execution
                    SET lease_until=(CURRENT_TIMESTAMP AT TIME ZONE 'UTC')-INTERVAL '1 second'
                    WHERE id=?
                    """, a);
            f.kernel.maintain(10);
            assertEquals("UNKNOWN", f.state(a));
            assertEquals("STOP_UNCONFIRMED", f.reason(a));
            assertTrue(f.kernel.claim("matrix-unknown-b").isEmpty());

            // The reconciler may query but never attests the earlier worker's physical stop:
            // without a stop acknowledgment the execution must stay UNKNOWN.
            f.jdbc.update("""
                    UPDATE job_execution
                    SET next_reconcile_at=(CURRENT_TIMESTAMP AT TIME ZONE 'UTC')-INTERVAL '1 second'
                    WHERE id=?
                    """, a);
            assertEquals(1, f.kernel.reconcileDue("matrix-reconciler", 10));
            assertEquals("UNKNOWN", f.state(a));
            assertNull(f.time("SELECT stopped_at FROM job_execution WHERE id=?", a));
            assertTrue(f.kernel.claim("matrix-unknown-b2").isEmpty());
        }
    }

    @Test
    void agingPromotesAcrossRoundsCapsAtNineAndNeverBypassesTheSerialHead() {
        try (Fixture f = new Fixture()) {
            long serialDefinition = f.definition("matrix-aging-serial", "SERIAL", 0);
            long head = f.execution(serialDefinition, "aging-head");
            var running = f.kernel.claim("matrix-aging-head").orElseThrow();
            assertEquals(head, running.executionId());
            long tail = f.execution(serialDefinition, "aging-tail");
            assertEquals(0, f.number("SELECT effective_priority FROM job_execution WHERE id=?", tail));
            assertEquals(1, f.number("SELECT COUNT(*) FROM job_execution WHERE id=? AND aging_eligible", tail));

            // First aging round: two tiers promote the low-priority tail above the other queue.
            f.jdbc.update("""
                    UPDATE job_execution
                    SET ready_since=(CURRENT_TIMESTAMP AT TIME ZONE 'UTC')-INTERVAL '130 seconds',
                        next_age_at=(CURRENT_TIMESTAMP AT TIME ZONE 'UTC')-INTERVAL '1 second'
                    WHERE id=?
                    """, tail);
            f.kernel.maintain(10);
            assertEquals(2, f.number("SELECT effective_priority FROM job_execution WHERE id=?", tail));
            assertEquals(1, f.number("SELECT COUNT(*) FROM job_execution WHERE id=? AND aging_eligible", tail));

            long otherDefinition = f.definition("matrix-aging-other", "SERIAL", 1);
            long other = f.execution(otherDefinition, "aging-other");
            // The promoted tail is still not the SERIAL head, so the claim switches to the
            // next candidate instead of bypassing the queue front.
            var firstClaim = f.kernel.claim("matrix-aging-1").orElseThrow();
            assertEquals(other, firstClaim.executionId());

            // Second aging round: the promotion caps at nine and closes the aging flags.
            f.jdbc.update("""
                    UPDATE job_execution
                    SET ready_since=(CURRENT_TIMESTAMP AT TIME ZONE 'UTC')-INTERVAL '1000 seconds',
                        next_age_at=(CURRENT_TIMESTAMP AT TIME ZONE 'UTC')-INTERVAL '1 second'
                    WHERE id=?
                    """, tail);
            f.kernel.maintain(10);
            assertEquals(9, f.number("SELECT effective_priority FROM job_execution WHERE id=?", tail));
            assertEquals(0, f.number("SELECT COUNT(*) FROM job_execution WHERE id=? AND aging_eligible", tail));
            assertNull(f.time("SELECT next_age_at FROM job_execution WHERE id=?", tail));

            f.kernel.complete(
                    running,
                    new JobResult(
                            JobResult.Outcome.SUCCESS, "VERIFIED", null, null, Map.of(), Map.of("verified", true)));
            var promoted = f.kernel.claim("matrix-aging-2").orElseThrow();
            assertEquals(tail, promoted.executionId());
        }
    }

    @Test
    void dependencyRecipientSnapshotIsVersionBoundLateEventsNeverRequeueAndCyclesAreBlockedBothWays() {
        try (Fixture f = new Fixture()) {
            long upstream = f.definition("matrix-dep-upstream", "SERIAL", 5);
            long downstream = f.definition("matrix-dep-downstream", "SERIAL", 5);
            long pausedTarget = f.definition("matrix-dep-paused", "SERIAL", 5);
            long trigger = f.dependencyTrigger("edge-one", downstream, upstream);
            long pausedTrigger = f.dependencyTrigger("edge-two", pausedTarget, upstream);
            f.schedules.transitionTrigger(pausedTrigger, 1, "PAUSE", 1001L);
            assertEquals(1, f.number("""
                            SELECT COUNT(*) FROM job_dependency_subscription
                            WHERE trigger_id=? AND effective_to IS NULL
                            """, trigger));
            assertEquals(0, f.number("""
                            SELECT COUNT(*) FROM job_dependency_subscription
                            WHERE trigger_id=? AND effective_to IS NULL
                            """, pausedTrigger));

            // The upstream's success commit freezes the recipient snapshot: only the open,
            // active subscription is captured with its exact version.
            long execution = f.execution(upstream, "dep-up-exec");
            var worker = f.kernel.claim("matrix-dep-worker").orElseThrow();
            assertEquals(execution, worker.executionId());
            f.kernel.complete(
                    worker,
                    new JobResult(
                            JobResult.Outcome.SUCCESS, "VERIFIED", null, null, Map.of(), Map.of("verified", true)));
            List<Map<String, Object>> recipients = f.recipients(execution);
            assertEquals(1, recipients.size());
            assertEquals(
                    Long.toString(trigger), String.valueOf(recipients.get(0).get("triggerId")));
            assertEquals(1, ((Number) recipients.get(0).get("subscriptionVersion")).intValue());

            // The current version materializes exactly one execution; a duplicate late
            // delivery of the same event never requeues.
            String eventId = UUID.randomUUID().toString();
            Map<String, Object> snapshot = recipients.get(0);
            assertTrue(f.kernel.materializeDependency(eventId, trigger, 1, snapshot));
            assertTrue(f.kernel.materializeDependency(eventId, trigger, 1, snapshot));
            assertEquals(1, f.number("SELECT COUNT(*) FROM job_execution WHERE definition_id=?", downstream));
            assertEquals(
                    "DEPENDENCY:" + trigger + ":1:" + eventId,
                    f.text("SELECT execution_key FROM job_execution WHERE definition_id=?", downstream));

            // After the edge changes, the old version's late event is refused and never
            // injected into the new edge.
            f.schedules.transitionTrigger(trigger, 1, "PAUSE", 1001L);
            f.schedules.transitionTrigger(trigger, 2, "RESUME", 1001L);
            assertEquals(2, f.number("SELECT subscription_version FROM job_trigger WHERE id=?", trigger));
            assertFalse(f.kernel.materializeDependency(eventId, trigger, 1, snapshot));
            assertEquals(1, f.number("SELECT COUNT(*) FROM job_execution WHERE definition_id=?", downstream));

            // Both interleavings of a bidirectional cycle are rejected at trigger creation.
            long x = f.definition("matrix-cycle-x", "SERIAL", 5);
            long y = f.definition("matrix-cycle-y", "SERIAL", 5);
            f.dependencyTrigger("cycle-a", y, x);
            assertThrows(IllegalArgumentException.class, () -> f.dependencyTrigger("cycle-b", x, y));
            long p = f.definition("matrix-cycle-p", "SERIAL", 5);
            long q = f.definition("matrix-cycle-q", "SERIAL", 5);
            f.dependencyTrigger("cycle-c", p, q);
            assertThrows(IllegalArgumentException.class, () -> f.dependencyTrigger("cycle-d", q, p));
            long z = f.definition("matrix-cycle-z", "SERIAL", 5);
            assertThrows(IllegalArgumentException.class, () -> f.dependencyTrigger("cycle-e", z, z));
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final String schema = SqlIdentifiers.requireSafe(
                "job_matrix_" + UUID.randomUUID().toString().replace("-", ""));
        private final JdbcTemplate admin;
        private final JdbcTemplate jdbc;
        private final JobExecutionKernel kernel;
        private final JobScheduleService schedules;
        private final JobDefinitionMapper definitions;
        private final ValidatorFactory validation = Validation.buildDefaultValidatorFactory();
        private final AtomicBoolean credentialsReady = new AtomicBoolean(true);
        private final JsonMapper serde = JsonMapper.builder().build();

        private Fixture() {
            String url = "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/postgres";
            admin = new JdbcTemplate(new DriverManagerDataSource(url, "astral_audit", ""));
            admin.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
            try {
                var source = new DriverManagerDataSource(url + "?currentSchema=" + schema, "astral_audit", "");
                jdbc = new JdbcTemplate(source);
                new ResourceDatabasePopulator(new FileSystemResource(Path.of(
                                System.getProperty("basedir"),
                                "..",
                                "astral-server",
                                "src",
                                "main",
                                "resources",
                                "db",
                                "migration",
                                "V20261119001__job_checkin_tables.sql")))
                        .execute(source);
                jdbc.execute("""
                        CREATE TABLE sys_config(id BIGINT PRIMARY KEY,config_key VARCHAR(128) UNIQUE NOT NULL,
                        config_name VARCHAR(128) NOT NULL,config_value TEXT,config_type INTEGER,description VARCHAR(256),
                        create_time TIMESTAMP,update_time TIMESTAMP)
                        """);
                jdbc.execute("""
                        CREATE TABLE sys_dict_type(id BIGINT PRIMARY KEY,dict_code VARCHAR(64));
                        CREATE TABLE sys_dict_data(
                            id BIGINT PRIMARY KEY,
                            dict_type_id BIGINT,
                            dict_value VARCHAR(64),
                            dict_label VARCHAR(128),
                            dict_sort INT,
                            status INT);
                        CREATE TABLE sequence_segment(
                            id BIGSERIAL,
                            biz_key VARCHAR(128) UNIQUE,
                            min_value BIGINT,
                            max_value BIGINT,
                            current_max_value BIGINT,
                            step INT,
                            version INT,
                            update_time TIMESTAMP)
                        """);
                try {
                    jdbc.execute(java.nio.file.Files.readString(Path.of(
                            System.getProperty("basedir"),
                            "..",
                            "astral-server",
                            "src",
                            "main",
                            "resources",
                            "db",
                            "migration",
                            "V20261119002__job_checkin_constraints.sql")));
                    jdbc.execute(java.nio.file.Files.readString(Path.of(
                            System.getProperty("basedir"),
                            "..",
                            "astral-server",
                            "src",
                            "main",
                            "resources",
                            "db",
                            "migration",
                            "V20261120004__job_circuit_ownership.sql")));
                } catch (java.io.IOException missing) {
                    throw new IllegalStateException("Circuit migration missing", missing);
                }
                var config = new MybatisConfiguration();
                config.setEnvironment(
                        new Environment("job-matrix-test", new SpringManagedTransactionFactory(), source));
                config.setMapUnderscoreToCamelCase(true);
                var ids = new AtomicLong(1_000_000);
                GlobalConfigUtils.setGlobalConfig(
                        config,
                        new GlobalConfig()
                                .setDbConfig(new GlobalConfig.DbConfig())
                                .setMetaObjectHandler(new MetaObjectHandler() {
                                    @Override
                                    public void insertFill(MetaObject row) {
                                        LocalDateTime now = jdbc.queryForObject(
                                                "SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
                                        if (row.getValue("id") == null) {
                                            row.setValue("id", ids.incrementAndGet());
                                        }
                                        if (row.hasSetter("createTime")) {
                                            row.setValue("createTime", now);
                                        }
                                        if (row.hasSetter("updateTime")) {
                                            row.setValue("updateTime", now);
                                        }
                                    }

                                    @Override
                                    public void updateFill(MetaObject row) {
                                        // The kernel's explicit UPDATEs use database time directly.
                                    }
                                }));
                config.addMapper(JobAuditEventMapper.class);
                config.addMapper(JobCommandReceiptMapper.class);
                config.addMapper(JobTriggerMapper.class);
                config.addMapper(JobCalendarMapper.class);
                config.addMapper(JobCalendarDateMapper.class);
                config.addMapper(JobDependencySubscriptionMapper.class);
                config.addMapper(SysConfigMapper.class);
                config.addMapper(JobDefinitionMapper.class);
                config.addMapper(JobExecutionMapper.class);
                config.addMapper(JobDedupMapper.class);
                config.addMapper(JobAttemptMapper.class);
                config.addMapper(JobCircuitMapper.class);
                config.addMapper(JobAlertBucketMapper.class);
                config.addMapper(JobPermitMapper.class);
                config.addMapper(JobRunLogMapper.class);
                config.addMapper(JobOutboxMapper.class);
                config.addMapper(JobResourceMapper.class);
                var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
                definitions = session.getMapper(JobDefinitionMapper.class);
                var tx = new DataSourceTransactionManager(source);
                var handler = new FixtureHandler();
                var registry = new JobHandlerRegistry(List.of(handler));
                JobOwnerPolicy owner = new FixtureOwnerPolicy();
                List<JobOwnerPolicy> policies = List.of(owner);
                var audit = new JobAuditService(
                        session.getMapper(JobAuditEventMapper.class), jdbc, serde, validation.getValidator());
                var settings = new JobSettingsService(jdbc, session.getMapper(SysConfigMapper.class), serde, audit, tx);
                var definitionService = new JobDefinitionService(
                        jdbc, tx, definitions, registry, policies, serde, validation.getValidator(), audit, settings);
                schedules = new JobScheduleService(
                        jdbc,
                        tx,
                        session.getMapper(JobTriggerMapper.class),
                        session.getMapper(JobCalendarMapper.class),
                        session.getMapper(JobCalendarDateMapper.class),
                        session.getMapper(JobDependencySubscriptionMapper.class),
                        definitionService,
                        audit,
                        settings,
                        serde,
                        validation.getValidator());
                var circuits = new JobCircuitService(
                        jdbc,
                        session.getMapper(JobCircuitMapper.class),
                        session.getMapper(JobResourceMapper.class),
                        session.getMapper(JobOutboxMapper.class),
                        settings,
                        serde);
                var alerts = new JobAlertService(
                        jdbc,
                        session.getMapper(JobAlertBucketMapper.class),
                        session.getMapper(JobOutboxMapper.class),
                        serde,
                        tx);
                kernel = new JobExecutionKernel(
                        jdbc,
                        tx,
                        serde,
                        registry,
                        policies,
                        definitions,
                        session.getMapper(JobExecutionMapper.class),
                        session.getMapper(JobDedupMapper.class),
                        session.getMapper(JobAttemptMapper.class),
                        session.getMapper(JobPermitMapper.class),
                        session.getMapper(JobRunLogMapper.class),
                        session.getMapper(JobOutboxMapper.class),
                        settings,
                        schedules,
                        circuits,
                        alerts);
            } catch (RuntimeException | AssertionError e) {
                close();
                throw e;
            }
        }

        long definition(String code, String policy, int priority) {
            var d = new JobDefinition();
            d.setJobCode(code);
            d.setName(code);
            d.setOwnerNamespace("fixture");
            d.setHandlerType("FIXTURE");
            d.setStatus("ACTIVE");
            d.setConcurrencyPolicy(policy);
            d.setPriority(priority);
            d.setMaxParallel(2);
            definitions.insert(d);
            return d.getId();
        }

        long execution(long definition, String requestId) {
            var receipt = kernel.enqueue(
                    definition, new JobExecutionKernel.ManualRequest(requestId, 1, Map.of(), Map.of(), null));
            return Long.parseLong(receipt.executionId());
        }

        long dependencyTrigger(String name, long definitionId, long upstreamDefinitionId) {
            schedules.saveTrigger(
                    definitionId,
                    null,
                    Map.of(
                            "name",
                            name,
                            "type",
                            "DEPENDENCY",
                            "status",
                            "ACTIVE",
                            "timezone",
                            "UTC",
                            "upstreamDefinitionId",
                            upstreamDefinitionId,
                            "expectedDefinitionVersion",
                            1),
                    1001L);
            return Long.parseLong(text("SELECT id FROM job_trigger WHERE name=?", name));
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> recipients(long execution) {
            String payload = text(
                    "SELECT payload_json FROM job_outbox WHERE aggregate_id=? AND event_type='EXECUTION_SUCCEEDED'",
                    execution);
            Map<String, Object> parsed = serde.readValue(payload, new TypeReference<Map<String, Object>>() {});
            return (List<Map<String, Object>>) parsed.get("dependencyRecipients");
        }

        String state(long execution) {
            return text("SELECT state FROM job_execution WHERE id=?", execution);
        }

        String reason(long execution) {
            return text("SELECT reason_code FROM job_execution WHERE id=?", execution);
        }

        void makeDue(long execution) {
            jdbc.update("""
                    UPDATE job_execution
                    SET next_check_at=(CURRENT_TIMESTAMP AT TIME ZONE 'UTC')-INTERVAL '1 second'
                    WHERE id=?
                    """, execution);
        }

        String text(String sql, Object... args) {
            return jdbc.queryForObject(sql, String.class, args);
        }

        int number(String sql, Object... args) {
            return jdbc.queryForObject(sql, Integer.class, args);
        }

        LocalDateTime time(String sql, Object... args) {
            return jdbc.queryForObject(sql, LocalDateTime.class, args);
        }

        @Override
        public void close() {
            if (kernel != null) kernel.destroy();
            validation.close();
            admin.execute(String.format("DROP SCHEMA IF EXISTS %s CASCADE", SqlIdentifiers.requireSafe(schema)));
        }

        private static final class FixtureHandler implements JobHandler {
            @Override
            public String type() {
                return "FIXTURE";
            }

            @Override
            public Map<String, Object> parameterSchema() {
                return Map.of();
            }

            @Override
            public Set<JobHandler.Capability> capabilities() {
                return Set.of(JobHandler.Capability.RECONCILABLE);
            }

            @Override
            public void validate(Map<String, Object> parameters) {}

            @Override
            public JobResult execute(JobContext context) {
                return new JobResult(
                        JobResult.Outcome.SUCCESS, "VERIFIED", null, null, Map.of(), Map.of("verified", true));
            }

            @Override
            public JobResult reconcile(JobContext context) {
                return new JobResult(
                        JobResult.Outcome.SUCCESS, "VERIFIED", null, null, Map.of(), Map.of("verified", true));
            }
        }

        private final class FixtureOwnerPolicy implements JobOwnerPolicy {
            @Override
            public String namespace() {
                return "fixture";
            }

            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public void authorize(String action, long definitionId) {}

            @Override
            public void validateParameters(Map<String, Object> parameters) {}

            @Override
            public Snapshot freeze(SnapshotRequest request) {
                LocalDate date = LocalDate.ofInstant(
                        request.scheduledFor() == null ? Instant.now() : request.scheduledFor(), ZoneOffset.UTC);
                return new Snapshot(
                        Map.of("accountId", "1"),
                        "FIXTURE:1:1:" + date,
                        date,
                        Instant.now().plus(2, ChronoUnit.HOURS));
            }

            @Override
            public void lockExecutionParents(JobContext context) {}

            @Override
            public void checkBeforeExternalAction(JobContext context) {
                if (!credentialsReady.get()) throw new JobGateException("FIXTURE_CREDENTIAL_PENDING", false);
            }
        }
    }
}
