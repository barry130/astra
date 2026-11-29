package com.astral.checkin.browser;

import com.astral.checkin.CheckinBrowserWorkflow;
import com.astral.checkin.CheckinBrowserWorkflow.DomValue;
import com.astral.checkin.CheckinBrowserWorkflow.Load;
import com.astral.checkin.CheckinBrowserWorkflow.WaitState;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.CDPSession;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Route;
import com.microsoft.playwright.options.WaitForSelectorState;
import com.microsoft.playwright.options.WaitUntilState;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Synchronous owned browser context: user configuration supplies CSS/data, never JavaScript. */
public final class CheckinBrowserSession implements AutoCloseable {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final Playwright driver;
    private final BrowserContext context;
    private final Page page;
    private final CheckinBrowserGateway gateway;
    private final Path profile;
    private final Set<String> origins;
    private final Instant deadline;
    private final Runnable fence;
    private final AtomicBoolean writes = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicReference<String> failure = new AtomicReference<>();
    private final Map<String, Long> bytes = new HashMap<>();
    private int requests;
    private Runnable requestBudget = () -> {};
    private boolean sensitive = true;

    CheckinBrowserSession(
            Playwright driver,
            BrowserContext context,
            CheckinBrowserGateway gateway,
            Path profile,
            Set<String> origins,
            Instant deadline,
            Runnable fence) {
        this.driver = driver;
        this.context = context;
        this.gateway = gateway;
        this.profile = profile;
        this.origins = Set.copyOf(origins);
        this.deadline = deadline;
        this.fence = fence;
        page = context.pages().isEmpty() ? context.newPage() : context.pages().getFirst();
        context.setDefaultTimeout(15_000);
        context.route("**/*", this::request);
        context.routeWebSocket("**/*", socket -> {
            failure.compareAndSet(null, "BROWSER_WEBSOCKET_DENIED");
            socket.close();
        });
        context.onPage(popup -> {
            if (popup != page) {
                failure.compareAndSet(null, "BROWSER_POPUP_DENIED");
                popup.close();
            }
        });
        context.onDownload(download -> {
            failure.compareAndSet(null, "BROWSER_DOWNLOAD_DENIED");
            download.cancel();
        });
        page.onDialog(dialog -> dialog.dismiss());
        CDPSession cdp = context.newCDPSession(page);
        cdp.send("Network.enable");
        cdp.on("Network.dataReceived", event -> {
            String id = event.get("requestId").getAsString();
            long total = bytes.merge(id, event.get("dataLength").getAsLong(), Long::sum);
            if (total > CheckinBrowserWorkflow.MAX_RESPONSE_BYTES) {
                failure.compareAndSet(null, "BROWSER_RESPONSE_LIMIT");
                cdp.send("Page.stopLoading");
            }
        });
        cdp.on(
                "Network.loadingFinished",
                event -> bytes.remove(event.get("requestId").getAsString()));
        cdp.on(
                "Network.loadingFailed",
                event -> bytes.remove(event.get("requestId").getAsString()));
        // These APIs can bypass HTTP interception or persist workers beyond the step boundary.
        context.addInitScript(
                "(() => { for (const key of ['RTCPeerConnection','webkitRTCPeerConnection','WebTransport']) Object.defineProperty(globalThis,key,{value:undefined,writable:false}); })();");
    }

    private void request(Route route) {
        try {
            check();
            if (++requests > 2000) throw new IllegalStateException("BROWSER_REQUEST_LIMIT");
            var request = route.request();
            if (request.postDataBuffer() != null && request.postDataBuffer().length > 65536)
                throw new IllegalStateException("BROWSER_REQUEST_LIMIT");
            if (!writes.get() && !Set.of("GET", "HEAD", "OPTIONS").contains(request.method()))
                throw new IllegalStateException("BROWSER_UNDECLARED_WRITE");
            if (Set.of("eventsource", "websocket", "media").contains(request.resourceType()))
                throw new IllegalStateException("BROWSER_STREAM_DENIED");
            gateway.validate(URI.create(request.url()));
            requestBudget.run();
            fence.run();
            route.resume();
        } catch (RuntimeException | IOException denied) {
            failure.compareAndSet(null, "BROWSER_REQUEST_DENIED");
            route.abort("blockedbyclient");
        }
    }

