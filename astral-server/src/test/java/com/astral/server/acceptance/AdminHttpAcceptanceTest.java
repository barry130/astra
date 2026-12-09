package com.astral.server.acceptance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.hutool.crypto.digest.BCrypt;
import com.astral.common.util.SqlIdentifiers;
import java.io.File;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import javax.crypto.Cipher;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperties;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Exercises the real application in a child JVM, keeping test configuration out of component scanning.
 * Requires disposable loopback fixtures and an empty Redis database 15, which is cleared during teardown.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperties({
    @EnabledIfSystemProperty(named = "audit.postgres.port", matches = "[0-9]+"),
    @EnabledIfSystemProperty(named = "audit.redis.port", matches = "[0-9]+")
})
class AdminHttpAcceptanceTest {
    private static final String AUTH = "/api/v1/all/auth";
    private static final String ROLE = "/api/v1/admin/system/role";
    private static final String SMS = "/api/v1/admin/system/sms/provider";
    private static final String USER = "/api/v1/admin/system/user";

    private static final String ADMIN_PASSWORD =
            "Ad" + UUID.randomUUID().toString().replace("-", "") + "!4c";

    private static final String FIXTURE_PASSWORD =
            "Fx" + UUID.randomUUID().toString().replace("-", "") + "!9a";

    private static final String REPLACEMENT_PASSWORD =
            "Rp" + UUID.randomUUID().toString().replace("-", "") + "!7b";

    private final JsonMapper json = JsonMapper.builder().build();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private Process application;
    private JdbcTemplate database;
    private LettuceConnectionFactory redis;
    private boolean ownsRedisDatabase;
    private String schema;
    private String origin;
    private Path runtime;
    private Session administrator;
    private int scenarioNumber;
    private String scenarioClientIp = "192.0.2.1";

    @BeforeEach
    void isolateScenarioClientRateLimits() {
        // Loopback is a trusted proxy in this disposable app; each scenario retains its own real quota.
        scenarioClientIp = "192.0.2." + ++scenarioNumber;
    }

