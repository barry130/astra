package com.astral.job.operations;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.astral.common.exception.BusinessException;
import com.astral.common.util.SqlIdentifiers;
import com.astral.dao.entity.JobAuditEvent;
import com.astral.dao.entity.JobCircuit;
import com.astral.dao.entity.JobDefinition;
import com.astral.dao.entity.JobEventDelivery;
import com.astral.dao.entity.JobExecution;
import com.astral.dao.entity.JobNode;
import com.astral.dao.entity.JobOutbox;
import com.astral.dao.mapper.JobAuditEventMapper;
import com.astral.dao.mapper.JobCircuitMapper;
import com.astral.dao.mapper.JobCommandReceiptMapper;
import com.astral.dao.mapper.JobDefinitionMapper;
import com.astral.dao.mapper.JobEventDeliveryMapper;
import com.astral.dao.mapper.JobExecutionMapper;
import com.astral.dao.mapper.JobNodeMapper;
import com.astral.dao.mapper.JobOutboxMapper;
import com.astral.dao.mapper.SysConfigMapper;
import com.astral.job.api.JobContext;
import com.astral.job.api.JobNotificationBridge;
import com.astral.job.api.JobOwnerPolicy;
import com.astral.job.audit.JobAuditService;
import com.astral.job.config.JobSettingsService;
import com.astral.job.delivery.JobDeliveryService;
import com.astral.job.execution.JobAuthorizationWakeService;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.reflection.MetaObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@EnabledIfSystemProperty(named = "audit.postgres.port", matches = "[0-9]+")
class JobOperationsPostgresTest {
    @Test
    void overviewCountsUnknownAuthorizationWaitAndCalendarSkipSeparately() {
        try (Fixture f = new Fixture()) {
            long definition = f.definition("system");
            for (String state :
                    List.of("SUCCEEDED", "FAILED", "TIMED_OUT", "UNKNOWN", "WAITING_AUTH", "SKIPPED", "READY"))
                f.execution(definition, state);
            JobOperationsService.Overview result = f.operations.overview();
            assertEquals(7, result.total());
            assertEquals(1, result.failed());
            assertEquals(1, result.unknown());
            assertEquals(1, result.waitingAuth());
            assertEquals(1, result.skipped());
            assertEquals(1, result.timedOut());
        }
    }

    @Test
    void nodeHeartbeatExpiryIsObservedWithoutWritingAStopMarker() {
        try (Fixture f = new Fixture()) {
            JobNode node = new JobNode();
            node.setNodeId("fixture-node");
            node.setHostLabel("fixture-host");
            node.setProcessId("100");
            node.setState("ACTIVE");
            node.setBuildVersion("fixture");
            node.setStartedAt(f.now().minusHours(2));
            node.setHeartbeatAt(f.now().minusHours(1));
            f.nodes.insert(node);
            JobOperationsService.NodeView result = f.operations.nodes().getFirst();
            assertEquals("ACTIVE", result.state());
            assertEquals("OFFLINE", result.observedState());
            assertTrue(result.heartbeatExpired());
            assertTrue(result.heartbeatAt().endsWith("Z"));
            assertEquals("ACTIVE", f.nodes.selectById(node.getId()).getState());
        }
    }

