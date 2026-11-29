package com.astral.server.acceptance;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Boots the real application in its own child JVM through the isolated capacity bootstrap
 * launcher. Every node keeps a distinct operating-system pid, registers its own random worker node
 * id, and never shares working directories with the other node. Egress stays on the loopback
 * fixture: the proxy route, browser route and trust material are pinned to the capacity target, so
 * a fixture failure surfaces as an error instead of any direct fallback.
 *
 * <p>The child classpath is the application's own classpath plus the node-owned bootstrap
 * directory, into which exactly the launcher classes named in {@code BOOTSTRAP_CLASSES} are copied
 * from test-classes. The launcher package sits outside the {@code com.astral} component scan, and
 * the fixture certificate pin travels as the launcher's first main argument - never as a
 * production-readable property or configuration value.
 */
final class CapacityTestNode implements AutoCloseable {
    /** Explicit copy list: only these classes ever leave test-classes into the child JVM. */
    private static final List<String> BOOTSTRAP_CLASSES = List.of(
            "capacity/test/CapacityBootstrapLauncher.class",
            "capacity/test/CapacityBootstrapLauncher$CapacityFixtureChromeWiring.class");

    private static final String BOOTSTRAP_MAIN = "capacity.test.CapacityBootstrapLauncher";

    private final Process process;
    private final Path runtime;
    private final int port;
    private final String label;
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final JsonMapper json = JsonMapper.builder().build();

    private CapacityTestNode(Process process, Path runtime, int port, String label) {
        this.process = process;
        this.runtime = runtime;
        this.port = port;
        this.label = label;
    }

    long pid() {
        return process.pid();
    }

    boolean alive() {
        return process.isAlive();
    }

    int port() {
        return port;
    }

    String label() {
        return label;
    }

    Path log() {
        return runtime.resolve("application.log");
    }

    Path runtimeDirectory() {
        return runtime;
    }

