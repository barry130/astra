package com.astral.checkin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.astral.checkin.proxy.ProxyRoute;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CheckinDualStackTransportTest {
    @TempDir
    static Path directory;

    private static SSLContext context;
    private static final String ORIGIN = "https://dual.example.test";

    @BeforeAll
    static void certificate() throws Exception {
        Path store = directory.resolve("fixture.p12");
        String secret = "fixture-only-secret";
        String binary = System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool";
        Process process = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", binary).toString(),
                        "-genkeypair",
                        "-noprompt",
                        "-alias",
                        "fixture",
                        "-keyalg",
                        "RSA",
                        "-keysize",
                        "2048",
                        "-validity",
                        "2",
                        "-dname",
                        "CN=dual.example.test",
                        "-ext",
                        "SAN=DNS:dual.example.test",
                        "-ext",
                        "EKU=serverAuth",
                        "-storetype",
                        "PKCS12",
                        "-keystore",
                        store.toString(),
                        "-storepass",
                        secret,
                        "-keypass",
                        secret)
                .redirectErrorStream(true)
                .redirectOutput(directory.resolve("keytool.log").toFile())
                .start();
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IOException("Fixture certificate generation timed out");
        }
        assertThat(process.exitValue()).isZero();
        var keys = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(store)) {
            keys.load(input, secret.toCharArray());
        }
        var managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(keys, secret.toCharArray());
        var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(keys);
        context = SSLContext.getInstance("TLS");
        context.init(managers.getKeyManagers(), trust.getTrustManagers(), null);
    }

    @Test
    void ipv6OnlyWebsiteUsesIpv6ThroughAnIpv4ProxyWithVerifiedTls() throws Exception {
        verifyRequest(false, false, ORIGIN);
    }

    @Test
    void failedIpv6FallsBackBeforePostAndSendsTheBodyExactlyOnce() throws Exception {
        verifyRequest(true, false, ORIGIN);
    }

    @Test
    void losingThePostResponseDoesNotRetryAnotherAddress() throws Exception {
        verifyRequest(false, true, ORIGIN);
    }

    @Test
    void certificateHostMismatchDoesNotFallBackOrSendTheRequest() throws Exception {
        verifyRequest(false, false, "https://wrong.example.test");
    }

    private void verifyRequest(boolean rejectFirst, boolean dropResponse, String origin) throws Exception {
        var ipv6 = InetAddress.getByName("2606:4700:4700::1111");
        var ipv4 = InetAddress.getByName("8.8.4.4");
        InetAddress[] addresses = rejectFirst || dropResponse || !ORIGIN.equals(origin)
                ? new InetAddress[] {ipv6, ipv4}
                : new InetAddress[] {ipv6};
        SSLContext previous = SSLContext.getDefault();
        SSLContext.setDefault(context);
        var lookups = new AtomicInteger();
        var submitted = new AtomicInteger();
        try (var listener = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
                var workers = Executors.newVirtualThreadPerTaskExecutor();
                var transport = new CheckinHttpTransport((host, deadline) -> {
                    lookups.incrementAndGet();
                    return addresses;
                })) {
            listener.setSoTimeout(3000);
            var received = workers.submit(() -> {
                var requests = new ArrayList<String>();
                for (int attempt = 0; attempt < (rejectFirst ? 2 : 1); attempt++) {
                    try (var socket = listener.accept()) {
                        socket.setSoTimeout(3000);
                        String connect = header(socket.getInputStream());
                        requests.add(connect.substring(0, connect.indexOf("\r\n")));
                        if (rejectFirst && attempt == 0) {
                            socket.getOutputStream()
                                    .write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n"
                                            .getBytes(StandardCharsets.US_ASCII));
                            continue;
                        }
                        socket.getOutputStream()
                                .write("HTTP/1.1 200 Connection Established\r\n\r\n"
                                        .getBytes(StandardCharsets.US_ASCII));
                        try (var secure = (SSLSocket)
                                context.getSocketFactory().createSocket(socket, "dual.example.test", 443, false)) {
                            secure.setUseClientMode(false);
                            secure.setSoTimeout(3000);
                            try {
                                secure.startHandshake();
                            } catch (IOException exception) {
                                if (!ORIGIN.equals(origin)) return requests;
                                throw exception;
                            }
                            String request = header(secure.getInputStream());
                            assertThat(request).startsWith("POST /submit HTTP/1.1\r\n");
                            assertThat(request.toLowerCase()).contains("host: dual.example.test");
                            assertThat(request.toLowerCase()).doesNotContain("proxy-authorization");
                            assertThat(secure.getInputStream().readNBytes(4)).containsExactly('p', 'i', 'n', 'g');
                            requests.add("POST /submit");
                            if (!dropResponse)
                                secure.getOutputStream()
                                        .write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
                                                .getBytes(StandardCharsets.US_ASCII));
                        }
                    }
                }
                return requests;
            });
            var route = new ProxyRoute(1L, 2L, "HTTP", "127.0.0.1", listener.getLocalPort(), null, null);
            java.util.function.Supplier<CheckinHttpTransport.Response> send = () -> transport.send(
                    Set.of(origin),
                    URI.create(origin + "/submit"),
                    "POST",
                    Map.of(),
                    "ping".getBytes(StandardCharsets.US_ASCII),
                    new CheckinCookieJar(Set.of(origin), List.of()),
                    Instant.now().plusSeconds(8),
                    submitted::incrementAndGet,
                    true,
                    route);
            if (!ORIGIN.equals(origin) || dropResponse) {
                assertThatThrownBy(send::get)
                        .isInstanceOf(CheckinHttpTransport.Failure.class)
                        .hasMessage("NETWORK_ERROR");
            } else {
                var response = send.get();
                assertThat(response.status()).isEqualTo(200);
                assertThat(response.body()).containsExactly('o', 'k');
            }
            List<String> requests = received.get(4, TimeUnit.SECONDS);
            assertThat(requests.getFirst()).isEqualTo("CONNECT [" + ipv6.getHostAddress() + "]:443 HTTP/1.1");
            if (rejectFirst) assertThat(requests.get(1)).isEqualTo("CONNECT 8.8.4.4:443 HTTP/1.1");
            assertThat(requests.stream().filter("POST /submit"::equals).count())
                    .isEqualTo(ORIGIN.equals(origin) ? 1 : 0);
            assertThat(submitted).hasValue(ORIGIN.equals(origin) ? 1 : 0);
            assertThat(lookups).hasValue(1);
        } finally {
            SSLContext.setDefault(previous);
        }
    }

    private static String header(InputStream input) throws IOException {
        var bytes = new ByteArrayOutputStream();
        int state = 0;
        while (bytes.size() < 16384) {
            int value = input.read();
            if (value < 0) throw new IOException("Incomplete fixture header");
            bytes.write(value);
            state = value == (state == 0 || state == 2 ? 13 : 10) ? state + 1 : value == 13 ? 1 : 0;
            if (state == 4) return bytes.toString(StandardCharsets.US_ASCII);
        }
        throw new IOException("Oversized fixture header");
    }
}