    @Test
    void projectionsAreBoundedAndNeverReturnSnapshotsProviderReferencesOrRawAuditPayloads() {
        try (Fixture f = new Fixture()) {
            JobCircuit first = f.circuit(
                    Map.of("failureThreshold", 5, "cooldownSeconds", 300, "secret", "circuit-private-sentinel"));
            f.circuit(Map.of("failureThreshold", 7));
            var page = f.operations.circuits(query(1, 1));
            assertEquals(2, page.total());
            assertEquals(1, page.records().size());
            var beyond = f.operations.circuits(query(100, 1));
            assertEquals(2, beyond.total());
            assertTrue(beyond.records().isEmpty());
            JobEventDelivery delivery = f.delivery(
                    "SYSTEM",
                    1001L,
                    Map.of("recipient", "private-recipient-sentinel", "providerId", "private-provider-sentinel"));
            f.jdbc.update(
                    "UPDATE job_event_delivery SET quota_ref='private-quota-sentinel',result_json=? WHERE id=?",
                    f.json.writeValueAsString(Map.of("remoteReceipt", "private-receipt-sentinel")),
                    delivery.getId());
            f.jdbc.update(
                    "UPDATE job_circuit SET policy_snapshot_json=? WHERE id=?",
                    f.json.writeValueAsString(Map.of("failureThreshold", 5, "secret", "circuit-private-sentinel")),
                    first.getId());
            JobAuditEvent audit = new JobAuditEvent();
            audit.setEventId(UUID.randomUUID().toString());
            audit.setActorType("ADMIN");
            audit.setActorId("42");
            audit.setNamespace("system");
            audit.setTargetType("DELIVERY");
            audit.setTargetRef(delivery.getId().toString());
            audit.setAction("REPLAY");
            audit.setChangeSummaryJson(f.json.writeValueAsString(Map.of(
                    "changedFields",
                    Map.of("previousResult", "private-audit-sentinel"),
                    "reason",
                    "password=hidden-value")));
            f.audits.insert(audit);
            String encoded = f.json.writeValueAsString(List.of(
                    f.operations.circuits(query(1, 20)),
                    f.operations.eventDeliveries(query(1, 20)),
                    f.operations.auditEvents(query(1, 20))));
            for (String secret : List.of(
                    "circuit-private-sentinel",
                    "private-recipient-sentinel",
                    "private-provider-sentinel",
                    "private-quota-sentinel",
                    "private-receipt-sentinel",
                    "private-audit-sentinel",
                    "hidden-value")) assertFalse(encoded.contains(secret), secret);
            assertFalse(encoded.contains("targetSnapshotJson"));
            assertFalse(encoded.contains("quotaRef"));
            assertEquals(
                    delivery.getId().toString(),
                    f.operations
                            .eventDeliveries(query(1, 20))
                            .records()
                            .getFirst()
                            .id());
            assertThrows(IllegalArgumentException.class, () -> query(1, 101));
        }
    }