    @BeforeAll
    void startIsolatedApplication() throws Exception {
        var redisConfig =
                new RedisStandaloneConfiguration("127.0.0.1", Integer.parseInt(System.getProperty("audit.redis.port")));
        redisConfig.setDatabase(15);
        redis = new LettuceConnectionFactory(redisConfig);
        redis.afterPropertiesSet();
        redis.start();
        try (var connection = redis.getConnection()) {
            assertEquals(
                    0L, connection.serverCommands().dbSize(), "HTTP acceptance requires an empty Redis database 15");
            ownsRedisDatabase = true;
        }
        schema = "http_acceptance_" + UUID.randomUUID().toString().replace("-", "");
        String databaseUrl = "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/"
                + SqlIdentifiers.requireSafe(System.getProperty("audit.postgres.database", "postgres"));
        String databaseUser = System.getProperty("audit.postgres.user", "astral_audit");
        database = new JdbcTemplate(new DriverManagerDataSource(databaseUrl, databaseUser, ""));
        database.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
        // Deferred binding triggers resolve helper functions in this isolated schema too.
        database = new JdbcTemplate(
                new DriverManagerDataSource(databaseUrl + "?currentSchema=" + schema, databaseUser, ""));
        Files.createDirectories(Path.of("target"));
        runtime = Files.createTempDirectory(Path.of("target").toAbsolutePath(), "http-acceptance-");
        int port;
        try (var reservation = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))) {
            port = reservation.getLocalPort();
        }
        origin = "http://127.0.0.1:" + port;
        // The application's own classpath only: nested test @Configuration classes are not application components.
        String classpath = Arrays.stream(
                        System.getProperty("surefire.test.class.path").split(File.pathSeparator))
                .map(Path::of)
                .filter(path -> !path.getFileName().toString().equals("test-classes"))
                .map(path -> path.toAbsolutePath().toString())
                .collect(Collectors.joining(File.pathSeparator));
        var process = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dastral.schema.sync-on-startup=false",
                "-cp",
                classpath,
                "com.astral.server.AstralApplication",
                "--server.address=127.0.0.1",
                "--server.port=" + port,
                "--spring.profiles.active=http-acceptance",
                "--spring.config.location=classpath:/application.yml",
                "--management.endpoint.health.probes.enabled=true",
                "--spring.datasource.url=" + databaseUrl + "?currentSchema=" + schema,
                "--spring.datasource.username=" + databaseUser,
                "--spring.datasource.password=",
                "--spring.flyway.schemas=" + schema,
                "--spring.flyway.default-schema=" + schema,
                "--spring.data.redis.host=127.0.0.1",
                "--spring.data.redis.port=" + System.getProperty("audit.redis.port"),
                "--spring.data.redis.password=",
                "--spring.data.redis.database=15",
                "--astral.auth.cookie-secure=false",
                "--astral.auth.cookie-same-site=Strict",
                "--astral.auth.rsa-key-path=./data/rsa-key.pair",
                "--astral.plugins.storage.upload-ticket-key=",
                "--astral.plugins.storage.origin-shared-secret=",
                "--astral.plugins.storage.download-signing-key=",
                "--astral.plugins.ai.secret-key=",
                "--astral.plugins.checkin.enabled=true");
        // Inherit only OS essentials, never a developer's application credentials or feature overrides.
        Set<String> osEnvironment =
                Set.of("SYSTEMROOT", "WINDIR", "PATH", "TEMP", "TMP", "HOME", "USERPROFILE", "LANG");
        process.environment().keySet().removeIf(key -> !osEnvironment.contains(key.toUpperCase(java.util.Locale.ROOT)));
        process.directory(runtime.toFile())
                .redirectErrorStream(true)
                .redirectOutput(runtime.resolve("application.log").toFile());
        application = process.start();
        Files.writeString(
                runtime.resolve("fixture.json"),
                json.writeValueAsString(Map.of(
                        "pid", application.pid(), "origin", origin, "schema", schema, "runtime", runtime.toString())));
        long deadline = System.nanoTime() + Duration.ofMinutes(2).toNanos();
        while (System.nanoTime() < deadline) {
            assertTrue(application.isAlive(), "Application exited; inspect " + runtime.resolve("application.log"));
            try {
                Reply readiness = request("GET", "/actuator/health/readiness", null, Map.of());
                if (readiness.status() == 200
                        && "UP".equals(readiness.body().path("status").asText())) {
                    assertReply(request("GET", AUTH + "/public-key", null, Map.of()), 200, 200);
                    assertEquals(
                            1,
                            database.update(
                                    "UPDATE sys_user SET password=? WHERE username=? AND user_type=?",
                                    BCrypt.hashpw(ADMIN_PASSWORD),
                                    "admin",
                                    "ADMIN"));
                    return;
                }
            } catch (java.io.IOException unavailable) {
                // Tomcat has not started listening yet.
            }
            Thread.sleep(200);
        }
        throw new AssertionError("Application startup timed out; inspect " + runtime.resolve("application.log"));
    }

    @AfterAll
    void stopIsolatedApplication() throws Exception {
        try {
            if (application != null) {
                application.destroy();
                if (!application.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)) {
                    application.destroyForcibly();
                    assertTrue(application.waitFor(10, java.util.concurrent.TimeUnit.SECONDS));
                }
            }
        } finally {
            http.close();
            try {
                if (database != null && schema != null) {
                    database.execute(
                            String.format("DROP SCHEMA IF EXISTS %s CASCADE", SqlIdentifiers.requireSafe(schema)));
                }
            } finally {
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
    }

    @Test
    void cookieLoginRestoresSessionAndLogoutRevokesIt() throws Exception {
        Reply anonymous = request("GET", AUTH + "/info", null, Map.of());
        assertReply(anonymous, 200, 401);
        assertEquals("AUTH001", anonymous.body().path("errorCode").asText());

        Session session = login("admin", ADMIN_PASSWORD);
        Reply restored = request("GET", AUTH + "/info", null, session.headers(false));
        assertReply(restored, 200, 200);
        assertEquals("admin", restored.body().path("data").path("username").asText());
        assertEquals(
                session.csrf(), restored.body().path("data").path("csrfToken").asText());
        assertFalse(restored.body().path("data").has("token"));

        Reply logout = request("POST", AUTH + "/logout", Map.of(), session.headers(true));
        assertReply(logout, 200, 200);
        assertTrue(logout.cookies().stream()
                .anyMatch(value -> value.startsWith("satoken=") && value.contains("Max-Age=0")));
        assertReply(request("GET", AUTH + "/info", null, session.headers(false)), 200, 401);
    }

    @Test
    void roleWritesRequireCsrfAndPreserveOmittedAndProtectedFields() throws Exception {
        Session admin = administrator();
        String code = "HTTP_PATCH";
        Map<String, Object> role =
                Map.of("roleCode", code, "roleName", "Original role", "sort", 7, "status", 1, "isSuper", 1);
        Reply missingCsrf = request("POST", ROLE, role, admin.headers(false));
        assertReply(missingCsrf, 200, 403);
        assertEquals("AUTH013", missingCsrf.body().path("errorCode").asText());
        assertFalse(readData(ROLE + "/all", admin).toString().contains(code));

        assertReply(request("POST", ROLE, role, admin.headers(true)), 200, 200);
        JsonNode created = find(readData(ROLE + "/all", admin), "roleCode", code);
        assertEquals(0, created.path("isSuper").asInt());
        String detail = ROLE + "/" + created.path("id").asLong();
        assertReply(
                request(
                        "PUT",
                        detail,
                        Map.of("roleName", "Updated role", "roleCode", "FORBIDDEN", "isSuper", 1),
                        admin.headers(true)),
                200,
                200);
        JsonNode updated = readData(detail, admin);
        assertEquals("Updated role", updated.path("roleName").asText());
        assertEquals(code, updated.path("roleCode").asText());
        assertEquals(0, updated.path("isSuper").asInt());
        assertEquals(7, updated.path("sort").asInt());
        assertEquals(1, updated.path("status").asInt());

        Reply invalid = request("PUT", detail, Map.of("roleName", "x".repeat(129)), admin.headers(true));
        assertReply(invalid, 200, 320);
        assertTrue(invalid.body().path("msg").asText().contains("roleName"));
        assertEquals(updated, readData(detail, admin));
    }

    @Test
    void smsPartialWritesPreserveConfigurationAndNeverExposeCredentials() throws Exception {
        Session admin = administrator();
        assertReply(
                request(
                        "POST",
                        SMS,
                        Map.of(
                                "providerName",
                                "HTTP SMS",
                                "providerType",
                                " mock ",
                                "accessSecret",
                                UUID.randomUUID().toString(),
                                "signName",
                                "Fixture",
                                "weight",
                                3,
                                "enabled",
                                1),
                        admin.headers(true)),
                200,
                200);
        JsonNode created = find(readData(SMS + "/page", admin).path("records"), "providerName", "HTTP SMS");
        assertEquals("MOCK", created.path("providerType").asText());
        assertFalse(created.hasNonNull("accessSecret"));
        String detail = SMS + "/" + created.path("id").asLong();
        assertFalse(readData(detail, admin).hasNonNull("accessSecret"));

        assertReply(request("PUT", detail, Map.of("enabled", 0), admin.headers(true)), 200, 200);
        JsonNode disabled = readData(detail, admin);
        assertEquals(0, disabled.path("enabled").asInt());
        assertEquals("HTTP SMS", disabled.path("providerName").asText());
        assertEquals("MOCK", disabled.path("providerType").asText());
        assertEquals("Fixture", disabled.path("signName").asText());
        assertEquals(3, disabled.path("weight").asInt());
        assertFalse(disabled.hasNonNull("accessSecret"));

        Reply blankSecret = request(
                "PUT", detail, Map.of("providerName", "Must not persist", "accessSecret", " "), admin.headers(true));
        assertReply(blankSecret, 200, 300);
        assertEquals("MAIL007", blankSecret.body().path("errorCode").asText());
        assertEquals(disabled, readData(detail, admin));
        Reply invalidType = request("PUT", detail, Map.of("providerType", "unknown"), admin.headers(true));
        assertReply(invalidType, 200, 300);
        assertEquals("SMS006", invalidType.body().path("errorCode").asText());
        assertEquals(disabled, readData(detail, admin));
    }

    @Test
    void permissionGrantsAndRevocationsApplyToTheExistingSession() throws Exception {
        Session admin = administrator();
        assertReply(request("GET", ROLE + "/all", null, Map.of()), 200, 401);
        assertReply(
                request("POST", ROLE, Map.of("roleCode", "HTTP_DELEGATE", "roleName", "Delegate"), admin.headers(true)),
                200,
                200);
        long roleId = find(readData(ROLE + "/all", admin), "roleCode", "HTTP_DELEGATE")
                .path("id")
                .asLong();
        long userId = createUser("http_delegate", "ADMIN", admin);
        assertReply(
                request("PUT", USER + "/" + userId + "/roles", Map.of("roleIds", List.of(roleId)), admin.headers(true)),
                200,
                200);
        Session delegated = login("http_delegate", FIXTURE_PASSWORD);
        assertReply(request("GET", ROLE + "/all", null, delegated.headers(false)), 200, 403);
        assertReply(
                request("PUT", ROLE + "/" + roleId, Map.of("roleName", "Denied"), delegated.headers(true)), 200, 403);
        assertEquals(
                "Delegate",
                readData(ROLE + "/" + roleId, admin).path("roleName").asText());

        List<Long> permissionIds = new ArrayList<>();
        for (JsonNode permission :
                readData("/api/v1/admin/system/permission/tree", admin).findParents("permissionCode")) {
            if (Set.of("admin:system:role:view", "admin:system:role:edit")
                    .contains(permission.path("permissionCode").asText())) {
                permissionIds.add(permission.path("id").asLong());
            }
        }
        assertEquals(2, permissionIds.size());
        assertReply(
                request(
                        "PUT",
                        ROLE + "/" + roleId + "/permissions",
                        Map.of("permissionIds", permissionIds),
                        admin.headers(true)),
                200,
                200);
        assertReply(request("GET", ROLE + "/all", null, delegated.headers(false)), 200, 200);
        assertReply(
                request(
                        "PUT",
                        ROLE + "/" + roleId,
                        Map.of("roleName", "Delegated change", "isSuper", 1),
                        delegated.headers(true)),
                200,
                200);
        assertEquals(
                "Delegated change",
                readData(ROLE + "/" + roleId, admin).path("roleName").asText());
        assertEquals(0, readData(ROLE + "/" + roleId, admin).path("isSuper").asInt());
        assertReply(
                request(
                        "POST",
                        ROLE,
                        Map.of("roleCode", "DENIED_ESCALATION", "roleName", "Forbidden"),
                        delegated.headers(true)),
                200,
                403);
        assertReply(
                request(
                        "PUT",
                        ROLE + "/" + roleId + "/permissions",
                        Map.of("permissionIds", permissionIds),
                        delegated.headers(true)),
                200,
                403);

        assertReply(
                request(
                        "PUT",
                        ROLE + "/" + roleId + "/permissions",
                        Map.of("permissionIds", List.of()),
                        admin.headers(true)),
                200,
                200);
        assertReply(request("GET", ROLE + "/all", null, delegated.headers(false)), 200, 403);
        assertReply(
                request("PUT", ROLE + "/" + roleId, Map.of("roleName", "Revoked"), delegated.headers(true)), 200, 403);
        assertEquals(
                "Delegated change",
                readData(ROLE + "/" + roleId, admin).path("roleName").asText());
        assertReply(request("GET", AUTH + "/info", null, delegated.headers(false)), 200, 200);
    }

    @Test
    void appIdentityCannotUseAdminRoutesEvenWithAnAssignedAdminRole() throws Exception {
        Session admin = administrator();
        long appId = createUser("http_app", "APP", admin);
        long superRoleId =
                find(readData(ROLE + "/all", admin), "isSuper", "1").path("id").asLong();
        assertReply(
                request(
                        "PUT",
                        USER + "/" + appId + "/roles",
                        Map.of("roleIds", List.of(superRoleId)),
                        admin.headers(true)),
                200,
                200);
        Reply login = request(
                "POST",
                "/api/v1/app/user/login",
                Map.of("username", "http_app", "password", FIXTURE_PASSWORD),
                Map.of());
        assertReply(login, 200, 200);
        String token = login.body().path("data").path("token").asText();
        assertFalse(token.isBlank());
        assertEquals(
                "APP", login.body().path("data").path("user").path("userType").asText());
        Reply denied = request("GET", ROLE + "/all", null, Map.of("satoken", token));
        assertReply(denied, 200, 403);
        assertEquals("COMMON005", denied.body().path("errorCode").asText());
        Reply deniedWrite = request(
                "POST", ROLE, Map.of("roleCode", "APP_FORBIDDEN", "roleName", "Forbidden"), Map.of("satoken", token));
        assertReply(deniedWrite, 200, 403);
        assertFalse(readData(ROLE + "/all", admin).toString().contains("APP_FORBIDDEN"));
        assertReply(request("POST", "/api/v1/app/user/logout", Map.of(), Map.of("satoken", token)), 200, 200);
    }

    @Test
    void invalidRequestsUseTheDocumentedTransportAndBusinessCodes() throws Exception {
        Session admin = administrator();
        assertError(requestJson("POST", ROLE, "{broken-json", admin.headers(true)), 200, 320, "COMMON002");
        assertError(
                request("POST", ROLE, Map.of("roleCode", "MISSING_NAME"), admin.headers(true)), 200, 320, "COMMON002");
        assertError(
                request(
                        "POST",
                        ROLE,
                        Map.of("roleCode", "LONG_NAME", "roleName", "x".repeat(129)),
                        admin.headers(true)),
                200,
                320,
                "COMMON002");
        assertError(request("GET", ROLE + "/page?pageNum=invalid", null, admin.headers(false)), 200, 320, "COMMON002");
        assertError(
                request("GET", "/api/v1/admin/system/dict/data/byCode", null, admin.headers(false)),
                200,
                320,
                "COMMON004");
        assertError(
                request("GET", "/api/v1/admin/http-acceptance-missing", null, admin.headers(false)),
                404,
                404,
                "COMMON003");
        assertError(request("DELETE", AUTH + "/public-key", null, admin.headers(true)), 405, 405, "COMMON008");
        String roles = readData(ROLE + "/all", admin).toString();
        assertFalse(roles.contains("MISSING_NAME"));
        assertFalse(roles.contains("LONG_NAME"));
    }

    @Test
    void userProfilePatchKeepsCredentialsIdentityAndOmittedFields() throws Exception {
        Session admin = administrator();
        long userId = createUser("http_profile", "ADMIN", admin);
        String detail = USER + "/" + userId;
        assertReply(
                request(
                        "PUT",
                        detail,
                        Map.of(
                                "nickname",
                                "Profile change",
                                "password",
                                REPLACEMENT_PASSWORD,
                                "userType",
                                "APP",
                                "status",
                                0),
                        admin.headers(true)),
                200,
                200);
        JsonNode updated = readData(detail, admin);
        assertEquals("http_profile", updated.path("username").asText());
        assertEquals("Profile change", updated.path("nickname").asText());
        assertEquals("ADMIN", updated.path("userType").asText());
        assertEquals(1, updated.path("status").asInt());
        assertFalse(updated.hasNonNull("password"));
        assertReply(
                request(
                        "PUT",
                        detail,
                        Map.of("nickname", "Must not persist", "phone", "1".repeat(33)),
                        admin.headers(true)),
                200,
                320);
        assertEquals(updated, readData(detail, admin));
        Session user = login("http_profile", FIXTURE_PASSWORD);
        assertEquals(
                "Profile change",
                readData(AUTH + "/info", user).path("nickname").asText());
    }

    @Test
    void jobSettingsUseVersionedWritesAndRejectGenericConfigurationBypass() throws Exception {
        Session admin = administrator();
        String path = "/api/v1/admin/job/settings";
        assertReply(request("GET", path, null, Map.of()), 200, 401);
        createUser("http_job_unprivileged", "ADMIN", admin);
        Session unprivileged = login("http_job_unprivileged", FIXTURE_PASSWORD);
        assertReply(request("GET", path, null, unprivileged.headers(false)), 200, 403);
        assertReply(request("GET", "/api/v1/admin/plugin/checkin/sites", null, unprivileged.headers(false)), 200, 403);
        JsonNode original = readData(path, admin);
        assertFalse(original.path("engine").path("dispatcherEnabled").asBoolean());
        var update = (tools.jackson.databind.node.ObjectNode) original.deepCopy();
        int version = update.remove("version").asInt();
        update.put("expectedVersion", version);
        ((tools.jackson.databind.node.ObjectNode) update.path("engine")).put("scanSeconds", 2);
        assertError(request("PUT", path, update, admin.headers(false)), 200, 403, "AUTH013");
        Reply saved = request("PUT", path, update, admin.headers(true));
        assertReply(saved, 200, 200);
        assertEquals(version + 1, saved.body().path("data").path("version").asInt());
        assertError(request("PUT", path, update, admin.headers(true)), 200, 300, "JOB_VERSION_CONFLICT");
        assertEquals(saved.body().path("data"), readData(path, admin));
        assertError(
                request(
                        "POST",
                        "/api/v1/admin/system/config",
                        Map.of("configKey", "job.settings.v1", "configName", "Forbidden bypass", "configValue", "{}"),
                        admin.headers(true)),
                200,
                300,
                "JOB_SETTINGS_MANAGED");
        Long id = database.queryForObject(
                "SELECT id FROM " + SqlIdentifiers.requireSafe(schema)
                        + ".sys_config WHERE config_key='job.settings.v1'",
                Long.class);
        assertError(
                request(
                        "PUT",
                        "/api/v1/admin/system/config/" + id,
                        Map.of("configKey", "ordinary.key", "configValue", "{}"),
                        admin.headers(true)),
                200,
                300,
                "JOB_SETTINGS_MANAGED");
        assertEquals(saved.body().path("data"), readData(path, admin));
        assertEquals(
                1,
                database.queryForObject(
                        "SELECT count(*) FROM " + SqlIdentifiers.requireSafe(schema)
                                + ".job_audit_event WHERE action='SETTINGS_SAVED'",
                        Integer.class));
    }

    @Test
    void checkinSiteAndWorkflowWritesPreserveVersionAndPublishedContent() throws Exception {
        Session admin = administrator();
        String base = "/api/v1/admin/plugin/checkin";
        Map<String, Object> site = Map.of(
                "siteCode",
                "http-checkin",
                "name",
                "HTTP fixture",
                "baseUrl",
                "https://checkin.example.invalid",
                "allowedOrigins",
                List.of("https://checkin.example.invalid"),
                "templateType",
                "BUTTON_REWARD",
                "executorType",
                "HTTP",
                "businessTimezone",
                "Asia/Shanghai",
                "dayResetAt",
                "00:00:00");
        assertError(request("POST", base + "/sites", site, admin.headers(false)), 200, 403, "AUTH013");
        Reply created = request("POST", base + "/sites", site, admin.headers(true));
        assertReply(created, 200, 200);
        long id = created.body().path("data").path("id").asLong();
        String sitePath = base + "/sites/" + id;
        assertTrue(id > 0);
        assertFalse(created.body().path("data").path("enabled").asBoolean());
        int version = created.body().path("data").path("version").asInt();
        var updatedSite = new java.util.LinkedHashMap<>(site);
        updatedSite.remove("siteCode");
        updatedSite.put("name", "Updated HTTP fixture");
        updatedSite.put("expectedVersion", version);
        assertReply(request("PUT", sitePath, updatedSite, admin.headers(true)), 200, 200);
        assertEquals("http-checkin", readData(sitePath, admin).path("siteCode").asText());
        assertReply(request("PUT", sitePath, updatedSite, admin.headers(true)), 200, 300);
        version++;
        assertReply(
                request("PATCH", sitePath, Map.of("expectedVersion", version, "enabled", true), admin.headers(true)),
                200,
                300);
        assertEquals(version, readData(sitePath, admin).path("version").asInt());
        JsonNode content = json.readTree("""
                {"schemaVersion":1,
                 "identity":{"path":"/profile/me","subjectPointer":"/subject"},
                 "today":{"path":"/checkin/today","subjectPointer":"/subject","datePointer":"/date","donePointer":"/done"},
                 "steps":[{"id":"submit","name":"Submit","type":"REQUEST","timeoutMs":8000,
                 "effect":"NON_IDEMPOTENT_WRITE","onFailure":"ABORT","method":"POST","url":"/api/checkin",
                 "role":"ACTION","resultPointer":"/ok","resultValue":true}]}
                """);
        Reply draft = request(
                "POST",
                sitePath + "/workflow-versions",
                Map.of("expectedSiteVersion", version, "executorType", "HTTP", "content", content),
                admin.headers(true));
        assertReply(draft, 200, 200);
        long workflowId = draft.body().path("data").path("id").asLong();
        String workflowPath = base + "/workflow-versions/" + workflowId;
        version++;
        Reply validation = request("POST", workflowPath + "/validate", null, admin.headers(true));
        assertReply(validation, 200, 200);
        assertTrue(validation.body().path("data").path("valid").asBoolean());
        assertReply(
                request("POST", workflowPath + "/publish", Map.of("expectedSiteVersion", version), admin.headers(true)),
                200,
                200);
        assertEquals(
                workflowId,
                readData(sitePath, admin).path("publishedWorkflowId").asLong());
        JsonNode published = readData(workflowPath, admin);
        assertEquals("PUBLISHED", published.path("state").asText());
        assertReply(
                request("POST", workflowPath + "/publish", Map.of("expectedSiteVersion", version), admin.headers(true)),
                200,
                300);
        assertEquals(published, readData(workflowPath, admin));
        assertEquals(version + 1, readData(sitePath, admin).path("version").asInt());
        version++;
        assertReply(
                request("PATCH", sitePath, Map.of("expectedVersion", version, "enabled", true), admin.headers(true)),
                200,
                200);
        assertTrue(readData(sitePath, admin).path("enabled").asBoolean());
        assertEquals(version + 1, readData(sitePath, admin).path("version").asInt());
    }

    @Test
    void checkinAccountWritesPreserveOwnershipAndRejectStaleOrUnverifiedChanges() throws Exception {
        Session admin = administrator();
        String base = "/api/v1/admin/plugin/checkin";
        Reply site = request(
                "POST",
                base + "/sites",
                Map.of(
                        "siteCode",
                        "http-account-site",
                        "name",
                        "Account HTTP fixture",
                        "baseUrl",
                        "https://account.example.invalid",
                        "allowedOrigins",
                        List.of("https://account.example.invalid"),
                        "templateType",
                        "BUTTON_REWARD",
                        "executorType",
                        "HTTP",
                        "businessTimezone",
                        "Asia/Shanghai",
                        "dayResetAt",
                        "00:00:00"),
                admin.headers(true));
        assertReply(site, 200, 200);
        String siteId = site.body().path("data").path("id").asText();
        Map<String, Object> input = Map.of(
                "siteId",
                siteId,
                "label",
                "HTTP account",
                "expectedSubject",
                "fixture-subject",
                "authType",
                "COOKIE_IMPORT",
                "siteAdapterType",
                "HTTP_COOKIE",
                "useProxyPool",
                false,
                "enabled",
                false,
                "expectedSiteVersion",
                site.body().path("data").path("version").asInt());
        assertError(request("POST", base + "/accounts", input, admin.headers(false)), 200, 403, "AUTH013");
        createUser("http_checkin_unprivileged", "ADMIN", admin);
        Session unprivileged = login("http_checkin_unprivileged", FIXTURE_PASSWORD);
        assertReply(request("POST", base + "/accounts", input, unprivileged.headers(true)), 200, 403);
        var premature = new java.util.LinkedHashMap<>(input);
        premature.put("enabled", true);
        assertReply(request("POST", base + "/accounts", premature, admin.headers(true)), 200, 300);
        Reply created = request("POST", base + "/accounts", input, admin.headers(true));
        assertReply(created, 200, 200);
        JsonNode account = created.body().path("data");
        long accountId = account.path("id").asLong();
        long definitionId = account.path("jobDefinitionId").asLong();
        String path = base + "/accounts/" + accountId;
        assertTrue(accountId > 0 && definitionId > 0);
        assertTrue(readData(path + "/authorizations/active", admin).isNull());
        assertReply(request("GET", path + "/authorizations/active", null, unprivileged.headers(false)), 200, 403);
        assertError(
                request(
                        "POST",
                        path + "/authorizations",
                        Map.of("requestId", " ", "expectedVersion", 1),
                        admin.headers(true)),
                200,
                320,
                "COMMON002");
        assertError(
                request(
                        "POST",
                        path + "/session/refresh",
                        Map.of("requestId", "http-refresh", "expectedVersion", 1),
                        admin.headers(false)),
                200,
                403,
                "AUTH013");
        assertReply(
                request(
                        "POST",
                        path + "/authorizations",
                        Map.of("requestId", "http-cookie-auth", "expectedVersion", 1),
                        admin.headers(true)),
                200,
                300);
        assertFalse(account.path("enabled").asBoolean());
        assertFalse(account.path("hasCookie").asBoolean());
        assertEquals("UNVERIFIED", account.path("sessionHealth").asText());
        assertFalse(account.has("cookieJarCipher"));
        assertFalse(account.has("accessTokenCipher"));
        assertEquals(
                1,
                database.queryForObject(
                        "SELECT COUNT(*) FROM " + SqlIdentifiers.requireSafe(schema)
                                + ".job_definition WHERE id=? AND owner_namespace='checkin' AND status='DRAFT' "
                                + "AND job_code=? AND params_json::jsonb ->> 'accountId'=?",
                        Integer.class,
                        definitionId,
                        "account:" + accountId,
                        Long.toString(accountId)));
        assertEquals(
                1,
                database.queryForObject(
                        "SELECT max_concurrent FROM " + SqlIdentifiers.requireSafe(schema)
                                + ".job_resource WHERE resource_key=?",
                        Integer.class,
                        "checkin:account:" + accountId));
        Map<String, Object> update = Map.of(
                "label",
                "Updated HTTP account",
                "expectedSubject",
                "fixture-subject",
                "authType",
                "COOKIE_IMPORT",
                "siteAdapterType",
                "HTTP_COOKIE",
                "useProxyPool",
                false,
                "enabled",
                false,
                "expectedVersion",
                account.path("version").asInt());
        assertReply(request("PUT", path, update, admin.headers(true)), 200, 200);
        JsonNode saved = readData(path, admin);
        assertEquals("Updated HTTP account", saved.path("label").asText());
        assertEquals(definitionId, saved.path("jobDefinitionId").asLong());
        assertReply(request("PUT", path, update, admin.headers(true)), 200, 300);
        assertEquals(saved, readData(path, admin));
        int version = saved.path("version").asInt();
        assertReply(
                request("PATCH", path, Map.of("expectedVersion", version, "enabled", true), admin.headers(true)),
                200,
                300);
        assertEquals(saved, readData(path, admin));
        assertReply(
                request("PATCH", path, Map.of("expectedVersion", version, "enabled", false), admin.headers(true)),
                200,
                200);
        version++;
        assertReply(
                request(
                        "POST",
                        path + "/archive",
                        Map.of("expectedVersion", version - 1, "reason", "HTTP regression"),
                        admin.headers(true)),
                200,
                300);
        Reply archived = request(
                "POST",
                path + "/archive",
                Map.of("expectedVersion", version, "reason", "HTTP regression"),
                admin.headers(true));
        assertReply(archived, 200, 200);
        assertEquals(version + 1, archived.body().path("data").path("version").asInt());
        assertEquals(
                "REVOKED", archived.body().path("data").path("sessionHealth").asText());
        assertFalse(archived.body().path("data").path("enabled").asBoolean());
        assertEquals(
                "ARCHIVED",
                database.queryForObject(
                        "SELECT status FROM " + SqlIdentifiers.requireSafe(schema) + ".job_definition WHERE id=?",
                        String.class,
                        definitionId));
        assertEquals(
                1,
                database.queryForObject(
                        "SELECT COUNT(*) FROM " + SqlIdentifiers.requireSafe(schema)
                                + ".job_audit_event WHERE namespace='checkin' AND target_type='ACCOUNT' AND target_ref=? AND action='UPDATE'",
                        Integer.class,
                        Long.toString(accountId)));
        assertEquals(
                1,
                database.queryForObject(
                        "SELECT COUNT(*) FROM " + SqlIdentifiers.requireSafe(schema)
                                + ".job_audit_event WHERE namespace='checkin' AND target_type='ACCOUNT' AND target_ref=? AND action='ARCHIVE'",
                        Integer.class,
                        Long.toString(accountId)));
    }

    @Test
    void sourceRetryUsesFrozenExecutionAndReplaysThroughTheRealHttpBoundary() throws Exception {
        Session admin = administrator();
        String base = "/api/v1/admin/plugin/checkin";
        assertFalse(readData("/api/v1/admin/job/settings", admin)
                .path("engine")
                .path("dispatcherEnabled")
                .asBoolean());
        Reply site = request(
                "POST",
                base + "/sites",
                Map.of(
                        "siteCode",
                        "http-retry-site",
                        "name",
                        "Retry HTTP fixture",
                        "baseUrl",
                        "https://retry.example.invalid",
                        "allowedOrigins",
                        List.of("https://retry.example.invalid"),
                        "templateType",
                        "BUTTON_REWARD",
                        "executorType",
                        "HTTP",
                        "businessTimezone",
                        "UTC",
                        "dayResetAt",
                        "00:00:00"),
                admin.headers(true));
        assertReply(site, 200, 200);
        String siteId = site.body().path("data").path("id").asText();
        Reply created = request(
                "POST",
                base + "/accounts",
                Map.of(
                        "siteId",
                        siteId,
                        "label",
                        "HTTP retry account",
                        "expectedSubject",
                        "fixture-subject",
                        "authType",
                        "COOKIE_IMPORT",
                        "siteAdapterType",
                        "HTTP_COOKIE",
                        "useProxyPool",
                        false,
                        "enabled",
                        false,
                        "expectedSiteVersion",
                        site.body().path("data").path("version").asInt()),
                admin.headers(true));
        assertReply(created, 200, 200);
        long accountId = created.body().path("data").path("id").asLong();
        long definitionId = created.body().path("data").path("jobDefinitionId").asLong();
        String tables = SqlIdentifiers.requireSafe(schema) + ".";
        long sourceId = 900101L;
        java.time.Instant businessEnd = java.time.Instant.now().plusSeconds(1800);
        Map<String, Object> policy = com.astral.job.config.JobPolicyRules.defaults();
        var frozen = new java.util.LinkedHashMap<String, Object>();
        frozen.put("accountId", Long.toString(accountId));
        frozen.put("siteId", siteId);
        frozen.put("handlerType", "CHECKIN");
        frozen.put("ownerNamespace", "checkin");
        frozen.put("executorType", "HTTP");
        frozen.put("parameters", Map.of("accountId", Long.toString(accountId)));
        frozen.put("policy", policy);
        frozen.put("businessRunBefore", businessEnd.toString());
        frozen.put("workflowHash", "frozen-historical-workflow");
        String snapshot = json.writeValueAsString(frozen);
        // A retained terminal execution is the fixture; the dispatcher stays disabled throughout this HTTP test.
        database.update("UPDATE " + tables + "job_definition SET status='ACTIVE' WHERE id=?", definitionId);
        database.update(
                "INSERT INTO " + tables + "job_execution(id,definition_id,execution_key,dedup_kind,source,"
                        + "scheduled_for,available_at,deadline_at,state,definition_version,snapshot_json,business_date,"
                        + "retention_snapshot_json,create_time,update_time,finished_at) VALUES(?,?,?,'MANUAL','MANUAL',"
                        + "CURRENT_TIMESTAMP AT TIME ZONE 'UTC',CURRENT_TIMESTAMP AT TIME ZONE 'UTC',?,'CANCELLED',1,?,"
                        + "(CURRENT_TIMESTAMP AT TIME ZONE 'UTC')::date,?,CURRENT_TIMESTAMP AT TIME ZONE 'UTC',"
                        + "CURRENT_TIMESTAMP AT TIME ZONE 'UTC',CURRENT_TIMESTAMP AT TIME ZONE 'UTC')",
                sourceId,
                definitionId,
                "MANUAL:" + definitionId + ":http-original:" + UUID.randomUUID(),
                java.time.LocalDateTime.ofInstant(businessEnd, java.time.ZoneOffset.UTC),
                snapshot,
                json.writeValueAsString(policy.get("retention")));
        String path = "/api/v1/admin/job/executions/" + sourceId + "/retry";
        Map<String, Object> command = Map.of(
                "requestId", "http-rerun", "expectedVersion", 1, "snapshotMode", "SOURCE", "reason", "HTTP rerun");
        assertError(request("POST", path, command, admin.headers(false)), 200, 403, "AUTH013");
        createUser("http_retry_unprivileged", "ADMIN", admin);
        Session unprivileged = login("http_retry_unprivileged", FIXTURE_PASSWORD);
        assertReply(request("POST", path, command, unprivileged.headers(true)), 200, 403);
        assertReply(
                request(
                        "POST",
                        path,
                        Map.of("requestId", "bad-mode", "expectedVersion", 1, "snapshotMode", "LATEST"),
                        admin.headers(true)),
                200,
                320);
        assertError(
                request("POST", path, Map.of("requestId", "stale-version", "expectedVersion", 2), admin.headers(true)),
                200,
                300,
                "JOB_VERSION_CONFLICT");
        assertError(
                request("POST", path, Map.of("requestId", "http-original", "expectedVersion", 1), admin.headers(true)),
                200,
                300,
                "NEW_REQUEST_ID_REQUIRED");
        Reply first = request("POST", path, command, admin.headers(true));
        assertReply(first, 200, 200);
        JsonNode receipt = first.body().path("data");
        assertFalse(receipt.path("duplicateRequest").asBoolean());
        long childId = receipt.path("executionId").asLong();
        assertTrue(childId != sourceId);
        assertEquals(
                snapshot,
                database.queryForObject(
                        "SELECT snapshot_json FROM " + tables + "job_execution WHERE id=?", String.class, childId));
        assertEquals(
                Long.toString(sourceId),
                readData("/api/v1/admin/job/executions/" + childId, admin)
                        .path("retryOfExecutionId")
                        .asText());
        assertError(
                request(
                        "POST",
                        "/api/v1/admin/job/definitions/" + definitionId + "/executions",
                        Map.of("requestId", "http-rerun", "expectedVersion", 1),
                        admin.headers(true)),
                200,
                300,
                "JOB_REQUEST_ID_CONFLICT");
        database.update("UPDATE " + tables + "job_execution SET version=version+1 WHERE id=?", sourceId);
        database.update("UPDATE " + tables + "job_definition SET status='PAUSED' WHERE id=?", definitionId);
        var repeated = new java.util.LinkedHashMap<>(command);
        repeated.put("reason", "Different explanatory text must not create another execution");
        Reply replay = request("POST", path, repeated, admin.headers(true));
        assertReply(replay, 200, 200);
        assertTrue(replay.body().path("data").path("duplicateRequest").asBoolean());
        assertEquals(receipt.path("executionId"), replay.body().path("data").path("executionId"));
        assertEquals(
                1,
                database.queryForObject(
                        "SELECT COUNT(*) FROM " + tables + "job_execution WHERE retry_of_execution_id=?",
                        Integer.class,
                        sourceId));
        assertEquals(
                1,
                database.queryForObject(
                        "SELECT COUNT(*) FROM " + tables + "job_audit_event WHERE action='RERUN' AND target_ref=?",
                        Integer.class,
                        Long.toString(sourceId)));
    }

    @Test
    void checkinProviderConfigurationUsesFullDetailVersioningAndIndependentClear() throws Exception {
        Session admin = administrator();
        String base = "/api/v1/admin/plugin/checkin/providers";
        var input = new java.util.LinkedHashMap<String, Object>();
        input.put("providerCode", "http-provider");
        input.put("name", "HTTP provider fixture");
        input.put("adapterType", "RFC8628");
        input.put("issuer", "https://provider.example.invalid");
        input.put("deviceEndpoint", "https://provider.example.invalid/oauth/device?audience=checkin");
        input.put("tokenEndpoint", "https://provider.example.invalid/oauth/token");
        input.put("clientId", "http-fixture-client");
        input.put("scopes", List.of("profile", "offline_access"));
        input.put("deviceFlow", true);
        input.put("enabled", false);
        assertError(request("POST", base, input, admin.headers(false)), 200, 403, "AUTH013");
        createUser("http_provider_unprivileged", "ADMIN", admin);
        Session restricted = login("http_provider_unprivileged", FIXTURE_PASSWORD);
        assertReply(request("POST", base, input, restricted.headers(true)), 200, 403);
        Reply created = request("POST", base, input, admin.headers(true));
        assertReply(created, 200, 200);
        JsonNode provider = created.body().path("data");
        String path = base + "/" + provider.path("id").asText();
        assertEquals(provider, readData(path, admin));
        assertEquals(
                input.get("deviceEndpoint"), provider.path("deviceEndpoint").asText());
        assertFalse(provider.path("hasClientSecret").asBoolean());
        assertFalse(provider.has("clientSecretCipher"));
        assertFalse(provider.has("clientSecret"));
        assertReply(request("POST", base, input, admin.headers(true)), 200, 300);
        input.remove("providerCode");
        input.put("clientId", "updated-http-client");
        input.put("clientSecret", " ");
        input.put("expectedVersion", provider.path("version").asInt());
        Reply updated = request("PUT", path, input, admin.headers(true));
        assertReply(updated, 200, 200);
        assertEquals(2, updated.body().path("data").path("version").asInt());
        assertEquals(
                "updated-http-client", readData(path, admin).path("clientId").asText());
        assertReply(request("PUT", path, input, admin.headers(true)), 200, 300);
        assertReply(
                request("POST", path + "/clear-client-secret", Map.of("expectedVersion", 2), admin.headers(true)),
                200,
                200);
        assertEquals(3, readData(path, admin).path("version").asInt());
        assertFalse(readData(path, admin).path("hasClientSecret").asBoolean());
        assertReply(
                request("POST", path + "/clear-client-secret", Map.of("expectedVersion", 2), admin.headers(true)),
                200,
                300);
        assertEquals(
                3,
                database.queryForObject(
                        "SELECT COUNT(*) FROM " + SqlIdentifiers.requireSafe(schema)
                                + ".job_audit_event WHERE namespace='checkin' AND target_type='PROVIDER' AND target_ref=?",
                        Integer.class,
                        provider.path("id").asText()));
    }

    @Test
    void jobOperationsReadsExposeBoundedSafeViewsAndValidateCommands() throws Exception {
        Session admin = administrator();
        String base = "/api/v1/admin/job";
        assertTrue(readData(base + "/overview", admin).isObject());
        assertTrue(readData(base + "/nodes", admin).isArray());
        for (String resource : List.of("circuits", "audit-events", "event-deliveries")) {
            JsonNode page = readData(base + "/" + resource + "?pageNum=1&pageSize=10", admin);
            assertTrue(page.path("records").isArray());
            assertTrue(page.path("records").size() <= 10);
            assertTrue(page.path("total").asLong(-1) >= 0);
        }
        assertError(request("GET", base + "/circuits?pageSize=101", null, admin.headers(false)), 200, 320, "COMMON002");
        assertError(
                request(
                        "POST",
                        base + "/circuits/1/reset",
                        Map.of("requestId", "http-invalid-reset", "reason", "validation"),
                        admin.headers(true)),
                200,
                320,
                "COMMON002");
        assertError(
                request(
                        "POST",
                        base + "/event-deliveries/1/replay",
                        Map.of("requestId", " ", "expectedVersion", 1, "reason", "validation"),
                        admin.headers(true)),
                200,
                320,
                "COMMON002");
        createUser("http_monitor_unprivileged", "ADMIN", admin);
        Session restricted = login("http_monitor_unprivileged", FIXTURE_PASSWORD);
        assertReply(request("GET", base + "/overview", null, restricted.headers(false)), 200, 403);
        assertReply(request("GET", base + "/audit-events", null, restricted.headers(false)), 200, 403);
    }

    @Test
    void recommendationIngestionAndDailyFmUseAuthenticatedAccountsAndSharedCatalog() throws Exception {
        String app = "/api/v1/app/recommend", management = "/api/v1/admin/qt/recommend";
        Session admin = administrator();
        assertReply(request("GET", app + "/daily", null, Map.of()), 200, 401);
        long uid = createUser("http_rec_listener", "APP", admin);
        long peer = createUser("http_rec_peer", "APP", admin);
        assertReply(
                request(
                        "POST",
                        ROLE,
                        Map.of("roleCode", "HTTP_REC", "roleName", "Recommendation test"),
                        admin.headers(true)),
                200,
                200);
        long role = find(readData(ROLE + "/all", admin), "roleCode", "HTTP_REC")
                .path("id")
                .asLong();
        List<Long> permissions = new ArrayList<>();
        for (JsonNode permission :
                readData("/api/v1/admin/system/permission/tree", admin).findParents("permissionCode"))
            if (Set.of("user:qt:recommend:write", "user:qt:recommend:read")
                    .contains(permission.path("permissionCode").asText()))
                permissions.add(permission.path("id").asLong());
        assertEquals(2, permissions.size());
        assertReply(
                request(
                        "PUT",
                        ROLE + "/" + role + "/permissions",
                        Map.of("permissionIds", permissions),
                        admin.headers(true)),
                200,
                200);
        for (long user : List.of(uid, peer))
            assertReply(
                    request("PUT", USER + "/" + user + "/roles", Map.of("roleIds", List.of(role)), admin.headers(true)),
                    200,
                    200);
        Reply login = request(
                "POST",
                "/api/v1/app/user/login",
                Map.of("username", "http_rec_listener", "password", FIXTURE_PASSWORD),
                Map.of());
        assertReply(login, 200, 200);
        Map<String, String> headers = Map.of(
                "Authorization",
                "Bearer " + login.body().path("data").path("token").asText());
        Reply peerLogin = request(
                "POST",
                "/api/v1/app/user/login",
                Map.of("username", "http_rec_peer", "password", FIXTURE_PASSWORD),
                Map.of());
        assertReply(peerLogin, 200, 200);
        Map<String, String> peerHeaders = Map.of(
                "Authorization",
                "Bearer " + peerLogin.body().path("data").path("token").asText());
        assertReply(
                request(
                        "GET",
                        management + "/overview",
                        null,
                        Map.of(
                                "satoken",
                                login.body().path("data").path("token").asText())),
                200,
                403);
        var at = java.time.Instant.now().minusSeconds(86400 * 3);
        List<Map<String, Object>> plays = new ArrayList<>(), tracks = new ArrayList<>(), reports = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            String id = "http-track-" + i;
            plays.add(Map.of(
                    "eventId",
                    "event-" + i,
                    "platform",
                    "qq",
                    "trackId",
                    id,
                    "startedAt",
                    at.minusSeconds(60).toString(),
                    "endedAt",
                    at.toString(),
                    "listenedMs",
                    45000,
                    "endReason",
                    "user_next",
                    "playSource",
                    "manual"));
            tracks.add(Map.of(
                    "platform", "qq", "trackId", id, "title", "HTTP Song " + i, "artists", List.of("Artist " + i)));
            reports.add(Map.of(
                    "reportId",
                    "report-" + i,
                    "platform",
                    "qq",
                    "trackId",
                    id,
                    "analyzedAt",
                    at.toString(),
                    "style",
                    Map.of("source", "tag", "candidates", List.of(Map.of("value", "rock", "score", .8)))));
        }
        Map<String, Object> batch = Map.of(
                "schemaVersion",
                2,
                "batchId",
                "batch-http",
                "installationId",
                "http-device",
                "timeZone",
                "Asia/Shanghai",
                "sentAt",
                java.time.Instant.now().toString(),
                "plays",
                plays,
                "tracks",
                tracks,
                "featureReports",
                reports);
        Reply first = request("POST", app + "/listens/batch", batch, peerHeaders);
        assertReply(first, 200, 200);
        assertEquals(
                "accepted",
                first.body().path("data").path("plays").get(0).path("status").asText());
        Reply duplicate = request("POST", app + "/listens/batch", batch, peerHeaders);
        assertReply(duplicate, 200, 200);
        assertEquals(
                "duplicate",
                duplicate
                        .body()
                        .path("data")
                        .path("plays")
                        .get(0)
                        .path("status")
                        .asText());
        Map<String, Object> own = Map.of(
                "schemaVersion",
                2,
                "batchId",
                "own-http",
                "installationId",
                "http-device",
                "timeZone",
                "Asia/Shanghai",
                "sentAt",
                java.time.Instant.now().toString(),
                "plays",
                List.of(plays.getFirst()),
                "tracks",
                List.of(tracks.getFirst()),
                "featureReports",
                List.of(Map.of("reportId", "bad", "source", "server")));
        Reply ownReply = request("POST", app + "/listens/batch", own, headers);
        assertReply(ownReply, 200, 200);
        assertEquals(
                "accepted",
                ownReply.body().path("data").path("plays").get(0).path("status").asText());
        assertEquals(
                "rejected",
                ownReply.body()
                        .path("data")
                        .path("featureReports")
                        .get(0)
                        .path("status")
                        .asText());
        JsonNode analysis = readData(management + "/users/" + uid + "/analysis", admin);
        assertEquals(1, analysis.path("history").size());
        assertEquals(1, analysis.path("history").get(0).path("plays").asInt());
        Map<String, Object> statusRequest = Map.of(
                "items", List.of(Map.of("platform", "qq", "trackId", "http-track-0", "reportId", "recovery-http")));
        assertReply(request("POST", app + "/features/status", statusRequest, Map.of()), 200, 401);
        Reply beforeRecovery = request("POST", app + "/features/status", statusRequest, headers);
        assertReply(beforeRecovery, 200, 200);
        assertTrue(beforeRecovery.body().path("data").get(0).path("qualified").asBoolean());
        assertFalse(beforeRecovery.body().path("data").get(0).path("received").asBoolean());
        Map<String, Object> recoveredFeature = Map.of(
                "reportId",
                "recovery-http",
                "platform",
                "qq",
                "trackId",
                "http-track-0",
                "analyzedAt",
                at.toString(),
                "featureVersion",
                "acoustic-v1",
                "sample",
                Map.of("offsetMs", 8000, "durationMs", 6400, "sampleRateHz", 16000),
                "style",
                Map.of("candidates", List.of()),
                "bpm",
                Map.of("value", 124, "source", "dsp", "score", .8),
                "acoustic",
                Map.of(
                        "rms",
                        .12,
                        "centroidHz",
                        2300,
                        "beatStrength",
                        .7,
                        "crestFactor",
                        3.8,
                        "flatness",
                        .16,
                        "onsetRate",
                        2.1));
        Map<String, Object> recovery = Map.of(
                "schemaVersion",
                2,
                "batchId",
                "recovery-batch",
                "installationId",
                "http-device",
                "timeZone",
                "Asia/Shanghai",
                "sentAt",
                java.time.Instant.now().toString(),
                "plays",
                List.of(),
                "featureReports",
                List.of(recoveredFeature));
        Reply recovered = request("POST", app + "/listens/batch", recovery, headers);
        assertReply(recovered, 200, 200);
        assertEquals(
                "accepted",
                recovered
                        .body()
                        .path("data")
                        .path("featureReports")
                        .get(0)
                        .path("status")
                        .asText());
        Reply recoveredStatus = request("POST", app + "/features/status", statusRequest, headers);
        assertReply(recoveredStatus, 200, 200);
        assertTrue(recoveredStatus.body().path("data").get(0).path("received").asBoolean());
        assertFalse(request("POST", app + "/features/status", statusRequest, peerHeaders)
                .body()
                .path("data")
                .get(0)
                .path("received")
                .asBoolean());
        JsonNode recoveredAnalysis = readData(management + "/users/" + uid + "/analysis", admin);
        assertEquals(1, recoveredAnalysis.path("history").get(0).path("plays").asInt());
        assertEquals(
                "mid",
                recoveredAnalysis
                        .path("history")
                        .get(0)
                        .path("song")
                        .path("analysis")
                        .path("tempoBand")
                        .asText());
        assertFalse("unknown"
                .equals(recoveredAnalysis
                        .path("history")
                        .get(0)
                        .path("song")
                        .path("analysis")
                        .path("energy")
                        .asText()));
        assertReply(request("POST", app + "/features/status", Map.of("items", List.of()), headers), 200, 320);
        Reply daily = request("GET", app + "/daily?platforms=qq&limit=5", null, headers);
        assertReply(daily, 200, 200);
        assertReply(request("GET", app + "/daily?limit=wrong", null, headers), 200, 320);
        assertReply(request("POST", app + "/fm", Map.of("limit", "wrong"), headers), 200, 320);
        assertEquals(5, daily.body().path("data").path("items").size());
        assertEquals("heart", daily.body().path("data").path("taste").asText());
        assertReply(request("GET", app + "/daily?taste=invalid", null, headers), 200, 320);
        for (String taste : List.of("heart", "familiar", "explore")) {
            Reply selected = request("GET", app + "/daily?platforms=qq&limit=5&taste=" + taste, null, headers);
            assertReply(selected, 200, 200);
            assertEquals(taste, selected.body().path("data").path("taste").asText());
            Reply preview = request(
                    "POST",
                    management + "/users/" + uid + "/preview",
                    Map.of("taste", taste, "limit", 5),
                    admin.headers(true));
            assertReply(preview, 200, 200);
            assertEquals(taste, preview.body().path("data").path("taste").asText());
            if ("explore".equals(taste))
                for (JsonNode item : selected.body().path("data").path("items"))
                    assertFalse(item.path("artists").toString().contains("Artist 0"));
        }
        assertEquals(
                daily.body().path("data"),
                request("GET", app + "/daily?platforms=qq&limit=5", null, headers)
                        .body()
                        .path("data"));
        assertFalse(daily.body().toString().contains("url"));
        Map<String, Object> fm = Map.of("requestId", "fm-http", "platforms", List.of("qq"), "limit", 2);
        Reply fm1 = request("POST", app + "/fm", fm, headers);
        assertReply(fm1, 200, 200);
        assertEquals(
                fm1.body().path("data"),
                request("POST", app + "/fm", fm, headers).body().path("data"));
        assertReply(
                request(
                        "POST",
                        app + "/fm",
                        Map.of("requestId", "fm-http", "platforms", List.of("qq"), "limit", 2, "taste", "explore"),
                        headers),
                200,
                320);
        for (String taste : List.of("familiar", "explore")) {
            Reply next = request(
                    "POST", app + "/fm", Map.of("requestId", "fm-http-" + taste, "taste", taste, "limit", 2), headers);
            assertReply(next, 200, 200);
            assertEquals(taste, next.body().path("data").path("taste").asText());
        }
        assertReply(request("GET", management + "/catalog", null, admin.headers(false)), 200, 200);
        assertReply(request("GET", management + "/rules", null, admin.headers(false)), 200, 200);
        // Removing write permission from the existing session must block uploads, including replays.
        assertReply(
                request(
                        "PUT",
                        ROLE + "/" + role + "/permissions",
                        Map.of("permissionIds", List.of()),
                        admin.headers(true)),
                200,
                200);
        Reply revoked = request("POST", app + "/listens/batch", own, headers);
        assertReply(revoked, 200, 403);
        assertEquals("COMMON005", revoked.body().path("errorCode").asText());
        assertReply(request("POST", app + "/features/status", statusRequest, headers), 200, 403);
    }

    private long createUser(String username, String type, Session admin) throws Exception {
        assertReply(
                request(
                        "POST",
                        USER,
                        Map.of("username", username, "password", FIXTURE_PASSWORD, "userType", type, "status", 1),
                        admin.headers(true)),
                200,
                200);
        JsonNode user =
                find(readData(USER + "/page?username=" + username, admin).path("records"), "username", username);
        assertFalse(user.hasNonNull("password"));
        return user.path("id").asLong();
    }

    private Session administrator() throws Exception {
        if (administrator == null) {
            administrator = login("admin", ADMIN_PASSWORD);
        }
        return administrator;
    }

    private JsonNode readData(String path, Session session) throws Exception {
        Reply reply = request("GET", path, null, session.headers(false));
        assertReply(reply, 200, 200);
        return reply.body().path("data");
    }

    private static JsonNode find(JsonNode records, String field, String value) {
        for (JsonNode record : records) {
            if (value.equals(record.path(field).asText())) {
                return record;
            }
        }
        throw new AssertionError("Expected record not returned: " + field + "=" + value);
    }

    private Session login(String username, String password) throws Exception {
        Reply key = request("GET", AUTH + "/public-key", null, Map.of());
        assertReply(key, 200, 200);
        byte[] encoded = Base64.getDecoder()
                .decode(key.body().path("data").path("publicKey").asText());
        var publicKey = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(encoded));
        Cipher cipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
        cipher.init(
                Cipher.ENCRYPT_MODE,
                publicKey,
                new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT));
        String encrypted =
                Base64.getEncoder().encodeToString(cipher.doFinal(password.getBytes(StandardCharsets.UTF_8)));
        Reply login = request("POST", AUTH + "/login", Map.of("username", username, "password", encrypted), Map.of());
        assertReply(login, 200, 200);
        assertTrue(login.cookies().stream()
                .anyMatch(value -> value.startsWith("satoken=")
                        && value.contains("HttpOnly")
                        && value.contains("SameSite=Strict")));
        String cookies =
                login.cookies().stream().map(value -> value.split(";", 2)[0]).collect(Collectors.joining("; "));
        return new Session(cookies, login.body().path("data").path("csrfToken").asText());
    }

    private Reply request(String method, String path, Object body, Map<String, String> headers) throws Exception {
        return requestJson(method, path, body == null ? null : json.writeValueAsString(body), headers);
    }

    private Reply requestJson(String method, String path, String body, Map<String, String> headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(origin + path)).timeout(Duration.ofSeconds(15));
        headers.forEach(request::header);
        request.header("X-Forwarded-For", scenarioClientIp);
        request.header("X-App-Ut", "web");
        request.header("X-App-Version", "1.0.0-http-acceptance");
        request.header("X-Device", "HttpClient fixture");
        request.header("X-OS", "Fixture OS");
        if (body == null) {
            request.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            request.header("Content-Type", "application/json");
            request.method(method, HttpRequest.BodyPublishers.ofString(body));
        }
        HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        return new Reply(
                response.statusCode(),
                json.readTree(response.body()),
                response.headers().allValues("set-cookie"));
    }

    private static void assertReply(Reply reply, int status, int code) {
        assertEquals(status, reply.status(), () -> "Unexpected HTTP status; body=" + reply.body());
        assertEquals(code, reply.body().path("code").asInt(), () -> "Unexpected business code; body=" + reply.body());
    }

    private static void assertError(Reply reply, int status, int code, String errorCode) {
        assertReply(reply, status, code);
        assertEquals(errorCode, reply.body().path("errorCode").asText());
        assertFalse(reply.body().path("msg").asText().isBlank());
    }

    private record Reply(int status, JsonNode body, List<String> cookies) {}

    private record Session(String cookies, String csrf) {
        Map<String, String> headers(boolean write) {
            return write ? Map.of("Cookie", cookies, "X-CSRF-Token", csrf) : Map.of("Cookie", cookies);
        }
    }
}
