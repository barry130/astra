package com.astral.storage.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import com.astral.common.exception.BusinessException;
import com.astral.common.util.SqlIdentifiers;
import com.astral.job.api.JobArtifactStorage;
import com.astral.storage.mapper.StorageConfigMapper;
import com.astral.storage.mapper.StorageFileMapper;
import com.astral.storage.mapper.StorageFolderConfigMapper;
import com.astral.storage.mapper.StorageFolderMapper;
import com.astral.storage.mapper.StorageFolderPermissionMapper;
import com.astral.storage.mapper.StoragePermissionConfigMapper;
import com.astral.storage.mapper.StorageUploadOperationMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.reflection.MetaObject;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

class JobArtifactStorageBridgePostgresTest {
    @Test
    void genericConfigurationCannotRedirectOrPublishRetainedArtifacts() {
        try (Fixture f = new Fixture()) {
            f.begin();
            String original =
                    f.jdbc.queryForObject("SELECT provider_options FROM sys_storage_config WHERE id=1", String.class);
            for (var change : List.of(
                    Map.of("bucket", "another-bucket"),
                    Map.of("endpoint", "https://other.example.test"),
                    Map.of("publicBaseUrl", "https://public.example.test"))) {
                var request =
                        new com.astral.storage.dto.StorageDtos.ConfigUpdateReq(null, null, change, null, null, null);
                assertEquals(
                        "ARTIFACT_OWNER_ACTION_REQUIRED",
                        assertThrows(
                                        BusinessException.class,
                                        () -> f.tx.execute(status -> f.configurations.update(1L, request, "operator")))
                                .getErrorCode());
                assertEquals(
                        original,
                        f.jdbc.queryForObject(
                                "SELECT provider_options FROM sys_storage_config WHERE id=1", String.class));
            }
            assertEquals(0, f.requests.size());
        }
    }

    @Test
    void retainedArtifactLocatorProtectsConfigurationWhenRegistrationIsMissing() {
        try (Fixture f = new Fixture()) {
            f.begin();
            f.jdbc.update("DELETE FROM sys_storage_file");
            var change = new com.astral.storage.dto.StorageDtos.ConfigUpdateReq(
                    null, null, Map.of("bucket", "another-bucket"), null, null, null);
            assertEquals(
                    "ARTIFACT_OWNER_ACTION_REQUIRED",
                    assertThrows(
                                    BusinessException.class,
                                    () -> f.tx.execute(status -> f.configurations.update(1L, change, "operator")))
                            .getErrorCode());
            assertEquals(
                    "ARTIFACT_OWNER_ACTION_REQUIRED",
                    assertThrows(
                                    BusinessException.class,
                                    () -> f.tx.executeWithoutResult(status -> f.configurations.delete(1L, "operator")))
                            .getErrorCode());
            assertEquals(1, f.jdbc.queryForObject("SELECT COUNT(*) FROM sys_storage_config WHERE id=1", Integer.class));
        }
    }

    @Test
    void credentialRotationKeepsRetainedArtifactReadableAndInvalidatesOnlyAfterCommit() {
        try (Fixture f = new Fixture()) {
            var upload = f.begin();
            f.bridge.put(f.request, upload, f.content);
            var verified = f.bridge.verify(f.request, upload).orElseThrow();
            f.persist(upload, verified);
            var cached = f.configurationCache.getById(1L);
            var rotate = new com.astral.storage.dto.StorageDtos.ConfigUpdateReq(
                    null, null, Map.of("secretAccessKey", "rotated-fixture-secret"), null, "rotation", null);
            f.tx.executeWithoutResult(status -> {
                f.configurations.update(1L, rotate, "operator");
                org.junit.jupiter.api.Assertions.assertSame(cached, f.configurationCache.getById(1L));
                status.setRollbackOnly();
            });
            org.junit.jupiter.api.Assertions.assertSame(cached, f.configurationCache.getById(1L));
            assertFalse(
                    f.jdbc.queryForObject("SELECT provider_options FROM sys_storage_config WHERE id=1", String.class)
                            .contains("rotated-fixture-secret"));
            f.tx.executeWithoutResult(status -> {
                f.configurations.update(1L, rotate, "operator");
                org.junit.jupiter.api.Assertions.assertSame(cached, f.configurationCache.getById(1L));
            });
            assertTrue(f.configurationCache.getById(1L).getProviderOptions().contains("rotated-fixture-secret"));
            assertEquals(1L, f.configurationCache.getById(1L).getConfigVersion());
            assertTrue(f.bridge
                    .read(f.principal, verified.locator(), Duration.ofSeconds(60))
                    .url()
                    .contains("versionId=object-version-1"));
        }
    }

