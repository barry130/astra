package com.astral.checkin.browser;

import com.astral.checkin.proxy.ProxyRoute;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.options.Proxy;
import com.microsoft.playwright.options.ServiceWorkerPolicy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Launches only owned Chrome processes. No CDP endpoint or personal browser profile can be supplied. */
@Component
public final class ManagedCheckinChrome {
    private static final Logger LOG = LoggerFactory.getLogger(ManagedCheckinChrome.class);
    private static final Semaphore INITIALIZERS = new Semaphore(8, true);
    private final Path executable;
    private final Path profiles;

    @FunctionalInterface
    public interface GatewayFactory {
        CheckinBrowserGateway open(Set<String> origins, ProxyRoute route, Instant deadline, Runnable fence)
                throws IOException;
    }

    @FunctionalInterface
    public interface DriverFactory {
        Playwright create(Map<String, String> environment);
    }

    private final GatewayFactory gateways;
    private final DriverFactory drivers;
    private final List<String> fixtureCertificateSpkiPins;

    @Autowired
    public ManagedCheckinChrome(
            @Value("${astral.checkin.browser.executable:C:/Program Files/Google/Chrome/Application/chrome.exe}")
                    String executable,
            @Value("${astral.checkin.browser.profile-root:./data/checkin/browser}") String profiles) {
        this(executable, profiles, CheckinBrowserGateway::new, List.of());
    }

    public ManagedCheckinChrome(String executable, String profiles, GatewayFactory gateways) {
        this(
                executable,
                profiles,
                gateways,
                environment -> Playwright.create(new Playwright.CreateOptions().setEnv(environment)),
                List.of());
    }
    /** Fixture-only trust for an exact bounded SPKI set; the Spring constructor always supplies an empty list. */
    public ManagedCheckinChrome(
            String executable, String profiles, GatewayFactory gateways, List<String> fixtureCertificateSpkiPins) {
        this(
                executable,
                profiles,
                gateways,
                environment -> Playwright.create(new Playwright.CreateOptions().setEnv(environment)),
                fixtureCertificateSpkiPins);
    }
    /** Explicit external-tool test seams; trust exceptions are never read from configuration or environment. */
    public ManagedCheckinChrome(String executable, String profiles, GatewayFactory gateways, DriverFactory drivers) {
        this(executable, profiles, gateways, drivers, List.of());
    }

    public ManagedCheckinChrome(
            String executable,
            String profiles,
            GatewayFactory gateways,
            DriverFactory drivers,
            List<String> fixtureCertificateSpkiPins) {
        this.executable = Path.of(executable).toAbsolutePath().normalize();
        this.profiles = Path.of(profiles).toAbsolutePath().normalize();
        this.gateways = gateways;
        this.drivers = drivers;
        this.fixtureCertificateSpkiPins = validateFixturePins(fixtureCertificateSpkiPins);
    }

    static List<String> validateFixturePins(List<String> pins) {
        if (pins == null || pins.size() > 4) throw new IllegalArgumentException("Invalid fixture certificate pin set");
        var validated = new ArrayList<String>(pins.size());
        for (String pin : pins) {
            try {
                byte[] digest = Base64.getDecoder().decode(pin);
                if (digest.length != 32
                        || !Base64.getEncoder().encodeToString(digest).equals(pin))
                    throw new IllegalArgumentException("Invalid fixture certificate SPKI pin");
                validated.add(pin);
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("Invalid fixture certificate SPKI pin", invalid);
            }
        }
        return List.copyOf(validated);
    }

    List<String> chromiumArgs() {
        var args = new ArrayList<>(List.of(
                "--disable-background-networking",
                "--disable-component-update",
                "--disable-sync",
                "--no-first-run",
                "--disable-default-apps",
                "--disable-quic",
                "--proxy-bypass-list=<-loopback>",
                "--force-webrtc-ip-handling-policy=disable_non_proxied_udp",
                "--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1"));
        if (!fixtureCertificateSpkiPins.isEmpty())
            args.add("--ignore-certificate-errors-spki-list=" + String.join(",", fixtureCertificateSpkiPins));
        return List.copyOf(args);
    }

