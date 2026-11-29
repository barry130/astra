package com.astral.checkin.browser;

import com.astral.checkin.proxy.ProxyRoute;
import com.astral.checkin.proxy.ProxyTunnel;
import com.astral.checkin.proxy.PublicTargetAddresses;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** The only Chrome egress: validates every target and connects to a vetted IP, including through an upstream proxy. */
public final class CheckinBrowserGateway implements AutoCloseable {
    @FunctionalInterface
    public interface Resolver {
        InetAddress[] resolve(String host) throws IOException;
    }

    private final ServerSocket listener;
    private final ProxyRoute route;
    private final Set<String> origins;
    private final Instant deadline;
    private final Runnable fence;

    @FunctionalInterface
    public interface Connector {
        Socket connect(ProxyRoute route, InetAddress address, int port, Instant deadline, Runnable fence)
                throws IOException;
    }

    private final Resolver resolver;
    private final Connector connector;
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean failed = new AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicInteger accepted = new java.util.concurrent.atomic.AtomicInteger();
    private volatile String failureCode = "NONE";

    public CheckinBrowserGateway(Set<String> origins, ProxyRoute route, Instant deadline, Runnable fence)
            throws IOException {
        this(origins, route, deadline, fence, InetAddress::getAllByName, null);
    }

