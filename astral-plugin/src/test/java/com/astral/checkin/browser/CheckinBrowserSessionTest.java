package com.astral.checkin.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.astral.checkin.CheckinBrowserWorkflow;
import com.astral.checkin.proxy.ProxyRoute;
import com.microsoft.playwright.options.Cookie;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

@EnabledIfSystemProperty(named = "audit.chrome.executable", matches = ".+")
class CheckinBrowserSessionTest {
    @TempDir
    Path profiles;

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final CheckinBrowserWorkflow.DomValue SUBJECT =
            new CheckinBrowserWorkflow.DomValue("#subject", CheckinBrowserWorkflow.Source.TEXT, null);

    @Test
    void realChromeCookieAndLocalStorageStayIsolatedPerAccount() throws Exception {
        try (CheckinBrowserFixture fixture = new CheckinBrowserFixture(LocalDate.of(2026, 11, 20))) {
            AtomicInteger fences = new AtomicInteger();
            try (var alice = fixture.worker(profiles)
                    .open(
                            1,
                            Set.of(fixture.origin),
                            ProxyRoute.direct(),
                            Instant.now().plusSeconds(45),
                            fences::incrementAndGet,
                            null)) {
                alice.install(
                        List.of(new Cookie("sid", "Alice")
                                .setDomain("fixture.example")
                                .setPath("/")),
                        JSON.valueToTree(java.util.Map.of(
                                "origins",
                                List.of(java.util.Map.of(
                                        "origin",
                                        fixture.origin,
                                        "localStorage",
                                        List.of(java.util.Map.of("name", "token", "value", "ALICE_PRIVATE")))))));
                alice.navigate(fixture.origin, "/identity", CheckinBrowserWorkflow.Load.DOMCONTENTLOADED, 5000);
                assertEquals("Alice", alice.read(SUBJECT, 5000));
                assertEquals(
                        "ALICE_PRIVATE",
                        alice.read(
                                new CheckinBrowserWorkflow.DomValue(
                                        "#storage", CheckinBrowserWorkflow.Source.TEXT, null),
                                5000));
            }
            try (var bob = fixture.worker(profiles)
                    .open(
                            2,
                            Set.of(fixture.origin),
                            ProxyRoute.direct(),
                            Instant.now().plusSeconds(45),
                            fences::incrementAndGet,
                            null)) {
                bob.install(
                        List.of(new Cookie("sid", "Bob")
                                .setDomain("fixture.example")
                                .setPath("/")),
                        JSON.valueToTree(java.util.Map.of("origins", List.of())));
                bob.navigate(fixture.origin, "/identity", CheckinBrowserWorkflow.Load.DOMCONTENTLOADED, 5000);
                assertEquals("Bob", bob.read(SUBJECT, 5000));
                assertEquals(
                        "empty",
                        bob.read(
                                new CheckinBrowserWorkflow.DomValue(
                                        "#storage", CheckinBrowserWorkflow.Source.TEXT, null),
                                5000));
            }
            assertTrue(fences.get() >= 4);
            try (var entries = Files.list(profiles)) {
                assertEquals(0, entries.count());
            }
        }
    }

    @Test
    void realDomClickWaitsForRemoteCompletionAndDoesNotUseProtocolFallback() throws Exception {
        try (var fixture = new CheckinBrowserFixture(LocalDate.of(2026, 11, 20));
                var session = fixture.worker(profiles)
                        .open(
                                1,
                                Set.of(fixture.origin),
                                ProxyRoute.direct(),
                                Instant.now().plusSeconds(40),
                                () -> {},
                                null)) {
            session.install(
                    List.of(new Cookie("sid", "Alice")
                            .setDomain("fixture.example")
                            .setPath("/")),
                    JSON.valueToTree(java.util.Map.of("origins", List.of())));
            session.navigate(fixture.origin, "/form", CheckinBrowserWorkflow.Load.DOMCONTENTLOADED, 5000);
            session.allowWrites(true);
            session.click("#checkin", 5000);
            session.waitFor("#completed", CheckinBrowserWorkflow.WaitState.VISIBLE, "done", 5000);
            assertEquals(1, fixture.writes.get());
            assertEquals(
                    1,
                    fixture.requests.stream()
                            .filter(value -> value.startsWith("POST /checkin"))
                            .count());
        }
    }

    @Test
    void redirectedPrivateDestinationIsBlockedBeforeSocketConnection() throws Exception {
        try (var fixture = new CheckinBrowserFixture(LocalDate.of(2026, 11, 20));
                var session = fixture.worker(profiles)
                        .open(
                                1,
                                Set.of(fixture.origin),
                                ProxyRoute.direct(),
                                Instant.now().plusSeconds(40),
                                () -> {},
                                null)) {
            fixture.redirect = "http://127.0.0.1:9/private";
            assertThrows(
                    RuntimeException.class,
                    () -> session.navigate(
                            fixture.origin, "/redirect", CheckinBrowserWorkflow.Load.DOMCONTENTLOADED, 5000));
            assertTrue(fixture.requests.stream().anyMatch(value -> value.contains("/redirect")));
            assertTrue(fixture.requests.stream().noneMatch(value -> value.contains("/private")));
        }
    }

    @Test
    void fenceRevocationStopsTheNextNetworkRequest() throws Exception {
        AtomicInteger generation = new AtomicInteger();
        try (var fixture = new CheckinBrowserFixture(LocalDate.of(2026, 11, 20));
                var session = fixture.worker(profiles)
                        .open(
                                1,
                                Set.of(fixture.origin),
                                ProxyRoute.direct(),
                                Instant.now().plusSeconds(40),
                                () -> {
                                    if (generation.get() > 0) throw new IllegalStateException("REVOKED");
                                },
                                null)) {
            session.navigate(fixture.origin, "/identity", CheckinBrowserWorkflow.Load.DOMCONTENTLOADED, 5000);
            generation.incrementAndGet();
            assertThrows(
                    RuntimeException.class,
                    () -> session.navigate(
                            fixture.origin, "/today", CheckinBrowserWorkflow.Load.DOMCONTENTLOADED, 5000));
            assertFalse(fixture.requests.stream().anyMatch(value -> value.contains("/today")));
        }
    }

    @Test
    void authScreensHaveNoScreenshotByDefault() throws Exception {
        try (var fixture = new CheckinBrowserFixture(LocalDate.of(2026, 11, 20));
                var session = fixture.worker(profiles)
                        .open(
                                1,
                                Set.of(fixture.origin),
                                ProxyRoute.direct(),
                                Instant.now().plusSeconds(40),
                                () -> {},
                                null)) {
            session.navigate(fixture.origin, "/identity", CheckinBrowserWorkflow.Load.DOMCONTENTLOADED, 5000);
            assertEquals(null, session.failureScreenshot());
            session.sensitive(false);
            assertTrue(session.failureScreenshot().length > 100);
        }
    }
}
