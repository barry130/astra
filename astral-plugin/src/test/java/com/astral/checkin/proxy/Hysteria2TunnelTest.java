package com.astral.checkin.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.DatagramSocket;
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
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

@EnabledIfSystemProperty(named = "astral.checkin.proxy.xray-executable", matches = ".+")
class Hysteria2TunnelTest {
    @TempDir
    static Path directory;

    private static List<String> certificate;
    private static List<String> privateKey;
    private static String pin;
    private static final String AUTH = "fixture-auth";

    @BeforeAll
    static void certificate() throws Exception {
        Path store = directory.resolve("fixture.p12");
        String secret = "test-fixture-pass";
        String binary = System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool";
        Process process = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", binary).toString(),
                        "-genkeypair",
                        "-noprompt",
                        "-alias",
                        "fixture",
                        "-keyalg",
                        "RSA",
                        "-keysize",
                        "2048",
                        "-validity",
                        "2",
                        "-dname",
                        "CN=hy2.example.test",
                        "-ext",
                        "SAN=DNS:hy2.example.test",
                        "-ext",
                        "EKU=serverAuth",
                        "-storetype",
                        "PKCS12",
                        "-keystore",
                        store.toString(),
                        "-storepass",
                        secret,
                        "-keypass",
                        secret)
                .redirectErrorStream(true)
                .redirectOutput(directory.resolve("keytool.log").toFile())
                .start();
        try {
            assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).isZero();
        } finally {
            process.destroyForcibly();
        }
        var keys = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(store)) {
            keys.load(input, secret.toCharArray());
        }
        byte[] encoded = keys.getCertificate("fixture").getEncoded();
        certificate = pem("CERTIFICATE", encoded);
        privateKey =
                pem("PRIVATE KEY", keys.getKey("fixture", secret.toCharArray()).getEncoded());
        pin = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(encoded));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void actualQuicTlsAndOptionalSalamanderReachTheTargetAndReleaseTheCore(boolean obfuscate) throws Exception {
        assertThat(XrayTunnel.hysteria2Available()).isTrue();
        try (var target = ProxyProtocolsTest.listener();
                var workers = Executors.newVirtualThreadPerTaskExecutor();
                var server = server(target.getLocalPort(), obfuscate)) {
            var response = workers.submit(() -> {
                try (var socket = target.accept()) {
                    socket.setSoTimeout(4000);
                    assertThat(socket.getInputStream().readNBytes(4)).containsExactly('p', 'i', 'n', 'g');
                    socket.getOutputStream().write("pong".getBytes(StandardCharsets.UTF_8));
                    return true;
                }
            });
            List<Long> before =
                    ProcessHandle.current().children().map(ProcessHandle::pid).toList();
            List<ProcessHandle> children;
            var route = route(server.port(), AUTH, pin, obfuscate);
            try (var socket = ProxyTunnel.connect(
                    route,
                    InetAddress.getByName(obfuscate ? "2606:4700:4700::1111" : "8.8.4.4"),
                    443,
                    Instant.now().plusSeconds(8),
                    () -> {})) {
                socket.getOutputStream().write("ping".getBytes(StandardCharsets.UTF_8));
                assertThat(socket.getInputStream().readNBytes(4)).containsExactly('p', 'o', 'n', 'g');
                children = ProcessHandle.current()
                        .children()
                        .filter(child -> !before.contains(child.pid()))
                        .toList();
                assertThat(children).hasSize(1);
            }
            for (ProcessHandle child : children) child.onExit().get(3, TimeUnit.SECONDS);
            assertThat(response.get(3, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void wrongAuthenticationAndCertificatePinNeverReachTheDestination() throws Exception {
        try (var target = ProxyProtocolsTest.listener();
                var server = server(target.getLocalPort(), false)) {
            for (ProxyRoute route : List.of(
                    route(server.port(), "wrong-auth", pin, false),
                    route(server.port(), AUTH, "00".repeat(32), false))) {
                assertThatThrownBy(() -> {
                            try (var socket = ProxyTunnel.connect(
                                    route,
                                    ProxyProtocolsTest.target(),
                                    443,
                                    Instant.now().plusSeconds(3),
                                    () -> {})) {
                                socket.getOutputStream().write("ping".getBytes(StandardCharsets.UTF_8));
                                if (socket.getInputStream().read() < 0)
                                    throw new IOException("Proxy rejected connection");
                                throw new AssertionError("Unauthenticated tunnel returned application data");
                            }
                        })
                        .isInstanceOf(IOException.class);
            }
            target.setSoTimeout(200);
            assertThatThrownBy(target::accept).isInstanceOf(java.net.SocketTimeoutException.class);
        }
    }

    @Test
    void installedCoreAcceptsPortHoppingBandwidthAndSalamanderConfiguration() throws Exception {
        var profile = Hysteria2Profile.parse("hy2://fixture@proxy.example:443?mport=443,8443-8450"
                + "&hopInterval=30&up=20&down=100&obfs=salamander&obfs-password=" + "mask");
        Process process = start(Map.of("outbounds", List.of(profile.outbound())), true);
        try {
            assertThat(process.waitFor(3, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).isZero();
        } finally {
            process.destroyForcibly();
        }
    }

    private static ProxyRoute route(int port, String auth, String fingerprint, boolean obfuscate) {
        String link = "hy2://" + auth + "@127.0.0.1:" + port + "?sni=hy2.example.test&pinSHA256=" + fingerprint
                + (obfuscate ? "&obfs=salamander&obfs-password=" + "mask" : "");
        return new ProxyRoute(1L, 2L, "HYSTERIA2", "127.0.0.1", port, null, null, link);
    }

    private static CoreServer server(int targetPort, boolean obfuscate) throws Exception {
        int port;
        int readyPort;
        try (var reservation = new DatagramSocket(0, InetAddress.getLoopbackAddress());
                var ready = ProxyProtocolsTest.listener()) {
            port = reservation.getLocalPort();
            readyPort = ready.getLocalPort();
        }
        Map<String, Object> stream = new java.util.LinkedHashMap<>();
        stream.put("network", "hysteria");
        stream.put("security", "tls");
        stream.put("hysteriaSettings", Map.of("version", 2));
        stream.put(
                "tlsSettings",
                Map.of(
                        "alpn", List.of("h3"),
                        "certificates", List.of(Map.of("certificate", certificate, "key", privateKey))));
        if (obfuscate)
            stream.put(
                    "finalmask",
                    Map.of("udp", List.of(Map.of("type", "salamander", "settings", Map.of("password", "mask")))));
        Process process = start(
                Map.of(
                        "log", Map.of("loglevel", "none"),
                        "inbounds",
                                List.of(
                                        Map.of(
                                                "listen",
                                                "127.0.0.1",
                                                "port",
                                                port,
                                                "protocol",
                                                "hysteria",
                                                "settings",
                                                Map.of("version", 2, "users", List.of(Map.of("auth", AUTH))),
                                                "streamSettings",
                                                stream),
                                        Map.of(
                                                "listen",
                                                "127.0.0.1",
                                                "port",
                                                readyPort,
                                                "protocol",
                                                "socks",
                                                "settings",
                                                Map.of("auth", "noauth", "udp", false))),
                        "outbounds",
                                List.of(Map.of(
                                        "protocol",
                                        "freedom",
                                        "settings",
                                        Map.of(
                                                "redirect",
                                                "127.0.0.1:" + targetPort,
                                                "finalRules",
                                                List.of(Map.of("action", "allow", "ip", List.of("127.0.0.1/32"))))))),
                false);
        try {
            Instant deadline = Instant.now().plusSeconds(3);
            while (true) {
                assertThat(process.isAlive()).isTrue();
                try (var probe = new Socket()) {
                    probe.connect(new InetSocketAddress("127.0.0.1", readyPort), 100);
                    return new CoreServer(port, process);
                } catch (java.net.ConnectException exception) {
                    assertThat(Instant.now()).isBefore(deadline);
                    Thread.sleep(20);
                }
            }
        } catch (Exception | AssertionError exception) {
            process.destroyForcibly();
            throw exception;
        }
    }

    private static Process start(Map<String, ?> config, boolean check) throws Exception {
        var command = new java.util.ArrayList<>(List.of(
                System.getProperty("astral.checkin.proxy.xray-executable"),
                "run",
                "-config",
                "stdin:",
                "-format",
                "json"));
        if (check) command.add("-test");
        Process process = new ProcessBuilder(command)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        try (var input = process.getOutputStream()) {
            input.write(JsonMapper.builder().build().writeValueAsBytes(config));
        }
        return process;
    }

    private static List<String> pem(String type, byte[] encoded) {
        return List.of(
                "-----BEGIN " + type + "-----",
                Base64.getEncoder().encodeToString(encoded),
                "-----END " + type + "-----");
    }

    private record CoreServer(int port, Process process) implements AutoCloseable {
        @Override
        public void close() throws InterruptedException {
            process.destroyForcibly();
            assertThat(process.waitFor(3, TimeUnit.SECONDS)).isTrue();
        }
    }
}
