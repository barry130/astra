package com.astral.checkin.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.astral.checkin.CheckinBrowserWorkflow.DomValue;
import com.astral.checkin.CheckinBrowserWorkflow.Load;
import com.astral.checkin.CheckinBrowserWorkflow.Source;
import com.astral.checkin.proxy.ProxyRoute;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

class ManagedCheckinChromePinsTest {
    private static final String IP = "8.8.8.8";

    @TempDir
    Path temporary;

    @Test
    void defaultProductionArgsDoNotRelaxCertificateValidation() {
        var chrome = new ManagedCheckinChrome("not-launched", temporary.toString());
        assertTrue(chrome.chromiumArgs().stream().noneMatch(arg -> arg.startsWith("--ignore-certificate-errors")));
    }

    @Test
    void exactPinIsImmutableAndBounded() {
        String valid = Base64.getEncoder().encodeToString(new byte[32]);
        var mutable = new java.util.ArrayList<>(List.of(valid));
        var chrome =
                new ManagedCheckinChrome("not-launched", temporary.toString(), CheckinBrowserGateway::new, mutable);
        mutable.clear();
        assertEquals(
                List.of("--ignore-certificate-errors-spki-list=" + valid),
                chrome.chromiumArgs().stream()
                        .filter(arg -> arg.startsWith("--ignore-certificate-errors"))
                        .toList());
        assertThrows(
                IllegalArgumentException.class,
                () -> new ManagedCheckinChrome(
                        "not-launched", temporary.toString(), CheckinBrowserGateway::new, List.of("bad")));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ManagedCheckinChrome(
                        "not-launched",
                        temporary.toString(),
                        CheckinBrowserGateway::new,
                        List.of(Base64.getEncoder().encodeToString(new byte[31]))));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ManagedCheckinChrome(
                        "not-launched",
                        temporary.toString(),
                        CheckinBrowserGateway::new,
                        java.util.Collections.nCopies(5, valid)));
    }

    @Test
    @EnabledIfSystemProperty(named = "audit.chrome.executable", matches = ".+")
    void ownedChromeAcceptsMatchingFixtureCertificate() throws Exception {
        try (var fixture = new TlsFixture(temporary.resolve("match"))) {
            var chrome = fixture.chrome(temporary.resolve("profiles-match"), fixture.pin);
            try (var session = chrome.open(
                    1,
                    Set.of(fixture.origin()),
                    ProxyRoute.direct(),
                    Instant.now().plusSeconds(30),
                    () -> {},
                    null)) {
                session.navigate(fixture.origin(), "/", Load.DOMCONTENTLOADED, 10000);
                assertEquals("fixture-response", session.read(new DomValue("body", Source.TEXT, null), 5000));
            }
            assertEquals(1, fixture.responses.get());
            assertTrue(fixture.sockets.get() > 0);
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "audit.chrome.executable", matches = ".+")
    void ownedChromeRejectsDifferentFixtureCertificate() throws Exception {
        try (var fixture = new TlsFixture(temporary.resolve("mismatch"))) {
            String wrong = Base64.getEncoder().encodeToString(new byte[32]);
            assertTrue(!wrong.equals(fixture.pin));
            var chrome = fixture.chrome(temporary.resolve("profiles-mismatch"), wrong);
            try (var session = chrome.open(
                    2,
                    Set.of(fixture.origin()),
                    ProxyRoute.direct(),
                    Instant.now().plusSeconds(30),
                    () -> {},
                    null)) {
                RuntimeException failure = assertThrows(
                        RuntimeException.class,
                        () -> session.navigate(fixture.origin(), "/", Load.DOMCONTENTLOADED, 10000));
                assertTrue(
                        failure.getMessage() != null && failure.getMessage().contains("ERR_CERT"),
                        String.valueOf(failure.getMessage()));
            }
            assertEquals(0, fixture.responses.get());
            assertTrue(fixture.sockets.get() > 0);
        }
    }

    private static final class TlsFixture implements AutoCloseable {
        final HttpsServer server;
        final String pin;
        final java.util.concurrent.ExecutorService executor =
                java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        final AtomicInteger sockets = new AtomicInteger();
        final AtomicInteger responses = new AtomicInteger();
        private final String password = UUID.randomUUID().toString();

        TlsFixture(Path directory) throws Exception {
            Files.createDirectories(directory);
            Path keyStore = directory.resolve("fixture.p12");
            String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
            Path keytool =
                    Path.of(System.getProperty("java.home"), "bin", os.contains("win") ? "keytool.exe" : "keytool");
            Path log = directory.resolve("keytool.log");
            Process process = new ProcessBuilder(
                            keytool.toString(),
                            "-genkeypair",
                            "-alias",
                            "fixture",
                            "-keyalg",
                            "RSA",
                            "-keysize",
                            "2048",
                            "-validity",
                            "2",
                            "-dname",
                            "CN=fixture",
                            "-ext",
                            "SAN=IP:" + IP,
                            "-keystore",
                            keyStore.toString(),
                            "-storetype",
                            "PKCS12",
                            "-storepass",
                            password,
                            "-keypass",
                            password,
                            "-noprompt")
                    .redirectErrorStream(true)
                    .redirectOutput(log.toFile())
                    .start();
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("keytool timed out");
            }
            if (process.exitValue() != 0) throw new IOException("keytool failed; inspect the isolated fixture log");
            KeyStore keys = KeyStore.getInstance("PKCS12");
            try (var input = Files.newInputStream(keyStore)) {
                keys.load(input, password.toCharArray());
            }
            pin = Base64.getEncoder()
                    .encodeToString(MessageDigest.getInstance("SHA-256")
                            .digest(keys.getCertificate("fixture")
                                    .getPublicKey()
                                    .getEncoded()));
            KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            managers.init(keys, password.toCharArray());
            SSLContext ssl = SSLContext.getInstance("TLS");
            ssl.init(managers.getKeyManagers(), null, null);
            server = HttpsServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8);
            server.setHttpsConfigurator(new HttpsConfigurator(ssl));
            server.setExecutor(executor);
            server.createContext("/", exchange -> {
                responses.incrementAndGet();
                byte[] body = "fixture-response".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
                exchange.sendResponseHeaders(200, body.length);
                try (var output = exchange.getResponseBody()) {
                    output.write(body);
                }
            });
            server.start();
        }

        String origin() {
            return "https://" + IP + ":" + server.getAddress().getPort();
        }

        ManagedCheckinChrome chrome(Path profiles, String expectedPin) {
            return new ManagedCheckinChrome(
                    System.getProperty("audit.chrome.executable"),
                    profiles.toString(),
                    (origins, route, deadline, fence) -> new CheckinBrowserGateway(
                            origins,
                            route,
                            deadline,
                            fence,
                            host -> {
                                if (!IP.equals(host)) throw new IOException("unexpected test host");
                                return new InetAddress[] {InetAddress.getByAddress(new byte[] {8, 8, 8, 8})};
                            },
                            (socketRoute, pinnedAddress, socketPort, socketDeadline, socketFence) -> {
                                if (!IP.equals(pinnedAddress.getHostAddress())
                                        || socketPort != server.getAddress().getPort())
                                    throw new IOException("unexpected test socket");
                                socketFence.run();
                                sockets.incrementAndGet();
                                return new Socket(
                                        InetAddress.getByName("127.0.0.1"),
                                        server.getAddress().getPort());
                            }),
                    List.of(expectedPin));
        }

        @Override
        public void close() {
            server.stop(0);
            executor.shutdownNow();
        }
    }
}