    /** Reads one actuator metric; absent endpoints are reported as missing instead of failing the run. */
    JsonNode metric(String name) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/actuator/metrics/" + name))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) return null;
        return json.readTree(response.body());
    }

    /** The largest recorded timer measurement in milliseconds, or null when unavailable. */
    Double metricMaxMillis(String name) throws IOException, InterruptedException {
        return timerMaxMillis(metric(name));
    }

    static Double timerMaxMillis(JsonNode metric) {
        if (metric == null || !metric.has("measurements")) return null;
        if (!"seconds".equals(metric.path("baseUnit").asText())) return null;
        JsonNode measurements = metric.path("measurements");
        double max = Double.NEGATIVE_INFINITY;
        for (JsonNode measurement : measurements) {
            if ("MAX".equals(measurement.path("statistic").asText()))
                max = Math.max(max, measurement.path("value").asDouble());
        }
        return Double.isFinite(max) ? max * 1000.0 : null;
    }

    Double metricValue(String name) throws IOException, InterruptedException {
        JsonNode metric = metric(name);
        if (metric == null || !metric.has("measurements")) return null;
        JsonNode measurements = metric.path("measurements");
        for (JsonNode measurement : measurements) {
            if ("VALUE".equals(measurement.path("statistic").asText()))
                return measurement.path("value").asDouble();
        }
        return null;
    }

    boolean ready() throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/actuator/health/readiness"))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200 && response.body().contains("\"status\":\"UP\"");
        } catch (java.net.ConnectException starting) {
            return false;
        }
    }

    void stop() throws InterruptedException {
        if (process.isAlive()) {
            process.destroy();
            if (!process.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS);
            }
        }
    }

    @Override
    public void close() {
        try {
            stop();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    static CapacityTestNode start(Options options) throws IOException {
        Files.createDirectories(options.runtime());
        Path bootstrapDirectory = copyBootstrapClasses(options.runtime().resolve("bootstrap"));
        int port;
        try (var reservation = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))) {
            port = reservation.getLocalPort();
        }
        // The application's own classpath, plus the isolated bootstrap directory - never test-classes.
        String classpath =
                Arrays.stream(System.getProperty("surefire.test.class.path").split(File.pathSeparator))
                                .map(Path::of)
                                .filter(path -> !path.getFileName().toString().equals("test-classes"))
                                .map(path -> path.toAbsolutePath().toString())
                                .collect(Collectors.joining(File.pathSeparator))
                        + File.pathSeparator
                        + bootstrapDirectory.toAbsolutePath();
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.add("-Dastral.schema.sync-on-startup=false");
        Path hosts = options.runtime().resolve("capacity-hosts");
        Files.writeString(
                hosts,
                "127.0.0.1 localhost\n" + CapacityTargetFixture.PUBLIC_TEST_IP + " " + CapacityTargetFixture.TEST_HOST
                        + "\n");
        command.add("-Djdk.net.hosts.file=" + hosts.toAbsolutePath());
        // The loopback fixture certificate is the only trust addition; nothing else changes TLS behavior.
        command.add("-Djavax.net.ssl.trustStore=" + options.trustStore().toAbsolutePath());
        command.add("-Djavax.net.ssl.trustStoreType=PKCS12");
        command.add("-Djavax.net.ssl.trustStorePassword=" + options.trustStorePassword());
        command.add("-cp");
        command.add(classpath);
        command.add(BOOTSTRAP_MAIN);
        // The exact fixture pin travels as the launcher's first argument for this instance only.
        command.add(options.fixtureChromePin());
        command.add("--server.address=127.0.0.1");
        command.add("--server.port=" + port);
        command.add("--spring.profiles.active=capacity-acceptance");
        command.add("--spring.config.location=classpath:/application.yml");
        command.add("--management.endpoint.health.probes.enabled=true");
        command.add("--management.endpoints.web.exposure.include=health,metrics");
        command.add("--spring.datasource.url=" + options.databaseUrl());
        command.add("--spring.datasource.username=" + options.databaseUsername());
        command.add("--spring.datasource.password=" + options.databasePassword());
        command.add("--spring.flyway.schemas=" + options.schema());
        command.add("--spring.flyway.default-schema=" + options.schema());
        command.add("--spring.data.redis.host=127.0.0.1");
        command.add("--spring.data.redis.port=" + options.redisPort());
        command.add("--spring.data.redis.password=");
        command.add("--spring.data.redis.database=" + options.redisDatabase());
        command.add("--astral.auth.cookie-secure=false");
        command.add("--astral.auth.cookie-same-site=Strict");
        // Each node owns its working directory; two nodes never share an RSA key pair or browser profiles.
        command.add("--astral.auth.rsa-key-path=" + options.runtime().resolve("rsa-key.pair"));
        command.add("--astral.plugins.storage.upload-ticket-key=");
        command.add("--astral.plugins.storage.origin-shared-secret=");
        command.add("--astral.plugins.storage.download-signing-key=");
        command.add("--astral.plugins.ai.secret-key=");
        command.add("--astral.plugins.checkin.enabled=true");
        command.add("--astral.checkin.browser.executable=" + options.chromeExecutable());
        command.add("--astral.checkin.browser.profile-root=" + options.runtime().resolve("checkin-browser"));
        // The seed encrypts fixture cookies under this exact key; both nodes decrypt with the same material.
        command.add("--astral.job.credentials.active-key-id=" + options.credentialKeyId());
        command.add("--astral.job.credentials.keys." + options.credentialKeyId() + "=" + options.credentialKey());
        command.add("--astral.sequence.snowflake.worker-id=" + options.snowflakeWorkerId());
        ProcessBuilder builder = new ProcessBuilder(command);
        Set<String> osEnvironment =
                Set.of("SYSTEMROOT", "WINDIR", "PATH", "TEMP", "TMP", "HOME", "USERPROFILE", "LANG");
        builder.environment().keySet().removeIf(key -> !osEnvironment.contains(key.toUpperCase(java.util.Locale.ROOT)));
        Process process = builder.directory(options.runtime().toFile())
                // Inherit only OS essentials, never a developer's application credentials or feature overrides.
                .redirectErrorStream(true)
                .redirectOutput(options.runtime().resolve("application.log").toFile())
                .start();
        return new CapacityTestNode(process, options.runtime(), port, options.label());
    }

    /** Copies the explicit bootstrap class list into the node-owned directory, preserving package paths. */
    private static Path copyBootstrapClasses(Path bootstrapDirectory) throws IOException {
        for (String resource : BOOTSTRAP_CLASSES) {
            Path target = bootstrapDirectory.resolve(resource);
            Files.createDirectories(target.getParent());
            try (InputStream bytes = CapacityTestNode.class.getClassLoader().getResourceAsStream(resource)) {
                if (bytes == null) {
                    throw new IOException("Capacity bootstrap class not compiled: " + resource);
                }
                Files.copy(bytes, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }
        return bootstrapDirectory;
    }

    record Options(
            String label,
            Path runtime,
            String databaseUrl,
            String databaseUsername,
            String databasePassword,
            String schema,
            int redisPort,
            int redisDatabase,
            String chromeExecutable,
            String fixtureChromePin,
            Path trustStore,
            String trustStorePassword,
            String credentialKeyId,
            String credentialKey,
            int snowflakeWorkerId) {}
}