    public synchronized void install(List<com.microsoft.playwright.options.Cookie> cookies, JsonNode storage) {
        CheckinBrowserCredentials.validateStorage(storage, origins);
        context.addCookies(cookies);
        if (!storage.path("origins").isEmpty()) {
            Path state = null;
            try {
                state = java.nio.file.Files.createTempFile(profile, "storage-", ".json");
                var document = JSON.createObjectNode();
                document.putArray("cookies");
                document.set("origins", storage.path("origins"));
                java.nio.file.Files.writeString(state, document.toString());
                context.setStorageState(state);
                context.addCookies(cookies);
            } catch (IOException failure) {
                throw new IllegalStateException("BROWSER_STORAGE_RESTORE_FAILED", failure);
            } finally {
                if (state != null)
                    try {
                        java.nio.file.Files.deleteIfExists(state);
                    } catch (IOException failure) {
                        throw new IllegalStateException("BROWSER_STORAGE_CLEANUP_FAILED", failure);
                    }
            }
        }
    }

    public synchronized void beforeRequest(Runnable budget) {
        requestBudget = java.util.Objects.requireNonNull(budget);
    }

    public synchronized void allowWrites(boolean value) {
        writes.set(value);
    }

    public synchronized void sensitive(boolean value) {
        sensitive = value;
    }

    public synchronized void check() {
        if (closed.get() || !Instant.now().isBefore(deadline)) throw new IllegalStateException("BROWSER_DEADLINE");
        if (failure.get() != null) throw new IllegalStateException(failure.get());
        fence.run();
    }

    private double timeout(int requested) {
        check();
        return Math.max(
                1, Math.min(requested, Duration.between(Instant.now(), deadline).toMillis()));
    }

    private URI target(String base, String path) {
        CheckinBrowserWorkflow.relative(path, "path");
        URI target = URI.create(base).resolve(path);
        if (!origins.contains(CheckinBrowserGateway.origin(target)))
            throw new IllegalArgumentException("BROWSER_ORIGIN_DENIED");
        return target;
    }

    public synchronized void navigate(String base, String path, Load load, int millis) {
        page.navigate(
                target(base, path).toASCIIString(),
                new Page.NavigateOptions()
                        .setTimeout(timeout(millis))
                        .setWaitUntil(WaitUntilState.valueOf(load.name())));
        check();
    }

