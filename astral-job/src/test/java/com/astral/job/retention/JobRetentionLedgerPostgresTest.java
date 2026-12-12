package com.astral.job.retention;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.astral.auth.security.PermissionChecker;
import com.astral.common.exception.BusinessException;
import com.astral.common.util.SqlIdentifiers;
import com.astral.dao.entity.JobAuditEvent;
import com.astral.dao.entity.JobCommandReceipt;
import com.astral.dao.entity.JobDedup;
import com.astral.dao.entity.JobDefinition;
import com.astral.dao.entity.JobExecution;
import com.astral.dao.entity.JobOutbox;
import com.astral.dao.entity.JobRunLog;
import com.astral.dao.mapper.JobAuditEventMapper;
import com.astral.dao.mapper.JobCommandReceiptMapper;
import com.astral.dao.mapper.JobDedupMapper;
import com.astral.dao.mapper.JobDefinitionMapper;
import com.astral.dao.mapper.JobExecutionMapper;
import com.astral.dao.mapper.JobOutboxMapper;
import com.astral.dao.mapper.JobRunLogMapper;
import com.astral.job.audit.JobAuditService;
import com.astral.job.config.JobPolicyRules;
import com.astral.job.config.JobSettingsService;
import com.astral.job.execution.JobExecutionKernel;
import com.astral.job.schedule.JobScheduleService;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.reflection.MetaObject;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

class JobRetentionLedgerPostgresTest {
    @Test
    void expiredLogsAreDeletedWithoutDeletingTheirPermanentlyRetainedExecution() {
        try (Fixture f = new Fixture()) {
            long execution = f.execution("FAILED", 0);
            long log = f.log(execution);
            var preview = f.ledgers.page("LOGS", null, 10, true, () -> {});
            assertEquals(1, preview.deleted());
            assertEquals(1, f.count("job_run_log"));
            var deleted = f.ledgers.page("LOGS", null, 10, false, () -> {});
            assertEquals(1, deleted.deleted());
            assertEquals(0, f.count("job_run_log"));
            assertEquals(1, f.count("job_execution"));
        }
    }

    @Test
    void unknownExecutionProtectsItsExpiredLogsAndManualGeneration() {
        try (Fixture f = new Fixture()) {
            long execution = f.execution("UNKNOWN", 1);
            f.log(execution);
            f.dedup(execution, true);
            assertEquals(1, f.ledgers.page("LOGS", null, 10, false, () -> {}).protectedCount());
            assertEquals(
                    1, f.ledgers.page("MANUAL_DEDUP", null, 10, false, () -> {}).protectedCount());
            assertEquals(1, f.count("job_dedup"));
        }
    }

    @Test
    void manualDedupActuallyDeletesExpiredTerminalGenerationAndKeepsPermanentReceipt() {
        try (Fixture f = new Fixture()) {
            long execution = f.execution("FAILED", 1);
            f.dedup(execution, true);
            f.dedup(execution, false);
            var result = f.ledgers.page("MANUAL_DEDUP", null, 10, false, () -> {});
            assertEquals(1, result.deleted());
            assertEquals(1, f.count("job_dedup"));
            assertNull(f.jdbc.queryForObject("SELECT window_expires_at FROM job_dedup", LocalDateTime.class));
        }
    }

    @Test
    void pendingCommandReceiptAndPermanentCompletedReceiptAreRetained() {
        try (Fixture f = new Fixture()) {
            f.receipt("PENDING", true);
            f.receipt("COMPLETED", false);
            f.receipt("COMPLETED", true);
            assertEquals(
                    1,
                    f.ledgers
                            .page("COMMAND_RECEIPTS", null, 10, false, () -> {})
                            .deleted());
            assertEquals(2, f.count("job_command_receipt"));
        }
    }

    @Test
    void eventCleanupWaitsForDeliveryAndOpenAlertThenLeavesNoReplaySource() {
        try (Fixture f = new Fixture()) {
            long execution = f.execution("FAILED", 1);
            JobOutbox event = f.event(execution);
            f.jdbc.update(
                    "INSERT INTO job_alert_bucket(id,aggregate_key,namespace,event_type,first_event_id,last_event_id,opened_at,emit_at,suppressed_count,state,create_time,update_time) VALUES(999001,'bucket','system','EXECUTION_FAILED',?,?,?, ?,0,'OPEN',?,?)",
                    event.getEventId(),
                    event.getEventId(),
                    f.old(),
                    f.old(),
                    f.old(),
                    f.old());
            assertEquals(1, f.ledgers.page("OUTBOX", null, 10, false, () -> {}).protectedCount());
            f.jdbc.update("UPDATE job_alert_bucket SET state='CLOSED'");
            assertEquals(1, f.ledgers.page("OUTBOX", null, 10, false, () -> {}).deleted());
            assertEquals(0, f.count("job_outbox"));
        }
    }

