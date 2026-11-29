package com.astral.checkin.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.astral.checkin.proxy.ProxyRoute;
import com.microsoft.playwright.Playwright;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ManagedCheckinChromeTest {
    @TempDir
    Path directory;

    @Test
    void expiredDeadlineNeverStartsDriverOrBrowser() throws Exception {
        Path executable = Files.createFile(directory.resolve("owned-fixture-executable"));
        Playwright driver = mock(Playwright.class);
        AtomicInteger creates = new AtomicInteger();
        var worker = new ManagedCheckinChrome(
                executable.toString(), directory.resolve("profiles").toString(), CheckinBrowserGateway::new, env -> {
                    creates.incrementAndGet();
                    return driver;
                });
        assertThrows(
                IOException.class,
                () -> worker.open(
                        1,
                        Set.of("https://site.example"),
                        ProxyRoute.direct(),
                        Instant.now().minusSeconds(1),
                        () -> {},
                        null));
        assertEquals(0, creates.get());
        verifyNoInteractions(driver);
    }

    @Test
    void initializationTimeoutClosesLateDriverWithoutLaunchingBrowser() throws Exception {
        Path executable = Files.createFile(directory.resolve("owned-fixture-executable"));
        Playwright driver = mock(Playwright.class);
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1), closed = new CountDownLatch(1);
        doAnswer(invocation -> {
                    closed.countDown();
                    return null;
                })
                .when(driver)
                .close();
        var worker = new ManagedCheckinChrome(
                executable.toString(),
                directory.resolve("profiles").toString(),
                CheckinBrowserGateway::new,
                environment -> {
                    assertEquals(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1"), environment);
                    started.countDown();
                    try {
                        assertTrue(release.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(interrupted);
                    }
                    return driver;
                });
        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var outcome = callers.submit(() -> assertThrows(
                    IOException.class,
                    () -> worker.open(
                            1,
                            Set.of("https://site.example"),
                            ProxyRoute.direct(),
                            Instant.now().plusMillis(300),
                            () -> {},
                            null)));
            try {
                assertTrue(started.await(2, TimeUnit.SECONDS));
                outcome.get(2, TimeUnit.SECONDS);
                verifyNoInteractions(driver);
            } finally {
                release.countDown();
            }
            assertTrue(closed.await(2, TimeUnit.SECONDS));
            org.mockito.Mockito.verify(driver).close();
            org.mockito.Mockito.verifyNoMoreInteractions(driver);
        }
    }
}
