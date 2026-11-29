package com.astral.checkin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.astral.checkin.proxy.ProxyRoute;
import com.astral.checkin.proxy.ProxyTunnel;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class CheckinProxyTransportTest {
    @Test
    void pinnedConnectUsesOnlyConfiguredProxyAndNeverLeaksProxyCredentialsIntoTheTunnel() throws Exception {
        try (var listener = listen();
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var received = executor.submit(() -> {
                try (var proxy = listener.accept()) {
                    proxy.setSoTimeout(3000);
                    var input = new BufferedReader(
                            new InputStreamReader(proxy.getInputStream(), StandardCharsets.US_ASCII));
                    var request = input.readLine();
                    var authority = input.readLine();
                    var authentication = input.readLine();
                    assertThat(input.readLine()).isEmpty();
                    proxy.getOutputStream()
                            .write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    return List.of(request, authority, authentication, input.readLine());
                }
            });
            var route = route(listener);
            var target = InetAddress.getByAddress(new byte[] {8, 8, 4, 4});
            var calls = new AtomicInteger();
            try (var tunnel = ProxyTunnel.connect(route, target, 443, deadline(), calls::incrementAndGet)) {
                tunnel.getOutputStream().write("application-data\n".getBytes(StandardCharsets.US_ASCII));
            }
            assertThat(received.get(3, TimeUnit.SECONDS))
                    .containsExactly(
                            "CONNECT 8.8.4.4:443 HTTP/1.1",
                            "Host: 8.8.4.4:443",
                            "Proxy-Authorization: Basic "
                                    + Base64.getEncoder()
                                            .encodeToString("fixture:private".getBytes(StandardCharsets.UTF_8)),
                            "application-data");
            assertThat(calls).hasValue(3);
            assertThat(route.toString()).doesNotContain("fixture", "private", "127.0.0.1");
        }
    }

    @Test
    void dualStackDnsPinsTheIpv6TargetAndAuthenticationRefusalDoesNotRetry() throws Exception {
        try (var listener = listen();
                var executor = Executors.newVirtualThreadPerTaskExecutor();
                var transport = new CheckinHttpTransport((host, deadline) -> new InetAddress[] {
                    InetAddress.getByName("2606:4700:4700::1111"),
                    InetAddress.getByAddress(host, new byte[] {8, 8, 4, 4})
                })) {
            var received = executor.submit(() -> {
                try (var proxy = listener.accept()) {
                    proxy.setSoTimeout(3000);
                    var input = new BufferedReader(
                            new InputStreamReader(proxy.getInputStream(), StandardCharsets.US_ASCII));
                    String first = input.readLine();
                    while (!input.readLine().isEmpty()) {
                        // Consume CONNECT headers before replying.
                    }
                    proxy.getOutputStream()
                            .write("HTTP/1.1 407 Proxy Authentication Required\r\nContent-Length: 0\r\n\r\n"
                                    .getBytes(StandardCharsets.US_ASCII));
                    return first;
                }
            });
            var origin = "https://example.test";
            var calls = new AtomicInteger();
            var fences = new AtomicInteger();
            assertThatThrownBy(() -> transport.send(
                            Set.of(origin),
                            URI.create(origin + "/checkin"),
                            "GET",
                            Map.of(),
                            new byte[0],
                            new CheckinCookieJar(Set.of(origin), List.of()),
                            deadline(),
                            calls::incrementAndGet,
                            false,
                            route(listener),
                            false,
                            fences::incrementAndGet))
                    .isInstanceOf(CheckinHttpTransport.Failure.class)
                    .hasMessage("PROXY_AUTH_FAILED");
            assertThat(received.get(3, TimeUnit.SECONDS))
                    .isEqualTo("CONNECT [2606:4700:4700:0:0:0:0:1111]:443 HTTP/1.1");
            assertThat(calls).hasValue(0);
            assertThat(fences).hasValueGreaterThanOrEqualTo(3);
        }
    }

    private static ServerSocket listen() throws Exception {
        var socket = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        socket.setSoTimeout(3000);
        return socket;
    }

    private static Instant deadline() {
        return Instant.now().plusSeconds(3);
    }

    private static ProxyRoute route(ServerSocket listener) {
        return new ProxyRoute(1L, 9L, "HTTP", "127.0.0.1", listener.getLocalPort(), "fixture", "private");
    }
}
