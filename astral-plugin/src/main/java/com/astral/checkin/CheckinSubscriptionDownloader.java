package com.astral.checkin;

import com.astral.common.exception.BusinessException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
public final class CheckinSubscriptionDownloader {
    private final CheckinHttpTransport transport;

    public CheckinSubscriptionDownloader(CheckinHttpTransport transport) {
        this.transport = transport;
    }

    public static String validateUrl(String value) {
        try {
            return CheckinAuthPolicy.httpsUri(value).toASCIIString();
        } catch (RuntimeException exception) {
            throw BusinessException.of("订阅地址必须是有效的 HTTPS 域名地址，不能包含账号或片段");
        }
    }

    public String download(String address) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Subscription downloads cannot run in a transaction");
        }
        URI uri = URI.create(validateUrl(address));
        Set<String> origins = Set.of(CheckinAuthPolicy.originOf(uri));
        try {
            var response = transport.send(
                    origins,
                    uri,
                    "GET",
                    Map.of("User-Agent", "Astral-ProxySubscription/1.0", "Accept", "text/plain, application/yaml, */*"),
                    new byte[0],
                    new CheckinCookieJar(origins, List.of()),
                    Instant.now().plusSeconds(20),
                    () -> {},
                    false);
            if (response.status() != 200) {
                String advice = switch (response.status()) {
                    case 401, 403 -> "服务商拒绝访问，请检查订阅令牌、有效期及访问限制";
                    case 404, 410 -> "订阅地址不存在或已失效，请从服务商重新复制地址";
                    case 429 -> "服务商限制请求频率，请稍后重试";
                    default -> "请稍后重试，或检查服务商的订阅服务";
                };
                throw BusinessException.of("订阅服务器返回 HTTP " + response.status() + "：" + advice);
            }
            return StandardCharsets.UTF_8
                    .newDecoder()
                    .decode(ByteBuffer.wrap(response.body()))
                    .toString();
        } catch (CheckinHttpTransport.Failure exception) {
            throw BusinessException.of(
                    switch (exception.diagnosticCode()) {
                        case "DNS_LOOKUP_FAILED" -> "订阅域名 DNS 解析失败，请检查 Astral 服务器的 DNS 和网络";
                        case "DNS_ADDRESS_REJECTED" -> "订阅域名解析到了内网或保留地址，无法连接；如使用 Fake-IP，请为订阅域名配置真实 DNS 解析，或改为粘贴订阅内容";
                        case "TARGET_DNS_REJECTED" -> "订阅域名未解析为允许的公网 IPv4 或 IPv6，请检查服务器 DNS";
                        case "TARGET_NOT_ALLOWED" -> "订阅地址跳转到了其他域名、端口或非 HTTPS 地址；请填写服务商的最终 HTTPS 订阅地址，或改为粘贴订阅内容";
                        case "INVALID_REDIRECT" -> "订阅服务器返回了无效跳转或跳转次数过多，请填写最终 HTTPS 订阅地址";
                        case "REQUEST_TIMEOUT" -> "订阅获取超时（最长 20 秒），请检查 Astral 服务器网络后重试";
                        case "TLS_FAILED" -> "订阅服务器 TLS 握手或证书校验失败，请检查证书及服务器时间";
                        case "CONNECTION_FAILED" -> "无法连接订阅服务器，请检查 Astral 服务器能否直接访问该地址";
                        case "NETWORK_ERROR" -> "订阅下载网络连接失败，请检查 Astral 服务器网络后重试";
                        case "RESPONSE_TOO_LARGE" -> "订阅内容超过 2 MiB，请在服务商处筛选节点或拆分订阅";
                        case "REQUEST_INTERRUPTED" -> "订阅获取已中断，请重试";
                        default -> "订阅获取失败，请检查订阅地址后重试，或改为粘贴订阅内容";
                    });
        } catch (CharacterCodingException exception) {
            throw BusinessException.of("订阅响应不是有效的 UTF-8 文本，请使用明文、Base64 或 Clash YAML 订阅");
        } catch (IllegalArgumentException exception) {
            throw BusinessException.of("订阅地址或响应格式无效，请检查地址，或改为粘贴订阅内容");
        }
    }
}