    @Test
    void unknownAuditEvidenceSurvivesItsOwnFiniteExpiry() {
        try (Fixture f = new Fixture()) {
            long execution = f.execution("UNKNOWN", 1);
            JobAuditEvent row = new JobAuditEvent();
            row.setEventId(UUID.randomUUID().toString());
            row.setActorType("SYSTEM");
            row.setActorId("0");
            row.setNamespace("system");
            row.setTargetType("EXECUTION");
            row.setTargetRef(Long.toString(execution));
            row.setAction("RESOLVE");
            row.setChangeSummaryJson("{}");
            row.setEvidenceRefs("[\"execution:" + execution + "\"]");
            row.setExpiresAt(f.old());
            f.session.getMapper(JobAuditEventMapper.class).insert(row);
            assertEquals(1, f.ledgers.page("AUDIT", null, 10, false, () -> {}).protectedCount());
            assertEquals(1, f.count("job_audit_event"));
        }
    }

    @Test
    void failedLedgerCandidateDoesNotAdvanceItsCursorOrDeleteLaterRows() {
        try (Fixture f = new Fixture()) {
            long execution = f.execution("FAILED", 1);
            f.dedup(execution, true);
            f.dedup(execution, true);
            f.jdbc.execute(
                    "CREATE FUNCTION reject_retention_delete() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RAISE EXCEPTION ''retention fixture reject''; END'; CREATE TRIGGER reject_retention_delete BEFORE DELETE ON job_dedup FOR EACH ROW EXECUTE FUNCTION reject_retention_delete()");
            var result = f.ledgers.page("MANUAL_DEDUP", null, 10, false, () -> {});
            assertEquals(1, result.failed());
            assertNull(result.nextCursor());
            assertEquals(2, f.count("job_dedup"));
        }
    }

    @Test
    void coldDefinitionContentionReturnsWithinBudgetAndRetriesTheSameGeneration() throws Exception {
        try (Fixture f = new Fixture();
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            long execution = f.execution("FAILED", 1);
            f.dedup(execution, true);
            CountDownLatch held = new CountDownLatch(1), release = new CountDownLatch(1);
            var writer = pool.submit(() -> f.tx.executeWithoutResult(tx -> {
                f.jdbc.queryForList("SELECT id FROM job_definition WHERE id=? FOR UPDATE", f.definition);
                held.countDown();
                await(release);
            }));
            assertTrue(held.await(5, TimeUnit.SECONDS));
            var busy = f.ledgers.page("MANUAL_DEDUP", null, 10, false, () -> {});
            assertEquals(1, busy.failed());
            assertNull(busy.nextCursor());
            release.countDown();
            writer.get(5, TimeUnit.SECONDS);
            assertEquals(
                    1, f.ledgers.page("MANUAL_DEDUP", null, 10, false, () -> {}).deleted());
        }
    }

    @Test
    void historicalPreviewCannotMutateAndApplyOnlyQueuesASeparateBoundPlan() {
        try (Fixture f = new Fixture()) {
            long execution = f.execution("FAILED", 90);
            Map<String, Object> policy = f.historyPolicy();
            String old = f.jdbc.queryForObject(
                    "SELECT retention_snapshot_json FROM job_execution WHERE id=?", String.class, execution);
            var preview = f.history.preview(List.of(Long.toString(execution)), policy);
            assertEquals(
                    old,
                    f.jdbc.queryForObject(
                            "SELECT retention_snapshot_json FROM job_execution WHERE id=?", String.class, execution));
            var command = new JobRetentionHistoryService.Apply(
                    "history-one", preview.contentHash(), preview.executionIds(), preview.retention(), "reviewed");
            var plan = f.history.apply(command, 42);
            assertFalse(plan.duplicateRequest());
            assertEquals(
                    old,
                    f.jdbc.queryForObject(
                            "SELECT retention_snapshot_json FROM job_execution WHERE id=?", String.class, execution));
            assertEquals(
                    plan.executionId(),
                    f.history
                            .apply(
                                    new JobRetentionHistoryService.Apply(
                                            "history-one",
                                            preview.contentHash(),
                                            preview.executionIds(),
                                            preview.retention(),
                                            "different explanation"),
                                    42)
                            .executionId());
            assertThrows(BusinessException.class, () -> f.history.executePlan(execution, "history-one", () -> {}));
            assertEquals(
                    1,
                    f.history
                            .executePlan(Long.parseLong(plan.executionId()), "history-one", () -> {})
                            .applied());
            assertTrue(f.jdbc.queryForObject(
                            "SELECT retention_snapshot_json FROM job_execution WHERE id=?", String.class, execution)
                    .contains("executionDays"));
        }
    }

