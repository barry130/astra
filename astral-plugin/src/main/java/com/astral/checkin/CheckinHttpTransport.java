package com.astral.checkin;

import com.astral.checkin.proxy.CheckinProxyService;
import com.astral.checkin.proxy.ProxyRoute;
import com.astral.checkin.proxy.ProxyTunnel;
import com.astral.checkin.proxy.PublicTargetAddresses;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLException;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.SchemePortResolver;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.DefaultHttpClientConnectionOperator;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.io.HttpClientConnectionOperator;
import org.apache.hc.client5.http.io.ManagedHttpClientConnection;
import org.apache.hc.client5.http.ssl.TlsSocketStrategy;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.io.SocketConfig;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.net.NamedEndpoint;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
final class CheckinHttpTransport implements AutoCloseable {
    static final int MAX_BODY = 2 * 1024 * 1024;
    private static final Set<Integer> REDIRECTS = Set.of(301, 302, 303, 307, 308);
    private static final Set<String> RESERVED = Set.of(
            "cookie",
            "host",
            "proxy-authorization",
            "connection",
            "content-length",
            "transfer-encoding",
            "upgrade",
            "te",
            "trailer",
            "expect",
            "accept-encoding",
            "proxy-connection",
            "keep-alive");
    private final Connector connector;
    private final TargetResolver resolver;
    private final CheckinProxyService proxies;
    private final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "checkin-http-deadline");
        thread.setDaemon(true);
        return thread;
    });
    private final ExecutorService lookups = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore lookupSlots = new Semaphore(8);

    @Autowired
    CheckinHttpTransport(CheckinProxyService proxies) {
        this.connector = null;
        this.resolver = this::resolve;
        this.proxies = proxies;
    }

    CheckinHttpTransport() {
        this((CheckinProxyService) null);
    }

    CheckinHttpTransport(Connector connector) {
        this.connector = connector;
        this.resolver = this::resolve;
        this.proxies = null;
    }

    CheckinHttpTransport(TargetResolver resolver) {
        this(resolver, null);
    }

    CheckinHttpTransport(TargetResolver resolver, CheckinProxyService proxies) {
        this.connector = null;
        this.resolver = resolver;
        this.proxies = proxies;
    }

    Response send(
            Set<String> origins,
            URI start,
            String method,
            Map<String, String> headers,
            byte[] body,
            CheckinCookieJar jar,
            Instant deadline,
            Runnable beforeSend,
            boolean mutates) {
        return send(origins, start, method, headers, body, jar, deadline, beforeSend, mutates, ProxyRoute.direct());
    }

    Response send(
            Set<String> origins,
            URI start,
            String method,
            Map<String, String> headers,
            byte[] body,
            CheckinCookieJar jar,
            Instant deadline,
            Runnable beforeSend,
            boolean mutates,
            ProxyRoute route) {
        return send(origins, start, method, headers, body, jar, deadline, beforeSend, mutates, route, false, () -> {});
    }

    Response send(
            Set<String> origins,
            URI start,
            String method,
            Map<String, String> headers,
            byte[] body,
            CheckinCookieJar jar,
            Instant deadline,
            Runnable beforeSend,
            boolean mutates,
            ProxyRoute route,
            boolean verificationOnly,
            Runnable beforeNetwork) {
        if (route == null || mutates && verificationOnly) throw new Failure("PROXY_UNAVAILABLE");
        Runnable fence = () -> {
            beforeNetwork.run();
            if (proxies != null) proxies.fence(route, verificationOnly);
        };
        if (body.length > MAX_BODY) {
            throw new Failure("REQUEST_TOO_LARGE");
        }
        Map<String, String> requestHeaders = new LinkedHashMap<>();
        headers.forEach((key, value) -> {
            validateHeader(key, value);
            requestHeaders.put(key.toLowerCase(Locale.ROOT), value);
        });
        URI uri = start;
        String methodUpper = method.toUpperCase(Locale.ROOT);
        if (!Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE").contains(methodUpper)
                || !mutates && !Set.of("GET", "HEAD").contains(methodUpper)) {
            throw new Failure("UNSUPPORTED_METHOD");
        }
        boolean crossedOrigin = false;
        for (int hop = 0; hop <= 5; hop++) {
            remainingMillis(deadline);
            uri = allowed(origins, uri);
            Map<String, String> outgoing = new LinkedHashMap<>(requestHeaders);
            String cookie = jar.header(uri, Instant.now(), crossedOrigin);
            if (!cookie.isEmpty()) {
                outgoing.put("Cookie", cookie);
            }
            Response response;
            try {
                response = route.isDirect() && connector != null
                        ? connector.exchange(uri, methodUpper, outgoing, body, deadline, () -> {
                            fence.run();
                            beforeSend.run();
                        })
                        : proxyExchange(
                                uri, methodUpper, outgoing, body, deadline, beforeSend, route, fence, verificationOnly);
            } catch (ProxyTunnel.Failure ex) {
                throw new Failure(ex.getMessage());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new Failure("REQUEST_INTERRUPTED");
            } catch (UnknownHostException ex) {
                throw new Failure("TARGET_DNS_REJECTED", "DNS_LOOKUP_FAILED");
            } catch (SocketTimeoutException ex) {
                throw new Failure("REQUEST_TIMEOUT");
            } catch (SSLException ex) {
                throw new Failure("NETWORK_ERROR", "TLS_FAILED");
            } catch (ConnectException ex) {
                throw new Failure("NETWORK_ERROR", "CONNECTION_FAILED");
            } catch (IOException ex) {
                throw new Failure(Instant.now().isBefore(deadline) ? "NETWORK_ERROR" : "REQUEST_TIMEOUT");
            }
            if (response.body().length > MAX_BODY) {
                throw new Failure("RESPONSE_TOO_LARGE");
            }
            jar.accept(uri, response.values("Set-Cookie"), Instant.now());
            if (!REDIRECTS.contains(response.status()) || mutates) {
                return response;
            }
            List<String> location = response.values("Location");
            if (location.size() != 1 || hop == 5) {
                throw new Failure("INVALID_REDIRECT");
            }
            URI next;
            try {
                next = allowed(origins, uri.resolve(location.getFirst()));
            } catch (IllegalArgumentException ex) {
                throw new Failure("INVALID_REDIRECT");
            }
            if (!CheckinAuthPolicy.originOf(uri).equals(CheckinAuthPolicy.originOf(next))) {
                // Every caller-supplied header, not only Authorization, can carry application credentials.
                crossedOrigin = true;
                requestHeaders.clear();
            }
            uri = next;
        }
        throw new Failure("INVALID_REDIRECT");
    }

    static void validateHeader(String key, String value) {
        if (key == null
                || !key.matches("[!#$%&'*+.^_`|~0-9A-Za-z-]{1,128}")
                || value == null
                || value.length() > 16_384
                || value.chars().anyMatch(c -> c < 0x20 || c >= 0x7f)
                || RESERVED.contains(key.toLowerCase(Locale.ROOT))) {
            throw new Failure("INVALID_REQUEST_HEADER");
        }
    }

    static URI allowed(Set<String> origins, URI uri) {
        URI checked;
        try {
            checked = CheckinAuthPolicy.httpsUri(uri.toASCIIString());
        } catch (IllegalArgumentException ex) {
            throw new Failure("TARGET_NOT_ALLOWED");
        }
        if (!origins.contains(CheckinAuthPolicy.originOf(checked))) {
            throw new Failure("TARGET_NOT_ALLOWED");
        }
        return checked;
    }

    protected Response proxyExchange(
            URI uri,
            String method,
            Map<String, String> headers,
            byte[] body,
            Instant deadline,
            Runnable beforeSend,
            ProxyRoute route,
            Runnable fence,
            boolean verificationOnly)
            throws IOException, InterruptedException {
        fence.run();
        var addresses = targetAddresses(uri, deadline);
        int port = uri.getPort() < 0 ? 443 : uri.getPort();
        try (Socket tls = ProxyTunnel.connectTls(route, addresses, uri.getHost(), port, deadline, fence)) {
            // Apache still owns HTTP framing. This operator accepts only the already authenticated tunnel.
            var builder = new PoolingHttpClientConnectionManagerBuilder() {
                @Override
                protected HttpClientConnectionOperator createConnectionOperator(
                        SchemePortResolver ports, DnsResolver dns, TlsSocketStrategy strategy) {
                    return new DefaultHttpClientConnectionOperator(ports, dns, scheme -> strategy) {
                        private boolean bound;

                        @Override
                        public void connect(
                                ManagedHttpClientConnection connection,
                                HttpHost target,
                                NamedEndpoint endpoint,
                                Path socketPath,
                                InetSocketAddress local,
                                Timeout timeout,
                                SocketConfig config,
                                Object attachment,
                                HttpContext context)
                                throws IOException {
                            if (bound || !uri.getHost().equalsIgnoreCase(target.getHostName())) {
                                throw new ProxyTunnel.Failure("PROXY_ROUTE_MISMATCH");
                            }
                            bound = true;
                            connection.bind(tls);
                        }
                    };
                }
            };
            return exchange(
                    uri,
                    method,
                    headers,
                    body,
                    deadline,
                    () -> {
                        fence.run();
                        if (proxies != null && !route.isDirect()) proxies.markUsed(route, verificationOnly);
                        beforeSend.run();
                    },
                    builder);
        }
    }

    private Response exchange(
            URI uri,
            String method,
            Map<String, String> headers,
            byte[] body,
            Instant deadline,
            Runnable beforeSend,
            PoolingHttpClientConnectionManagerBuilder builder)
            throws IOException {
        Timeout timeout = Timeout.ofMilliseconds(remainingMillis(deadline));
        var manager = builder.setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(timeout)
                        .setSocketTimeout(timeout)
                        .build())
                .build();
        var config = RequestConfig.custom()
                .setConnectionRequestTimeout(timeout)
                .setResponseTimeout(timeout)
                .setRedirectsEnabled(false)
                .setContentCompressionEnabled(false)
                .setProtocolUpgradeEnabled(false)
                .setHardCancellationEnabled(true)
                .build();
        try (var client = HttpClients.custom()
                .setConnectionManager(manager)
                .setDefaultRequestConfig(config)
                .disableAutomaticRetries()
                .disableRedirectHandling()
                .disableCookieManagement()
                .disableContentCompression()
                .build()) {
            var request = new HttpUriRequestBase(method, uri);
            headers.forEach(request::setHeader);
            if (body.length != 0) {
                request.setEntity(new ByteArrayEntity(body, ContentType.APPLICATION_OCTET_STREAM));
            }
            var cancel = deadlines.schedule(request::cancel, remainingMillis(deadline), TimeUnit.MILLISECONDS);
            try {
                beforeSend.run();
                remainingMillis(deadline);
                return client.execute(request, response -> {
                    Map<String, List<String>> responseHeaders = new LinkedHashMap<>();
                    for (var header : response.getHeaders()) {
                        responseHeaders
                                .computeIfAbsent(
                                        header.getName().toLowerCase(Locale.ROOT), ignored -> new ArrayList<>())
                                .add(header.getValue());
                    }
                    var entity = response.getEntity();
                    if (entity == null) {
                        return new Response(response.getCode(), responseHeaders, new byte[0]);
                    }
                    try (var stream = entity.getContent()) {
                        byte[] data = stream.readNBytes(MAX_BODY + 1);
                        if (data.length > MAX_BODY) {
                            request.cancel();
                            throw new Failure("RESPONSE_TOO_LARGE");
                        }
                        return new Response(response.getCode(), responseHeaders, data);
                    }
                });
            } finally {
                cancel.cancel(false);
            }
        }
    }

    private List<InetAddress> targetAddresses(URI uri, Instant deadline) throws IOException, InterruptedException {
        InetAddress[] addresses = resolver.resolve(uri.getHost(), deadline);
        if (addresses == null || addresses.length == 0) {
            throw new Failure("TARGET_DNS_REJECTED", "DNS_LOOKUP_FAILED");
        }
        for (InetAddress address : addresses) {
            if (!PublicTargetAddresses.isPublic(address)) {
                throw new Failure("TARGET_DNS_REJECTED", "DNS_ADDRESS_REJECTED");
            }
        }
        return PublicTargetAddresses.validate(addresses);
    }

    private InetAddress[] resolve(String host, Instant deadline) throws InterruptedException {
        long millis = remainingMillis(deadline);
        if (!lookupSlots.tryAcquire(millis, TimeUnit.MILLISECONDS)) {
            throw new Failure("REQUEST_TIMEOUT");
        }
        var lookup = lookups.submit(() -> {
            try {
                return InetAddress.getAllByName(host);
            } finally {
                lookupSlots.release();
            }
        });
        try {
            return lookup.get(remainingMillis(deadline), TimeUnit.MILLISECONDS);
        } catch (ExecutionException ex) {
            throw new Failure("TARGET_DNS_REJECTED", "DNS_LOOKUP_FAILED");
        } catch (TimeoutException ex) {
            // The resolver may ignore interrupts. It holds the slot until its actual return.
            throw new Failure("REQUEST_TIMEOUT");
        }
    }

    private static long remainingMillis(Instant deadline) {
        Duration remaining = Duration.between(Instant.now(), deadline);
        if (remaining.isZero() || remaining.isNegative()) {
            throw new Failure("REQUEST_TIMEOUT");
        }
        return Math.max(1, Math.min(remaining.toMillis(), 60_000));
    }

    @Override
    @PreDestroy
    public void close() {
        deadlines.shutdownNow();
        lookups.shutdownNow();
    }

    @FunctionalInterface
    interface TargetResolver {
        InetAddress[] resolve(String host, Instant deadline) throws IOException, InterruptedException;
    }

    @FunctionalInterface
    interface Connector {
        Response exchange(
                URI uri, String method, Map<String, String> headers, byte[] body, Instant deadline, Runnable beforeSend)
                throws IOException, InterruptedException;
    }

    record Response(int status, Map<String, List<String>> headers, byte[] body) {
        List<String> values(String name) {
            return headers.entrySet().stream()
                    .filter(entry -> entry.getKey().equalsIgnoreCase(name))
                    .flatMap(entry -> entry.getValue().stream())
                    .toList();
        }

        @Override
        public String toString() {
            return "Response[status=" + status + "]";
        }
    }

    static final class Failure extends RuntimeException {
        private final String diagnosticCode;

        Failure(String code) {
            this(code, code);
        }

        Failure(String code, String diagnosticCode) {
            super(code);
            this.diagnosticCode = diagnosticCode;
        }

        String diagnosticCode() {
            return diagnosticCode;
        }
    }
}