    @Test
    void configurationMutationWaitsForConcurrentArtifactRegistrationAndRechecksReferences() throws Exception {
        try (Fixture f = new Fixture();
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            CountDownLatch registered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch updating = new CountDownLatch(1);
            var registration = executor.submit(() -> f.tx.execute(status -> {
                var upload = f.begin();
                registered.countDown();
                await(release);
                return upload;
            }));
            await(registered);
            var update = executor.submit(() -> {
                updating.countDown();
                return assertThrows(
                        BusinessException.class,
                        () -> f.tx.execute(status -> f.configurations.update(
                                1L,
                                new com.astral.storage.dto.StorageDtos.ConfigUpdateReq(
                                        null, null, Map.of("bucket", "changed"), null, null, null),
                                "operator")));
            });
            try {
                await(updating);
                assertThrows(java.util.concurrent.TimeoutException.class, () -> update.get(150, TimeUnit.MILLISECONDS));
            } finally {
                release.countDown();
            }
            assertNotNull(registration.get(5, TimeUnit.SECONDS));
            assertEquals(
                    "ARTIFACT_OWNER_ACTION_REQUIRED",
                    update.get(5, TimeUnit.SECONDS).getErrorCode());
            assertEquals(
                    "private-bucket",
                    f.json.readTree(f.jdbc.queryForObject(
                                    "SELECT provider_options FROM sys_storage_config WHERE id=1", String.class))
                            .path("bucket")
                            .asText());
        }
    }

    @Test
    void delayedHealthProbeCannotRestoreCredentialsRotatedWhileRequestWasInFlight() throws Exception {
        try (Fixture f = new Fixture();
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            f.begin();
            f.probeStarted = new CountDownLatch(1);
            f.probeRelease = new CountDownLatch(1);
            var probe = executor.submit(
                    () -> assertThrows(BusinessException.class, () -> f.configurations.test(1L, "probe")));
            try {
                await(f.probeStarted);
                f.tx.executeWithoutResult(status -> f.configurations.update(
                        1L,
                        new com.astral.storage.dto.StorageDtos.ConfigUpdateReq(
                                null, null, Map.of("secretAccessKey", "rotated-during-probe"), null, null, null),
                        "operator"));
            } finally {
                f.probeRelease.countDown();
            }
            assertNotNull(probe.get(5, TimeUnit.SECONDS));
            assertTrue(f.jdbc.queryForObject("SELECT provider_options FROM sys_storage_config WHERE id=1", String.class)
                    .contains("rotated-during-probe"));
            assertEquals(
                    "UNKNOWN",
                    f.jdbc.queryForObject("SELECT health_status FROM sys_storage_config WHERE id=1", String.class));
            assertEquals(
                    "operator",
                    f.jdbc.queryForObject("SELECT update_by FROM sys_storage_config WHERE id=1", String.class));
        }
    }

    @Test
    void reservedArtifactConfigurationRemainsPrivateAndCannotBeDeletedBeforeFirstUpload() {
        try (Fixture f = new Fixture()) {
            org.springframework.test.util.ReflectionTestUtils.setField(f.configurations, "artifactConfigId", 1L);
            assertEquals(
                    "ARTIFACT_OWNER_ACTION_REQUIRED",
                    assertThrows(
                                    BusinessException.class,
                                    () -> f.tx.execute(status -> f.configurations.update(
                                            1L,
                                            new com.astral.storage.dto.StorageDtos.ConfigUpdateReq(
                                                    null,
                                                    null,
                                                    Map.of("publicBaseUrl", "https://public.example.test"),
                                                    null,
                                                    null,
                                                    null),
                                            "operator")))
                            .getErrorCode());
            assertEquals(
                    "ARTIFACT_OWNER_ACTION_REQUIRED",
                    assertThrows(
                                    BusinessException.class,
                                    () -> f.tx.executeWithoutResult(status -> f.configurations.delete(1L, "operator")))
                            .getErrorCode());
            assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM sys_storage_file", Integer.class));
        }
    }