    @Test
    void historyPreviewVersionDriftRejectsThePlanWithoutWritingAReceipt() {
        try (Fixture f = new Fixture()) {
            long execution = f.execution("FAILED", 90);
            var preview = f.history.preview(List.of(Long.toString(execution)), f.historyPolicy());
            f.jdbc.update("UPDATE job_execution SET version=version+? WHERE id=?", 1, execution);
            assertEquals(
                    "JOB_PREVIEW_STALE",
                    assertThrows(
                                    BusinessException.class,
                                    () -> f.history.apply(
                                            new JobRetentionHistoryService.Apply(
                                                    "stale",
                                                    preview.contentHash(),
                                                    preview.executionIds(),
                                                    preview.retention(),
                                                    "reviewed"),
                                            42))
                            .getErrorCode());
            assertEquals(0, f.count("job_command_receipt"));
        }
    }

    @Test
    void runtimeFenceIsCheckedBetweenEveryIndependentLedgerCandidate() {
        try (Fixture f = new Fixture()) {
            long execution = f.execution("FAILED", 1);
            f.dedup(execution, true);
            f.dedup(execution, true);
            AtomicLong calls = new AtomicLong();
            assertThrows(
                    BusinessException.class,
                    () -> f.ledgers.page("MANUAL_DEDUP", null, 10, false, () -> {
                        if (calls.incrementAndGet() == 3) throw new BusinessException("JOB_LEASE_LOST");
                    }));
            assertEquals(1, f.count("job_dedup"));
        }
    }

