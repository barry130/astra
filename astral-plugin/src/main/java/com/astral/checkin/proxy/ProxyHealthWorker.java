package com.astral.checkin.proxy;

import com.astral.checkin.proxy.CheckinProxyService.Probe;
import com.astral.checkin.proxy.CheckinProxyService.ProxyUnavailable;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
final class ProxyHealthWorker {
    private static final Logger LOG = LoggerFactory.getLogger(ProxyHealthWorker.class);
    private final String owner = UUID.randomUUID().toString();
    private final Semaphore workers = new Semaphore(4);
    private final Semaphore dnsSlots = new Semaphore(4);
    private final java.util.concurrent.ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final CheckinProxyService proxies;

    ProxyHealthWorker(CheckinProxyService proxies) {
        this.proxies = proxies;
    }

    @Scheduled(fixedDelay = 5000)
    void scan() {
        for (long id : proxies.dueProbes()) {
            if (!workers.tryAcquire()) break;
            boolean submitted = false;
            try {
                Probe probe = proxies.claimProbe(id, owner);
                if (probe != null) {
                    executor.execute(() -> {
                        try {
                            run(probe);
                        } finally {
                            workers.release();
                        }
                    });
                    submitted = true;
                }
            } finally {
                if (!submitted) workers.release();
            }
        }
    }

    @Scheduled(fixedDelay = 5000, initialDelay = 5000)
    void leases() {
        proxies.maintainLeases();
    }

    private void run(Probe probe) {
        Instant start = Instant.now();
        String code;
        try {
            code = exchange(probe, start.plusSeconds(10));
        } catch (ProxyUnavailable ex) {
            code = "PROBE_FENCE_LOST";
        } catch (ProxyTunnel.Failure ex) {
            code = ex.getMessage();
        } catch (SSLException ex) {
            code = "TARGET_TLS_FAILED";
        } catch (java.net.SocketTimeoutException ex) {
            code = "PROBE_TIMEOUT";
        } catch (UnknownHostException ex) {
            code = "TARGET_DNS_REJECTED";
        } catch (IOException ex) {
            code = "PROBE_IO_FAILED";
        } catch (RuntimeException ex) {
            code = "PROBE_FAILED";
        }
        try {
            proxies.completeProbe(probe, "HTTP_OK".equals(code), code, (int)
                    Math.min(Duration.between(start, Instant.now()).toMillis(), Integer.MAX_VALUE));
        } catch (RuntimeException ex) {
            // Do not log request, response, or credential material. The expired lease can be reclaimed.
            LOG.warn("Proxy probe completion failed for node id {}", probe.nodeId());
        }
    }

    private String exchange(Probe probe, Instant deadline) throws IOException {
        URI target = URI.create(probe.url());
        Runnable fence = () -> proxies.fenceProbe(probe);
        fence.run();
        var pinned = resolve(target.getHost(), deadline);
        var route = proxies.probeRoute(probe);
        try (var tls =
                ProxyTunnel.connectTls(route, java.util.List.of(pinned), target.getHost(), 443, deadline, fence)) {
            String path = target.getRawPath();
            if (path == null || path.isEmpty()) path = "/";
            byte[] head = ("HEAD " + path + " HTTP/1.1\r\nHost: " + target.getHost() + "\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII);
            fence.run();
            tls.getOutputStream().write(head);
            tls.getOutputStream().flush();
            String response = ProxyTunnel.readHeader(tls, deadline);
            int firstBreak = response.indexOf("\r\n");
            String status = response.substring(0, firstBreak);
            if (!status.matches("HTTP/1[.][01] [0-9]{3}(?: [ -~]*)?")) return "HTTP_INVALID";
            int code = Integer.parseInt(status.substring(9, 12));
            return code >= probe.policy().minStatus() && code <= probe.policy().maxStatus()
                    ? "HTTP_OK"
                    : "HTTP_STATUS_REJECTED";
        }
    }

    private java.net.InetAddress[] resolve(String host, Instant deadline) throws IOException {
        if (!dnsSlots.tryAcquire()) throw new ProxyTunnel.Failure("TARGET_DNS_BUSY");
        var result = new java.util.concurrent.CompletableFuture<java.net.InetAddress[]>();
        Thread.startVirtualThread(() -> {
            try {
                result.complete(PublicTargetAddresses.validate(java.net.InetAddress.getAllByName(host))
                        .toArray(java.net.InetAddress[]::new));
            } catch (IOException ex) {
                result.completeExceptionally(ex);
            } finally {
                dnsSlots.release();
            }
        });
        try {
            return result.get(ProxyTunnel.remainingMillis(deadline), TimeUnit.MILLISECONDS);
        } catch (ExecutionException ex) {
            throw new UnknownHostException();
        } catch (TimeoutException ex) {
            throw new java.net.SocketTimeoutException("PROBE_TIMEOUT");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ProxyTunnel.Failure("PROBE_INTERRUPTED");
        }
    }

    @PreDestroy
    void stop() {
        executor.shutdownNow();
    }
}