    public synchronized String identity(String base, CheckinBrowserWorkflow.Probe probe) {
        if (probe.json() == null) {
            navigate(base, probe.path(), probe.waitUntil(), probe.timeoutMs());
            return read(probe.subject(), probe.timeoutMs());
        }
        URI endpoint = target(base, probe.path());
        page.setExtraHTTPHeaders(probe.json().headers());
        try {
            var response = page.navigate(
                    endpoint.toASCIIString(),
                    new Page.NavigateOptions()
                            .setTimeout(timeout(probe.timeoutMs()))
                            .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
            check();
            if (response == null || !endpoint.toASCIIString().equals(response.url()))
                throw new IllegalStateException("BROWSER_IDENTITY_REDIRECT");
            return new CheckinBrowserResponse(
                            response.status(),
                            response.headerValue("content-type"),
                            response.headerValue("date"),
                            response.text())
                    .subject(probe.json());
        } finally {
            page.setExtraHTTPHeaders(Map.of());
        }
    }

    public synchronized String read(DomValue source, int millis) {
        Locator locator = page.locator(source.selector());
        locator.waitFor(new Locator.WaitForOptions()
                .setState(WaitForSelectorState.ATTACHED)
                .setTimeout(timeout(millis)));
        if (locator.count() != 1) throw new IllegalStateException("BROWSER_SELECTOR_NOT_UNIQUE");
        String value = switch (source.source()) {
            case TEXT -> locator.textContent();
            case VALUE -> locator.inputValue();
            case ATTRIBUTE -> locator.getAttribute(source.attribute());
        };
        if (value == null
                || value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                        > CheckinBrowserWorkflow.MAX_VARIABLE_BYTES)
            throw new IllegalStateException("BROWSER_VALUE_LIMIT");
        check();
        return value.trim();
    }

    public synchronized void click(String selector, int millis) {
        Locator locator = page.locator(selector);
        if (locator.count() != 1) throw new IllegalStateException("BROWSER_SELECTOR_NOT_UNIQUE");
        locator.click(new Locator.ClickOptions().setTimeout(timeout(millis)));
        check();
    }

    public synchronized void fill(String selector, String value, int millis) {
        Locator locator = page.locator(selector);
        if (locator.count() != 1) throw new IllegalStateException("BROWSER_SELECTOR_NOT_UNIQUE");
        locator.fill(value, new Locator.FillOptions().setTimeout(timeout(millis)));
        check();
    }

    public synchronized void waitFor(String selector, WaitState state, String text, int millis) {
        Locator locator = page.locator(selector);
        locator.waitFor(new Locator.WaitForOptions()
                .setState(WaitForSelectorState.valueOf(state.name()))
                .setTimeout(timeout(millis)));
        if (text != null)
            page.waitForCondition(
                    () -> text.equals(locator.textContent()),
                    new Page.WaitForConditionOptions().setTimeout(timeout(millis)));
        check();
    }

    public synchronized void expectedPath(String base, String path, int millis) {
        URI expected = target(base, path);
        page.waitForURL(
                expected.toASCIIString(),
                new Page.WaitForURLOptions().setTimeout(timeout(millis)).setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
        check();
    }

    public synchronized void clear(String origin) {
        if (!origins.contains(origin)) throw new IllegalArgumentException("BROWSER_ORIGIN_DENIED");
        CDPSession cdp = context.newCDPSession(page);
        com.google.gson.JsonObject params = new com.google.gson.JsonObject();
        params.addProperty("origin", origin);
        params.addProperty("storageTypes", "all");
        cdp.send("Storage.clearDataForOrigin", params);
        cdp.detach();
    }

    public synchronized int protocolRequest(
            String base, String path, String method, Map<String, String> headers, String body, int millis) {
        page.setDefaultTimeout(timeout(millis));
        String url = target(base, path).toASCIIString();
        // Fixed browser-side fetch preserves the isolated cookie jar and traverses the same intercepted/proxied network
        // path.
        Object value = page.evaluate(
                "async p => { const r=await fetch(p.url,{method:p.method,headers:p.headers,body:['GET','HEAD'].includes(p.method)?undefined:p.body,credentials:'include',redirect:'follow',signal:AbortSignal.timeout(p.timeout)}); const reader=r.body?.getReader(); let n=0; if(reader) { while(true) { const part=await reader.read(); if(part.done) break; n+=part.value.byteLength; if(n>2097152) { await reader.cancel(); throw Error('response limit'); } } } return r.status; }",
                new java.util.LinkedHashMap<>(Map.of(
                        "url",
                        url,
                        "method",
                        method,
                        "headers",
                        headers,
                        "body",
                        body == null ? "" : body,
                        "timeout",
                        (int) timeout(millis))));
        check();
        return ((Number) value).intValue();
    }

    public synchronized CheckinBrowserResponse protocolResponse(
            String base, String path, String method, Map<String, String> headers, String body, int millis) {
        String url = target(base, path).toASCIIString();
        Object result = page.evaluate(
                """
                async request => {
                  const response = await fetch(request.url, {
                    method: request.method, headers: request.headers, body: request.body,
                    credentials: 'include', redirect: 'error', cache: 'no-store',
                    signal: AbortSignal.timeout(request.timeout)
                  });
                  const reader = response.body?.getReader();
                  const decoder = new TextDecoder('utf-8', {fatal: true});
                  let size = 0;
                  let text = '';
                  if (reader) {
                    while (true) {
                      const part = await reader.read();
                      if (part.done) break;
                      size += part.value.byteLength;
                      if (size > 2097152) { await reader.cancel(); throw Error('response limit'); }
                      text += decoder.decode(part.value, {stream: true});
                    }
                    text += decoder.decode();
                  }
                  return {status: response.status, contentType: response.headers.get('content-type'),
                    date: response.headers.get('date'), body: text};
                }
                """,
                Map.of(
                        "url",
                        url,
                        "method",
                        method,
                        "headers",
                        headers,
                        "body",
                        body == null ? "" : body,
                        "timeout",
                        (int) timeout(millis)));
        check();
        if (!(result instanceof Map<?, ?> values)) throw new IllegalStateException("BROWSER_RESPONSE_INVALID");
        return new CheckinBrowserResponse(
                ((Number) values.get("status")).intValue(),
                (String) values.get("contentType"),
                (String) values.get("date"),
                (String) values.get("body"));
    }

    public synchronized Map<String, Object> networkDiagnostics() {
        return gateway.diagnostics();
    }

    public synchronized String storageState() {
        check();
        return context.storageState();
    }

    public synchronized byte[] failureScreenshot() {
        if (sensitive
                || page.isClosed()
                || page.locator("input[type=password],input[autocomplete=one-time-code]")
                                .count()
                        > 0) return null;
        byte[] image = page.screenshot(new Page.ScreenshotOptions()
                .setFullPage(false)
                .setTimeout(Math.max(
                        1,
                        Math.min(5000, Duration.between(Instant.now(), deadline).toMillis()))));
        return image.length <= 2 * 1024 * 1024 ? image : null;
    }

    @Override
    public synchronized void close() {
        if (!closed.compareAndSet(false, true)) return;
        RuntimeException error = null;
        try {
            context.close();
        } catch (RuntimeException failure) {
            error = failure;
        }
        try {
            driver.close();
        } catch (RuntimeException failure) {
            if (error == null) error = failure;
        }
        gateway.close();
        try {
            ManagedCheckinChrome.deleteOwned(profile);
        } catch (IOException failure) {
            if (error == null) error = new IllegalStateException("BROWSER_PROFILE_CLEANUP_FAILED", failure);
        }
        if (error != null) throw error;
    }
}
