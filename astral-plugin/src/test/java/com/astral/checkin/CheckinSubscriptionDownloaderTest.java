package com.astral.checkin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.astral.common.exception.BusinessException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLHandshakeException;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class CheckinSubscriptionDownloaderTest {
    @Test
    void privateDnsResultsAreRejectedBeforeAnyConnection() {
        try (var transport = new CheckinHttpTransport((host, deadline) ->
                new java.net.InetAddress[] {java.net.InetAddress.getByAddress(new byte[] {127, 0, 0, 1})})) {
            assertThatThrownBy(() ->
                            new CheckinSubscriptionDownloader(transport).download("https://sub.example/?token=private"))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("内网或保留地址")
                    .hasMessageNotContaining("private");
        }
    }

    @Test
    void followsSameOriginRedirectAndKeepsBoundedTransportContract() {
        var calls = new AtomicInteger();
        try (var transport = new CheckinHttpTransport((uri, method, headers, body, deadline, beforeSend) -> {
            assertThat(method).isEqualTo("GET");
            assertThat(headers).containsKey("user-agent");
            beforeSend.run();
            return calls.incrementAndGet() == 1
                    ? new CheckinHttpTransport.Response(302, Map.of("Location", List.of("/list")), new byte[0])
                    : new CheckinHttpTransport.Response(
                            200, Map.of(), "socks5://proxy.example:1080".getBytes(StandardCharsets.UTF_8));
        })) {
            assertThat(new CheckinSubscriptionDownloader(transport).download("https://sub.example/list?token=private"))
                    .isEqualTo("socks5://proxy.example:1080");
            assertThat(calls).hasValue(2);
        }
    }

    @Test
    void rejectsCrossOriginRedirectWithoutSendingSecretsAndSanitizesFailure() {
        var calls = new AtomicInteger();
        try (var transport = new CheckinHttpTransport((uri, method, headers, body, deadline, beforeSend) -> {
            calls.incrementAndGet();
            return new CheckinHttpTransport.Response(
                    302, Map.of("Location", List.of("https://other.example/private")), new byte[0]);
        })) {
            assertThatThrownBy(() ->
                            new CheckinSubscriptionDownloader(transport).download("https://sub.example/?token=private"))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("跳转")
                    .hasMessageContaining("最终 HTTPS")
                    .hasMessageNotContaining("private");
            assertThat(calls).hasValue(1);
        }
    }

    @Test
    void reportsConnectionFailuresWithoutEchoingTheSubscriptionOrException() {
        Map<IOException, String> cases = Map.of(
                new UnknownHostException("private-token"), "DNS 解析失败",
                new SocketTimeoutException("private-token"), "超时",
                new SSLHandshakeException("private-token"), "TLS",
                new ConnectException("private-token"), "无法连接",
                new IOException("private-token"), "网络连接失败");
        cases.forEach((failure, message) -> {
            try (var transport = new CheckinHttpTransport((uri, method, headers, body, deadline, beforeSend) -> {
                throw failure;
            })) {
                assertThatThrownBy(() -> new CheckinSubscriptionDownloader(transport)
                                .download("https://sub.example/?token=private-token"))
                        .isInstanceOf(BusinessException.class)
                        .hasMessageContaining(message)
                        .hasMessageNotContaining("private-token")
                        .hasMessageNotContaining("sub.example");
            }
        });
    }

    @Test
    void emptyDnsResultsRemainActionable() {
        try (var transport = new CheckinHttpTransport((host, deadline) -> new InetAddress[0])) {
            assertThatThrownBy(() -> new CheckinSubscriptionDownloader(transport)
                            .download("https://sub.example/?token=private-token"))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("DNS 解析失败")
                    .hasMessageNotContaining("private-token");
        }
    }

    @Test
    void stillRejectsMixedPublicAndPrivateIpv4Results() {
        for (String rejected : List.of("127.0.0.1", "10.0.0.1", "198.18.0.1", "192.0.2.1")) {
            try (var transport = new CheckinHttpTransport((host, deadline) -> new InetAddress[] {
                InetAddress.getByName("2606:4700:4700::1111"),
                InetAddress.getByAddress(new byte[] {1, 1, 1, 1}),
                InetAddress.getByName(rejected)
            })) {
                assertThatThrownBy(() -> new CheckinSubscriptionDownloader(transport)
                                .download("https://sub.example/?token=private-token"))
                        .isInstanceOf(BusinessException.class)
                        .hasMessageContaining("内网或保留地址")
                        .hasMessageNotContaining("private-token");
            }
        }
    }

    @Test
    void exposesHttpStatusButNeverTheResponseBody() {
        for (int status : List.of(401, 403, 404, 429, 503)) {
            try (var transport = new CheckinHttpTransport(
                    (uri, method, headers, body, deadline, beforeSend) -> new CheckinHttpTransport.Response(
                            status, Map.of(), "private-token".getBytes(StandardCharsets.UTF_8)))) {
                assertThatThrownBy(() -> new CheckinSubscriptionDownloader(transport)
                                .download("https://sub.example/?token=private-token"))
                        .isInstanceOf(BusinessException.class)
                        .hasMessageContaining("HTTP " + status)
                        .hasMessageNotContaining("private-token");
            }
        }
    }

    @Test
    void distinguishesSizeEncodingAndRedirectFailures() {
        for (String code : List.of("REQUEST_TIMEOUT", "RESPONSE_TOO_LARGE", "INVALID_REDIRECT")) {
            try (var transport = new CheckinHttpTransport((uri, method, headers, body, deadline, beforeSend) -> {
                throw new CheckinHttpTransport.Failure(code);
            })) {
                String expected = switch (code) {
                    case "REQUEST_TIMEOUT" -> "超时";
                    case "RESPONSE_TOO_LARGE" -> "2 MiB";
                    default -> "跳转";
                };
                assertThatThrownBy(() -> new CheckinSubscriptionDownloader(transport).download("https://sub.example/"))
                        .isInstanceOf(BusinessException.class)
                        .hasMessageContaining(expected)
                        .hasMessageNotContaining("请检查 HTTPS、公网地址");
            }
        }
        try (var transport = new CheckinHttpTransport((uri, method, headers, body, deadline, beforeSend) ->
                new CheckinHttpTransport.Response(200, Map.of(), new byte[] {(byte) 0xff}))) {
            assertThatThrownBy(() -> new CheckinSubscriptionDownloader(transport).download("https://sub.example/"))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("UTF-8");
        }
    }

    @Test
    void refusesInvalidAddressesOversizedBodiesAndNetworkInsideTransaction() {
        for (String value : List.of(
                "http://sub.example/",
                "https://user:secret@sub.example/",
                "https://127.0.0.1/",
                "https://sub.example/#token")) {
            assertThatThrownBy(() -> CheckinSubscriptionDownloader.validateUrl(value))
                    .isInstanceOf(BusinessException.class);
        }
        try (var transport = new CheckinHttpTransport((uri, method, headers, body, deadline, beforeSend) ->
                new CheckinHttpTransport.Response(200, Map.of(), new byte[CheckinHttpTransport.MAX_BODY + 1]))) {
            var downloader = new CheckinSubscriptionDownloader(transport);
            assertThatThrownBy(() -> downloader.download("https://sub.example/"))
                    .isInstanceOf(BusinessException.class);
            TransactionSynchronizationManager.setActualTransactionActive(true);
            try {
                assertThatThrownBy(() -> downloader.download("https://sub.example/"))
                        .isInstanceOf(IllegalStateException.class);
            } finally {
                TransactionSynchronizationManager.setActualTransactionActive(false);
            }
        }
    }
}
