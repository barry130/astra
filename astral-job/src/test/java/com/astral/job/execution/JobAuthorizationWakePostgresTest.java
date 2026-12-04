package com.astral.job.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.astral.common.util.SqlIdentifiers;
import com.astral.dao.entity.JobDefinition;
import com.astral.dao.entity.JobOutbox;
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
import com.astral.job.api.JobAuthorizationWakePolicy;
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
import java.util.Optional;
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
import tools.jackson.databind.json.JsonMapper;

/**
 * Real PostgreSQL regression for the authorization-completion wake vertical: a durable outbox event
 * wakes only the current business date's WAITING_AUTH executions through the full owner gate, the
 * restore never refreshes available_at, repeated events stay idempotent, unusable credentials keep
 * the wait (maintenance reschedules instead of blocking), and expiry still terminalizes as SKIPPED.
 */
@EnabledIfSystemProperty(named = "audit.postgres.port", matches = "[0-9]+")
class JobAuthorizationWakePostgresTest {

    @Test
    void wakeRestoresSameBusinessDateThroughTheFullOwnerGateWithoutRefreshingAvailabilityAndStaysIdempotent() {
        try (Fixture f = new Fixture()) {
            long definition = f.definition();
            Fixture.WaitRef waiting = f.waitingForAuth(definition, "wake-ready");
            LocalDateTime availableAt =
                    f.time("SELECT available_at FROM job_execution WHERE id=?", waiting.executionId());
            int version = f.number("SELECT version FROM job_execution WHERE id=?", waiting.executionId());
            String event = f.authEvent(waiting.businessKey(), waiting.businessDate());

            assertEquals(1, f.wakes.wake(event));
            assertEquals("READY", f.text("SELECT state FROM job_execution WHERE id=?", waiting.executionId()));
            assertEquals(
                    availableAt, f.time("SELECT available_at FROM job_execution WHERE id=?", waiting.executionId()));
            assertNull(f.time("SELECT next_check_at FROM job_execution WHERE id=?", waiting.executionId()));
            assertEquals(version + 1, f.number("SELECT version FROM job_execution WHERE id=?", waiting.executionId()));
            assertEquals(
                    1L,
                    f.number(
                            "SELECT COUNT(*) FROM job_run_log WHERE execution_id=? AND event_code='AUTH_WAKE'",
                            waiting.executionId()));
            assertTrue(f.text(
                            "SELECT detail_json FROM job_run_log WHERE execution_id=? AND event_code='AUTH_WAKE'",
                            waiting.executionId())
                    .contains(event));

            assertEquals(0, f.wakes.wake(event));
            assertEquals(version + 1, f.number("SELECT version FROM job_execution WHERE id=?", waiting.executionId()));
            assertEquals("READY", f.text("SELECT state FROM job_execution WHERE id=?", waiting.executionId()));
        }
    }

    @Test
    void unusableCredentialsKeepTheWaitAndMaintenanceReschedulesInsteadOfBlocking() {
        try (Fixture f = new Fixture()) {
            long definition = f.definition();
            Fixture.WaitRef waiting = f.waitingForAuth(definition, "wake-pending");
            // The wait must be established while credentials are usable: closing the gate first would
            // block the claim itself (BLOCKED/FIXTURE_CREDENTIAL_PENDING), never reaching WAITING_AUTH.
            f.credentialsReady.set(false);
            int version = f.number("SELECT version FROM job_execution WHERE id=?", waiting.executionId());
            String event = f.authEvent(waiting.businessKey(), waiting.businessDate());

            assertEquals(0, f.wakes.wake(event));
            assertEquals("WAITING_AUTH", f.text("SELECT state FROM job_execution WHERE id=?", waiting.executionId()));
            assertEquals(version, f.number("SELECT version FROM job_execution WHERE id=?", waiting.executionId()));
            assertEquals(
                    0L,
                    f.number(
                            "SELECT COUNT(*) FROM job_run_log WHERE execution_id=? AND event_code='AUTH_WAKE'",
                            waiting.executionId()));

            f.makeDue(waiting.executionId());
            f.kernel.maintain(100);
            assertEquals("WAITING_AUTH", f.text("SELECT state FROM job_execution WHERE id=?", waiting.executionId()));
            LocalDateTime rescheduled =
                    f.time("SELECT next_check_at FROM job_execution WHERE id=?", waiting.executionId());
            assertTrue(rescheduled.isAfter(f.dbNow()));
            assertEquals(version + 1, f.number("SELECT version FROM job_execution WHERE id=?", waiting.executionId()));

            f.credentialsReady.set(true);
            f.makeDue(waiting.executionId());
            f.kernel.maintain(100);
            assertEquals("READY", f.text("SELECT state FROM job_execution WHERE id=?", waiting.executionId()));
        }
    }