    @Test
    void resetUsesAStableReceiptBeforeLiveVersionChecksAndPreservesPolicy() {
        try (Fixture f = new Fixture()) {
            JobCircuit row = f.circuit(Map.of("failureThreshold", 9, "cooldownSeconds", 600));
            String policy = row.getPolicySnapshotJson();
            var command =
                    new JobOperationsService.Reset("same-intent", 1, "First operator reason password=secret-value");
            Map<String, Object> first = f.operations.resetCircuit(row.getId(), command, 42);
            Map<String, Object> repeated = f.operations.resetCircuit(
                    row.getId(), new JobOperationsService.Reset("same-intent", 1, "Explanation amended"), 42);
            assertEquals(first, repeated);
            assertEquals("CLOSED", first.get("state"));
            assertEquals(
                    2, f.jdbc.queryForObject("SELECT version FROM job_circuit WHERE id=?", Integer.class, row.getId()));
            assertEquals(
                    0,
                    f.jdbc.queryForObject(
                            "SELECT consecutive_failures FROM job_circuit WHERE id=?", Integer.class, row.getId()));
            assertEquals(
                    policy,
                    f.jdbc.queryForObject(
                            "SELECT policy_snapshot_json FROM job_circuit WHERE id=?", String.class, row.getId()));
            assertEquals(1, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_command_receipt", Integer.class));
            assertEquals(1, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_audit_event", Integer.class));
            String summary = f.jdbc.queryForObject("SELECT change_summary_json FROM job_audit_event", String.class);
            assertTrue(summary.contains("First operator reason"));
            assertFalse(summary.contains("secret-value"));
        }
    }

    @Test
    void resetConflictsByActorOrVersionAndReceiptTombstonesNeverReexecute() {
        try (Fixture f = new Fixture()) {
            JobCircuit row = f.circuit(Map.of());
            var command = new JobOperationsService.Reset("identity", 1, "reset");
            f.operations.resetCircuit(row.getId(), command, 42);
            assertEquals(
                    "JOB_REQUEST_ID_CONFLICT",
                    assertThrows(BusinessException.class, () -> f.operations.resetCircuit(row.getId(), command, 43))
                            .getErrorCode());
            assertEquals(
                    "JOB_REQUEST_ID_CONFLICT",
                    assertThrows(
                                    BusinessException.class,
                                    () -> f.operations.resetCircuit(
                                            row.getId(), new JobOperationsService.Reset("identity", 2, "reset"), 42))
                            .getErrorCode());
            f.jdbc.update("UPDATE job_command_receipt SET state='TOMBSTONE',expires_at=NULL");
            assertTrue(f.jdbc.queryForObject("SELECT result_json FROM job_command_receipt", String.class)
                    .contains("CLOSED"));
            assertEquals(
                    "JOB_REQUEST_ID_EXPIRED",
                    assertThrows(BusinessException.class, () -> f.operations.resetCircuit(row.getId(), command, 42))
                            .getErrorCode());
            f.jdbc.update("UPDATE job_command_receipt SET result_json='{}',expires_at=NULL");
            assertEquals(
                    "JOB_REQUEST_ID_EXPIRED",
                    assertThrows(BusinessException.class, () -> f.operations.resetCircuit(row.getId(), command, 42))
                            .getErrorCode());
            assertEquals(
                    2, f.jdbc.queryForObject("SELECT version FROM job_circuit WHERE id=?", Integer.class, row.getId()));
            assertEquals(1, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_audit_event", Integer.class));
        }
    }

    @Test
    void auditFailureRollsBackCircuitMutationAndItsReceipt() {
        try (Fixture f = new Fixture()) {
            JobCircuit row = f.circuit(Map.of());
            f.jdbc.execute("""
                    CREATE FUNCTION fixture_fail_audit() RETURNS trigger LANGUAGE plpgsql AS $failure$
                    BEGIN RAISE EXCEPTION 'fixture_audit_failure'; END; $failure$;
                    CREATE TRIGGER fixture_fail_audit BEFORE INSERT ON job_audit_event FOR EACH ROW EXECUTE FUNCTION fixture_fail_audit();
                    """);
            assertThrows(
                    RuntimeException.class,
                    () -> f.operations.resetCircuit(
                            row.getId(), new JobOperationsService.Reset("will-rollback", 1, "verify rollback"), 42));
            assertEquals(
                    "OPEN",
                    f.jdbc.queryForObject("SELECT state FROM job_circuit WHERE id=?", String.class, row.getId()));
            assertEquals(
                    1, f.jdbc.queryForObject("SELECT version FROM job_circuit WHERE id=?", Integer.class, row.getId()));
            assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_command_receipt", Integer.class));
            assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_audit_event", Integer.class));
        }
    }

    @Test
    void concurrentResetCallsOnTwoConnectionsCommitOneChangeAndOneAudit() throws Exception {
        try (Fixture f = new Fixture();
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            JobCircuit row = f.circuit(Map.of());
            var command = new JobOperationsService.Reset("parallel-intent", 1, "concurrent reset");
            CountDownLatch ready = new CountDownLatch(2), start = new CountDownLatch(1);
            var first = workers.submit(() -> {
                ready.countDown();
                assertTrue(start.await(5, TimeUnit.SECONDS));
                return f.operations.resetCircuit(row.getId(), command, 42);
            });
            var second = workers.submit(() -> {
                ready.countDown();
                assertTrue(start.await(5, TimeUnit.SECONDS));
                return f.operations.resetCircuit(row.getId(), command, 42);
            });
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            assertEquals(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
            assertEquals(
                    2, f.jdbc.queryForObject("SELECT version FROM job_circuit WHERE id=?", Integer.class, row.getId()));
            assertEquals(1, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_command_receipt", Integer.class));
            assertEquals(1, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_audit_event", Integer.class));
        }
    }

    @Test
    void explicitNamespaceMetadataRequiresOwnerPermissionAndNeverLeaksPolicySnapshots() {
        try (Fixture f = new Fixture()) {
            JobCircuit circuit = f.circuit(Map.of("ownerNamespace", "fixture", "secret", "private-policy"));
            f.allowed.set(false);
            assertEquals(
                    "JOB_OWNER_ACTION_FORBIDDEN",
                    assertThrows(BusinessException.class, () -> f.operations.circuits(query(1, 20)))
                            .getErrorCode());
            assertEquals(
                    "JOB_OWNER_ACTION_FORBIDDEN",
                    assertThrows(BusinessException.class, () -> f.operations.circuits(query(100, 20)))
                            .getErrorCode());
            assertEquals(
                    "JOB_OWNER_ACTION_FORBIDDEN",
                    assertThrows(
                                    BusinessException.class,
                                    () -> f.operations.resetCircuit(
                                            circuit.getId(),
                                            new JobOperationsService.Reset("denied", 1, "no permission"),
                                            42))
                            .getErrorCode());
            assertEquals(
                    "OPEN",
                    f.jdbc.queryForObject("SELECT state FROM job_circuit WHERE id=?", String.class, circuit.getId()));
            assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_command_receipt", Integer.class));
        }
    }

    @Test
    void deliveryReplayDelegatesToThePersistentServiceAndCreatesOneGenerationAndAudit() {
        try (Fixture f = new Fixture()) {
            JobEventDelivery row = f.delivery("SYSTEM", 1001L, Map.of("private", "never-public"));
            f.jdbc.update("UPDATE job_event_delivery SET state='FAILED_FINAL',attempt_count=5 WHERE id=?", row.getId());
            Map<String, Object> first =
                    f.operations.replayDelivery(row.getId(), "replay-once", 1, "reviewed remote result", 42);
            assertEquals(first, f.operations.replayDelivery(row.getId(), "replay-once", 1, "reason amended", 42));
            assertEquals(
                    1,
                    f.jdbc.queryForObject(
                            "SELECT replay_generation FROM job_event_delivery WHERE id=?", Integer.class, row.getId()));
            assertEquals(1, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_command_receipt", Integer.class));
            assertEquals(1, f.jdbc.queryForObject("SELECT COUNT(*) FROM job_audit_event", Integer.class));
        }
    }

    private static JobOperationsService.Query query(int page, int size) {
        return new JobOperationsService.Query(page, size, null, null, null, null, null, null);
    }

    private static final class Fixture implements AutoCloseable {
        private final String schema = SqlIdentifiers.requireSafe(
                "job_ops_" + UUID.randomUUID().toString().replace("-", ""));
        private final JdbcTemplate admin;
        private final JdbcTemplate jdbc;
        private final JsonMapper json = JsonMapper.builder().build();
        private final AtomicBoolean allowed = new AtomicBoolean(true);
        private final ValidatorFactory validation = Validation.buildDefaultValidatorFactory();
        private final JobCircuitMapper circuits;
        private final JobDefinitionMapper definitions;
        private final JobExecutionMapper executions;
        private final JobNodeMapper nodes;
        private final JobEventDeliveryMapper deliveries;
        private final JobOutboxMapper outboxes;
        private final JobAuditEventMapper audits;
        private final JobOperationsService operations;

        private Fixture() {
            String url = "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/postgres";
            admin = new JdbcTemplate(new DriverManagerDataSource(url, "astral_audit", ""));
            admin.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
            try {
                var source = new DriverManagerDataSource(url + "?currentSchema=" + schema, "astral_audit", "");
                jdbc = new JdbcTemplate(source);
                var manager = new DataSourceTransactionManager(source);
                new TransactionTemplate(manager).executeWithoutResult(tx -> {
                    for (String script : List.of(
                            "V20261119001__job_checkin_tables.sql", "V20261119002__job_checkin_constraints.sql")) {
                        try {
                            jdbc.execute(Files.readString(Path.of(
                                    System.getProperty("basedir"),
                                    "..",
                                    "astral-server",
                                    "src",
                                    "main",
                                    "resources",
                                    "db",
                                    "migration",
                                    script)));
                        } catch (IOException missing) {
                            throw new IllegalStateException("Required migration fixture cannot be read", missing);
                        }
                    }
                    jdbc.execute(
                            "CREATE TABLE sys_config(id BIGINT PRIMARY KEY,config_key VARCHAR(128),config_value TEXT)");
                });
                jdbc.execute(
                        "CREATE TABLE sys_dict_type(id BIGINT PRIMARY KEY,dict_code VARCHAR(64));CREATE TABLE sys_dict_data(id BIGINT PRIMARY KEY,dict_type_id BIGINT,dict_value VARCHAR(64),dict_label VARCHAR(128),dict_sort INT,status INT);CREATE TABLE sequence_segment(id BIGSERIAL,biz_key VARCHAR(128) UNIQUE,min_value BIGINT,max_value BIGINT,current_max_value BIGINT,step INT,version INT,update_time TIMESTAMP)");
                try {
                    jdbc.execute(Files.readString(Path.of(
                            System.getProperty("basedir"),
                            "..",
                            "astral-server",
                            "src",
                            "main",
                            "resources",
                            "db",
                            "migration",
                            "V20261120004__job_circuit_ownership.sql")));
                } catch (IOException missing) {
                    throw new IllegalStateException("Circuit migration missing", missing);
                }
                var configuration = new MybatisConfiguration();
                configuration.setEnvironment(
                        new Environment("job-operations", new SpringManagedTransactionFactory(), source));
                configuration.setMapUnderscoreToCamelCase(true);
                var ids = new AtomicLong(1_000_000);
                GlobalConfigUtils.setGlobalConfig(
                        configuration,
                        new GlobalConfig()
                                .setDbConfig(new GlobalConfig.DbConfig())
                                .setMetaObjectHandler(new MetaObjectHandler() {
                                    @Override
                                    public void insertFill(MetaObject row) {
                                        LocalDateTime now = now();
                                        if (row.getValue("id") == null) row.setValue("id", ids.incrementAndGet());
                                        if (row.hasSetter("createTime")) row.setValue("createTime", now);
                                        if (row.hasSetter("updateTime")) row.setValue("updateTime", now);
                                    }

                                    @Override
                                    public void updateFill(MetaObject row) {
                                        /* Explicit operations SQL assigns database UTC time. */
                                    }
                                }));
                configuration.addMapper(JobCircuitMapper.class);
                configuration.addMapper(JobCommandReceiptMapper.class);
                configuration.addMapper(JobAuditEventMapper.class);
                configuration.addMapper(JobDefinitionMapper.class);
                configuration.addMapper(JobExecutionMapper.class);
                configuration.addMapper(JobNodeMapper.class);
                configuration.addMapper(JobOutboxMapper.class);
                configuration.addMapper(JobEventDeliveryMapper.class);
                configuration.addMapper(SysConfigMapper.class);
                var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(configuration));
                circuits = session.getMapper(JobCircuitMapper.class);
                definitions = session.getMapper(JobDefinitionMapper.class);
                executions = session.getMapper(JobExecutionMapper.class);
                nodes = session.getMapper(JobNodeMapper.class);
                outboxes = session.getMapper(JobOutboxMapper.class);
                deliveries = session.getMapper(JobEventDeliveryMapper.class);
                audits = session.getMapper(JobAuditEventMapper.class);
                var receipts = session.getMapper(JobCommandReceiptMapper.class);
                var audit = new JobAuditService(audits, jdbc, json, validation.getValidator());
                var settings =
                        new JobSettingsService(jdbc, session.getMapper(SysConfigMapper.class), json, audit, manager);
                JobNotificationBridge bridge = new JobNotificationBridge() {
                    @Override
                    public List<Target> plan(String event, Map<String, String> payload) {
                        return List.of();
                    }

                    @Override
                    public boolean eligible(Target target) {
                        throw new AssertionError("Replay must not send inline");
                    }

                    @Override
                    public Quota reserveQuota(Target target, String key, String reference) {
                        throw new AssertionError("Replay must not reserve inline");
                    }

                    @Override
                    public void settleQuota(Target target, String key, String reference, boolean consumed) {
                        throw new AssertionError("Replay must not settle inline");
                    }

                    @Override
                    public SendResult sendOnce(Target target, String key) {
                        throw new AssertionError("Replay must not send inline");
                    }
                };
                var delivery = new JobDeliveryService(
                        jdbc,
                        manager,
                        outboxes,
                        deliveries,
                        receipts,
                        bridge,
                        json,
                        null,
                        audit,
                        settings,
                        new JobAuthorizationWakeService(jdbc, json, null, List.of()));
                JobOwnerPolicy owner = new JobOwnerPolicy() {
                    @Override
                    public String namespace() {
                        return "fixture";
                    }

                    @Override
                    public boolean isAvailable() {
                        return true;
                    }

                    @Override
                    public void authorize(String action, long id) {
                        if (!allowed.get()) throw new BusinessException("JOB_OWNER_ACTION_FORBIDDEN");
                    }

                    @Override
                    public void validateParameters(Map<String, Object> parameters) {}

                    @Override
                    public void checkBeforeExternalAction(JobContext context) {}
                };
                operations = new JobOperationsService(
                        jdbc, manager, receipts, audit, settings, delivery, json, List.of(owner));
            } catch (RuntimeException | AssertionError error) {
                close();
                throw error;
            }
        }

        LocalDateTime now() {
            return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
        }

        long definition(String namespace) {
            JobDefinition row = new JobDefinition();
            row.setJobCode("fixture-" + UUID.randomUUID());
            row.setName("Fixture");
            row.setOwnerNamespace(namespace);
            row.setHandlerType("FIXTURE");
            row.setStatus("ACTIVE");
            definitions.insert(row);
            return row.getId();
        }

        long execution(long definition, String state) {
            LocalDateTime now = now();
            JobExecution row = new JobExecution();
            row.setDefinitionId(definition);
            row.setDefinitionVersion(1);
            row.setExecutionKey(UUID.randomUUID().toString());
            row.setDedupKind("MANUAL");
            row.setSource("MANUAL");
            row.setState(state);
            row.setScheduledFor(now);
            row.setAvailableAt(now);
            row.setDeadlineAt(now.plusHours(1));
            executions.insert(row);
            return row.getId();
        }

        JobCircuit circuit(Map<String, Object> policy) {
            JobCircuit row = new JobCircuit();
            row.setCircuitKey("fixture:" + UUID.randomUUID());
            String namespace = policy.getOrDefault("ownerNamespace", "system").toString();
            row.setOwnerNamespace(namespace);
            row.setScopeKind("system".equals(namespace) ? "HOST" : "DEFINITION");
            if ("system".equals(namespace)) row.setScopeRef("fixture:" + UUID.randomUUID());
            else {
                long definition = definition(namespace);
                row.setDefinitionId(definition);
                row.setScopeRef(Long.toString(definition));
            }
            row.setCycleEpoch(1L);
            row.setState("OPEN");
            row.setConsecutiveFailures(7);
            row.setSuccessCount(0);
            row.setPolicySnapshotJson(json.writeValueAsString(policy));
            row.setPolicyVersion(1);
            row.setVersion(1);
            circuits.insert(row);
            return row;
        }

        JobEventDelivery delivery(String aggregateType, long aggregateId, Map<String, Object> snapshot) {
            LocalDateTime now = now();
            JobOutbox event = new JobOutbox();
            event.setEventId(UUID.randomUUID().toString());
            event.setAggregateType(aggregateType);
            event.setAggregateId(aggregateId);
            event.setEventType("jobExecutionFailed");
            event.setPayloadJson("{}");
            event.setState("PENDING");
            event.setOccurredAt(now);
            event.setNextAttemptAt(now);
            outboxes.insert(event);
            JobEventDelivery row = new JobEventDelivery();
            row.setEventId(event.getEventId());
            row.setKind("NOTIFY");
            row.setTargetKey("opaque-recipient-key");
            row.setTargetSnapshotJson(json.writeValueAsString(snapshot));
            row.setState("PENDING");
            row.setQuotaState("NONE");
            row.setReplayGeneration(0);
            row.setAttemptCount(0);
            row.setNextAttemptAt(now);
            row.setVersion(1);
            deliveries.insert(row);
            return row;
        }

        @Override
        public void close() {
            try {
                admin.execute(String.format("DROP SCHEMA IF EXISTS %s CASCADE", SqlIdentifiers.requireSafe(schema)));
            } finally {
                validation.close();
            }
        }
    }
}
