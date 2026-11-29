package com.astral.checkin.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ProxyProtocolsTest {
    @Test
    void stalledIpv6HandshakeLeavesTimeToTryIpv4() throws Exception {
        try (var listener = listener();
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var received = workers.submit(() -> {
                var requests = new ArrayList<String>();
                try (var socket = listener.accept()) {
                    socket.setSoTimeout(4000);
                    requests.add(ProxyTunnel.readHeader(socket, Instant.now().plusSeconds(5)));
                    assertThat(socket.getInputStream().read()).isEqualTo(-1);
                }
                try (var socket = listener.accept()) {
                    socket.setSoTimeout(2000);
                    requests.add(ProxyTunnel.readHeader(socket, deadline()));
                    socket.getOutputStream()
                            .write("HTTP/1.1 407 Authentication Required\r\nContent-Length: 0\r\n\r\n"
                                    .getBytes(StandardCharsets.US_ASCII));
                }
                return requests;
            });
            var route = new ProxyRoute(1L, 2L, "HTTP", "127.0.0.1", listener.getLocalPort(), null, null);
            assertThatThrownBy(() -> ProxyTunnel.connectTls(
                            route,
                            List.of(InetAddress.getByName("2606:4700:4700::1111"), target()),
                            "target.example",
                            443,
                            Instant.now().plusSeconds(6),
                            () -> {}))
                    .isInstanceOf(ProxyTunnel.Failure.class)
                    .hasMessage("PROXY_AUTH_FAILED");
            var requests = received.get(4, TimeUnit.SECONDS);
            assertThat(requests).hasSize(2);
            assertThat(requests.getFirst()).startsWith("CONNECT [2606:4700:4700:0:0:0:0:1111]:443 ");
            assertThat(requests.getLast()).startsWith("CONNECT 8.8.4.4:443 ");
        }
    }

    @Test
    void socksEncodesIpv6AsAnAddressInsteadOfADomain() throws Exception {
        var target = InetAddress.getByName("2606:4700:4700::1111");
        try (var listener = listener();
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var received = workers.submit(() -> {
                try (var socket = listener.accept()) {
                    socket.setSoTimeout(2000);
                    var input = socket.getInputStream();
                    assertThat(input.readNBytes(3)).containsExactly(5, 1, 0);
                    socket.getOutputStream().write(new byte[] {5, 0});
                    byte[] request = input.readNBytes(22);
                    socket.getOutputStream().write(new byte[] {5, 0, 0, 1, 0, 0, 0, 0, 0, 0, 'o', 'k'});
                    return request;
                }
            });
            var route = new ProxyRoute(1L, 2L, "SOCKS5", "127.0.0.1", listener.getLocalPort(), null, null);
            try (var socket = ProxyTunnel.connect(route, target, 443, deadline(), () -> {})) {
                assertThat(socket.getInputStream().readNBytes(2)).containsExactly('o', 'k');
            }
            byte[] request = received.get(3, TimeUnit.SECONDS);
            assertThat(java.util.Arrays.copyOfRange(request, 0, 4)).containsExactly(5, 1, 0, 4);
            assertThat(java.util.Arrays.copyOfRange(request, 4, 20)).containsExactly(target.getAddress());
            assertThat(java.util.Arrays.copyOfRange(request, 20, 22)).containsExactly(1, -69);
        }
    }

    @Test
    void targetRefusalTriesTheOtherFamilyThroughTheSameProxyBeforeAnyHttpRequest() throws Exception {
        var ipv6 = InetAddress.getByName("2606:4700:4700::1111");
        var ipv4 = target();
        for (List<InetAddress> candidates : List.of(List.of(ipv6, ipv4), List.of(ipv4, ipv6), List.of(ipv4))) {
            try (var listener = listener();
                    var workers = Executors.newVirtualThreadPerTaskExecutor()) {
                var received = workers.submit(() -> {
                    var authorities = new ArrayList<String>();
                    for (int index = 0; index < candidates.size(); index++) {
                        try (var socket = listener.accept()) {
                            socket.setSoTimeout(2000);
                            String header = ProxyTunnel.readHeader(socket, deadline());
                            authorities.add(header.substring(0, header.indexOf("\r\n")));
                            socket.getOutputStream()
                                    .write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n"
                                            .getBytes(StandardCharsets.US_ASCII));
                        }
                    }
                    return authorities;
                });
                var route = new ProxyRoute(1L, 2L, "HTTP", "127.0.0.1", listener.getLocalPort(), null, null);
                assertThatThrownBy(() ->
                                ProxyTunnel.connectTls(route, candidates, "target.example", 443, deadline(), () -> {}))
                        .isInstanceOf(ProxyTunnel.Failure.class)
                        .hasMessage("PROXY_CONNECT_REJECTED");
                assertThat(received.get(3, TimeUnit.SECONDS))
                        .containsExactlyElementsOf(candidates.stream()
                                .map(address -> "CONNECT "
                                        + (address.getAddress().length == 16
                                                ? "[" + address.getHostAddress() + "]"
                                                : address.getHostAddress())
                                        + ":443 HTTP/1.1")
                                .toList());
            }
        }
    }

    @Test
    void socksUsesPinnedIpv4AndLeavesApplicationBytesIntactWithAndWithoutAuthentication() throws Exception {
        for (boolean authenticated : new boolean[] {false, true}) {
            try (var listener = listener();
                    var workers = Executors.newVirtualThreadPerTaskExecutor()) {
                var received = workers.submit(() -> {
                    try (var socket = listener.accept()) {
                        socket.setSoTimeout(2000);
                        var input = socket.getInputStream();
                        var output = socket.getOutputStream();
                        assertThat(input.readNBytes(3)).containsExactly(5, 1, authenticated ? 2 : 0);
                        output.write(new byte[] {5, (byte) (authenticated ? 2 : 0)});
                        if (authenticated) {
                            assertThat(input.read()).isEqualTo(1);
                            assertThat(new String(input.readNBytes(input.read()), StandardCharsets.UTF_8))
                                    .isEqualTo("用户");
                            assertThat(new String(input.readNBytes(input.read()), StandardCharsets.UTF_8))
                                    .isEqualTo("fixture-secret");
                            output.write(new byte[] {1, 0});
                        }
                        byte[] request = input.readNBytes(10);
                        output.write(new byte[] {5, 0, 0, 3, 3, 'b', 'n', 'd', 0, 0, 'o', 'k'});
                        assertThat(new String(input.readNBytes(4), StandardCharsets.UTF_8))
                                .isEqualTo("ping");
                        return request;
                    }
                });
                var route = new ProxyRoute(
                        1L,
                        2L,
                        "SOCKS5",
                        "127.0.0.1",
                        listener.getLocalPort(),
                        authenticated ? "用户" : null,
                        authenticated ? "fixture-secret" : null);
                try (var socket = ProxyTunnel.connect(route, target(), 443, deadline(), () -> {})) {
                    assertThat(new String(socket.getInputStream().readNBytes(2), StandardCharsets.UTF_8))
                            .isEqualTo("ok");
                    socket.getOutputStream().write("ping".getBytes(StandardCharsets.UTF_8));
                }
                assertThat(received.get(3, TimeUnit.SECONDS)).containsExactly(5, 1, 0, 1, 8, 8, 4, 4, 1, -69);
            }
        }
    }

    @Test
    void socksRejectsAuthenticationDowngradeTruncationAndConnectionRefusal() throws Exception {
        byte[][] responses = {{5, 0}, {5}, {5, 2, 1, 1}, {5, 2, 1, 0, 5, 5, 0, 1}};
        for (byte[] response : responses) {
            try (var listener = listener();
                    var workers = Executors.newVirtualThreadPerTaskExecutor()) {
                var completed = workers.submit(() -> {
                    try (var socket = listener.accept()) {
                        socket.getInputStream().readNBytes(3);
                        socket.getOutputStream().write(response);
                    }
                    return true;
                });
                var route = new ProxyRoute(1L, 2L, "SOCKS5", "127.0.0.1", listener.getLocalPort(), "user", "secret");
                assertThatThrownBy(() -> ProxyTunnel.connect(route, target(), 443, deadline(), () -> {}))
                        .isInstanceOf(ProxyTunnel.Failure.class)
                        .hasMessageMatching("PROXY_(AUTH_FAILED|CONNECT_INVALID|CONNECT_REJECTED|CONNECT_FAILED)");
                assertThat(completed.get(3, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    @Test
    void socksHandshakeHonorsDeadlineAndRejectsPrivateTargetsBeforeConnecting() throws Exception {
        try (var listener = listener();
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var route = new ProxyRoute(1L, 2L, "SOCKS5", "127.0.0.1", listener.getLocalPort(), null, null);
            assertThatThrownBy(() ->
                            ProxyTunnel.connect(route, InetAddress.getLoopbackAddress(), 443, deadline(), () -> {}))
                    .hasMessage("TARGET_DNS_REJECTED");
            var ended = workers.submit(() -> {
                try (var socket = listener.accept()) {
                    socket.setSoTimeout(2000);
                    assertThat(socket.getInputStream().readNBytes(3)).containsExactly(5, 1, 0);
                    return socket.getInputStream().read();
                }
            });
            assertThatThrownBy(() -> ProxyTunnel.connect(
                            route, target(), 443, Instant.now().plusMillis(250), () -> {}))
                    .isInstanceOf(java.net.SocketTimeoutException.class);
            assertThat(ended.get(3, TimeUnit.SECONDS)).isEqualTo(-1);
        }
    }

    @Test
    void vlessParsesSupportedTransportsWithoutExposingSecrets() {
        String base = "vless://11111111-1111-4111-8111-111111111111@proxy.example:443";
        for (String suffix : new String[] {
            "?type=tcp&security=tls&flow=xtls-rprx-vision&sni=example.org",
            "?type=ws&security=tls&host=example.org&path=%2Fsocket&alpn=http%2F1.1",
            "?type=grpc&security=tls&serviceName=service&mode=multi",
            "?type=tcp&security=reality&pbk=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA&sid=12ab&fp=chrome"
        }) {
            var profile = VlessProfile.parse(base + suffix);
            assertThat(profile.host()).isEqualTo("proxy.example");
            assertThat(profile.port()).isEqualTo(443);
            assertThat(profile.outbound()).containsEntry("protocol", "vless");
            assertThat(profile.toString()).doesNotContain("11111111", "example", "AAAA");
        }
        for (String suffix : new String[] {
            "?security=tls&allowInsecure=1",
            "?type=xhttp",
            "?security=reality",
            "?unknown=secret",
            "?type=tcp&type=ws",
            "?type=tcp&path=/ignored",
            "?security=none&sni=ignored",
            "?type=ws&security=reality",
            "?type=ws&path=%2F%0d%0aheader",
            "?encryption=unsupported"
        }) {
            assertThatThrownBy(() -> VlessProfile.parse(base + suffix))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining("11111111")
                    .hasMessageNotContaining("secret");
        }
    }

    static InetAddress target() throws Exception {
        return InetAddress.getByAddress(new byte[] {8, 8, 4, 4});
    }

    static Instant deadline() {
        return Instant.now().plusSeconds(3);
    }

    static ServerSocket listener() throws Exception {
        var listener = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        listener.setSoTimeout(3000);
        return listener;
    }
}
