package com.astral.checkin.browser;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/** Real local HTTP and owned Chrome; only the physical socket destination is replaced at the external boundary. */
public final class CheckinBrowserFixture implements AutoCloseable {
    private final HttpServer server;
    private final List<String> certificatePins;
    public final String origin;
    public final LocalDate date;
    public final AtomicInteger writes = new AtomicInteger();
    public final List<String> requests = new CopyOnWriteArrayList<>();
    public final Set<String> done = ConcurrentHashMap.newKeySet();
    public volatile boolean loseWriteResponse;
    public volatile String apiReply = "{\"message\":\"\",\"success\":true}";
    public volatile String apiMime = "application/json";
    public volatile String apiSubject;
    public volatile String apiSubjectAfterWrite;
    public volatile String redirect;
    public volatile CountDownLatch actionRelease;
    public final CountDownLatch actionStarted = new CountDownLatch(1);

    public CheckinBrowserFixture(LocalDate date) throws IOException {
        this(date, null);
    }

    public CheckinBrowserFixture(LocalDate date, Path tlsDirectory) throws IOException {
        this.date = date;
        if (tlsDirectory == null) {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 32);
            certificatePins = List.of();
        } else {
            try {
                Files.createDirectories(tlsDirectory);
                Path store = tlsDirectory.resolve("browser-fixture.p12");
                String password = "browser-fixture";
                Process keytool = new ProcessBuilder(
                                Path.of(System.getProperty("java.home"), "bin", "keytool")
                                        .toString(),
                                "-genkeypair",
                                "-alias",
                                "fixture",
                                "-keyalg",
                                "RSA",
                                "-keysize",
                                "2048",
                                "-validity",
                                "2",
                                "-dname",
                                "CN=fixture.example",
                                "-ext",
                                "SAN=DNS:fixture.example",
                                "-keystore",
                                store.toString(),
                                "-storetype",
                                "PKCS12",
                                "-storepass",
                                password,
                                "-keypass",
                                password,
                                "-noprompt")
                        .redirectErrorStream(true)
                        .redirectOutput(tlsDirectory.resolve("keytool.log").toFile())
                        .start();
                if (!keytool.waitFor(30, TimeUnit.SECONDS)) {
                    keytool.destroyForcibly();
                    throw new IOException("Fixture key generation timed out");
                }
                if (keytool.exitValue() != 0) throw new IOException("Fixture key generation failed");
                KeyStore keys = KeyStore.getInstance("PKCS12");
                try (var input = Files.newInputStream(store)) {
                    keys.load(input, password.toCharArray());
                }
                certificatePins = List.of(Base64.getEncoder()
                        .encodeToString(MessageDigest.getInstance("SHA-256")
                                .digest(keys.getCertificate("fixture")
                                        .getPublicKey()
                                        .getEncoded())));
                KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
                managers.init(keys, password.toCharArray());
                SSLContext tls = SSLContext.getInstance("TLS");
                tls.init(managers.getKeyManagers(), null, null);
                HttpsServer secure = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 32);
                secure.setHttpsConfigurator(new HttpsConfigurator(tls));
                server = secure;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Fixture key generation interrupted", interrupted);
            } catch (java.security.GeneralSecurityException failure) {
                throw new IOException("Fixture TLS initialization failed", failure);
            }
        }
        origin = (tlsDirectory == null ? "http://" : "https://") + "fixture.example:"
                + server.getAddress().getPort();
        server.createContext("/", this::serve);
        server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        server.start();
    }

    public ManagedCheckinChrome worker(Path profileRoot) {
        return new ManagedCheckinChrome(
                System.getProperty("audit.chrome.executable", "C:/Program Files/Google/Chrome/Application/chrome.exe"),
                profileRoot.toString(),
                (origins, route, deadline, fence) -> new CheckinBrowserGateway(
                        origins,
                        route,
                        deadline,
                        fence,
                        host -> {
                            if (!host.equals("fixture.example")) throw new IOException("FIXTURE_DNS_DENIED");
                            return new InetAddress[] {InetAddress.getByName("8.8.8.8")};
                        },
                        (socketRoute, pinned, port, socketDeadline, socketFence) -> {
                            if (!pinned.getHostAddress().equals("8.8.8.8")
                                    || port != server.getAddress().getPort())
                                throw new IOException("FIXTURE_PIN_MISMATCH");
                            socketFence.run();
                            return new Socket(
                                    InetAddress.getLoopbackAddress(),
                                    server.getAddress().getPort());
                        }),
                certificatePins);
    }

    private void serve(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String cookie = exchange.getRequestHeaders().getFirst("Cookie");
        String subject = cookie != null && cookie.contains("sid=Bob")
                ? "Bob"
                : cookie != null && cookie.contains("sid=Alice") ? "Alice" : "anonymous";
        requests.add(exchange.getRequestMethod() + " " + path + " " + subject);
        if (path.equals("/api/user/self")) {
            String header = exchange.getRequestHeaders().getFirst("New-Api-User");
            String identity = writes.get() > 0 && apiSubjectAfterWrite != null
                    ? apiSubjectAfterWrite
                    : apiSubject == null ? subject : apiSubject;
            respond(
                    exchange,
                    "application/json",
                    "4242".equals(header)
                            ? "{\"success\":true,\"data\":{\"username\":\"" + identity + "\"}}"
                            : "{\"success\":false,\"message\":\"missing user header\"}");
            return;
        }
        if (path.equals("/api/user/sign_in")) {
            if (!"POST".equals(exchange.getRequestMethod())
                    || !"4242".equals(exchange.getRequestHeaders().getFirst("New-Api-User"))) {
                respond(exchange, "application/json", "{\"success\":false}");
                return;
            }
            writes.incrementAndGet();
            if (loseWriteResponse) {
                exchange.close();
                return;
            }
            respond(exchange, apiMime, apiReply);
            return;
        }
        if (path.equals("/redirect")) {
            exchange.getResponseHeaders().set("Location", redirect);
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
            return;
        }
        if (path.equals("/checkin")) {
            if (!exchange.getRequestMethod().equals("POST")) {
                exchange.sendResponseHeaders(405, -1);
                exchange.close();
                return;
            }
            writes.incrementAndGet();
            done.add(subject);
            actionStarted.countDown();
            if (actionRelease != null) {
                try {
                    if (!actionRelease.await(40, TimeUnit.SECONDS)) throw new IOException("FIXTURE_ACTION_TIMEOUT");
                } catch (InterruptedException cancelled) {
                    Thread.currentThread().interrupt();
                    throw new IOException(cancelled);
                }
            }
            if (loseWriteResponse) {
                exchange.close();
                return;
            }
            respond(exchange, "application/json", "{\"ok\":true}");
            return;
        }
        if (path.equals("/identity")) {
            respond(
                    exchange,
                    "text/html",
                    "<span id=subject>" + subject
                            + "</span><span id=storage></span><script>document.querySelector('#storage').textContent=localStorage.getItem('token')||'empty';</script>");
            return;
        }
        if (path.equals("/today")) {
            respond(
                    exchange,
                    "text/html",
                    "<span id=subject>" + subject + "</span><span id=date>" + date + "</span><span id=done>"
                            + done.contains(subject) + "</span>");
            return;
        }
        if (path.equals("/form")) {
            respond(
                    exchange,
                    "text/html",
                    "<button id=checkin onclick=\"fetch('/checkin',{method:'POST'}).then(r=>{if(r.ok){const e=document.createElement('span');e.id='completed';e.textContent='done';document.body.appendChild(e)}})\">Check in</button>");
            return;
        }
        respond(exchange, "text/html", "<p>fixture</p>");
    }

    private static void respond(HttpExchange exchange, String mime, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", mime + "; charset=utf-8");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    public String workflow(int clickTimeout) {
        return """
                {"schemaVersion":1,"identity":{"path":"/identity","subject":{"selector":"#subject"}},
                 "today":{"path":"/today","subject":{"selector":"#subject"},"date":{"selector":"#date"},"done":{"selector":"#done"},"doneValue":"true"},
                 "steps":[{"id":"form","name":"Open form","type":"NAVIGATE","timeoutMs":5000,"effect":"READ_ONLY","onFailure":"ABORT","path":"/form"},
                   {"id":"click","name":"Submit","type":"CLICK","timeoutMs":%d,"effect":"NON_IDEMPOTENT_WRITE","onFailure":"ABORT","role":"ACTION","selector":"#checkin","waitForSelector":"#completed"},
                   {"id":"verify","name":"Verify","type":"VERIFY","timeoutMs":5000,"effect":"READ_ONLY","onFailure":"ABORT"}]}
                """.formatted(clickTimeout);
    }

    public static String responseWorkflow() {
        return """
                {"schemaVersion":1,
                 "identity":{"format":"JSON","path":"/api/user/self","headers":{"New-Api-User":"4242"},
                  "subjectPointer":"/data/username","successPointer":"/success","successValue":true},
                 "completion":{"type":"RESPONSE","stepId":"sign_in","successPointer":"/success","successValue":true},
                 "steps":[{"id":"sign_in","name":"Sign in","type":"REQUEST","timeoutMs":5000,
                  "effect":"NON_IDEMPOTENT_WRITE","onFailure":"ABORT","role":"ACTION","method":"POST",
                  "path":"/api/user/sign_in","headers":{"New-Api-User":"4242"},"expectedStatuses":[200]}]}
                """;
    }

    @Override
    public void close() {
        if (actionRelease != null) actionRelease.countDown();
        server.stop(0);
    }
}
