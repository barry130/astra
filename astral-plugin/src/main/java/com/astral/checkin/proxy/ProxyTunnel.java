package com.astral.checkin.proxy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Connects to the authorized IP, never delegates resolution of the target to the proxy. */
public final class ProxyTunnel {
    private static final int MAX_HEADER = 16 * 1024;
    private static final Semaphore DNS_SLOTS = new Semaphore(8);
    private static final ScheduledThreadPoolExecutor DEADLINES = new ScheduledThreadPoolExecutor(1, runnable -> {
        Thread thread = new Thread(runnable, "checkin-proxy-deadline");
        thread.setDaemon(true);
        return thread;
    });

    static {
        DEADLINES.setRemoveOnCancelPolicy(true);
    }

    private ProxyTunnel() {}

    @FunctionalInterface
    public interface ConnectionAttempt {
        Socket connect(InetAddress target, Instant attemptDeadline) throws IOException;
    }

    public static Socket connectTls(
            ProxyRoute route, List<InetAddress> targets, String host, int port, Instant deadline, Runnable fence)
            throws IOException {
        return connectAvailable(targets, deadline, (target, attemptDeadline) -> {
            Socket tunnel = connect(route, target, port, attemptDeadline, fence, deadline);
            return tls(tunnel, host, port, attemptDeadline, fence);
        });
    }

    public static Socket connect(
            ProxyRoute route, List<InetAddress> targets, int port, Instant deadline, Runnable fence)
            throws IOException {
        return connectAvailable(
                targets,
                deadline,
                (target, attemptDeadline) -> connect(route, target, port, attemptDeadline, fence, deadline));
    }

    public static Socket connectAvailable(List<InetAddress> targets, Instant deadline, ConnectionAttempt attempt)
            throws IOException {
        List<InetAddress> candidates = PublicTargetAddresses.validate(targets.toArray(InetAddress[]::new));
        for (int index = 0; index < candidates.size(); index++) {
            remainingMillis(deadline);
            Instant attemptDeadline = index + 1 == candidates.size()
                    ? deadline
                    : Instant.now().plusMillis(Math.min(2000, remainingMillis(deadline)));
            try {
                Socket connected = attempt.connect(candidates.get(index), attemptDeadline);
                try {
                    connected.setSoTimeout(remainingMillis(deadline));
                    return connected;
                } catch (IOException exception) {
                    close(connected);
                    throw exception;
                }
            } catch (SSLException exception) {
                throw exception;
            } catch (IOException exception) {
                if (index + 1 == candidates.size() || !Instant.now().isBefore(deadline)) throw exception;
                if (exception instanceof Failure
                        && !java.util.Set.of("NETWORK_ERROR", "PROXY_CONNECT_FAILED", "PROXY_CONNECT_REJECTED")
                                .contains(exception.getMessage())) throw exception;
            }
        }
        throw new Failure("TARGET_DNS_REJECTED");
    }

    public static Socket connect(
            ProxyRoute route, InetAddress pinnedTarget, int targetPort, Instant deadline, Runnable fence)
            throws IOException {
        return connect(route, pinnedTarget, targetPort, deadline, fence, deadline);
    }