    @Test
    void anExpiredWaitTerminalizesAsSkippedAndACrossDayEventNeverRevivesIt() {
        try (Fixture f = new Fixture()) {
            long definition = f.definition();
            Fixture.WaitRef waiting = f.waitingForAuth(definition, "wake-expired");

            String staleEvent =
                    f.authEvent(waiting.businessKey(), waiting.businessDate().minusDays(1));
            assertEquals(0, f.wakes.wake(staleEvent));
            assertEquals("WAITING_AUTH", f.text("SELECT state FROM job_execution WHERE id=?", waiting.executionId()));

            f.jdbc.update("""
                    UPDATE job_execution
                    SET deadline_at=(CURRENT_TIMESTAMP AT TIME ZONE 'UTC')-INTERVAL '1 second',
                        next_check_at=(CURRENT_TIMESTAMP AT TIME ZONE 'UTC')-INTERVAL '1 second'
                    WHERE id=?
                    """, waiting.executionId());
            String sameDayEvent = f.authEvent(waiting.businessKey(), waiting.businessDate());
            assertEquals(0, f.wakes.wake(sameDayEvent));
            assertEquals("WAITING_AUTH", f.text("SELECT state FROM job_execution WHERE id=?", waiting.executionId()));

            f.kernel.maintain(100);
            assertEquals("SKIPPED", f.text("SELECT state FROM job_execution WHERE id=?", waiting.executionId()));
            assertEquals("EXPIRED", f.text("SELECT reason_code FROM job_execution WHERE id=?", waiting.executionId()));
        }
    }