    /** Resolver seam is for deterministic DNS/loopback fixtures; production always uses the OS resolver and public address policy. */
    public CheckinBrowserGateway(
            Set<String> origins,
            ProxyRoute route,
            Instant deadline,
            Runnable fence,
            Resolver resolver,
            Connector connector)
            throws IOException {
        this.origins = Set.copyOf(origins);
        this.route = route;
        this.deadline = deadline;
        this.fence = fence;
        this.resolver = resolver;
        this.connector = connector;
        listener = new ServerSocket();
        listener.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 16);
        Thread.ofVirtual().name("checkin-browser-egress").start(this::accept);
    }

    public String address() {
        return "http://127.0.0.1:" + listener.getLocalPort();
    }

    public boolean failed() {
        return failed.get();
    }

    public java.util.Map<String, Object> diagnostics() {
        return java.util.Map.of("acceptedConnections", accepted.get(), "failureCode", failureCode);
    }

    public static String origin(URI target) {
        String scheme = target.getScheme() == null ? "" : target.getScheme().toLowerCase(Locale.ROOT);
        if (!Set.of("http", "https").contains(scheme)
                || target.getHost() == null
                || target.getRawUserInfo() != null
                || target.getRawFragment() != null) throw new IllegalArgumentException("BROWSER_TARGET_DENIED");
        String host = target.getHost().toLowerCase(Locale.ROOT);
        int port = target.getPort();
        return scheme + "://" + host + (port < 0 || port == (scheme.equals("https") ? 443 : 80) ? "" : ":" + port);
    }

    public void validate(URI target) throws IOException {
        if (!origins.contains(origin(target))) throw new IOException("BROWSER_ORIGIN_DENIED");
        vetted(target.getHost());
    }

    private List<InetAddress> vetted(String host) throws IOException {
        InetAddress[] addresses = resolver.resolve(host);
        if (addresses == null || addresses.length == 0) throw new IOException("BROWSER_DNS_EMPTY");
        for (InetAddress address : addresses) if (!publicAddress(address)) throw new IOException("BROWSER_DNS_DENIED");
        return PublicTargetAddresses.validate(addresses);
    }

    public static boolean publicAddress(InetAddress address) {
        return PublicTargetAddresses.isPublic(address);
    }

    private void accept() {
        while (!closed.get()) {
            try {
                Socket client = listener.accept();
                accepted.incrementAndGet();
                if (sockets.size() >= 64) {
                    client.close();
                    continue;
                }
                sockets.add(client);
                Thread.ofVirtual().name("checkin-browser-tunnel").start(() -> serve(client));
            } catch (IOException failure) {
                if (!closed.get()) failed.set(true);
            }
        }
    }

    private void serve(Socket client) {
        Socket upstream = null;
        String stage = "HEADER";
        try {
            if (TransactionSynchronizationManager.isActualTransactionActive())
                throw new IOException("BROWSER_IO_IN_TRANSACTION");
            client.setSoTimeout(timeout());
            byte[] header = header(client.getInputStream());
            String[] lines = new String(header, StandardCharsets.ISO_8859_1).split("\r\n");
            String[] request = lines[0].split(" ");
            if (request.length != 3 || !request[2].equals("HTTP/1.1"))
                throw new IOException("BROWSER_PROXY_REQUEST_INVALID");
            boolean connect = request[0].equals("CONNECT");
            URI target = URI.create(connect ? "https://" + request[1] : request[1]);
            if (!origins.contains(origin(target))) throw new IOException("BROWSER_ORIGIN_DENIED");
            stage = "DNS";
            var pinned = vetted(target.getHost());
            fence.run();
            stage = "UPSTREAM";
            int port = target.getPort() < 0 ? (connect ? 443 : 80) : target.getPort();
            upstream = connector == null
                    ? ProxyTunnel.connect(route, pinned, port, deadline, fence)
                    : ProxyTunnel.connectAvailable(
                            pinned,
                            deadline,
                            (address, attemptDeadline) ->
                                    connector.connect(route, address, port, attemptDeadline, fence));
            sockets.add(upstream);
            upstream.setSoTimeout(timeout());
            if (connect) {
                client.getOutputStream()
                        .write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            } else {
                String path = target.getRawPath();
                if (path == null || path.isEmpty()) path = "/";
                if (target.getRawQuery() != null) path += "?" + target.getRawQuery();
                StringBuilder forwarded =
                        new StringBuilder(request[0]).append(' ').append(path).append(" HTTP/1.1\r\n");
                for (int i = 1; i < lines.length; i++) {
                    String lower = lines[i].toLowerCase(Locale.ROOT);
                    if (!lower.startsWith("proxy-") && !lower.startsWith("connection:") && !lower.startsWith("host:"))
                        forwarded.append(lines[i]).append("\r\n");
                }
                forwarded.append("Host: ").append(target.getRawAuthority()).append("\r\nConnection: close\r\n\r\n");
                upstream.getOutputStream().write(forwarded.toString().getBytes(StandardCharsets.ISO_8859_1));
            }
            Socket remote = upstream;
            Thread pump = Thread.ofVirtual().start(() -> copy(client, remote));
            try {
                if (!connect) {
                    String responseHeaders;
                    try {
                        responseHeaders = new String(header(remote.getInputStream()), StandardCharsets.ISO_8859_1);
                    } catch (IOException unavailable) {
                        client.getOutputStream()
                                .write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                        .getBytes(StandardCharsets.ISO_8859_1));
                        failed.set(true);
                        failureCode = "BROWSER_PROXY_RESPONSE_FAILED";
                        return;
                    }
                    StringBuilder response = new StringBuilder();
                    for (String line : responseHeaders.split("\r\n")) {
                        if (!line.toLowerCase(Locale.ROOT).startsWith("connection:")) {
                            response.append(line).append("\r\n");
                        }
                    }
                    response.append("Connection: close\r\n\r\n");
                    client.getOutputStream().write(response.toString().getBytes(StandardCharsets.ISO_8859_1));
                }
                copy(remote, client);
            } finally {
                pump.interrupt();
            }
        } catch (Exception failure) {
            if (!closed.get()) {
                failed.set(true);
                failureCode = "BROWSER_PROXY_" + stage + "_FAILED";
            }
            // Neither credential-bearing proxy headers nor target URLs enter logs or exception messages.
        } finally {
            closeSocket(client);
            if (upstream != null) closeSocket(upstream);
        }
    }

    private int timeout() throws IOException {
        long remaining = java.time.Duration.between(Instant.now(), deadline).toMillis();
        if (remaining <= 0) throw new IOException("BROWSER_DEADLINE");
        return (int) Math.min(remaining, 30_000);
    }

    private void copy(Socket source, Socket destination) {
        try {
            byte[] buffer = new byte[16_384];
            int count;
            while (!closed.get() && (count = source.getInputStream().read(buffer)) != -1) {
                if (!Instant.now().isBefore(deadline)) throw new IOException("BROWSER_DEADLINE");
                destination.getOutputStream().write(buffer, 0, count);
            }
            destination.shutdownOutput();
        } catch (IOException failure) {
            closeSocket(source);
            closeSocket(destination);
        }
    }

    private static byte[] header(InputStream input) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int state = 0;
        while (bytes.size() < 32_768) {
            int value = input.read();
            if (value == -1) throw new IOException("BROWSER_PROXY_EOF");
            bytes.write(value);
            state = value == (state == 0 || state == 2 ? 13 : 10) ? state + 1 : value == 13 ? 1 : 0;
            if (state == 4) return bytes.toByteArray();
        }
        throw new IOException("BROWSER_HEADER_LIMIT");
    }

    private void closeSocket(Socket socket) {
        sockets.remove(socket);
        try {
            socket.close();
        } catch (IOException failure) {
            /* best effort after a physical transport failure */
        }
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            try {
                listener.close();
            } catch (IOException failure) {
                /* all accepted sockets are closed below */
            }
            for (Socket socket : sockets) closeSocket(socket);
        }
    }
}
