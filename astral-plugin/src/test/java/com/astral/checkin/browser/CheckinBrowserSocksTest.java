package com.astral.checkin.browser;

import static org.assertj.core.api.Assertions.assertThat;

import com.astral.checkin.proxy.ProxyRoute;
import com.astral.checkin.proxy.ProxyTunnel;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class CheckinBrowserSocksTest {
    @Test
    void browserConnectUsesTheRealSocksTransportWithPinnedTargetAndKeepsAuthenticationOutsideTheTunnel()
            throws Exception {
        try (var listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            listener.setSoTimeout(3000);
            var received = workers.submit(() -> {
                try (var proxy = listener.accept()) {
                    proxy.setSoTimeout(3000);
                    var input = proxy.getInputStream();
                    var output = proxy.getOutputStream();
                    assertThat(input.readNBytes(3)).containsExactly(5, 1, 2);
                    output.write(new byte[] {5, 2});
                    assertThat(input.read()).isEqualTo(1);
                    assertThat(new String(input.readNBytes(input.read()), StandardCharsets.UTF_8))
                            .isEqualTo("fixture-user");
                    assertThat(new String(input.readNBytes(input.read()), StandardCharsets.UTF_8))
                            .isEqualTo("fixture-secret");
                    output.write(new byte[] {1, 0});
                    assertThat(input.readNBytes(10)).containsExactly(5, 1, 0, 1, 8, 8, 4, 4, 1, -69);
                    output.write(new byte[] {5, 0, 0, 1, 127, 0, 0, 1, 0, 0});
                    String payload = new String(input.readNBytes(4), StandardCharsets.UTF_8);
                    output.write("pong".getBytes(StandardCharsets.UTF_8));
                    return payload;
                }
            });
            var route = new ProxyRoute(
                    1L, 2L, "SOCKS5", "127.0.0.1", listener.getLocalPort(), "fixture-user", "fixture-secret");
            try (var gateway = new CheckinBrowserGateway(
                    Set.of("https://site.example"),
                    route,
                    Instant.now().plusSeconds(5),
                    () -> {},
                    host -> new InetAddress[] {InetAddress.getByAddress(new byte[] {8, 8, 4, 4})},
                    ProxyTunnel::connect)) {
                URI local = URI.create(gateway.address());
                try (var browser = new Socket(local.getHost(), local.getPort())) {
                    browser.setSoTimeout(3000);
                    browser.getOutputStream()
                            .write("CONNECT site.example:443 HTTP/1.1\r\nHost: site.example:443\r\n\r\n"
                                    .getBytes(StandardCharsets.US_ASCII));
                    var header = new StringBuilder();
                    while (!header.toString().endsWith("\r\n\r\n")) {
                        int next = browser.getInputStream().read();
                        assertThat(next).isGreaterThanOrEqualTo(0);
                        header.append((char) next);
                    }
                    assertThat(header.toString()).startsWith("HTTP/1.1 200");
                    browser.getOutputStream().write("ping".getBytes(StandardCharsets.UTF_8));
                    assertThat(new String(browser.getInputStream().readNBytes(4), StandardCharsets.UTF_8))
                            .isEqualTo("pong");
                }
            }
            assertThat(received.get(3, TimeUnit.SECONDS)).isEqualTo("ping");
        }
    }
}
