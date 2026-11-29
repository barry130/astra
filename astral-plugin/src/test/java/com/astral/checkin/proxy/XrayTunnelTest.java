package com.astral.checkin.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

@EnabledIfSystemProperty(named = "astral.checkin.proxy.xray-executable", matches = ".+")
class XrayTunnelTest {
    private static final String IDENTITY = "11111111-1111-4111-8111-111111111111";

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void actualCoreSendsEncryptedClientHelloForInlineAndDnsEch(boolean useDns) throws Exception {
        try (var listener = ProxyProtocolsTest.listener();
                var dns = new DatagramSocket(0, InetAddress.getLoopbackAddress());
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            dns.setSoTimeout(5000);
            var dnsQuery = useDns ? workers.submit(() -> answerEchDns(dns)) : null;
            var hello = workers.submit(() -> {
                try (var socket = listener.accept()) {
                    socket.setSoTimeout(5000);
                    byte[] header = socket.getInputStream().readNBytes(5);
                    assertThat(header).hasSize(5);
                    assertThat(header[0]).isEqualTo((byte) 22);
                    int length =
                            Short.toUnsignedInt(ByteBuffer.wrap(header, 3, 2).getShort());
                    return socket.getInputStream().readNBytes(length);
                }
            });
            String ech = useDns ? "ech.example+udp://127.0.0.1:" + dns.getLocalPort() : VlessProfileTest.ECH_CONFIG;
            String link = "vless://" + IDENTITY + "@127.0.0.1:" + listener.getLocalPort()
                    + "?type=ws&security=tls&fp=chrome&sni=inner.example&host=inner.example&path=%2Fsocket&ech=" + ech;
            var route = new ProxyRoute(1L, 2L, "VLESS", "127.0.0.1", listener.getLocalPort(), null, null, link);
            try (var tunnel = ProxyTunnel.connect(
                    route, ProxyProtocolsTest.target(), 443, Instant.now().plusSeconds(8), () -> {})) {
                try {
                    tunnel.getOutputStream().write("ping".getBytes(StandardCharsets.UTF_8));
                } catch (IOException exception) {
                    assertThat(hello.isDone()).isTrue();
                }
                byte[] captured = hello.get(6, TimeUnit.SECONDS);
                assertThat(new String(captured, StandardCharsets.ISO_8859_1))
                        .contains("example.com")
                        .doesNotContain("inner.example");
                ByteBuffer message = ByteBuffer.wrap(captured);
                assertThat(message.get()).isEqualTo((byte) 1);
                message.position(4 + 2 + 32);
                int sessionLength = Byte.toUnsignedInt(message.get());
                message.position(message.position() + sessionLength);
                int cipherLength = Short.toUnsignedInt(message.getShort());
                message.position(message.position() + cipherLength);
                int compressionLength = Byte.toUnsignedInt(message.get());
                message.position(message.position() + compressionLength);
                assertThat(Short.toUnsignedInt(message.getShort())).isEqualTo(message.remaining());
                boolean encryptedHello = false;
                while (message.hasRemaining()) {
                    int type = Short.toUnsignedInt(message.getShort());
                    int length = Short.toUnsignedInt(message.getShort());
                    if (type == 0xfe0d) {
                        assertThat(length).isGreaterThan(100);
                        assertThat(message.get(message.position())).isZero();
                        encryptedHello = true;
                    }
                    message.position(message.position() + length);
                }
                assertThat(encryptedHello).isTrue();
            }
            if (dnsQuery != null) assertThat(dnsQuery.get(6, TimeUnit.SECONDS)).isEqualTo("ech.example");
        }
    }

    private static String answerEchDns(DatagramSocket server) throws Exception {
        var request = new DatagramPacket(new byte[4096], 4096);
        server.receive(request);
        byte[] bytes = request.getData();
        ByteBuffer question = ByteBuffer.wrap(bytes, 0, request.getLength());
        question.position(12);
        var labels = new java.util.ArrayList<String>();
        for (int length = Byte.toUnsignedInt(question.get());
                length != 0;
                length = Byte.toUnsignedInt(question.get())) {
            byte[] label = new byte[length];
            question.get(label);
            labels.add(new String(label, StandardCharsets.US_ASCII));
        }
        assertThat(Short.toUnsignedInt(question.getShort())).isEqualTo(65);
        assertThat(Short.toUnsignedInt(question.getShort())).isEqualTo(1);
        byte[] ech = Base64.getDecoder().decode(VlessProfileTest.ECH_CONFIG);
        var buffer = new ByteArrayOutputStream();
        try (var response = new DataOutputStream(buffer)) {
            response.write(bytes, 0, 2);
            response.writeShort(0x8180);
            response.writeShort(1);
            response.writeShort(1);
            response.writeShort(0);
            response.writeShort(0);
            response.write(bytes, 12, question.position() - 12);
            response.writeShort(0xc00c);
            response.writeShort(65);
            response.writeShort(1);
            response.writeInt(60);
            response.writeShort(7 + ech.length);
            response.writeShort(1);
            response.writeByte(0);
            response.writeShort(5);
            response.writeShort(ech.length);
            response.write(ech);
        }
        byte[] response = buffer.toByteArray();
        server.send(new DatagramPacket(response, response.length, request.getSocketAddress()));
        return String.join(".", labels);
    }

