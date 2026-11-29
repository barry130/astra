package com.astral.checkin.proxy;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

final class XrayTunnel {
    private static final Logger LOGGER = LoggerFactory.getLogger(XrayTunnel.class);
    private static final Semaphore SLOTS = new Semaphore(16);
    private static final Set<OwnedSocket> ACTIVE = ConcurrentHashMap.newKeySet();
    private static CoreCapability hysteria2Capability;
    private static final ScheduledThreadPoolExecutor DEADLINES = new ScheduledThreadPoolExecutor(1, runnable -> {
        Thread thread = new Thread(runnable, "checkin-xray-deadline");
        thread.setDaemon(true);
        return thread;
    });

    static {
        DEADLINES.setRemoveOnCancelPolicy(true);
        Runtime.getRuntime()
                .addShutdownHook(new Thread(() -> ACTIVE.forEach(OwnedSocket::dispose), "checkin-xray-stop"));
    }

    private XrayTunnel() {}

    static boolean available() {
        return executable() != null;
    }

    static synchronized boolean hysteria2Available() {
        Path binary = executable();
        if (binary == null) return false;
        try {
            long modified = Files.getLastModifiedTime(binary).toMillis();
            long size = Files.size(binary);
            if (hysteria2Capability != null
                    && hysteria2Capability.path().equals(binary)
                    && hysteria2Capability.modified() == modified
                    && hysteria2Capability.size() == size) return hysteria2Capability.supported();
            Process process = new ProcessBuilder(
                            binary.toString(), "run", "-test", "-config", "stdin:", "-format", "json")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            boolean supported;
            try {
                try (var output = process.getOutputStream()) {
                    output.write(JsonMapper.builder()
                            .build()
                            .writeValueAsBytes(Map.of(
                                    "log", Map.of("loglevel", "none"),
                                    "outbounds",
                                            List.of(Hysteria2Profile.parse("hysteria2://capability@proxy.invalid:443")
                                                    .outbound()))));
                }
                supported = process.waitFor(3, TimeUnit.SECONDS) && process.exitValue() == 0;
            } finally {
                process.destroyForcibly();
            }
            hysteria2Capability = new CoreCapability(binary, modified, size, supported);
            return supported;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException exception) {
            return false;
        }
    }

    private static Path executable() {
        String configured = System.getProperty(
                "astral.checkin.proxy.xray-executable", System.getenv("ASTRAL_CHECKIN_XRAY_EXECUTABLE"));
        if (configured == null || configured.isBlank()) return null;
        try {
            Path path = Path.of(configured);
            return path.isAbsolute() && Files.isRegularFile(path) && Files.isExecutable(path) ? path : null;
        } catch (RuntimeException exception) {
            return null;
        }
    }