    @Test
    void genericStorageCannotReadArtifactByUploadIdentityOrExposeItInLists() {
        try (Fixture f = new Fixture()) {
            var upload = f.begin();
            assertEquals(
                    "ARTIFACT_OWNER_ACTION_REQUIRED",
                    assertThrows(
                                    BusinessException.class,
                                    () -> f.genericFiles.getByUploadId(upload.uploadRef(), "system"))
                            .getErrorCode());
            assertThrows(
                    BusinessException.class,
                    () -> f.genericFiles.registerFromBrowser(upload.uploadRef(), "system", null));
            assertThrows(
                    BusinessException.class,
                    () -> f.genericFiles.registerFromCallback(new com.astral.storage.dto.StorageDtos.WorkerCallbackReq(
                            upload.uploadRef(), "message", "telegram", "unique", 3L, "image/png", "proof.png")));
            assertTrue(
                    f.genericFiles.pageForAdmin(1, 20, null, null).getRecords().isEmpty());
            assertTrue(f.genericFiles
                    .pageFolderFiles(2L, "system", 1, 20)
                    .getRecords()
                    .isEmpty());
            assertTrue(f.genericManager
                    .page(
                            "system",
                            true,
                            1,
                            20,
                            new com.astral.storage.dto.StorageDtos.FileQuery(null, null, null, null, null))
                    .getRecords()
                    .isEmpty());
            assertEquals("ORPHAN_POSSIBLE", f.jdbc.queryForObject("SELECT status FROM sys_storage_file", String.class));
            assertEquals(0, f.requests.size());
        }
    }

    @Test
    void verificationAloneCannotPublishTheStorageRegistration() {
        try (Fixture f = new Fixture()) {
            var upload = f.begin();
            f.bridge.put(f.request, upload, f.content);
            var verified = f.bridge.verify(f.request, upload).orElseThrow();
            assertEquals("ORPHAN_POSSIBLE", f.jdbc.queryForObject("SELECT status FROM sys_storage_file", String.class));
            assertEquals("UPLOADING", f.jdbc.queryForObject("SELECT state FROM job_artifact", String.class));
            assertThrows(
                    BusinessException.class,
                    () -> f.bridge.read(f.principal, upload.locator(), Duration.ofSeconds(60)));
            assertNotNull(verified.locator().objectVersion());
        }
    }

    @Test
    void publicationRequiresTransactionAndRollsBackWithTheArtifact() {
        try (Fixture f = new Fixture()) {
            var upload = f.begin();
            f.bridge.put(f.request, upload, f.content);
            var verified = f.bridge.verify(f.request, upload).orElseThrow();
            assertThrows(IllegalStateException.class, () -> f.bridge.completeUpload(f.principal, verified));
            int sent = f.requests.size();
            f.tx.executeWithoutResult(tx -> {
                f.persist(upload, verified);
                assertEquals("AVAILABLE", f.jdbc.queryForObject("SELECT status FROM sys_storage_file", String.class));
                tx.setRollbackOnly();
            });
            assertEquals(sent, f.requests.size());
            assertEquals("ORPHAN_POSSIBLE", f.jdbc.queryForObject("SELECT status FROM sys_storage_file", String.class));
            assertEquals("UPLOADING", f.jdbc.queryForObject("SELECT state FROM job_artifact", String.class));
            f.persist(upload, verified);
            assertEquals("AVAILABLE", f.jdbc.queryForObject("SELECT status FROM sys_storage_file", String.class));
        }
    }

    @Test
    void publicationRechecksConfigurationAndCannotReviveADeletingRegistration() {
        try (Fixture f = new Fixture()) {
            var upload = f.begin();
            f.bridge.put(f.request, upload, f.content);
            var verified = f.bridge.verify(f.request, upload).orElseThrow();
            int sent = f.requests.size();
            f.jdbc.update("UPDATE sys_storage_config SET config_version=config_version+?", 1);
            assertThrows(BusinessException.class, () -> f.persist(upload, verified));
            assertEquals("ORPHAN_POSSIBLE", f.jdbc.queryForObject("SELECT status FROM sys_storage_file", String.class));
            f.jdbc.update("UPDATE sys_storage_config SET config_version=config_version-?", 1);
            f.jdbc.update("UPDATE sys_storage_file SET status='DELETING'");
            assertThrows(BusinessException.class, () -> f.persist(upload, verified));
            assertEquals("DELETING", f.jdbc.queryForObject("SELECT status FROM sys_storage_file", String.class));
            assertEquals("UPLOADING", f.jdbc.queryForObject("SELECT state FROM job_artifact", String.class));
            assertEquals(sent, f.requests.size());
        }
    }

