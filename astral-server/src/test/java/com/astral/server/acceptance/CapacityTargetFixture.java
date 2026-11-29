package com.astral.server.acceptance;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/** Loopback-only remote sites; application egress still validates a public IP and uses the real CONNECT path. */
final class CapacityTargetFixture implements AutoCloseable {
    static final String PUBLIC_TEST_IP = "8.8.8.8";
    static final String TEST_HOST = "capacity.example";
    private static final int MAX_HEADER_BYTES = 16_384;
    private final HttpsServer browser;
    private final HttpsServer http;
    private final String certificateSpkiPin;
    private final ServerSocket proxy;
    private final java.util.concurrent.ExecutorService servers = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService delays =
            Executors.newScheduledThreadPool(2, Thread.ofPlatform().daemon().factory());
    private final Set<String> completed = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final List<Observation> observations = new CopyOnWriteArrayList<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Path keyStore;
    private final Path trustStore;
    private final String storePassword;
    private final SSLContext serverContext;
    private final Thread proxyAcceptor;

    CapacityTargetFixture(Path directory) throws Exception {
        Files.createDirectories(directory);
        keyStore = directory.resolve("capacity-target.p12");
        trustStore = directory.resolve("capacity-trust.p12");
        storePassword = Base64.getUrlEncoder().withoutPadding().encodeToString(java.security.SecureRandom.getSeed(24));
        createCertificate(directory);
        serverContext = serverContext();
        certificateSpkiPin = computeCertificateSpkiPin();
        browser = HttpsServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 128);
        browser.setHttpsConfigurator(new HttpsConfigurator(serverContext));
        browser.setExecutor(servers);
        browser.createContext("/", this::serveBrowser);
        browser.start();
        http = HttpsServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 128);
        http.setHttpsConfigurator(new HttpsConfigurator(serverContext));
        http.setExecutor(servers);
        http.createContext("/", this::serveHttp);
        http.start();
        proxy = new ServerSocket(0, 128, InetAddress.getByName("127.0.0.1"));
        proxyAcceptor = Thread.ofVirtual().name("capacity-connect-accept").start(this::acceptProxy);
    }

    String httpOrigin() {
        return "https://" + TEST_HOST;
    }

    String browserOrigin() {
        return "https://" + TEST_HOST + ":" + browser.getAddress().getPort();
    }

    String certificateSpkiPin() {
        return certificateSpkiPin;
    }

    String chromeSpkiPin() {
        return certificateSpkiPin;
    }

    int proxyPort() {
        return proxy.getLocalPort();
    }

    Path trustStore() {
        return trustStore;
    }

    String storePassword() {
        return storePassword;
    }

    List<Observation> observations() {
        return List.copyOf(observations);
    }

    private String computeCertificateSpkiPin() throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(keyStore)) {
            store.load(input, storePassword.toCharArray());
        }
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(store.getCertificate("capacity-target").getPublicKey().getEncoded());
        return Base64.getEncoder().encodeToString(digest);
    }

    private void createCertificate(Path directory) throws Exception {
        Path keytool = Path.of(
                System.getProperty("java.home"),
                "bin",
                System.getProperty("os.name", "")
                                .toLowerCase(java.util.Locale.ROOT)
                                .contains("win")
                        ? "keytool.exe"
                        : "keytool");
        runKeytool(List.of(
                keytool.toString(),
                "-genkeypair",
                "-alias",
                "capacity-target",
                "-keyalg",
                "RSA",
                "-keysize",
                "2048",
                "-storetype",
                "PKCS12",
                "-keystore",
                keyStore.toString(),
                "-storepass",
                storePassword,
                "-keypass",
                storePassword,
                "-dname",
                "CN=Capacity Fixture",
                "-validity",
                "2",
                "-ext",
                "SAN=DNS:" + TEST_HOST,
                "-noprompt"));
        Path certificate = directory.resolve("capacity-target.cer");
        runKeytool(List.of(
                keytool.toString(),
                "-exportcert",
                "-alias",
                "capacity-target",
                "-keystore",
                keyStore.toString(),
                "-storetype",
                "PKCS12",
                "-storepass",
                storePassword,
                "-file",
                certificate.toString()));
        runKeytool(List.of(
                keytool.toString(),
                "-importcert",
                "-alias",
                "capacity-target",
                "-file",
                certificate.toString(),
                "-keystore",
                trustStore.toString(),
                "-storetype",
                "PKCS12",
                "-storepass",
                storePassword,
                "-noprompt"));
        Files.deleteIfExists(certificate);
    }

    private void runKeytool(List<String> command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output;
        try (var stream = process.getInputStream()) {
            output = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
        if (!process.waitFor(45, TimeUnit.SECONDS) || process.exitValue() != 0) {
            process.destroyForcibly();
            throw new IOException(
                    "Unable to prepare isolated target certificate: " + output.replace(storePassword, "[redacted]"));
        }
    }

    private SSLContext serverContext() throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(keyStore)) {
            store.load(input, storePassword.toCharArray());
        }
        KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(store, storePassword.toCharArray());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(managers.getKeyManagers(), null, null);
        return context;
    }

    private void acceptProxy() {
        while (!closed.get()) {
            try {
                Socket client = proxy.accept();
                servers.execute(() -> tunnel(client));
            } catch (IOException failure) {
                if (!closed.get())
                    observations.add(new Observation("proxy", "accept", Instant.now(), Instant.now(), 500));
            }
        }
    }

    private void tunnel(Socket client) {
        Socket target = null;
        try (client) {
            client.setSoTimeout(35_000);
            String[] request = new String(header(client.getInputStream()), StandardCharsets.ISO_8859_1)
                    .split("\r\n", 2)[0].split(" ");
            if (request.length != 3 || !"CONNECT".equals(request[0]))
                throw new IOException("Unexpected target tunnel method");
            String authority = request[1];
            int split = authority.lastIndexOf(':');
            if (split < 0 || !PUBLIC_TEST_IP.equals(authority.substring(0, split)))
                throw new IOException("Unexpected target address");
            int targetPort = Integer.parseInt(authority.substring(split + 1));
            int localPort = targetPort == 443
                    ? http.getAddress().getPort()
                    : targetPort == browser.getAddress().getPort()
                            ? browser.getAddress().getPort()
                            : -1;
            if (localPort < 0) throw new IOException("Unregistered fixture port");
            target = new Socket(InetAddress.getByName("127.0.0.1"), localPort);
            target.setSoTimeout(35_000);
            client.getOutputStream()
                    .write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            client.getOutputStream().flush();
            Socket upstream = target;
            Thread copyUp = Thread.ofVirtual().start(() -> copy(client, upstream));
            copy(upstream, client);
            copyUp.interrupt();
        } catch (Exception failure) {
            observations.add(new Observation("proxy", "CONNECT", Instant.now(), Instant.now(), 502));
            if (target != null) close(target);
        }
    }

    private static byte[] header(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        int state = 0;
        while (output.size() < MAX_HEADER_BYTES) {
            int value = input.read();
            if (value < 0) throw new IOException("Fixture proxy EOF");
            output.write(value);
            state = switch (state) {
                case 0 -> value == 13 ? 1 : 0;
                case 1 -> value == 10 ? 2 : value == 13 ? 1 : 0;
                case 2 -> value == 13 ? 3 : 0;
                case 3 -> value == 10 ? 4 : value == 13 ? 1 : 0;
                default -> 0;
            };
            if (state == 4) return output.toByteArray();
        }
        throw new IOException("Fixture proxy header too large");
    }

    private static void copy(Socket input, Socket output) {
        try {
            byte[] buffer = new byte[16_384];
            int count;
            while ((count = input.getInputStream().read(buffer)) >= 0) {
                output.getOutputStream().write(buffer, 0, count);
                output.getOutputStream().flush();
            }
        } catch (IOException ignored) {
            /* Remote client closing a completed fixture response is normal. */
        } finally {
            close(output);
        }
    }

    private void serveHttp(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String subject = subject(exchange.getRequestHeaders());
        String method = exchange.getRequestMethod();
        Instant start = Instant.now();
        try {
            long delay = switch (path) {
                case "/profile/me" -> 2_000;
                case "/today" -> 2_000;
                case "/checkin" -> 4_000;
                default -> 250;
            };
            awaitRemote(delay);
            if ("/health".equals(path) && "GET".equals(method)) {
                respond(exchange, 200, "application/json", "{\"ok\":true}");
            } else if ("/profile/me".equals(path) && "GET".equals(method)) {
                respond(exchange, 200, "application/json", "{\"subject\":\"" + subject + "\"}");
            } else if ("/today".equals(path) && "GET".equals(method)) {
                respond(
                        exchange,
                        200,
                        "application/json",
                        "{\"subject\":\"" + subject + "\",\"date\":\""
                                + java.time.LocalDate.now(java.time.ZoneOffset.UTC) + "\",\"done\":"
                                + completed.contains(subject) + "}");
            } else if ("/checkin".equals(path) && "POST".equals(method)) {
                completed.add(subject);
                respond(exchange, 200, "application/json", "{\"ok\":true}");
            } else {
                respond(exchange, 404, "application/json", "{}");
            }
            observations.add(new Observation("http", method + " " + path, start, Instant.now(), 200));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            respond(exchange, 503, "application/json", "{}");
            observations.add(new Observation("http", method + " " + path, start, Instant.now(), 503));
        }
    }

    private void serveBrowser(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String subject = subject(exchange.getRequestHeaders());
        String method = exchange.getRequestMethod();
        Instant start = Instant.now();
        try {
            long delay = switch (path) {
                case "/checkin" -> 27_000;
                case "/identity", "/today", "/form" -> 1_000;
                default -> 200;
            };
            awaitRemote(delay);
            if ("/identity".equals(path)) {
                respond(exchange, 200, "text/html", "<span id=subject>" + subject + "</span>");
            } else if ("/today".equals(path)) {
                respond(
                        exchange,
                        200,
                        "text/html",
                        "<span id=subject>" + subject + "</span><span id=date>"
                                + java.time.LocalDate.now(java.time.ZoneOffset.UTC) + "</span><span id=done>"
                                + completed.contains(subject) + "</span>");
            } else if ("/form".equals(path)) {
                respond(
                        exchange,
                        200,
                        "text/html",
                        "<button id=checkin onclick=\"fetch('/checkin',{method:'POST'}).then(r=>{if(r.ok){const n=document.createElement('span');n.id='completed';n.textContent='done';document.body.appendChild(n)}})\">Check in</button>");
            } else if ("/checkin".equals(path) && "POST".equals(method)) {
                completed.add(subject);
                respond(exchange, 200, "application/json", "{\"ok\":true}");
            } else {
                respond(exchange, 404, "text/html", "not found");
            }
            observations.add(new Observation("browser", method + " " + path, start, Instant.now(), 200));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            respond(exchange, 503, "text/html", "");
            observations.add(new Observation("browser", method + " " + path, start, Instant.now(), 503));
        }
    }

    private void awaitRemote(long millis) throws InterruptedException {
        if (millis <= 0) return;
        CountDownLatch response = new CountDownLatch(1);
        var scheduled = delays.schedule(response::countDown, millis, TimeUnit.MILLISECONDS);
        try {
            if (!response.await(millis + 10_000, TimeUnit.MILLISECONDS))
                throw new IllegalStateException("Remote fixture delay timed out");
        } finally {
            scheduled.cancel(false);
        }
    }

    private static String subject(Headers headers) {
        String cookie = headers.getFirst("Cookie");
        if (cookie == null) return "anonymous";
        for (String part : cookie.split(";")) {
            String value = part.trim();
            if (value.startsWith("sid=")) return value.substring(4);
        }
        return "anonymous";
    }

    private static void respond(HttpExchange exchange, int status, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
        exchange.close();
    }

    private static void close(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            /* Both sides own bounded fixture connections. */
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        try {
            proxy.close();
        } catch (IOException ignored) {
            /* Closing the listener stops the accept loop. */
        }
        browser.stop(0);
        http.stop(0);
        servers.close();
        delays.shutdownNow();
        try {
            proxyAcceptor.join(TimeUnit.SECONDS.toMillis(5));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    record Observation(String kind, String request, Instant startedAt, Instant finishedAt, int status) {
        long durationMillis() {
            return Duration.between(startedAt, finishedAt).toMillis();
        }
    }
}
