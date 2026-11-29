package com.astral.checkin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.astral.checkin.CheckinExecutionPersistence.CheckinDailyResultMapper;
import com.astral.checkin.CheckinExecutionPersistence.CheckinOperationMapper;
import com.astral.checkin.CheckinExecutionPersistence.CheckinProxyGroupMapper;
import com.astral.checkin.CheckinExecutionPersistence.CheckinProxyLeaseMapper;
import com.astral.checkin.CheckinExecutionPersistence.CheckinProxyNodeMapper;
import com.astral.checkin.proxy.CheckinProxyService;
import com.astral.common.util.SqlIdentifiers;
import com.astral.dao.mapper.JobAuditEventMapper;
import com.astral.job.api.JobContext;
import com.astral.job.api.JobContext.EffectHandle;
import com.astral.job.api.JobContext.EffectKind;
import com.astral.job.api.JobContext.EffectOutcome;
import com.astral.job.api.JobContext.PendingEffect;
import com.astral.job.api.JobResult;
import com.astral.job.api.JobResult.Outcome;
import com.astral.job.api.security.JobCredentialVault;
import com.astral.plugin.api.PluginRegistry;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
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

/**
 * Real-PostgreSQL regression for HTTP check-in execution on device-flow bearer accounts: the
 * success journal chain, the late-write fence over terminal operation states, the credential
 * fence against mid-flight re-authorization, and same-day reconciliation of UNKNOWN effects
 * (design 8/9/11.6).
 */
@EnabledIfSystemProperty(named = "audit.postgres.port", matches = "\\d+")
class CheckinDeviceExecutionPostgresTest {
    private static final String CONTENT =
            "{\"schemaVersion\":1,\"identity\":{\"path\":\"/profile/me\",\"subjectPointer\":\"/subject\"},\"today\":{\"path\":\"/today\",\"subjectPointer\":\"/subject\",\"datePointer\":\"/date\",\"donePointer\":\"/done\"},\"steps\":[{\"id\":\"submit\",\"name\":\"Submit\",\"type\":\"REQUEST\",\"timeoutMs\":1000,\"effect\":\"NON_IDEMPOTENT_WRITE\",\"onFailure\":\"ABORT\",\"method\":\"POST\",\"url\":\"/checkin\",\"role\":\"ACTION\",\"resultPointer\":\"/ok\",\"resultValue\":true}]}";

    @Test
    void transientDatabaseFenceFailureReachesTheKernelWithoutSendingAnAction() throws Exception {
        try (Fixture fixture = new Fixture()) {
            var busy = new org.springframework.dao.TransientDataAccessResourceException("fixture database busy");
            fixture.control.beforeRead = () -> {
                throw busy;
            };
            assertSame(
                    busy,
                    assertThrows(
                            org.springframework.dao.TransientDataAccessResourceException.class,
                            () -> fixture.handler.execute(fixture.context())));
            assertEquals(0, fixture.actionCalls.get());
            assertEquals(0, fixture.count("checkin_daily_result"));
        }
    }

    @Test
    void deviceBearerSuccessJournalsFencedOperationAndPersistsSingleDailyResult() throws Exception {
        try (Fixture fixture = new Fixture()) {
            JobContext context = fixture.context();
            JobResult result = fixture.handler.execute(context);
            assertEquals(Outcome.SUCCESS, result.outcome());
            assertEquals("CHECKIN_CONFIRMED", result.reasonCode());
            assertEquals(4, fixture.authorizationHeaders.size());
            assertTrue(fixture.authorizationHeaders.stream().allMatch("Bearer TOKEN"::equals));
            assertEquals(1, fixture.actionCalls.get());
            Map<String, Object> operation = fixture.jdbc.queryForMap(
                    "SELECT operation_id,state,step_id,effect_type,request_hash,sent_at,confirmed_at,evidence_json,"
                            + "proxy_lease_id FROM checkin_operation WHERE site_id=1 AND account_id=2");
            assertEquals("submit", operation.get("step_id"));
            assertEquals("NON_IDEMPOTENT_WRITE", operation.get("effect_type"));
            assertEquals("CONFIRMED_SUCCESS", operation.get("state"));
            assertNotNull(operation.get("request_hash"));
            assertNotNull(operation.get("sent_at"));
            assertNotNull(operation.get("confirmed_at"));
            assertNull(operation.get("proxy_lease_id"));
            assertEquals(
                    "{\"httpStatus\":200,\"requestHash\":\"" + operation.get("request_hash") + "\"}",
                    operation.get("evidence_json"));
            fixture.handler.persistResult(context, result);
            Map<String, Object> daily = fixture.jdbc.queryForMap(
                    "SELECT status,operation_id,remote_subject,verified_at FROM checkin_daily_result "
                            + "WHERE site_id=1 AND account_id=2 AND business_date=?",
                    fixture.date);
            assertEquals("VERIFIED_SUCCESS", daily.get("status"));
            assertEquals(operation.get("operation_id"), daily.get("operation_id"));
            assertEquals("subject-1", daily.get("remote_subject"));
            assertNotNull(daily.get("verified_at"));
            LocalDateTime firstExpiry = fixture.jdbc.queryForObject(
                    "SELECT expires_at FROM checkin_daily_result WHERE site_id=1 AND account_id=2 AND business_date=?",
                    LocalDateTime.class,
                    fixture.date);
            fixture.handler.persistResult(context, result);
            assertEquals(1, fixture.count("checkin_daily_result"));
            assertEquals(
                    firstExpiry,
                    fixture.jdbc.queryForObject(
                            "SELECT expires_at FROM checkin_daily_result WHERE site_id=1 AND account_id=2 AND business_date=?",
                            LocalDateTime.class,
                            fixture.date));
        }
    }