    @Test
    void privateUploadUsesConditionalPutAndExactVersionDownload() {
        try (Fixture f = new Fixture()) {
            var upload = f.begin();
            f.bridge.put(f.request, upload, f.content);
            var verified = f.bridge.verify(f.request, upload).orElseThrow();
            f.persist(upload, verified);
            assertEquals("object-version-1", verified.locator().objectVersion());
            assertTrue(f.requests.stream().anyMatch(r -> r.startsWith("PUT ") && r.contains("conditional=true")));
            var read = f.bridge.read(f.principal, verified.locator(), Duration.ofSeconds(60));
            assertTrue(read.url().contains("versionId=object-version-1"));
            assertTrue(read.url().contains("X-Amz-Expires=60"));
            assertFalse(read.url().contains("secret-access"));
            assertEquals("PRIVATE", f.jdbc.queryForObject("SELECT visibility FROM sys_storage_file", String.class));
            assertEquals(
                    "JOB_SERVICE", f.jdbc.queryForObject("SELECT uploader_type FROM sys_storage_file", String.class));
        }
    }

    @Test
    void deletionClaimRollsBackWithTheOwningArtifact() {
        try (Fixture f = new Fixture()) {
            var upload = f.begin();
            f.bridge.put(f.request, upload, f.content);
            var verified = f.bridge.verify(f.request, upload).orElseThrow();
            f.persist(upload, verified);
            int sent = f.requests.size();
            assertThrows(IllegalStateException.class, () -> f.bridge.beginDeletion(f.principal, verified.locator()));
            f.tx.executeWithoutResult(tx -> {
                f.jdbc.update("UPDATE job_artifact SET state='DELETING' WHERE id=40");
                f.bridge.beginDeletion(f.principal, verified.locator());
                assertEquals("DELETING", f.jdbc.queryForObject("SELECT status FROM sys_storage_file", String.class));
                tx.setRollbackOnly();
            });
            assertEquals("AVAILABLE", f.jdbc.queryForObject("SELECT status FROM sys_storage_file", String.class));
            assertEquals("AVAILABLE", f.jdbc.queryForObject("SELECT state FROM job_artifact", String.class));
            assertThrows(BusinessException.class, () -> f.bridge.delete(f.principal, verified.locator()));
            assertEquals(sent, f.requests.size());
        }
    }

    @Test
    void deletionOnlyCommitsWhenExactVersionIsConfirmedAbsent() {
        try (Fixture f = new Fixture()) {
            var upload = f.begin();
            f.bridge.put(f.request, upload, f.content);
            var verified = f.bridge.verify(f.request, upload).orElseThrow();
            f.persist(upload, verified);
            assertEquals(JobArtifactStorage.DeleteStatus.CONFIRMED_ABSENT, f.delete(verified.locator()));
            assertTrue(f.requests.stream()
                    .anyMatch(r -> r.startsWith("DELETE ") && r.contains("versionId=object-version-1")));
            assertEquals("DELETING", f.jdbc.queryForObject("SELECT status FROM sys_storage_file", String.class));
            f.tx.executeWithoutResult(tx -> f.bridge.completeDeletion(f.principal, verified.locator()));
            assertEquals("DELETED", f.jdbc.queryForObject("SELECT status FROM sys_storage_file", String.class));
        }
    }

    @Test
    void permissionErrorIsNeverMisclassifiedAsAnAbsentObject() {
        try (Fixture f = new Fixture()) {
            var upload = f.begin();
            f.bridge.put(f.request, upload, f.content);
            var verified = f.bridge.verify(f.request, upload).orElseThrow();
            f.persist(upload, verified);
            f.forbidden = true;
            assertThrows(BusinessException.class, () -> f.delete(verified.locator()));
            assertEquals(0, f.deletes.get());
            assertFalse("DELETED".equals(f.jdbc.queryForObject("SELECT status FROM sys_storage_file", String.class)));
        }
    }