    public boolean available() {
        return Files.isRegularFile(executable);
    }

    public CheckinBrowserSession open(
            long accountId, Set<String> origins, ProxyRoute route, Instant deadline, Runnable fence, String userAgent)
            throws IOException {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("BROWSER_IO_IN_TRANSACTION");
        if (accountId < 1 || !available()) throw new IllegalStateException("BROWSER_WORKER_UNAVAILABLE");
        remaining(deadline);
        fence.run();
        Files.createDirectories(profiles);
        if (Files.isSymbolicLink(profiles)) throw new IOException("BROWSER_PROFILE_ROOT_INVALID");
        Path profile = Files.createTempDirectory(profiles, "account-" + accountId + "-");
        CheckinBrowserGateway gateway = null;
        Playwright driver = null;
        BrowserContext context = null;
        try {
            gateway = gateways.open(origins, route, deadline, fence);
            driver = initialize(deadline);
            fence.run();
            var options = new BrowserType.LaunchPersistentContextOptions()
                    .setExecutablePath(executable)
                    .setHeadless(true)
                    .setAcceptDownloads(false)
                    .setServiceWorkers(ServiceWorkerPolicy.BLOCK)
                    .setProxy(new Proxy(gateway.address()).setBypass(""))
                    .setTimeout(remaining(deadline))
                    .setViewportSize(1280, 800)
                    .setArgs(chromiumArgs());
            if (userAgent != null && !userAgent.isBlank()) options.setUserAgent(userAgent);
            // Future.get publishes the fully initialized driver. Its initializer never touches it again.
            // Launch finishes before the session's synchronized API takes ownership; calls never overlap.
            synchronized (driver) {
                context = driver.chromium().launchPersistentContext(profile, options);
                remaining(deadline);
                fence.run();
                return new CheckinBrowserSession(driver, context, gateway, profile, origins, deadline, fence);
            }
        } catch (RuntimeException | IOException failure) {
            try {
                if (context != null) context.close();
            } finally {
                try {
                    if (driver != null) driver.close();
                } finally {
                    if (gateway != null) gateway.close();
                    deleteOwned(profile);
                }
            }
            throw new IOException("BROWSER_WORKER_START_FAILED", failure);
        }
    }

    private Playwright initialize(Instant deadline) throws IOException {
        long budget = remaining(deadline);
        try {
            if (!INITIALIZERS.tryAcquire(budget, TimeUnit.MILLISECONDS))
                throw new IOException("BROWSER_INITIALIZER_BUSY");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("BROWSER_INITIALIZER_INTERRUPTED", interrupted);
        }
        var result = new CompletableFuture<Playwright>();
        Thread.ofVirtual().name("checkin-playwright-initialize").start(() -> {
            try {
                result.complete(drivers.create(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            } finally {
                INITIALIZERS.release();
            }
        });
        try {
            return result.get(remaining(deadline), TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            closeLate(result);
            throw new IOException("BROWSER_INITIALIZER_INTERRUPTED", interrupted);
        } catch (TimeoutException timeout) {
            closeLate(result);
            throw new IOException("BROWSER_INITIALIZER_DEADLINE", timeout);
        } catch (ExecutionException failure) {
            throw new IOException("BROWSER_INITIALIZER_FAILED", failure.getCause());
        } catch (IOException expired) {
            closeLate(result);
            throw expired;
        }
    }

    private static void closeLate(CompletableFuture<Playwright> result) {
        // A timed-out initializer has no browser/context and cannot submit business requests.
        // Its result is never handed to the caller; the late close cannot overlap another driver call.
        result.thenAccept(driver -> {
            try {
                driver.close();
            } catch (RuntimeException failure) {
                LOG.warn("Late checkin browser driver close failed");
            }
        });
    }

    private static long remaining(Instant deadline) throws IOException {
        long millis = Duration.between(Instant.now(), deadline).toMillis();
        if (millis <= 0) throw new IOException("BROWSER_INITIALIZER_DEADLINE");
        return Math.min(30_000, millis);
    }

    static void deleteOwned(Path profile) throws IOException {
        try (var paths = Files.walk(profile)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }
}