    @Test
    void migrationSeedsDaily0330UtcAboveLeasedIdHighWatermarks() throws Exception {
        try (Fixture f = new Fixture()) {
            f.jdbc.execute(
                    "CREATE TABLE sys_dict_type(id BIGINT PRIMARY KEY,dict_code VARCHAR(64),dict_name VARCHAR(128),status INT);CREATE TABLE sys_dict_data(id BIGINT PRIMARY KEY,dict_type_id BIGINT,dict_value VARCHAR(64),dict_label VARCHAR(128),dict_sort INT,status INT);CREATE TABLE sequence_segment(id BIGSERIAL,biz_key VARCHAR(128) UNIQUE,min_value BIGINT,max_value BIGINT,current_max_value BIGINT,step INT,version INT,update_time TIMESTAMP)");
            f.jdbc.update(
                    "INSERT INTO sequence_segment(biz_key,min_value,max_value,current_max_value,step,version) VALUES('sys_dict_type_id',1,9000000,9000000,1000,0),('sys_dict_data_id',1,9000000,9000000,1000,0),('job_definition_id',1,9000000,9000000,1000,0),('job_trigger_id',1,9000000,9000000,1000,0)");
            f.jdbc.execute(Files.readString(f.migrations.resolve("V20261120005__system_retention_job.sql")));
            assertEquals(
                    "UTC",
                    f.jdbc.queryForObject(
                            "SELECT timezone FROM job_trigger WHERE definition_id=?",
                            String.class,
                            f.systemDefinition));
            assertEquals(
                    "0 30 3 * * *",
                    f.jdbc.queryForObject(
                            "SELECT expression FROM job_trigger WHERE definition_id=?",
                            String.class,
                            f.systemDefinition));
            assertTrue(f.jdbc.queryForObject(
                            "SELECT id FROM sys_dict_data WHERE dict_value='SYSTEM_RETENTION'", Long.class)
                    > 9000000);
            assertTrue(f.jdbc.queryForObject(
                            "SELECT max_value FROM sequence_segment WHERE biz_key='sys_dict_data_id'", Long.class)
                    > 9000001);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Retention latch timed out");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final String schema =
                "retention_ledgers_" + UUID.randomUUID().toString().replace("-", "");
        final JdbcTemplate admin, jdbc;
        final TransactionTemplate tx;
        final SqlSessionTemplate session;
        final JobRetentionLedgerService ledgers;
        final JobRetentionHistoryService history;
        final JsonMapper json = JsonMapper.builder().build();
        final ValidatorFactory validation = Validation.buildDefaultValidatorFactory();
        final long definition, systemDefinition;
        final Path migrations;

        Fixture() {
            String port = Objects.requireNonNull(System.getProperty("audit.postgres.port"), "Use isolated PG fixture");
            String url = "jdbc:postgresql://127.0.0.1:" + port + "/postgres";
            admin = new JdbcTemplate(new DriverManagerDataSource(url, "astral_audit", ""));
            admin.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
            try {
                var source = new DriverManagerDataSource(url + "?currentSchema=" + schema, "astral_audit", "");
                jdbc = new JdbcTemplate(source);
                var manager = new DataSourceTransactionManager(source);
                tx = new TransactionTemplate(manager);
                migrations = Path.of(
                        System.getProperty("basedir"),
                        "..",
                        "astral-server",
                        "src",
                        "main",
                        "resources",
                        "db",
                        "migration");
                jdbc.execute(Files.readString(migrations.resolve("V20261119001__job_checkin_tables.sql")));
                jdbc.execute(Files.readString(migrations.resolve("V20261119002__job_checkin_constraints.sql")));
                var config = new MybatisConfiguration();
                config.setEnvironment(
                        new Environment("retention-ledgers", new SpringManagedTransactionFactory(), source));
                config.setMapUnderscoreToCamelCase(true);
                AtomicLong ids = new AtomicLong(1000000);
                GlobalConfigUtils.setGlobalConfig(
                        config,
                        new GlobalConfig()
                                .setDbConfig(new GlobalConfig.DbConfig())
                                .setMetaObjectHandler(new MetaObjectHandler() {
                                    @Override
                                    public void insertFill(MetaObject row) {
                                        if (row.getValue("id") == null) row.setValue("id", ids.incrementAndGet());
                                        if (row.hasSetter("createTime")) row.setValue("createTime", now());
                                        if (row.hasSetter("updateTime")) row.setValue("updateTime", now());
                                    }

                                    @Override
                                    public void updateFill(MetaObject row) {}
                                }));
                config.addMapper(JobDefinitionMapper.class);
                config.addMapper(JobExecutionMapper.class);
                config.addMapper(JobRunLogMapper.class);
                config.addMapper(JobDedupMapper.class);
                config.addMapper(JobCommandReceiptMapper.class);
                config.addMapper(JobAuditEventMapper.class);
                config.addMapper(JobOutboxMapper.class);
                session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
                definition = definition("fixture", "FIXTURE");
                systemDefinition = definition(JobRetentionHistoryService.JOB_CODE, "SYSTEM_RETENTION");
                JobExecutionKernel kernel = mock(JobExecutionKernel.class);
                var beans = new StaticListableBeanFactory();
                beans.addBean("kernel", kernel);
                JobScheduleService schedules = mock(JobScheduleService.class);
                var locks = new JobRetentionLocks(
                        jdbc, schedules, beans.getBeanProvider(JobExecutionKernel.class), List.of(), List.of());
                var settings = mock(JobSettingsService.class);
                when(settings.current()).thenReturn(new JobSettingsService.Settings(1, JobPolicyRules.defaults()));
                var audit = new JobAuditService(
                        session.getMapper(JobAuditEventMapper.class), jdbc, json, validation.getValidator());
                var retention = new JobRetentionService(
                        jdbc,
                        manager,
                        beans.getBeanProvider(JobExecutionKernel.class),
                        List.of(),
                        List.of(),
                        audit,
                        settings,
                        json);
                ledgers = new JobRetentionLedgerService(jdbc, locks, List.of(), audit, settings, json, manager);
                history = new JobRetentionHistoryService(
                        jdbc,
                        locks,
                        retention,
                        beans.getBeanProvider(JobExecutionKernel.class),
                        List.of(),
                        session.getMapper(JobCommandReceiptMapper.class),
                        audit,
                        settings,
                        mock(PermissionChecker.class),
                        json,
                        manager);
                when(kernel.enqueue(anyLong(), any())).thenAnswer(call -> {
                    long id = execution("READY", 90, call.getArgument(0));
                    var receipt = mock(JobExecutionKernel.Receipt.class);
                    when(receipt.executionId()).thenReturn(Long.toString(id));
                    return receipt;
                });
            } catch (Exception failure) {
                admin.execute(String.format("DROP SCHEMA IF EXISTS %s CASCADE", SqlIdentifiers.requireSafe(schema)));
                throw new IllegalStateException(failure);
            }
        }

        long definition(String code, String handler) {
            JobDefinition row = new JobDefinition();
            row.setJobCode(code);
            row.setName(code);
            row.setOwnerNamespace("system");
            row.setHandlerType(handler);
            row.setStatus("ACTIVE");
            session.getMapper(JobDefinitionMapper.class).insert(row);
            return row.getId();
        }

        long execution(String state, int days) {
            return execution(state, days, definition);
        }

        long execution(String state, int days, long definitionId) {
            JobExecution row = new JobExecution();
            row.setDefinitionId(definitionId);
            row.setDefinitionVersion(1);
            row.setExecutionKey(UUID.randomUUID().toString());
            row.setDedupKind("MANUAL");
            row.setSource("MANUAL");
            row.setState(state);
            row.setScheduledFor(old());
            row.setAvailableAt(old());
            row.setDeadlineAt(now().plusDays(1));
            row.setFinishedAt(old());
            row.setLogState("CLOSED");
            Map<String, Object> policy = new java.util.LinkedHashMap<>(
                    JobPolicyRules.object(JobPolicyRules.defaults().get("retention")));
            policy.put("executionDays", days);
            row.setRetentionSnapshotJson(json.writeValueAsString(policy));
            session.getMapper(JobExecutionMapper.class).insert(row);
            return row.getId();
        }

        long log(long execution) {
            JobRunLog row = new JobRunLog();
            row.setExecutionId(execution);
            row.setSequenceNo(1L);
            row.setOccurredAt(old());
            row.setPhase("EXECUTION");
            row.setLevel("INFO");
            row.setEventCode("EXPIRED");
            row.setExpiresAt(old());
            session.getMapper(JobRunLogMapper.class).insert(row);
            return row.getId();
        }

        void dedup(long execution, boolean finite) {
            JobDedup row = new JobDedup();
            row.setKind("MANUAL");
            row.setRequestIdentity("MANUAL:" + definition + ":" + UUID.randomUUID());
            row.setRequestHash("a".repeat(64));
            row.setDedupGeneration(UUID.randomUUID().toString());
            row.setExecutionId(execution);
            row.setExecutionRef(Long.toString(execution));
            row.setExecutionKey(UUID.randomUUID().toString());
            row.setWindowExpiresAt(finite ? old() : null);
            session.getMapper(JobDedupMapper.class).insert(row);
        }

        void receipt(String state, boolean finite) {
            JobCommandReceipt row = new JobCommandReceipt();
            row.setNamespace("system");
            row.setCommandKind("CANCEL");
            row.setTargetRef("99999999");
            row.setRequestId(UUID.randomUUID().toString());
            row.setRequestHash("a".repeat(64));
            row.setActorId(42L);
            row.setState(state);
            row.setResultJson("{}");
            row.setExpiresAt(finite ? old() : null);
            session.getMapper(JobCommandReceiptMapper.class).insert(row);
        }

        JobOutbox event(long execution) {
            JobOutbox event = new JobOutbox();
            event.setEventId(UUID.randomUUID().toString());
            event.setAggregateType("JOB_EXECUTION");
            event.setAggregateId(execution);
            event.setEventType("EXECUTION_FAILED");
            event.setOccurredAt(old());
            event.setPayloadJson(json.writeValueAsString(Map.of("definitionId", Long.toString(definition))));
            event.setState("SENT");
            event.setNextAttemptAt(now());
            event.setFinishedAt(old());
            event.setExpiresAt(old());
            session.getMapper(JobOutboxMapper.class).insert(event);
            return event;
        }

        Map<String, Object> historyPolicy() {
            Map<String, Object> policy = new java.util.LinkedHashMap<>(
                    JobPolicyRules.object(JobPolicyRules.defaults().get("retention")));
            policy.put("executionDays", 1);
            policy.put("logDays", 1);
            policy.put("artifactDays", 1);
            return policy;
        }

        int count(String table) {
            return jdbc.queryForObject(
                    String.format("SELECT COUNT(*) FROM %s", SqlIdentifiers.requireSafe(table)), Integer.class);
        }

        LocalDateTime now() {
            return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
        }

        LocalDateTime old() {
            return now().minusDays(400);
        }

        @Override
        public void close() {
            validation.close();
            admin.execute(String.format("DROP SCHEMA IF EXISTS %s CASCADE", SqlIdentifiers.requireSafe(schema)));
        }
    }
}