    static Socket connect(
            ProxyRoute route, InetAddress target, int port, Instant deadline, Runnable fence, Instant lifetimeDeadline)
            throws IOException {
        Path binary = executable();
        if (binary == null) throw new ProxyTunnel.Failure("PROXY_CORE_UNAVAILABLE");
        if ("HYSTERIA2".equals(route.scheme()) && !hysteria2Available()) {
            throw new ProxyTunnel.Failure("PROXY_CORE_UNAVAILABLE");
        }
        ProxyProfile profile;
        try {
            profile = ProxyProfile.parse(route.scheme(), route.protocolConfig());
            if (!profile.host().equals(route.host()) || profile.port() != route.port()) {
                throw new IllegalArgumentException();
            }
        } catch (IllegalArgumentException exception) {
            throw new ProxyTunnel.Failure("PROXY_CONFIG_INVALID");
        }
        fence.run();
        ProxyTunnel.remainingMillis(deadline);
        if (!SLOTS.tryAcquire()) throw new ProxyTunnel.Failure("PROXY_CORE_BUSY");
        var socket = new OwnedSocket();
        ACTIVE.add(socket);
        socket.alarm = DEADLINES.schedule(
                socket::dispose,
                Math.max(1, Duration.between(Instant.now(), lifetimeDeadline).toMillis()),
                TimeUnit.MILLISECONDS);
        boolean connected = false;
        try {
            int localPort;
            try (var reservation = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
                localPort = reservation.getLocalPort();
            }
            String user = UUID.randomUUID().toString();
            String secret = UUID.randomUUID().toString();
            byte[] config = JsonMapper.builder()
                    .build()
                    .writeValueAsBytes(Map.of(
                            "log", Map.of("loglevel", "none", "access", "none", "error", "none"),
                            "inbounds",
                                    List.of(Map.of(
                                            "listen",
                                            "127.0.0.1",
                                            "port",
                                            localPort,
                                            "protocol",
                                            "socks",
                                            "settings",
                                            Map.of(
                                                    "auth",
                                                    "password",
                                                    "udp",
                                                    false,
                                                    "accounts",
                                                    List.of(Map.of("user", user, "pass", secret))),
                                            "sniffing",
                                            Map.of("enabled", false))),
                            "outbounds", List.of(profile.outbound())));
            fence.run();
            Process process = new ProcessBuilder(binary.toString(), "run", "-config", "stdin:", "-format", "json")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            socket.own(process);
            process.onExit().thenRun(socket::dispose);
            try (var input = process.getOutputStream()) {
                input.write(config);
            }
            awaitReady(process, localPort, deadline, fence);
            fence.run();
            socket.connect(new InetSocketAddress("127.0.0.1", localPort), ProxyTunnel.remainingMillis(deadline));
            ProxyTunnel.socksConnect(socket, user, secret, target, port, deadline, fence);
            ProxyTunnel.remainingMillis(deadline);
            connected = true;
            return socket;
        } catch (ProxyTunnel.Failure | SocketTimeoutException exception) {
            throw exception;
        } catch (IOException exception) {
            if (!Instant.now().isBefore(deadline)) throw new SocketTimeoutException("REQUEST_TIMEOUT");
            throw new ProxyTunnel.Failure("PROXY_CORE_FAILED");
        } finally {
            if (!connected) socket.dispose();
        }
    }

    private static void awaitReady(Process process, int port, Instant deadline, Runnable fence) throws IOException {
        Instant startupDeadline = Instant.now().plusSeconds(5);
        if (deadline.isBefore(startupDeadline)) startupDeadline = deadline;
        while (true) {
            fence.run();
            int timeout = ProxyTunnel.remainingMillis(startupDeadline);
            if (!process.isAlive()) throw new ProxyTunnel.Failure("PROXY_CORE_FAILED");
            try (var probe = new Socket()) {
                probe.connect(new InetSocketAddress("127.0.0.1", port), Math.min(timeout, 100));
                return;
            } catch (java.net.ConnectException exception) {
                try {
                    Thread.sleep(Math.min(timeout, 25));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new ProxyTunnel.Failure("REQUEST_INTERRUPTED");
                }
            }
        }
    }

    private static final class OwnedSocket extends Socket {
        private final AtomicBoolean disposed = new AtomicBoolean();
        private Process process;
        private volatile ScheduledFuture<?> alarm;

        synchronized void own(Process child) {
            if (disposed.get()) child.destroyForcibly();
            else process = child;
        }

        @Override
        public synchronized void close() throws IOException {
            if (!disposed.compareAndSet(false, true)) return;
            try {
                super.close();
            } finally {
                if (process != null) process.destroyForcibly();
                if (alarm != null) alarm.cancel(false);
                ACTIVE.remove(this);
                SLOTS.release();
            }
        }

        void dispose() {
            try {
                close();
            } catch (IOException exception) {
                LOGGER.debug("Failed to close the proxy core tunnel socket", exception);
            }
        }
    }

    private record CoreCapability(Path path, long modified, long size, boolean supported) {}
}