    @Test
    void revokedBearerBeforeActionLeavesNotSentOperationAndNoDailyResult() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.onFirstTodayAnswered = () ->
                    fixture.jdbc.update("UPDATE checkin_account SET credential_version=2,version=version+1 WHERE id=2");
            JobResult result = fixture.handler.execute(fixture.context());
            assertEquals(Outcome.AUTH_REQUIRED, result.outcome());
            assertEquals("CREDENTIALS_UNAVAILABLE", result.reasonCode());
            assertEquals(0, fixture.actionCalls.get());
            Map<String, Object> operation = fixture.jdbc.queryForMap(
                    "SELECT state,sent_at,evidence_json FROM checkin_operation WHERE site_id=1 AND account_id=2");
            assertEquals("CONFIRMED_FAILURE", operation.get("state"));
            assertNull(operation.get("sent_at"));
            assertEquals("{\"transport\":\"NOT_SENT\"}", operation.get("evidence_json"));
            assertEquals(0, fixture.count("checkin_daily_result"));
        }
    }

    @Test
    void transportFailureAfterSendRecordsUnknownOperationWithoutResend() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.failActionAfterSend = true;
            JobContext context = fixture.context();
            JobResult result = fixture.handler.execute(context);
            assertEquals(Outcome.UNKNOWN, result.outcome(), fixture.control.lastError.toString());
            assertEquals("EFFECT_UNKNOWN", result.reasonCode());
            assertEquals(1, fixture.actionCalls.get());
            Map<String, Object> operation = fixture.jdbc.queryForMap(
                    "SELECT state,sent_at,evidence_json FROM checkin_operation WHERE site_id=1 AND account_id=2");
            assertEquals("UNKNOWN", operation.get("state"));
            assertNotNull(operation.get("sent_at"));
            assertEquals("{\"transport\":\"UNKNOWN\"}", operation.get("evidence_json"));
            assertFalse(fixture.control.pendingEffects(context).isEmpty());
            assertEquals(0, fixture.count("checkin_daily_result"));
        }
    }

    @Test
    void reconcileConfirmsUnknownOperationAndPersistsDailyResultSameBusinessDay() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.firstTodayDone = true;
            fixture.control.stage("fx-reconcile-1");
            fixture.stageOperation("fx-reconcile-1", "UNKNOWN", "{\"transport\":\"UNKNOWN\"}", fixture.utc(), null);
            JobContext context = fixture.reconcileContext();
            JobResult result = fixture.handler.reconcile(context);
            assertEquals(Outcome.SUCCESS, result.outcome(), fixture.control.lastError.toString());
            assertEquals("CHECKIN_CONFIRMED", result.reasonCode());
            Map<String, Object> operation = fixture.jdbc.queryForMap(
                    "SELECT state,confirmed_at,evidence_json FROM checkin_operation WHERE operation_id='fx-reconcile-1'");
            assertEquals("CONFIRMED_SUCCESS", operation.get("state"));
            assertNotNull(operation.get("confirmed_at"));
            assertEquals("{\"businessDate\":\"" + fixture.date + "\"}", operation.get("evidence_json"));
            assertTrue(fixture.control.pendingEffects(context).isEmpty());
            fixture.handler.persistResult(context, result);
            assertEquals(
                    "VERIFIED_SUCCESS",
                    fixture.jdbc.queryForObject(
                            "SELECT status FROM checkin_daily_result WHERE site_id=1 AND account_id=2 AND business_date=?",
                            String.class,
                            fixture.date));
            assertEquals(
                    "fx-reconcile-1",
                    fixture.jdbc.queryForObject(
                            "SELECT operation_id FROM checkin_daily_result WHERE site_id=1 AND account_id=2 AND business_date=?",
                            String.class,
                            fixture.date));
        }
    }

    @Test
    void lateConfirmCannotOverwriteTerminalOperationRecord() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.firstTodayDone = true;
            fixture.control.stage("fx-late-1");
            LocalDateTime originalConfirmedAt = fixture.utc().minusMinutes(30);
            fixture.stageOperation(
                    "fx-late-1", "CONFIRMED_FAILURE", "{\"transport\":\"NOT_SENT\"}", null, originalConfirmedAt);
            JobResult result = fixture.handler.reconcile(fixture.reconcileContext());
            assertEquals(Outcome.SUCCESS, result.outcome());
            Map<String, Object> operation = fixture.jdbc.queryForMap(
                    "SELECT state,confirmed_at,evidence_json FROM checkin_operation WHERE operation_id='fx-late-1'");
            assertEquals("CONFIRMED_FAILURE", operation.get("state"));
            assertEquals(java.sql.Timestamp.valueOf(originalConfirmedAt), operation.get("confirmed_at"));
            assertEquals("{\"transport\":\"NOT_SENT\"}", operation.get("evidence_json"));
        }
    }

    @Test
    void todaySubjectMismatchBlocksBeforeAnyWrite() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.todaySubject = "intruder";
            JobResult result = fixture.handler.execute(fixture.context());
            assertEquals(Outcome.BLOCKED, result.outcome());
            assertEquals("TODAY_IDENTITY_OR_DATE_MISMATCH", result.reasonCode());
            assertEquals(0, fixture.count("checkin_operation"));
            assertEquals(0, fixture.count("checkin_daily_result"));
        }
    }

    @Test
    void identityMismatchStopsBeforeAnyWrite() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.identitySubject = "someone-else";
            JobResult result = fixture.handler.execute(fixture.context());
            assertEquals(Outcome.AUTH_REQUIRED, result.outcome());
            assertEquals("IDENTITY_MISMATCH", result.reasonCode());
            assertEquals(0, fixture.count("checkin_operation"));
            assertEquals(0, fixture.count("checkin_daily_result"));
        }
    }

    @Test
    void concurrentSameDayPersistKeepsSingleRowAndBothTransactionsStayCommittable() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.firstTodayDone = true;
            JobResult result = fixture.handler.execute(fixture.context());
            assertEquals(Outcome.ALREADY_DONE, result.outcome());
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                List<Future<?>> workers = new ArrayList<>();
                for (int worker = 1; worker <= 2; worker++) {
                    long marker = worker;
                    workers.add(pool.submit(() -> fixture.transaction.execute(status -> {
                        fixture.handler.persistResult(fixture.context(), result);
                        // Subsequent journal SQL in the same transaction must stay committable even
                        // when this worker lost the same-day race (no statement may be left aborted).
                        fixture.jdbc.update(
                                "INSERT INTO checkin_operation(id,operation_id,execution_id,execution_ref,attempt_no,"
                                        + "site_id,account_id,credential_version,business_date,step_id,effect_type,state,"
                                        + "request_hash,create_time) "
                                        + "VALUES(?,?,4,'4',1,1,2,1,?,'post-persist','IDEMPOTENT_WRITE','CONFIRMED_SUCCESS',"
                                        + "'concurrency-marker',?)",
                                1000 + marker,
                                "fx-concurrent-" + marker,
                                fixture.date,
                                fixture.utc());
                        return null;
                    })));
                }
                for (Future<?> worker : workers) {
                    worker.get(30, TimeUnit.SECONDS);
                }
            } finally {
                pool.shutdownNow();
            }
            assertEquals(1, fixture.count("checkin_daily_result"));
            assertEquals(
                    "VERIFIED_ALREADY_DONE",
                    fixture.jdbc.queryForObject(
                            "SELECT status FROM checkin_daily_result WHERE site_id=1 AND account_id=2 AND business_date=?",
                            String.class,
                            fixture.date));
            assertEquals(
                    2,
                    fixture.jdbc.queryForObject(
                            "SELECT COUNT(*) FROM checkin_operation WHERE step_id='post-persist'", Integer.class));
        }
    }

    @Test
    void poolWithoutUsableNodeBlocksAsProxyUnavailable() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.proxyGroupId = "77";
            JobResult result = fixture.handler.execute(fixture.context());
            assertEquals(Outcome.BLOCKED, result.outcome());
            assertEquals("PROXY_UNAVAILABLE", result.reasonCode());
            assertEquals(0, fixture.count("checkin_daily_result"));
            assertEquals(0, fixture.count("checkin_operation"));
            assertEquals(0, fixture.count("checkin_proxy_lease"));
        }
    }

    @Test
    void revokedGroupIsAuthGateFailureNeverPoolUnavailable() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.seedProxyPool();
            fixture.proxyGroupId = "77";
            JobResult result = fixture.handler.execute(fixture.context());
            assertEquals(Outcome.AUTH_REQUIRED, result.outcome());
            assertEquals("PROXY_ROUTE_INVALID", result.reasonCode());
            fixture.gateway.assertTraffic(0, false);
            assertEquals(0, fixture.count("checkin_daily_result"));
            assertEquals(0, fixture.count("checkin_operation"));
            assertEquals(0, fixture.count("checkin_proxy_lease"));
        }
    }

    @Test
    void unknownAfterSendQuarantinesLeaseAndJournalsProxyLeaseId() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.seedProxyPool();
            fixture.useProxyPool();
            fixture.proxyGroupId = "77";
            fixture.failActionAfterSend = true;
            JobResult result = fixture.handler.execute(fixture.context());
            assertEquals(Outcome.UNKNOWN, result.outcome(), fixture.control.lastError.toString());
            assertEquals("EFFECT_UNKNOWN", result.reasonCode());
            fixture.gateway.assertTraffic(3, true);
            Long leaseId =
                    fixture.jdbc.queryForObject("SELECT id FROM checkin_proxy_lease WHERE account_id=2", Long.class);
            assertNotNull(leaseId);
            assertNotNull(fixture.jdbc.queryForObject(
                    "SELECT first_used_at FROM checkin_proxy_lease WHERE id=?", LocalDateTime.class, leaseId));
            assertEquals(
                    "QUARANTINED",
                    fixture.jdbc.queryForObject(
                            "SELECT state FROM checkin_proxy_lease WHERE id=?", String.class, leaseId));
            assertEquals(
                    leaseId,
                    fixture.jdbc.queryForObject(
                            "SELECT proxy_lease_id FROM checkin_operation WHERE state='UNKNOWN'", Long.class));
            assertEquals(0, fixture.count("checkin_daily_result"));
        }
    }

    @Test
    void successWithProxyPoolJournalsLeaseIdAndKeepsLeaseUntilDurableEvidence() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.seedProxyPool();
            fixture.useProxyPool();
            fixture.proxyGroupId = "77";
            JobContext context = fixture.context();
            JobResult result = fixture.handler.execute(context);
            assertEquals(Outcome.SUCCESS, result.outcome(), fixture.control.lastError.toString());
            fixture.gateway.assertTraffic(4, true);
            Long leaseId =
                    fixture.jdbc.queryForObject("SELECT id FROM checkin_proxy_lease WHERE account_id=2", Long.class);
            assertEquals(
                    "ACTIVE",
                    fixture.jdbc.queryForObject(
                            "SELECT state FROM checkin_proxy_lease WHERE id=?", String.class, leaseId));
            assertNotNull(fixture.jdbc.queryForObject(
                    "SELECT first_used_at FROM checkin_proxy_lease WHERE id=?", LocalDateTime.class, leaseId));
            assertEquals(
                    leaseId,
                    fixture.jdbc.queryForObject(
                            "SELECT proxy_lease_id FROM checkin_operation WHERE state='CONFIRMED_SUCCESS'",
                            Long.class));
            fixture.handler.persistResult(context, result);
            assertEquals(1, fixture.count("checkin_daily_result"));
        }
    }

    /** Kernel-shaped control: real effect protocol with an in-memory pending journal. */
    private static final class RecordingControl implements JobContext.Control {
        private Map<String, Object> lastError = Map.of();
        private Runnable beforeRead = () -> {};
        private final List<PendingEffect> pending = new ArrayList<>();
        private final AtomicLong effectIds = new AtomicLong();

        void stage(String effectId) {
            pending.add(new PendingEffect(
                    new EffectHandle(effectId, 4, 5, 1),
                    "submit",
                    EffectKind.NON_IDEMPOTENT_WRITE,
                    Map.of("operationId", effectId)));
        }

        @Override
        public void checkActive(JobContext context) {}

        @Override
        public void beforeRead(JobContext context) {
            beforeRead.run();
        }

        @Override
        public void reportStopped(JobContext context) {}

        @Override
        public JobContext.Scope manage(JobContext context, AutoCloseable resource) {
            return () -> {};
        }

        @Override
        public EffectHandle prepareEffect(
                JobContext context,
                String stepId,
                EffectKind kind,
                Map<String, Object> journalReference,
                Consumer<EffectHandle> recordPrepared) {
            EffectHandle handle = new EffectHandle(
                    "fx-" + effectIds.incrementAndGet(),
                    context.executionId(),
                    context.attemptId(),
                    context.ownerEpoch());
            recordPrepared.accept(handle);
            pending.add(new PendingEffect(handle, stepId, kind, journalReference));
            return handle;
        }

        @Override
        public void markEffectSent(JobContext context, EffectHandle handle, Runnable recordSent) {
            recordSent.run();
        }

        @Override
        public void confirmEffect(
                JobContext context,
                EffectHandle handle,
                EffectOutcome outcome,
                Map<String, Object> evidence,
                Runnable recordOutcome) {
            recordOutcome.run();
            if (outcome != EffectOutcome.UNKNOWN) {
                pending.removeIf(effect -> effect.handle().effectId().equals(handle.effectId()));
            }
        }

        @Override
        public List<PendingEffect> pendingEffects(JobContext context) {
            return List.copyOf(pending);
        }

        @Override
        public void log(JobContext context, String eventCode, String level, Map<String, Object> sanitizedDetails) {
            if ("ERROR".equals(level)) lastError = Map.copyOf(sanitizedDetails);
        }
    }

    /** Real proxy endpoint: CONNECT pin validation, strict server certificate and HTTP responses inside TLS. */
    private static final class ConnectGateway implements AutoCloseable {
        private static final java.util.concurrent.locks.ReentrantLock TLS_SCOPE =
                new java.util.concurrent.locks.ReentrantLock();
        private final javax.net.ssl.SSLContext previousTls;
        private final javax.net.ssl.SSLContext tls;
        private final java.net.ServerSocket listener;
        private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
        private final java.util.Set<java.net.Socket> sockets = java.util.concurrent.ConcurrentHashMap.newKeySet();
        private final java.util.concurrent.atomic.AtomicBoolean closed =
                new java.util.concurrent.atomic.AtomicBoolean();
        private final List<String> connectAuthorities = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final List<String> targetPaths = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final List<String> errors = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final Path material;
        private final CheckinHttpTransport.Connector target;

        ConnectGateway(CheckinHttpTransport.Connector target) throws Exception {
            TLS_SCOPE.lock();
            this.target = target;
            javax.net.ssl.SSLContext original = javax.net.ssl.SSLContext.getDefault();
            Path directory = Files.createTempDirectory("astral-handler-connect-");
            try {
                char[] password = "fixture-only-password".toCharArray();
                Path store = directory.resolve("target.p12");
                String executable = System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool";
                Path keytool = Path.of(System.getProperty("java.home"), "bin", executable);
                Process process = new ProcessBuilder(
                                keytool.toString(),
                                "-genkeypair",
                                "-noprompt",
                                "-alias",
                                "target",
                                "-keyalg",
                                "RSA",
                                "-keysize",
                                "2048",
                                "-validity",
                                "2",
                                "-dname",
                                "CN=site.example.com",
                                "-ext",
                                "SAN=DNS:site.example.com",
                                "-ext",
                                "EKU=serverAuth",
                                "-storetype",
                                "PKCS12",
                                "-keystore",
                                store.toString(),
                                "-storepass",
                                new String(password),
                                "-keypass",
                                new String(password))
                        .redirectErrorStream(true)
                        .start();
                if (!process.waitFor(30, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(5, TimeUnit.SECONDS);
                    throw new IOException("Fixture certificate generation timed out");
                }
                String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                if (process.exitValue() != 0) throw new IOException("Fixture keytool failed: " + output);
                var keyStore = java.security.KeyStore.getInstance("PKCS12");
                try (var input = Files.newInputStream(store)) {
                    keyStore.load(input, password);
                }
                var keys = javax.net.ssl.KeyManagerFactory.getInstance(
                        javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm());
                keys.init(keyStore, password);
                var trust = javax.net.ssl.TrustManagerFactory.getInstance(
                        javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
                trust.init(keyStore);
                tls = javax.net.ssl.SSLContext.getInstance("TLS");
                tls.init(keys.getKeyManagers(), trust.getTrustManagers(), new java.security.SecureRandom());
                previousTls = original;
                material = directory;
                listener = new java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"));
                // Only this fixture certificate is trusted. ProxyTunnel still enforces HTTPS hostname/SAN validation.
                javax.net.ssl.SSLContext.setDefault(tls);
                workers.submit(this::accept);
            } catch (Exception failure) {
                javax.net.ssl.SSLContext.setDefault(original);
                workers.shutdownNow();
                delete(directory);
                TLS_SCOPE.unlock();
                throw failure;
            }
        }

        int port() {
            return listener.getLocalPort();
        }

        private void accept() {
            while (!closed.get()) {
                try {
                    java.net.Socket socket = listener.accept();
                    sockets.add(socket);
                    workers.submit(() -> serve(socket));
                } catch (IOException failure) {
                    if (!closed.get()) errors.add("ACCEPT_FAILED");
                }
            }
        }

        private void serve(java.net.Socket socket) {
            try (socket) {
                socket.setSoTimeout(5000);
                String connect = header(socket.getInputStream());
                String first = connect.substring(0, connect.indexOf("\r\n"));
                if (!first.equals("CONNECT 8.8.4.4:443 HTTP/1.1"))
                    throw new IOException("Unexpected pinned CONNECT authority");
                if (connect.toLowerCase(java.util.Locale.ROOT).contains("authorization:"))
                    throw new IOException("Unexpected upstream authentication in credential-free fixture");
                connectAuthorities.add(first);
                socket.getOutputStream()
                        .write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                socket.getOutputStream().flush();
                try (var secure =
                        (javax.net.ssl.SSLSocket) tls.getSocketFactory().createSocket(socket, "8.8.4.4", 443, false)) {
                    secure.setUseClientMode(false);
                    secure.setSoTimeout(5000);
                    secure.startHandshake();
                    String request = header(secure.getInputStream());
                    String[] lines = request.split("\r\n");
                    String[] start = lines[0].split(" ");
                    if (start.length != 3) throw new IOException("Invalid target HTTP request");
                    Map<String, String> headers = new java.util.LinkedHashMap<>();
                    for (int index = 1; index < lines.length; index++) {
                        int delimiter = lines[index].indexOf(':');
                        if (delimiter > 0)
                            headers.put(
                                    lines[index].substring(0, delimiter).toLowerCase(java.util.Locale.ROOT),
                                    lines[index].substring(delimiter + 1).strip());
                    }
                    if (headers.keySet().stream().anyMatch(name -> name.startsWith("proxy-")))
                        throw new IOException("Proxy credential/header leaked into target TLS");
                    int length = Integer.parseInt(headers.getOrDefault("content-length", "0"));
                    if (length < 0 || length > 65536) throw new IOException("Fixture target request body too large");
                    byte[] body = secure.getInputStream().readNBytes(length);
                    if (body.length != length) throw new IOException("Fixture incomplete target body");
                    java.net.URI uri = java.net.URI.create(start[1]);
                    if (!uri.isAbsolute())
                        uri = java.net.URI.create("https://site.example.com").resolve(uri);
                    if (!"site.example.com".equals(uri.getHost()))
                        throw new IOException("Fixture target host mismatch");
                    targetPaths.add(start[0] + " " + uri.getPath());
                    CheckinHttpTransport.Response response;
                    try {
                        response = target.exchange(
                                uri, start[0], headers, body, Instant.now().plusSeconds(5), () -> {});
                    } catch (IOException expectedAfterSend) {
                        // The UNKNOWN test intentionally loses the target response after consuming its POST.
                        return;
                    }
                    var output = secure.getOutputStream();
                    output.write(("HTTP/1.1 " + response.status()
                                    + " Fixture\r\nContent-Type: application/json\r\nContent-Length: "
                                    + response.body().length + "\r\nConnection: close\r\n\r\n")
                            .getBytes(StandardCharsets.ISO_8859_1));
                    output.write(response.body());
                    output.flush();
                }
            } catch (Exception failure) {
                if (!closed.get()) errors.add(failure.getClass().getSimpleName());
            } finally {
                sockets.remove(socket);
            }
        }

        private static String header(java.io.InputStream input) throws IOException {
            var bytes = new java.io.ByteArrayOutputStream();
            int state = 0;
            while (bytes.size() < 32768) {
                int value = input.read();
                if (value < 0) throw new IOException("Fixture premature EOF");
                bytes.write(value);
                state = value == (state == 0 || state == 2 ? 13 : 10) ? state + 1 : value == 13 ? 1 : 0;
                if (state == 4) return bytes.toString(StandardCharsets.ISO_8859_1);
            }
            throw new IOException("Fixture oversized header");
        }

        void assertTraffic(int expectedConnects, boolean submitted) {
            assertTrue(errors.isEmpty(), errors.toString());
            assertEquals(
                    expectedConnects,
                    connectAuthorities.size(),
                    "Every target request must traverse the configured CONNECT pool");
            assertTrue(connectAuthorities.stream().allMatch(value -> value.equals("CONNECT 8.8.4.4:443 HTTP/1.1")));
            assertEquals(
                    submitted ? 1 : 0,
                    targetPaths.stream()
                            .filter(value -> value.equals("POST /checkin"))
                            .count());
        }

        private static void delete(Path directory) throws IOException {
            try (var paths = Files.walk(directory)) {
                for (Path path :
                        paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }

        @Override
        public void close() {
            closed.set(true);
            try {
                listener.close();
                for (var socket : sockets)
                    try {
                        socket.close();
                    } catch (IOException ignored) {
                        /* Closing all owned fixture sockets. */
                    }
                workers.shutdownNow();
                if (!workers.awaitTermination(5, TimeUnit.SECONDS))
                    throw new IllegalStateException("Fixture proxy did not terminate");
                delete(material);
            } catch (IOException failure) {
                throw new IllegalStateException(failure);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            } finally {
                javax.net.ssl.SSLContext.setDefault(previousTls);
                TLS_SCOPE.unlock();
            }
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final String schema = "handler_" + UUID.randomUUID().toString().replace("-", "");
        private final JdbcTemplate admin;
        private final JdbcTemplate jdbc;
        private final AtomicLong ids = new AtomicLong(100);
        private final List<String> authorizationHeaders = new java.util.concurrent.CopyOnWriteArrayList<>();
        private CheckinHttpTransport transport;
        private final CheckinHttpTransport.Connector targetResponses;
        private final CheckinProxyService proxies;
        private final CheckinOperationMapper operations;
        private final CheckinDailyResultMapper daily;
        private ConnectGateway gateway;
        private final JobCredentialVault vault = mock(JobCredentialVault.class);
        private final PluginRegistry plugins = mock(PluginRegistry.class);
        private CheckinJobHandler handler;
        private final RecordingControl control = new RecordingControl();
        private final LocalDate date;
        private final TransactionTemplate transaction;
        private final AtomicInteger todayCalls = new AtomicInteger();
        private final AtomicInteger actionCalls = new AtomicInteger();
        private String identitySubject = "subject-1";
        private String todaySubject = "subject-1";
        private boolean firstTodayDone = false;
        private boolean laterTodayDone = true;
        private boolean failActionAfterSend = false;
        private String proxyGroupId = "";
        private Runnable onFirstTodayAnswered;

        Fixture() throws Exception {
            String url = "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/postgres";
            admin = new JdbcTemplate(new DriverManagerDataSource(url, "astral_audit", ""));
            admin.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
            DriverManagerDataSource source =
                    new DriverManagerDataSource(url + "?currentSchema=" + schema, "astral_audit", "");
            jdbc = new JdbcTemplate(source);
            Path migrations = Path.of(
                    System.getProperty("basedir"),
                    "..",
                    "astral-server",
                    "src",
                    "main",
                    "resources",
                    "db",
                    "migration");
            try (Connection connection = source.getConnection();
                    Statement statement = connection.createStatement()) {
                statement.execute(Files.readString(migrations.resolve("V20261119001__job_checkin_tables.sql")));
                statement.execute(Files.readString(migrations.resolve("V20261119002__job_checkin_constraints.sql")));
                // Only the DDL segment of the proxy lifecycle migration applies here: the proxy service
                // queries archived_at and the lease indexes, but the dict/sequence registration needs host tables.
                String lifecycle = Files.readString(migrations.resolve("V20261120007__checkin_proxy_lifecycle.sql"));
                statement.execute(lifecycle.substring(0, lifecycle.indexOf("-- Registration follows")));
                String protocols = Files.readString(migrations.resolve("V20261129001__checkin_proxy_protocols.sql"));
                statement.execute(protocols.substring(0, protocols.indexOf("LOCK TABLE")));
                statement.execute(
                        Files.readString(migrations.resolve("V20261129002__checkin_proxy_subscriptions.sql")));
                statement.execute(Files.readString(migrations.resolve("V20261129005__checkin_proxy_deletion.sql")));
            }
            MybatisConfiguration config = new MybatisConfiguration();
            config.setEnvironment(new Environment("handler", new SpringManagedTransactionFactory(), source));
            config.setMapUnderscoreToCamelCase(true);
            GlobalConfig global = new GlobalConfig().setDbConfig(new GlobalConfig.DbConfig());
            global.setMetaObjectHandler(new MetaObjectHandler() {
                @Override
                public void insertFill(MetaObject meta) {
                    if (meta.hasSetter("id") && meta.getValue("id") == null) meta.setValue("id", ids.incrementAndGet());
                    if (meta.hasSetter("createTime") && meta.getValue("createTime") == null)
                        meta.setValue("createTime", utc());
                    if (meta.hasSetter("updateTime") && meta.getValue("updateTime") == null)
                        meta.setValue("updateTime", utc());
                }

                @Override
                public void updateFill(MetaObject meta) {}
            });
            GlobalConfigUtils.setGlobalConfig(config, global);
            config.addMapper(CheckinDailyResultMapper.class);
            config.addMapper(CheckinOperationMapper.class);
            config.addMapper(CheckinProxyGroupMapper.class);
            config.addMapper(CheckinProxyNodeMapper.class);
            config.addMapper(CheckinProxyLeaseMapper.class);
            SqlSessionTemplate session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
            daily = session.getMapper(CheckinDailyResultMapper.class);
            operations = session.getMapper(CheckinOperationMapper.class);
            CheckinProxyGroupMapper proxyGroups = session.getMapper(CheckinProxyGroupMapper.class);
            CheckinProxyNodeMapper proxyNodes = session.getMapper(CheckinProxyNodeMapper.class);
            CheckinProxyLeaseMapper proxyLeases = session.getMapper(CheckinProxyLeaseMapper.class);
            when(vault.open(anyString(), anyLong(), anyString(), anyString())).thenReturn("TOKEN");
            when(plugins.isEnabled(CheckinPlugin.ID)).thenReturn(true);
            date = utc().toLocalDate();
            transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
            CheckinHttpTransport.Connector connector = (uri, method, headers, body, deadline, beforeSend) -> {
                beforeSend.run();
                // The transport lowercases header names before the connector sees them.
                authorizationHeaders.add(headers.getOrDefault("authorization", ""));
                String payload;
                if ("/checkin".equals(uri.getPath())) {
                    actionCalls.incrementAndGet();
                    if (failActionAfterSend) {
                        throw new IOException("connection reset after send");
                    }
                    payload = "{\"ok\":true}";
                } else if ("/profile/me".equals(uri.getPath())) {
                    payload = "{\"subject\":\"" + identitySubject + "\"}";
                } else if ("/today".equals(uri.getPath())) {
                    int call = todayCalls.incrementAndGet();
                    if (call == 1 && onFirstTodayAnswered != null) {
                        onFirstTodayAnswered.run();
                    }
                    boolean done = call == 1 ? firstTodayDone : laterTodayDone;
                    payload = "{\"subject\":\"" + todaySubject + "\",\"date\":\"" + date + "\",\"done\":" + done + "}";
                } else {
                    throw new IOException("unexpected path " + uri.getPath());
                }
                return new CheckinHttpTransport.Response(
                        200,
                        Map.of("Content-Type", List.of("application/json")),
                        payload.getBytes(StandardCharsets.UTF_8));
            };
            targetResponses = connector;
            transport = new CheckinHttpTransport(connector);
            proxies = new CheckinProxyService(
                    jdbc,
                    proxyGroups,
                    proxyNodes,
                    proxyLeases,
                    mock(JobAuditEventMapper.class),
                    vault,
                    plugins,
                    new DataSourceTransactionManager(source));
            handler = new CheckinJobHandler(jdbc, transport, operations, daily, vault, plugins, proxies);
            seed();
        }

        private void seed() {
            transaction.execute(status -> {
                LocalDateTime now = utc();
                jdbc.update(
                        "INSERT INTO checkin_site(id,site_code,name,base_url,allowed_origins_json,template_type,executor_type,business_timezone,day_reset_at,enabled,version,create_time,update_time) VALUES(1,'site','Site','https://site.example.com/','[\"https://site.example.com\"]','BUTTON_REWARD','HTTP','UTC','00:00',TRUE,1,?,?)",
                        now,
                        now);
                jdbc.update(
                        "INSERT INTO checkin_workflow_version(id,site_id,version_no,state,executor_type,steps_json,input_schema_json,capabilities_json,content_hash,published_by,version,create_time,update_time) VALUES(5,1,1,'PUBLISHED','HTTP',?,'{}','{}',?,41,1,?,?)",
                        CONTENT,
                        sha256(CONTENT),
                        now,
                        now);
                jdbc.update("UPDATE checkin_site SET published_workflow_id=5 WHERE id=1");
                jdbc.update(
                        "INSERT INTO job_definition(id,job_code,name,owner_namespace,handler_type,status,params_json,policy_json,version,create_time,update_time) VALUES(3,'account:2','Account','checkin','CHECKIN','ACTIVE','{\"accountId\":\"2\"}','{}',1,?,?)",
                        now,
                        now);
                jdbc.update(
                        "INSERT INTO checkin_account(id,site_id,label,expected_subject,job_definition_id,auth_type,site_adapter_type,access_token_cipher,credential_version,session_generation,auth_generation,token_expires_at,session_health,enabled,version,create_time,update_time) VALUES(2,1,'account','subject-1',3,'DEVICE_CODE','HTTP_BEARER','v1|TOKEN',1,0,1,?,'VALID',TRUE,1,?,?)",
                        now.plusHours(1),
                        now,
                        now);
                jdbc.update(
                        "INSERT INTO job_execution(id,definition_id,execution_key,dedup_kind,source,scheduled_for,available_at,deadline_at,business_date,state,definition_version,create_time,update_time) VALUES(4,3,'exec-4','MANUAL','MANUAL',?,?,?,?,'READY',1,?,?)",
                        now,
                        now,
                        now.plusHours(1),
                        date,
                        now,
                        now);
                return null;
            });
        }

        JobContext context() {
            return new JobContext(4, 5, 1, Instant.now().plusSeconds(60), Map.of(), snapshot(), false, control);
        }

        JobContext reconcileContext() {
            return new JobContext(4, 5, 1, Instant.now().plusSeconds(60), Map.of(), snapshot(), true, control);
        }

        private Map<String, Object> snapshot() {
            return Map.ofEntries(
                    Map.entry("definitionId", "3"),
                    Map.entry("accountId", "2"),
                    Map.entry("siteId", "1"),
                    Map.entry("workflowContent", CONTENT),
                    Map.entry("contentHash", sha256(CONTENT)),
                    Map.entry("executorType", "HTTP"),
                    Map.entry("templateType", "BUTTON_REWARD"),
                    Map.entry("baseUrl", "https://site.example.com/"),
                    Map.entry("allowedOrigins", List.of("https://site.example.com")),
                    Map.entry("expectedSubject", "subject-1"),
                    Map.entry("businessDate", date.toString()),
                    Map.entry("credentialVersion", "1"),
                    Map.entry("authGeneration", "1"),
                    Map.entry("proxyGroupId", proxyGroupId),
                    Map.entry("sessionGeneration", "0"));
        }

        void stageOperation(
                String operationId, String state, String evidence, LocalDateTime sentAt, LocalDateTime confirmedAt) {
            jdbc.update(
                    "INSERT INTO checkin_operation(id,operation_id,execution_id,execution_ref,attempt_no,site_id,"
                            + "account_id,credential_version,business_date,step_id,effect_type,state,request_hash,"
                            + "sent_at,confirmed_at,evidence_json,create_time) "
                            + "VALUES(50,?,4,'4',1,1,2,1,?,'submit','NON_IDEMPOTENT_WRITE',?,'seed-hash',?,?,?,?)",
                    operationId,
                    date,
                    state,
                    sentAt,
                    confirmedAt,
                    evidence,
                    utc());
        }

        void seedProxyPool() throws Exception {
            gateway = new ConnectGateway(targetResponses);
            transaction.execute(status -> {
                LocalDateTime now = utc();
                jdbc.update(
                        "INSERT INTO checkin_proxy_group(id,name,strategy,sticky_scope,enabled,health_check_url,"
                                + "health_policy_json,selection_cursor,version,create_time,update_time) "
                                + "VALUES(77,'pool','ROUND_ROBIN','EXECUTION',TRUE,'https://probe.example.com/',"
                                + "'{\"intervalSeconds\":60,\"failureThreshold\":2,\"recoveryThreshold\":1,"
                                + "\"minStatus\":200,\"maxStatus\":299}',0,1,?,?)",
                        now,
                        now);
                jdbc.update(
                        "INSERT INTO checkin_proxy_node(id,group_id,scheme,host,port,weight,enabled,health_state,"
                                + "version,create_time,update_time) "
                                + "VALUES(70,77,'HTTP','127.0.0.1',?,1,TRUE,'HEALTHY',1,?,?)",
                        gateway.port(),
                        now,
                        now);
                return null;
            });
        }

        void useProxyPool() {
            jdbc.update("UPDATE checkin_account SET use_proxy_pool=TRUE, proxy_group_id=77 WHERE id=2");
            transport.close();
            transport = new CheckinHttpTransport(
                    (host, deadline) -> {
                        if (!"site.example.com".equals(host)) throw new IOException("Fixture host mismatch");
                        return new java.net.InetAddress[] {java.net.InetAddress.getByAddress(new byte[] {8, 8, 4, 4})};
                    },
                    proxies);
            handler = new CheckinJobHandler(jdbc, transport, operations, daily, vault, plugins, proxies);
        }

        int count(String table) {
            return jdbc.queryForObject(
                    String.format("SELECT COUNT(*) FROM %s", SqlIdentifiers.requireSafe(table)), Integer.class);
        }

        LocalDateTime utc() {
            return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
        }

        private static String sha256(String value) {
            try {
                return java.util.HexFormat.of()
                        .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
        }

        @Override
        public void close() {
            try {
                transport.close();
            } finally {
                try {
                    if (gateway != null) gateway.close();
                } finally {
                    admin.execute(String.format("DROP SCHEMA %s CASCADE", SqlIdentifiers.requireSafe(schema)));
                }
            }
        }
    }
}