    @ParameterizedTest
    @ValueSource(strings = {"tcp", "ws", "grpc"})
    void actualXraySupportsTcpWebSocketAndGrpcAndStopsItsChildWhenTunnelCloses(String transport) throws Exception {
        try (var destination = ProxyProtocolsTest.listener();
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            int serverPort;
            try (var reservation = ProxyProtocolsTest.listener()) {
                serverPort = reservation.getLocalPort();
            }
            var config = Map.of(
                    "log", Map.of("loglevel", "none"),
                    "inbounds",
                            List.of(Map.of(
                                    "listen",
                                    "127.0.0.1",
                                    "port",
                                    serverPort,
                                    "protocol",
                                    "vless",
                                    "settings",
                                    Map.of("clients", List.of(Map.of("id", IDENTITY)), "decryption", "none"),
                                    "streamSettings",
                                    Map.of("network", transport))),
                    "outbounds",
                            List.of(Map.of(
                                    "protocol",
                                    "freedom",
                                    "settings",
                                    Map.of(
                                            "redirect",
                                            "127.0.0.1:" + destination.getLocalPort(),
                                            "finalRules",
                                            List.of(Map.of("action", "allow", "ip", List.of("127.0.0.1/32")))))));
            Process server = start(config);
            try {
                awaitServer(server, serverPort);
                var response = workers.submit(() -> {
                    try (var socket = destination.accept()) {
                        socket.setSoTimeout(3000);
                        assertThat(new String(socket.getInputStream().readNBytes(4), StandardCharsets.UTF_8))
                                .isEqualTo("ping");
                        socket.getOutputStream().write("pong".getBytes(StandardCharsets.UTF_8));
                        return socket.getInputStream().read();
                    }
                });
                var before = ProcessHandle.current()
                        .children()
                        .map(ProcessHandle::pid)
                        .toList();
                String link = "vless://" + IDENTITY + "@127.0.0.1:" + serverPort + "?type=" + transport
                        + "&host=&path=&serviceName=&headerType=none&quicSecurity=none&insecure=0&pcs=";
                var route = new ProxyRoute(1L, 2L, "VLESS", "127.0.0.1", serverPort, null, null, link);
                List<ProcessHandle> children;
                try (var tunnel = ProxyTunnel.connect(
                        route, ProxyProtocolsTest.target(), 443, Instant.now().plusSeconds(8), () -> {})) {
                    tunnel.getOutputStream().write("ping".getBytes(StandardCharsets.UTF_8));
                    assertThat(new String(tunnel.getInputStream().readNBytes(4), StandardCharsets.UTF_8))
                            .isEqualTo("pong");
                    children = ProcessHandle.current()
                            .children()
                            .filter(child -> !before.contains(child.pid()))
                            .toList();
                    assertThat(children).hasSize(1);
                }
                for (ProcessHandle child : children) child.onExit().get(3, TimeUnit.SECONDS);
                assertThat(response.get(3, TimeUnit.SECONDS)).isEqualTo(-1);
            } finally {
                server.destroyForcibly();
                assertThat(server.waitFor(3, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"8.8.4.4", "2606:4700:4700::1111"})
    void actualVlessWireCarriesThePinnedAddressAndRejectsPrivateTargets(String literal) throws Exception {
        var target = java.net.InetAddress.getByName(literal);
        try (var listener = ProxyProtocolsTest.listener();
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var captured = workers.submit(() -> {
                try (var socket = listener.accept()) {
                    socket.setSoTimeout(3000);
                    var input = socket.getInputStream();
                    assertThat(input.read()).isEqualTo(0);
                    assertThat(input.readNBytes(16)).hasSize(16);
                    int addons = input.read();
                    input.readNBytes(addons);
                    byte[] destination = input.readNBytes(4 + target.getAddress().length);
                    assertThat(input.readNBytes(4)).containsExactly('p', 'i', 'n', 'g');
                    socket.getOutputStream().write(new byte[] {0, 0, 'o', 'k'});
                    return destination;
                }
            });
            var route = new ProxyRoute(
                    1L,
                    2L,
                    "VLESS",
                    "127.0.0.1",
                    listener.getLocalPort(),
                    null,
                    null,
                    "vless://" + IDENTITY + "@127.0.0.1:" + listener.getLocalPort());
            try (var socket =
                    ProxyTunnel.connect(route, target, 443, Instant.now().plusSeconds(8), () -> {})) {
                socket.getOutputStream().write("ping".getBytes(StandardCharsets.UTF_8));
                assertThat(socket.getInputStream().readNBytes(2)).containsExactly('o', 'k');
            }
            byte[] capturedTarget = captured.get(3, TimeUnit.SECONDS);
            assertThat(java.util.Arrays.copyOfRange(capturedTarget, 0, 4))
                    .containsExactly(1, 1, -69, target.getAddress().length == 16 ? 3 : 1);
            assertThat(java.util.Arrays.copyOfRange(capturedTarget, 4, capturedTarget.length))
                    .containsExactly(target.getAddress());
            assertThatThrownBy(() -> ProxyTunnel.connect(
                            route,
                            java.net.InetAddress.getLoopbackAddress(),
                            443,
                            ProxyProtocolsTest.deadline(),
                            () -> {}))
                    .hasMessage("TARGET_DNS_REJECTED");
        }
    }

    private static Process start(Map<String, ?> config) throws Exception {
        Process process = new ProcessBuilder(
                        System.getProperty("astral.checkin.proxy.xray-executable"),
                        "run",
                        "-config",
                        "stdin:",
                        "-format",
                        "json")
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        try (var output = process.getOutputStream()) {
            output.write(JsonMapper.builder().build().writeValueAsBytes(config));
        }
        return process;
    }

    @Test
    void actualCoreAcceptsTlsRealityAndVisionConfigurations() throws Exception {
        String base = "vless://" + IDENTITY + "@proxy.example:443";
        for (String suffix : List.of(
                "?type=tcp&security=tls&flow=xtls-rprx-vision",
                "?type=ws&security=tls&path=%2Fsocket&alpn=http%2F1.1",
                "?type=grpc&security=tls&serviceName=fixture&mode=multi",
                "?type=ws&security=tls&ech=" + VlessProfileTest.ECH_CONFIG,
                "?type=ws&security=tls&ech=ech.example%2Bhttps%3A%2F%2Fdns.example%2Fdns-query",
                "?type=tcp&security=reality&pbk=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA&sid=abcd&flow=xtls-rprx-vision",
                "?type=grpc&security=reality&pbk=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")) {
            var profile = VlessProfile.parse(base + suffix + "&headerType=none&quicSecurity=none&insecure=0&pcs=");
            Process process = new ProcessBuilder(
                            System.getProperty("astral.checkin.proxy.xray-executable"),
                            "run",
                            "-test",
                            "-config",
                            "stdin:",
                            "-format",
                            "json")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            try {
                try (var input = process.getOutputStream()) {
                    input.write(JsonMapper.builder()
                            .build()
                            .writeValueAsBytes(Map.of(
                                    "log", Map.of("loglevel", "none"), "outbounds", List.of(profile.outbound()))));
                }
                assertThat(process.waitFor(3, TimeUnit.SECONDS)).isTrue();
                assertThat(process.exitValue()).isZero();
            } finally {
                process.destroyForcibly();
            }
        }
    }

    @Test
    void deadlineClosesTheTunnelAndItsActualCoreWithoutWaitingForTheCaller() throws Exception {
        try (var listener = ProxyProtocolsTest.listener();
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var ended = workers.submit(() -> {
                try (var connection = listener.accept()) {
                    connection.setSoTimeout(3000);
                    assertThat(connection.getInputStream().read()).isEqualTo(0);
                    try {
                        connection.getInputStream().readAllBytes();
                    } catch (java.net.SocketException reset) {
                        assertThat(reset).isNotInstanceOf(java.net.SocketTimeoutException.class);
                    }
                    return true;
                }
            });
            var before =
                    ProcessHandle.current().children().map(ProcessHandle::pid).toList();
            var route = new ProxyRoute(
                    1L,
                    2L,
                    "VLESS",
                    "127.0.0.1",
                    listener.getLocalPort(),
                    null,
                    null,
                    "vless://" + IDENTITY + "@127.0.0.1:" + listener.getLocalPort());
            try (var socket = ProxyTunnel.connect(
                    route, ProxyProtocolsTest.target(), 443, Instant.now().plusSeconds(1), () -> {})) {
                socket.getOutputStream().write("ping".getBytes(StandardCharsets.UTF_8));
                var children = ProcessHandle.current()
                        .children()
                        .filter(child -> !before.contains(child.pid()))
                        .toList();
                assertThat(children).hasSize(1);
                for (ProcessHandle child : children) child.onExit().get(3, TimeUnit.SECONDS);
                assertThat(socket.isClosed()).isTrue();
            }
            assertThat(ended.get(3, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static void awaitServer(Process process, int port) throws Exception {
        Instant deadline = Instant.now().plusSeconds(3);
        while (true) {
            assertThat(process.isAlive()).isTrue();
            try (var socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", port), 100);
                return;
            } catch (java.net.ConnectException exception) {
                assertThat(Instant.now()).isBefore(deadline);
                Thread.sleep(20);
            }
        }
    }
}