    @Test
    void publicBackendAndEndpointMutationFailClosed() {
        try (Fixture f = new Fixture()) {
            var upload = f.begin();
            f.bridge.put(f.request, upload, f.content);
            f.publicReadable = true;
            assertThrows(BusinessException.class, () -> f.bridge.verify(f.request, upload));
            f.publicReadable = false;
            f.jdbc.update("UPDATE sys_storage_config SET provider_options=?", f.options("different-bucket"));
            int sent = f.requests.size();
            assertThrows(BusinessException.class, () -> f.bridge.delete(f.principal, upload.locator()));
            assertEquals(sent, f.requests.size());
        }
    }

    @Test
    void localRegistrationMissingStillRequiresActualRemoteDeletionAnd404() {
        try (Fixture f = new Fixture()) {
            var upload = f.begin();
            f.bridge.put(f.request, upload, f.content);
            var verified = f.bridge.verify(f.request, upload).orElseThrow();
            f.persist(upload, verified);
            f.jdbc.update("DELETE FROM sys_storage_file");
            assertEquals(JobArtifactStorage.DeleteStatus.CONFIRMED_ABSENT, f.delete(verified.locator()));
            assertEquals(1, f.deletes.get());
        }
    }

    @Test
    void privateDirectoryGuardRunsUnderTheSameTreeLockAsNewArtifactRegistration() throws Exception {
        try (Fixture f = new Fixture();
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            CountDownLatch begun = new CountDownLatch(1),
                    release = new CountDownLatch(1),
                    updating = new CountDownLatch(1);
            var upload = pool.submit(() -> f.tx.execute(tx -> {
                var prepared = f.bridge.begin(f.request);
                begun.countDown();
                await(release);
                return prepared;
            }));
            assertTrue(begun.await(5, TimeUnit.SECONDS));
            var mutation = pool.submit(() -> {
                updating.countDown();
                return assertThrows(
                        BusinessException.class,
                        () -> f.tx.executeWithoutResult(tx -> f.folders.update(2L, null, "admin")));
            });
            assertTrue(updating.await(5, TimeUnit.SECONDS));
            release.countDown();
            assertNotNull(upload.get(5, TimeUnit.SECONDS));
            assertEquals(
                    "ARTIFACT_OWNER_ACTION_REQUIRED",
                    mutation.get(5, TimeUnit.SECONDS).getErrorCode());
            assertEquals(
                    "PRIVATE",
                    f.jdbc.queryForObject("SELECT visibility FROM sys_storage_folder WHERE id=2", String.class));
        }
    }

    @Test
    void dedicatedDirectoryCannotBePublishedEvenBeforeItsFirstArtifactExists() {
        try (Fixture f = new Fixture()) {
            assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM sys_storage_file", Integer.class));
            assertEquals(
                    "ARTIFACT_OWNER_ACTION_REQUIRED",
                    assertThrows(
                                    BusinessException.class,
                                    () -> f.tx.executeWithoutResult(tx -> f.folders.update(2L, null, "admin")))
                            .getErrorCode());
            assertEquals(
                    "ARTIFACT_OWNER_ACTION_REQUIRED",
                    assertThrows(
                                    BusinessException.class,
                                    () -> f.tx.executeWithoutResult(tx -> f.folders.delete(1L, "admin")))
                            .getErrorCode());
        }
    }

