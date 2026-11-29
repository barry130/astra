package com.astral.checkin.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.astral.checkin.proxy.ProxyRoute;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class CheckinBrowserGatewayTest {
    @Test
    void unreachableIpv6TriesIpv4WithoutChangingTheSelectedProxy() throws Exception {
        var candidates = new CopyOnWriteArrayList<String>();
        var proxy = new ProxyRoute(1L, 2L, "SOCKS5", "proxy.example", 1080, null, null);
        try (var gateway = new CheckinBrowserGateway(
                Set.of("https://site.example"),
                proxy,
                Instant.now().plusSeconds(5),
                () -> {},
                host -> new InetAddress[] {
                    InetAddress.getByName("2606:4700:4700::1111"), InetAddress.getByName("8.8.8.8")
                },
                (route, pinned, port, deadline, fence) -> {
                    assertEquals(proxy, route);
                    candidates.add(pinned.getHostAddress());
                    throw new java.net.ConnectException("Fixture route unavailable");
                })) {
            URI address = URI.create(gateway.address());
            try (var client = new Socket(address.getHost(), address.getPort())) {
                client.setSoTimeout(5000);
                client.getOutputStream()
                        .write("CONNECT site.example:443 HTTP/1.1\r\nHost: site.example:443\r\n\r\n"
                                .getBytes(StandardCharsets.US_ASCII));
                assertEquals(-1, client.getInputStream().read());
            }
            assertEquals(List.of("2606:4700:4700:0:0:0:0:1111", "8.8.8.8"), candidates);
            assertTrue(gateway.failed());
        }
    }

    @Test
    void mixedPublicPrivateDnsAnswerIsRejectedAsAWhole() throws Exception {
        AtomicInteger sockets = new AtomicInteger();
        try (var gateway = new CheckinBrowserGateway(
                Set.of("https://site.example"),
                ProxyRoute.direct(),
                Instant.now().plusSeconds(15),
                () -> {},
                host -> new InetAddress[] {InetAddress.getByName("8.8.8.8"), InetAddress.getByName("127.0.0.1")},
                (route, pinned, port, deadline, fence) -> {
                    sockets.incrementAndGet();
                    throw new IOException("should not connect");
                })) {
            assertThrows(IOException.class, () -> gateway.validate(URI.create("https://site.example/private")));
            assertEquals(0, sockets.get());
        }
    }

    @Test
    void dnsRebindingBetweenInterceptAndConnectNeverUsesPrivateAddress() throws Exception {
        AtomicInteger queries = new AtomicInteger(), sockets = new AtomicInteger();
        try (var gateway = new CheckinBrowserGateway(
                Set.of("https://site.example"),
                ProxyRoute.direct(),
                Instant.now().plusSeconds(15),
                () -> {},
                host -> new InetAddress[] {
                    InetAddress.getByName(queries.incrementAndGet() == 1 ? "8.8.8.8" : "127.0.0.1")
                },
                (route, pinned, port, deadline, fence) -> {
                    sockets.incrementAndGet();
                    throw new IOException("should not connect");
                })) {
            gateway.validate(URI.create("https://site.example/"));
            URI address = URI.create(gateway.address());
            try (Socket client = new Socket(address.getHost(), address.getPort())) {
                client.setSoTimeout(5000);
                client.getOutputStream()
                        .write("CONNECT site.example:443 HTTP/1.1\r\nHost: site.example:443\r\n\r\n"
                                .getBytes(StandardCharsets.ISO_8859_1));
                assertEquals(-1, client.getInputStream().read());
            }
            assertEquals(0, sockets.get());
            assertTrue(gateway.failed());
        }
    }

    @Test
    void configuredUpstreamFailureCannotFallBackToAnotherSocket() throws Exception {
        AtomicInteger sockets = new AtomicInteger();
        ProxyRoute proxy = new ProxyRoute(1L, 2L, "HTTP", "proxy.example", 8080, "private-user", "private-pass");
        try (var gateway = new CheckinBrowserGateway(
                Set.of("https://site.example"),
                proxy,
                Instant.now().plusSeconds(15),
                () -> {},
                host -> new InetAddress[] {InetAddress.getByName("8.8.8.8")},
                (route, pinned, port, deadline, fence) -> {
                    assertEquals(1L, route.leaseId());
                    assertEquals("8.8.8.8", pinned.getHostAddress());
                    assertEquals(443, port);
                    sockets.incrementAndGet();
                    throw new IOException("upstream unavailable");
                })) {
            URI address = URI.create(gateway.address());
            try (Socket client = new Socket(address.getHost(), address.getPort())) {
                client.setSoTimeout(5000);
                client.getOutputStream()
                        .write("CONNECT site.example:443 HTTP/1.1\r\nHost: site.example:443\r\n\r\n"
                                .getBytes(StandardCharsets.ISO_8859_1));
                assertEquals(-1, client.getInputStream().read());
            }
            assertEquals(1, sockets.get());
        }
    }
}
