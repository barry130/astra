package com.astral.checkin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.astral.checkin.CheckinDtos.CookieEntry;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CheckinHttpTransportTest {

    private static final URI SITE = URI.create("https://signin.example.test");
    private static final URI AUX = URI.create("https://aux.example.test");
    private static final Set<String> ORIGINS = Set.of(SITE.toString(), AUX.toString());
    private static final Runnable ACTIVE = () -> {};
    private HttpServer fixture;
    private CheckinHttpTransport transport;
    private java.util.concurrent.atomic.AtomicReference<String> initialCookie =
            new java.util.concurrent.atomic.AtomicReference<>();

    @BeforeEach
    void startFixture() throws Exception {
        fixture = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fixture.createContext("/profile/me", exchange -> {
            initialCookie.set(exchange.getRequestHeaders().getFirst("Cookie"));
            exchange.getResponseHeaders().set("Location", AUX.resolve("/other").toString());
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        fixture.createContext("/other", exchange -> {
            boolean clean = exchange.getRequestHeaders().getFirst("Cookie") == null
                    && exchange.getRequestHeaders().getFirst("Authorization") == null;
            byte[] body = (clean ? "alice" : "leaked").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        fixture.createContext("/outside", exchange -> {
            exchange.getResponseHeaders().set("Location", "https://external.example.test/other");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        fixture.start();
        HttpClient client = HttpClient.newHttpClient();
        int port = fixture.getAddress().getPort();
        transport = new CheckinHttpTransport((uri, method, headers, body, deadline, beforeSend) -> {
            beforeSend.run();
            HttpRequest.Builder request = HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + port + uri.getRawPath()))
                    .timeout(Duration.ofSeconds(3));
            headers.forEach(request::header);
            var response = client.send(
                    request.method(method, HttpRequest.BodyPublishers.ofByteArray(body))
                            .build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            return new CheckinHttpTransport.Response(
                    response.statusCode(), response.headers().map(), response.body());
        });
    }

    @AfterEach
    void stopFixture() {
        if (fixture != null) {
            fixture.stop(0);
        }
        if (transport != null) {
            transport.close();
        }
    }

    @Test
    void sendsDuplicateCookieNamesByPathAndDoesNotForwardSessionToOtherOrigin() {
        var jar = new CheckinCookieJar(
                ORIGINS,
                List.of(
                        cookie("root", "/", null),
                        cookie("specific", "/profile", null),
                        cookie("expired", "/profile/me", Instant.EPOCH)));
        AtomicInteger fenced = new AtomicInteger();
        var response = transport.send(
                ORIGINS,
                SITE.resolve("/profile/me"),
                "GET",
                Map.of("Authorization", "Bearer test"),
                new byte[0],
                jar,
                Instant.now().plusSeconds(5),
                fenced::incrementAndGet,
                false);

        assertThat(initialCookie.get()).isEqualTo("sid=specific; sid=root");
        assertThat(response.status()).isEqualTo(200);
        assertThat(new String(response.body(), StandardCharsets.UTF_8)).isEqualTo("alice");
        assertThat(fenced).hasValue(2);
    }

    @Test
    void rejectsRedirectOutsideAllowlistBeforeSecondRequest() {
        AtomicInteger fenced = new AtomicInteger();
        assertThatThrownBy(() -> transport.send(
                        ORIGINS,
                        SITE.resolve("/outside"),
                        "GET",
                        Map.of(),
                        new byte[0],
                        new CheckinCookieJar(ORIGINS, List.of()),
                        Instant.now().plusSeconds(5),
                        fenced::incrementAndGet,
                        false))
                .isInstanceOf(CheckinHttpTransport.Failure.class)
                .hasMessage("TARGET_NOT_ALLOWED");
        assertThat(fenced).hasValue(1);
    }

    @Test
    void failsClosedForUnpermittedOriginAndExpiredDeadline() {
        assertThatThrownBy(() -> transport.send(
                        ORIGINS,
                        SITE,
                        "GET",
                        Map.of(),
                        new byte[0],
                        new CheckinCookieJar(ORIGINS, List.of()),
                        Instant.EPOCH,
                        ACTIVE,
                        false))
                .isInstanceOf(CheckinHttpTransport.Failure.class)
                .hasMessage("REQUEST_TIMEOUT");
        assertThatThrownBy(() -> transport.send(
                        Set.of(),
                        SITE,
                        "GET",
                        Map.of(),
                        new byte[0],
                        new CheckinCookieJar(ORIGINS, List.of()),
                        Instant.now().plusSeconds(10),
                        ACTIVE,
                        false))
                .isInstanceOf(CheckinHttpTransport.Failure.class)
                .hasMessage("TARGET_NOT_ALLOWED");
    }

    private static CookieEntry cookie(String value, String path, Instant expiresAt) {
        return new CookieEntry("sid", value, SITE.getHost(), path, true, true, true, null, expiresAt);
    }
}