    @Test
    void aFutureAvailabilityRestoresAsRetryWaitOrScheduledWithoutTouchingAvailableAt() {
        try (Fixture f = new Fixture()) {
            // Each execution needs its own definition: the fixture default is SERIAL, so a second
            // live execution on the same definition queues behind the first and claim() stays empty.
            Fixture.WaitRef retry = f.waitingForAuth(f.definition(), "wake-retry");
            Fixture.WaitRef scheduled = f.waitingForAuth(f.definition(), "wake-scheduled");
            f.jdbc.update("""
                    UPDATE job_execution
                    SET available_at=(CURRENT_TIMESTAMP AT TIME ZONE 'UTC')+INTERVAL '1 hour',
                        wait_kind='RETRY'
                    WHERE id=?
                    """, retry.executionId());
            f.jdbc.update("""
                    UPDATE job_execution
                    SET available_at=(CURRENT_TIMESTAMP AT TIME ZONE 'UTC')+INTERVAL '1 hour',
                        wait_kind='NONE'
                    WHERE id=?
                    """, scheduled.executionId());
            LocalDateTime retryAvailable =
                    f.time("SELECT available_at FROM job_execution WHERE id=?", retry.executionId());
            LocalDateTime scheduledAvailable =
                    f.time("SELECT available_at FROM job_execution WHERE id=?", scheduled.executionId());

            String event = f.authEvent(retry.businessKey(), retry.businessDate());
            assertEquals(2, f.wakes.wake(event));
            assertEquals("RETRY_WAIT", f.text("SELECT state FROM job_execution WHERE id=?", retry.executionId()));
            assertEquals("SCHEDULED", f.text("SELECT state FROM job_execution WHERE id=?", scheduled.executionId()));
            assertEquals(
                    retryAvailable, f.time("SELECT available_at FROM job_execution WHERE id=?", retry.executionId()));
            assertEquals(
                    scheduledAvailable,
                    f.time("SELECT available_at FROM job_execution WHERE id=?", scheduled.executionId()));
            assertNull(f.time("SELECT ready_since FROM job_execution WHERE id=?", retry.executionId()));
            assertNull(f.time("SELECT ready_since FROM job_execution WHERE id=?", scheduled.executionId()));
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final String schema = SqlIdentifiers.requireSafe(
                "job_wake_" + UUID.randomUUID().toString().replace("-", ""));
        private final JdbcTemplate admin;
        private final JdbcTemplate jdbc;
        private final JobExecutionKernel kernel;
        private final JobAuthorizationWakeService wakes;
        private final JobDefinitionMapper definitions;
        private final JobOutboxMapper outboxes;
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
                config.setEnvironment(new Environment("job-wake-test", new SpringManagedTransactionFactory(), source));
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
                config.addMapper(JobAuditEventMapper.class);
                config.addMapper(JobCommandReceiptMapper.class);
                config.addMapper(SysConfigMapper.class);
                config.addMapper(JobTriggerMapper.class);
                config.addMapper(JobCalendarMapper.class);
                config.addMapper(JobCalendarDateMapper.class);
                config.addMapper(JobDependencySubscriptionMapper.class);
                var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
                definitions = session.getMapper(JobDefinitionMapper.class);
                outboxes = session.getMapper(JobOutboxMapper.class);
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
                var schedules = new JobScheduleService(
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
                wakes = new JobAuthorizationWakeService(jdbc, serde, kernel, List.of(new FixtureWakePolicy()));
            } catch (RuntimeException | AssertionError e) {
                close();
                throw e;
            }
        }

        long definition() {
            var d = new JobDefinition();
            d.setJobCode("wake-" + UUID.randomUUID());
            d.setName("wake-fixture");
            d.setOwnerNamespace("fixture");
            d.setHandlerType("FIXTURE");
            d.setStatus("ACTIVE");
            definitions.insert(d);
            return d.getId();
        }

        WaitRef waitingForAuth(long definition, String requestId) {
            var receipt = kernel.enqueue(
                    definition, new JobExecutionKernel.ManualRequest(requestId, 1, Map.of(), Map.of(), null));
            long execution = Long.parseLong(receipt.executionId());
            var lease = kernel.claim("wake-test-worker").orElseThrow();
            assertEquals(execution, lease.executionId());
            kernel.complete(
                    lease,
                    new JobResult(
                            JobResult.Outcome.AUTH_REQUIRED, "FIXTURE_AUTH_REQUIRED", null, null, Map.of(), Map.of()));
            assertEquals("WAITING_AUTH", text("SELECT state FROM job_execution WHERE id=?", execution));
            return new WaitRef(
                    execution,
                    text("SELECT business_key FROM job_execution WHERE id=?", execution),
                    LocalDate.parse(text("SELECT business_date FROM job_execution WHERE id=?", execution)));
        }

        String authEvent(String businessKey, LocalDate businessDate) {
            JobOutbox row = new JobOutbox();
            row.setEventId(UUID.randomUUID().toString());
            row.setAggregateType("FIXTURE_ACCOUNT");
            row.setAggregateId(1001L);
            row.setEventType("fixtureAuthorizationCompleted");
            row.setOccurredAt(dbNow());
            row.setPayloadJson(serde.writeValueAsString(
                    Map.of("businessKey", businessKey, "businessDate", businessDate.toString())));
            row.setState("PENDING");
            row.setNextAttemptAt(dbNow());
            row.setAttemptCount(0);
            row.setVersion(1);
            outboxes.insert(row);
            return row.getEventId();
        }

        void makeDue(long execution) {
            jdbc.update("""
                    UPDATE job_execution
                    SET next_check_at=(CURRENT_TIMESTAMP AT TIME ZONE 'UTC')-INTERVAL '1 second'
                    WHERE id=?
                    """, execution);
        }

        LocalDateTime dbNow() {
            return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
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

        record WaitRef(long executionId, String businessKey, LocalDate businessDate) {}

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

        private static final class FixtureWakePolicy implements JobAuthorizationWakePolicy {
            @Override
            public String namespace() {
                return "fixture";
            }

            @Override
            public Set<String> eventTypes() {
                return Set.of("fixtureAuthorizationCompleted");
            }

            @Override
            public Optional<Wake> resolve(String eventType, Map<String, Object> payload) {
                if (!"fixtureAuthorizationCompleted".equals(eventType)) return Optional.empty();
                Object key = payload.get("businessKey");
                Object date = payload.get("businessDate");
                if (key == null || date == null) return Optional.empty();
                return Optional.of(new Wake(key.toString(), LocalDate.parse(date.toString())));
            }
        }
    }
}