    @Test
    void anotherStorageRegistrationReferencingTheObjectPreventsPhysicalDeletion() {
        try (Fixture f = new Fixture()) {
            var upload = f.begin();
            f.bridge.put(f.request, upload, f.content);
            var verified = f.bridge.verify(f.request, upload).orElseThrow();
            f.persist(upload, verified);
            f.jdbc.update(
                    "INSERT INTO sys_storage_file(id,public_id,upload_id,storage_config_id,provider_locator_json,status) VALUES(9000011,'another','another',1,?,'AVAILABLE')",
                    f.json.writeValueAsString(Map.of("key", verified.locator().objectKey())));
            assertEquals(JobArtifactStorage.DeleteStatus.RETAINED_REFERENCE, f.delete(verified.locator()));
            assertEquals(0, f.deletes.get());
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Storage test latch timed out");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final String schema = "artifact_bridge_" + UUID.randomUUID().toString().replace("-", "");
        final JdbcTemplate admin, jdbc;
        final TransactionTemplate tx;
        final JsonMapper json = JsonMapper.builder().build();
        final HttpServer server;
        final JobArtifactStorageBridge bridge;
        final StorageFolderService folders;
        final StorageFileService genericFiles;
        final FileManagerService genericManager;
        final StorageConfigService configurations;
        final StorageConfigCache configurationCache;
        final Map<String, byte[]> objects = new ConcurrentHashMap<>();
        final List<String> requests = new CopyOnWriteArrayList<>();
        final AtomicInteger deletes = new AtomicInteger();
        final byte[] content = new byte[] {1, 2, 3};
        final JobArtifactStorage.Principal principal;
        final JobArtifactStorage.UploadRequest request;
        volatile boolean forbidden, publicReadable;
        volatile CountDownLatch probeStarted = new CountDownLatch(0);
        volatile CountDownLatch probeRelease = new CountDownLatch(0);

        Fixture() {
            String port =
                    Objects.requireNonNull(System.getProperty("audit.postgres.port"), "Use isolated real PG fixture");
            String url = "jdbc:postgresql://127.0.0.1:" + port + "/postgres";
            admin = new JdbcTemplate(new DriverManagerDataSource(url, "astral_audit", ""));
            admin.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
            try {
                server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                server.createContext("/", exchange -> {
                    String query = Objects.toString(exchange.getRequestURI().getRawQuery(), "");
                    String key = exchange.getRequestURI().getPath();
                    String method = exchange.getRequestMethod();
                    boolean signed = query.contains("X-Amz-Signature=");
                    requests.add(method + " " + query + " conditional="
                            + "*".equals(exchange.getRequestHeaders().getFirst("If-None-Match")));
                    int status;
                    byte[] body = new byte[0];
                    if ("HEAD".equals(method)
                            && "/private-bucket".equals(key)
                            && exchange.getRequestHeaders().containsKey("Authorization")) {
                        probeStarted.countDown();
                        await(probeRelease);
                        status = 200;
                    } else if (!signed) status = publicReadable ? 200 : 403;
                    else if (forbidden) status = 403;
                    else if ("PUT".equals(method)) {
                        byte[] received = exchange.getRequestBody().readAllBytes();
                        status = objects.putIfAbsent(key, received) == null ? 200 : 412;
                    } else if ("DELETE".equals(method)) {
                        deletes.incrementAndGet();
                        objects.remove(key);
                        status = 204;
                    } else {
                        body = objects.get(key);
                        status = body == null ? 404 : 200;
                        if (body == null) body = new byte[0];
                    }
                    if (status == 200 && signed)
                        exchange.getResponseHeaders().set("x-amz-version-id", "object-version-1");
                    if ("HEAD".equals(method)) {
                        exchange.getResponseHeaders().set("Content-Length", Integer.toString(body.length));
                        exchange.sendResponseHeaders(status, -1);
                    } else {
                        exchange.sendResponseHeaders(status, status == 204 ? -1 : body.length);
                        if (body.length > 0) exchange.getResponseBody().write(body);
                    }
                    exchange.close();
                });
                server.start();
                var source = new DriverManagerDataSource(url + "?currentSchema=" + schema, "astral_audit", "");
                jdbc = new JdbcTemplate(source);
                var manager = new DataSourceTransactionManager(source);
                tx = new TransactionTemplate(manager);
                Path migrations = Path.of(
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
                jdbc.execute(
                        "CREATE TABLE sys_storage_folder(id BIGINT PRIMARY KEY,parent_id BIGINT,folder_name VARCHAR(128),folder_path VARCHAR(512),storage_strategy VARCHAR(24),target_version BIGINT,owner_type VARCHAR(24),owner_id VARCHAR(64),visibility VARCHAR(24),status VARCHAR(24),upload_acl_required BOOLEAN,upload_policy TEXT,create_time TIMESTAMP,update_time TIMESTAMP,create_by BIGINT,update_by BIGINT)");
                jdbc.execute(
                        "CREATE TABLE sys_storage_config(id BIGINT PRIMARY KEY,name VARCHAR(128),provider_type VARCHAR(32),provider_options TEXT,max_file_size BIGINT,status VARCHAR(24),is_default INT,config_version BIGINT,chat_id VARCHAR(128),worker_base_url VARCHAR(512),health_status VARCHAR(24),last_test_time TIMESTAMP,last_test_message TEXT,remark TEXT,create_by VARCHAR(128),create_time TIMESTAMP,update_by VARCHAR(128),update_time TIMESTAMP)");
                jdbc.execute(
                        "CREATE TABLE sys_storage_file(id BIGINT PRIMARY KEY,public_id VARCHAR(64) UNIQUE,upload_id VARCHAR(128) UNIQUE,folder_id BIGINT,storage_config_id BIGINT,upload_operation_id BIGINT,provider_type VARCHAR(32),provider_locator_json TEXT,original_name VARCHAR(256),content_type VARCHAR(128),size_bytes BIGINT,checksum VARCHAR(64),content_version BIGINT,visibility VARCHAR(24),status VARCHAR(24),uploader_type VARCHAR(32),uploader_id VARCHAR(128),uploader_ip VARCHAR(64),create_time TIMESTAMP,update_time TIMESTAMP,deleted_time TIMESTAMP)");
                jdbc.update(
                        "INSERT INTO sys_storage_folder(id,folder_path,owner_type,owner_id,visibility,status) VALUES(1,'/root','ADMIN','admin','PRIVATE','ENABLED'),(2,'/root/job','PLUGIN','job','PRIVATE','ENABLED')");
                jdbc.update(
                        "INSERT INTO sys_storage_config(id,provider_type,provider_options,config_version,status,max_file_size) VALUES(1,'S3_COMPATIBLE',?,1,'ENABLED',8388608)",
                        options("private-bucket"));
                jdbc.update(
                        "INSERT INTO job_definition(id,job_code,name,owner_namespace,handler_type,status,create_time,update_time) VALUES(10,'fixture','Fixture','system','FIXTURE','ACTIVE',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
                jdbc.update(
                        "INSERT INTO job_execution(id,definition_id,definition_version,execution_key,dedup_kind,source,state,scheduled_for,available_at,deadline_at,create_time,update_time) VALUES(20,10,1,'fixture','MANUAL','MANUAL','FAILED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP+INTERVAL '1 day',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
                jdbc.update(
                        "INSERT INTO job_attempt(id,execution_id,attempt_no,kind,state,owner_id,owner_epoch,started_at,attempt_deadline_at,create_time,update_time) VALUES(30,20,1,'EXECUTE','FAILED','node',1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP+INTERVAL '1 hour',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
                principal = new JobArtifactStorage.Principal("system", 20, 30, "bridge-fixture");
                String hash = HexFormat.of()
                        .formatHex(MessageDigest.getInstance("SHA-256").digest(content));
                request = new JobArtifactStorage.UploadRequest(principal, "image/png", content.length, hash);
                jdbc.update(
                        "INSERT INTO job_artifact(id,artifact_key,execution_id,attempt_id,owner_namespace,mime,size_bytes,sha256,state,create_time,update_time) VALUES(40,?,20,30,'system','image/png',3,?,'UPLOADING',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                        principal.artifactKey(),
                        hash);
                var config = new MybatisConfiguration();
                config.setEnvironment(
                        new Environment("artifact-bridge", new SpringManagedTransactionFactory(), source));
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
                                        if (row.hasSetter("createTime"))
                                            row.setValue("createTime", LocalDateTime.now());
                                        if (row.hasSetter("updateTime"))
                                            row.setValue("updateTime", LocalDateTime.now());
                                    }

                                    @Override
                                    public void updateFill(MetaObject row) {}
                                }));
                config.addMapper(StorageConfigMapper.class);
                config.addMapper(StorageFileMapper.class);
                config.addMapper(StorageFolderMapper.class);
                var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
                var files = session.getMapper(StorageFileMapper.class);
                configurations = new StorageConfigService();
                configurationCache = new StorageConfigCache();
                org.springframework.test.util.ReflectionTestUtils.setField(
                        configurationCache, "configMapper", session.getMapper(StorageConfigMapper.class));
                org.springframework.test.util.ReflectionTestUtils.setField(
                        configurations, "configMapper", session.getMapper(StorageConfigMapper.class));
                org.springframework.test.util.ReflectionTestUtils.setField(configurations, "fileMapper", files);
                org.springframework.test.util.ReflectionTestUtils.setField(
                        configurations, "folderConfigMapper", mock(StorageFolderConfigMapper.class));
                org.springframework.test.util.ReflectionTestUtils.setField(
                        configurations, "permissionConfigMapper", mock(StoragePermissionConfigMapper.class));
                org.springframework.test.util.ReflectionTestUtils.setField(
                        configurations, "configCache", configurationCache);
                org.springframework.test.util.ReflectionTestUtils.setField(
                        configurations, "auditService", mock(StorageAuditService.class));
                org.springframework.test.util.ReflectionTestUtils.setField(
                        configurations, "s3ObjectService", new S3ObjectService(json));
                org.springframework.test.util.ReflectionTestUtils.setField(configurations, "objectMapper", json);

                bridge = new JobArtifactStorageBridge(jdbc, files, new S3ObjectService(json), json, 1, 2);
                var folderPermissions = mock(StorageFolderService.class);
                genericFiles = new StorageFileService(
                        files,
                        mock(com.astral.storage.mapper.StorageTaskMapper.class),
                        mock(StorageConfigCache.class),
                        folderPermissions,
                        mock(StorageAuditService.class),
                        mock(com.astral.storage.security.UploadTicketService.class),
                        mock(UploadPolicyService.class),
                        mock(com.astral.storage.security.StorageUrlSigner.class),
                        new S3ObjectService(json),
                        mock(CosApiService.class),
                        mock(OssApiService.class),
                        mock(UpyunApiService.class),
                        mock(StorageRemoteDeleteService.class),
                        new com.astral.storage.config.StorageProperties(),
                        json,
                        mock(WorkerCachePurgeService.class));
                genericManager = new FileManagerService(
                        files, genericFiles, folderPermissions, mock(StorageAuditService.class), json);
                folders = new StorageFolderService(
                        session.getMapper(StorageFolderMapper.class),
                        mock(StorageFolderConfigMapper.class),
                        mock(StorageFolderPermissionMapper.class),
                        mock(StoragePermissionConfigMapper.class),
                        mock(StorageConfigMapper.class),
                        files,
                        mock(StorageAuditService.class),
                        mock(UploadPolicyService.class),
                        mock(StorageTargetResolver.class),
                        mock(StorageUploadOperationMapper.class),
                        mock(LegacyUploadReceiptService.class));
            } catch (Exception failure) {
                admin.execute(String.format("DROP SCHEMA IF EXISTS %s CASCADE", SqlIdentifiers.requireSafe(schema)));
                throw new IllegalStateException(failure);
            }
        }

        String options(String bucket) {
            return json.writeValueAsString(Map.of(
                    "endpoint",
                    "http://127.0.0.1:" + server.getAddress().getPort(),
                    "bucket",
                    bucket,
                    "region",
                    "us-east-1",
                    "accessKeyId",
                    "fixture-access",
                    "secretAccessKey",
                    "secret-access"));
        }

        JobArtifactStorage.Upload begin() {
            return tx.execute(status -> {
                JobArtifactStorage.Upload upload = bridge.begin(request);
                jdbc.update(
                        "UPDATE job_artifact SET locator_json=?,storage_public_id=?,upload_ref=?,object_ref=? WHERE id=40",
                        json.writeValueAsString(upload),
                        upload.locator().storagePublicId(),
                        upload.uploadRef(),
                        upload.locator().objectKey());
                return upload;
            });
        }

        JobArtifactStorage.DeleteStatus delete(JobArtifactStorage.Locator locator) {
            tx.executeWithoutResult(status -> {
                jdbc.update("UPDATE job_artifact SET state='DELETING' WHERE id=40");
                bridge.beginDeletion(principal, locator);
            });
            return bridge.delete(principal, locator);
        }

        void persist(JobArtifactStorage.Upload original, JobArtifactStorage.Verified verified) {
            tx.executeWithoutResult(status -> {
                bridge.completeUpload(principal, verified);
                jdbc.update(
                        "UPDATE job_artifact SET locator_json=?,state='AVAILABLE' WHERE id=40",
                        json.writeValueAsString(
                                new JobArtifactStorage.Upload(original.uploadRef(), verified.locator(), true)));
            });
        }

        @Override
        public void close() {
            server.stop(0);
            admin.execute(String.format("DROP SCHEMA IF EXISTS %s CASCADE", SqlIdentifiers.requireSafe(schema)));
        }
    }
}