    private static Socket connect(
            ProxyRoute route,
            InetAddress pinnedTarget,
            int targetPort,
            Instant deadline,
            Runnable fence,
            Instant lifetimeDeadline)
            throws IOException {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Proxy I/O is not allowed inside a database transaction");
        }
        if (!PublicTargetAddresses.isPublic(pinnedTarget) || targetPort < 1 || targetPort > 65535) {
            throw new Failure("TARGET_DNS_REJECTED");
        }
        boolean direct = route.isDirect();
        if (!direct
                && (!validHost(route.host())
                        || route.port() < 1
                        || route.port() > 65535
                        || route.scheme() == null
                        || !java.util.Set.of("HTTP", "HTTPS", "SOCKS5", "VLESS", "HYSTERIA2")
                                .contains(route.scheme()))) {
            throw new Failure("PROXY_UNAVAILABLE");
        }
        if (ProxyProfile.usesLink(route.scheme())) {
            return XrayTunnel.connect(route, pinnedTarget, targetPort, deadline, fence, lifetimeDeadline);
        }
        Socket socket = new Socket(Proxy.NO_PROXY);
        var timedOut = new java.util.concurrent.atomic.AtomicBoolean();
        var alarm = DEADLINES.schedule(
                () -> {
                    timedOut.set(true);
                    close(socket);
                },
                remainingMillis(deadline),
                TimeUnit.MILLISECONDS);
        Socket connected = socket;
        boolean success = false;
        try {
            fence.run();
            InetAddress peer = direct ? pinnedTarget : resolveProxy(route.host(), deadline);
            // Recheck after DNS before opening the actual connection.
            if (!direct) fence.run();
            socket.connect(new InetSocketAddress(peer, direct ? targetPort : route.port()), remainingMillis(deadline));
            socket.setSoTimeout(remainingMillis(deadline));
            if (!direct) {
                if ("HTTPS".equals(route.scheme())) {
                    try {
                        connected = tls(socket, route.host(), route.port(), deadline, fence);
                    } catch (SSLException e) {
                        throw new Failure("PROXY_TLS_FAILED");
                    }
                }
                if ("SOCKS5".equals(route.scheme())) {
                    socksConnect(
                            connected, route.username(), route.password(), pinnedTarget, targetPort, deadline, fence);
                } else {
                    String address = pinnedTarget.getHostAddress();
                    String authority =
                            (pinnedTarget.getAddress().length == 16 ? "[" + address + "]" : address) + ":" + targetPort;
                    connectRequest(connected, route, authority, deadline, fence);
                }
            }
            remainingMillis(deadline);
            success = true;
            return connected;
        } catch (IOException ex) {
            if (timedOut.get() || !Instant.now().isBefore(deadline))
                throw new SocketTimeoutException("REQUEST_TIMEOUT");
            if (ex instanceof Failure || ex instanceof SocketTimeoutException) throw ex;
            if (direct) throw ex;
            throw new Failure("PROXY_CONNECT_FAILED");
        } finally {
            alarm.cancel(false);
            if (!success) close(connected);
        }
    }

    static void socksConnect(
            Socket socket,
            String username,
            String secret,
            InetAddress target,
            int port,
            Instant deadline,
            Runnable fence)
            throws IOException {
        byte[] userBytes = username == null ? null : username.getBytes(StandardCharsets.UTF_8);
        byte[] secretBytes = secret == null ? null : secret.getBytes(StandardCharsets.UTF_8);
        if (userBytes != null
                        && (secretBytes == null
                                || userBytes.length < 1
                                || userBytes.length > 255
                                || secretBytes.length < 1
                                || secretBytes.length > 255)
                || userBytes == null && secretBytes != null) {
            throw new Failure("PROXY_AUTH_FAILED");
        }
        var output = socket.getOutputStream();
        fence.run();
        socket.setSoTimeout(remainingMillis(deadline));
        output.write(new byte[] {5, 1, (byte) (username == null ? 0 : 2)});
        output.flush();
        byte[] selection = readExactly(socket, 2, deadline);
        if (selection[0] != 5) throw new Failure("PROXY_CONNECT_INVALID");
        if (selection[1] != (username == null ? 0 : 2)) throw new Failure("PROXY_AUTH_FAILED");
        if (username != null) {
            var auth = new ByteArrayOutputStream();
            auth.write(1);
            auth.write(userBytes.length);
            auth.writeBytes(userBytes);
            auth.write(secretBytes.length);
            auth.writeBytes(secretBytes);
            fence.run();
            output.write(auth.toByteArray());
            output.flush();
            byte[] result = readExactly(socket, 2, deadline);
            if (result[0] != 1 || result[1] != 0) throw new Failure("PROXY_AUTH_FAILED");
        }
        var request = new ByteArrayOutputStream();
        request.writeBytes(new byte[] {5, 1, 0, (byte) (target.getAddress().length == 16 ? 4 : 1)});
        request.writeBytes(target.getAddress());
        request.write(port >>> 8);
        request.write(port & 255);
        fence.run();
        output.write(request.toByteArray());
        output.flush();
        byte[] response = readExactly(socket, 4, deadline);
        if (response[0] != 5 || response[2] != 0) throw new Failure("PROXY_CONNECT_INVALID");
        if (response[1] != 0) throw new Failure("PROXY_CONNECT_REJECTED");
        int length = switch (response[3]) {
            case 1 -> 4;
            case 3 -> readExactly(socket, 1, deadline)[0] & 255;
            case 4 -> 16;
            default -> throw new Failure("PROXY_CONNECT_INVALID");
        };
        if (length == 0) throw new Failure("PROXY_CONNECT_INVALID");
        readExactly(socket, length + 2, deadline);
    }

    private static byte[] readExactly(Socket socket, int length, Instant deadline) throws IOException {
        byte[] result = new byte[length];
        int offset = 0;
        while (offset < length) {
            socket.setSoTimeout(remainingMillis(deadline));
            int count = socket.getInputStream().read(result, offset, length - offset);
            if (count < 0) throw new Failure("PROXY_CONNECT_INVALID");
            offset += count;
        }
        return result;
    }

    public static SSLSocket tls(Socket tunnel, String expectedHost, int port, Instant deadline, Runnable fence)
            throws IOException {
        var timedOut = new java.util.concurrent.atomic.AtomicBoolean();
        var alarm = DEADLINES.schedule(
                () -> {
                    timedOut.set(true);
                    close(tunnel);
                },
                remainingMillis(deadline),
                TimeUnit.MILLISECONDS);
        try {
            fence.run();
            var factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
            var tls = (SSLSocket) factory.createSocket(tunnel, expectedHost, port, true);
            var parameters = tls.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            tls.setSSLParameters(parameters);
            tls.setSoTimeout(remainingMillis(deadline));
            tls.startHandshake();
            remainingMillis(deadline);
            return tls;
        } catch (IOException | RuntimeException ex) {
            close(tunnel);
            if (ex instanceof IOException && (timedOut.get() || !Instant.now().isBefore(deadline))) {
                throw new SocketTimeoutException("REQUEST_TIMEOUT");
            }
            throw ex;
        } finally {
            alarm.cancel(false);
        }
    }

    static boolean validHost(String host) {
        return host != null
                && host.length() <= 253
                && host.matches("[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?")
                && !host.contains("..");
    }

    private static InetAddress resolveProxy(String host, Instant deadline) throws IOException {
        if (!DNS_SLOTS.tryAcquire()) throw new Failure("PROXY_DNS_BUSY");
        var result = new java.util.concurrent.CompletableFuture<InetAddress>();
        Thread.startVirtualThread(() -> {
            try {
                result.complete(InetAddress.getByName(host));
            } catch (IOException ex) {
                result.completeExceptionally(ex);
            } finally {
                DNS_SLOTS.release();
            }
        });
        try {
            return result.get(remainingMillis(deadline), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new Failure("REQUEST_INTERRUPTED");
        } catch (ExecutionException ex) {
            throw new Failure("PROXY_DNS_FAILED");
        } catch (TimeoutException ex) {
            throw new SocketTimeoutException("REQUEST_TIMEOUT");
        }
    }

    private static void connectRequest(
            Socket socket, ProxyRoute route, String authority, Instant deadline, Runnable fence) throws IOException {
        String auth = route.username() == null
                ? ""
                : "Proxy-Authorization: Basic "
                        + Base64.getEncoder()
                                .encodeToString(
                                        (route.username() + ":" + route.password()).getBytes(StandardCharsets.UTF_8))
                        + "\r\n";
        byte[] request = ("CONNECT " + authority + " HTTP/1.1\r\nHost: " + authority + "\r\n" + auth + "\r\n")
                .getBytes(StandardCharsets.US_ASCII);
        fence.run();
        socket.setSoTimeout(remainingMillis(deadline));
        socket.getOutputStream().write(request);
        socket.getOutputStream().flush();
        String header = readHeader(socket, deadline);
        int firstBreak = header.indexOf("\r\n");
        String status = header.substring(0, firstBreak);
        if (!status.matches("HTTP/1[.][01] [0-9]{3}(?: [ -~]*)?")) throw new Failure("PROXY_CONNECT_INVALID");
        int code = Integer.parseInt(status.substring(9, 12));
        if (code == 407) throw new Failure("PROXY_AUTH_FAILED");
        if (code < 200 || code >= 300) throw new Failure("PROXY_CONNECT_REJECTED");
    }

    static String readHeader(Socket socket, Instant deadline) throws IOException {
        var input = socket.getInputStream();
        var header = new StringBuilder();
        // Read exactly through CRLF CRLF, retaining all application/TLS bytes for the caller.
        for (int i = 0; i < MAX_HEADER; i++) {
            socket.setSoTimeout(remainingMillis(deadline));
            int next = input.read();
            if (next < 0) throw new Failure("PROXY_CONNECT_INVALID");
            header.append((char) next);
            if (i >= 3
                    && next == '\n'
                    && header.charAt(i - 1) == '\r'
                    && header.charAt(i - 2) == '\n'
                    && header.charAt(i - 3) == '\r') return header.toString();
        }
        throw new Failure("PROXY_RESPONSE_TOO_LARGE");
    }

    static int remainingMillis(Instant deadline) throws SocketTimeoutException {
        Duration duration = Duration.between(Instant.now(), deadline);
        if (duration.isNegative() || duration.isZero()) throw new SocketTimeoutException("REQUEST_TIMEOUT");
        return (int) Math.max(1, Math.min(duration.toMillis(), 60_000));
    }

    private static void close(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // Closing is best-effort; the operation already failed or exceeded its deadline.
        }
    }

    public static final class Failure extends IOException {
        public Failure(String code) {
            super(code);
        }
    }
}
