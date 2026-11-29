package com.astral.system.notify.sms;

import com.astral.dao.entity.SysSmsProvider;
import com.astral.job.api.JobNotificationBridge.Outcome;
import com.astral.job.api.JobNotificationBridge.SendResult;
import jakarta.annotation.Resource;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * 阿里云短信（dysmsapi SendSms）实现：RPC 风格 HMAC-SHA1 签名，JDK HttpClient 直调，
 * 不引入阿里云 SDK（避免为一条 HTTP 调用拉全家桶）。
 *
 * <p>签名规则（阿里云旧版 RPC API）：请求参数按名排序后 URL 编码拼接，
 * stringToSign = "POST&%2F&" + urlencode(查询串)，HMAC-SHA1 密钥 = accessSecret + "&"，
 * 结果 Base64 后作为 Signature 参数。业务成功以响应 JSON 的 Code == "OK" 为准。</p>
 */
@Slf4j
@Component
public class AliyunSmsProvider implements SmsProvider {

    private static final String DEFAULT_ENDPOINT = "https://dysmsapi.aliyuncs.com";
    private static final String DEFAULT_REGION = "cn-hangzhou";
    private static final DateTimeFormatter UTC_ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);

    private final java.net.http.HttpClient httpClient = java.net.http.HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofSeconds(10))
            .build();

    @Resource
    private ObjectMapper objectMapper;

    @Override
    public String type() {
        return "ALIYUN";
    }

    @Override
    public void send(
            SysSmsProvider provider, String phone, String signName, String templateCode, Map<String, String> params)
            throws Exception {
        SendResult result = sendOnce(
                provider,
                phone,
                signName,
                templateCode,
                params,
                UUID.randomUUID().toString());
        if (result.outcome() != Outcome.CONFIRMED_SENT) {
            throw new IllegalStateException("阿里云短信发送失败: " + result.outcome() + "/" + result.transportStage());
        }
    }

    @Override
    public SendResult sendOnce(
            SysSmsProvider provider,
            String phone,
            String signName,
            String templateCode,
            Map<String, String> params,
            String deliveryKey) {
        java.net.http.HttpRequest request;
        try {
            request = request(provider, phone, signName, templateCode, params, deliveryKey);
        } catch (Exception invalid) {
            return new SendResult(Outcome.CONFIRMED_REJECTED, "PREPARE", null);
        }
        try {
            var response = httpClient.send(request, ignored -> boundedResponse());
            if (response.statusCode() != 200) return new SendResult(Outcome.UNKNOWN, "HTTP_RESPONSE", null);
            var body = objectMapper.readTree(response.body());
            String code = body.path("Code").asString("");
            if (code.isBlank() || !code.matches("[A-Za-z0-9_.-]{1,128}")) {
                return new SendResult(Outcome.UNKNOWN, "INVALID_RESPONSE", null);
            }
            var receipt = new TreeMap<String, String>();
            receipt.put("code", code);
            for (String field : java.util.List.of("BizId", "RequestId")) {
                String value = body.path(field).asString("");
                if (value.matches("[A-Za-z0-9_.:-]{1,256}")) {
                    receipt.put(Character.toLowerCase(field.charAt(0)) + field.substring(1), value);
                }
            }
            return new SendResult(
                    "OK".equals(code) ? Outcome.CONFIRMED_SENT : Outcome.CONFIRMED_REJECTED,
                    "OK".equals(code) ? "ACCEPTED" : "REJECTED",
                    objectMapper.writeValueAsString(receipt));
        } catch (java.net.ConnectException | java.net.http.HttpConnectTimeoutException notSent) {
            return new SendResult(Outcome.NOT_SENT_RETRYABLE, "CONNECT", null);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new SendResult(Outcome.UNKNOWN, "SUBMITTED", null);
        } catch (Exception uncertain) {
            return new SendResult(Outcome.UNKNOWN, "SUBMITTED", null);
        }
    }

    private java.net.http.HttpRequest request(
            SysSmsProvider provider,
            String phone,
            String signName,
            String templateCode,
            Map<String, String> params,
            String deliveryKey)
            throws Exception {
        if (signName == null || signName.isBlank()) {
            throw new IllegalArgumentException("阿里云短信缺少签名（模板或 sys_sms_provider.sign_name）");
        }
        String endpoint =
                provider.getEndpoint() == null || provider.getEndpoint().isBlank()
                        ? DEFAULT_ENDPOINT
                        : provider.getEndpoint();
        if (!endpoint.startsWith("http")) {
            endpoint = "https://" + endpoint;
        }

        TreeMap<String, String> p = new TreeMap<>();
        p.put("AccessKeyId", provider.getAccessKey());
        p.put("Action", "SendSms");
        p.put("Format", "JSON");
        p.put("PhoneNumbers", phone);
        p.put(
                "RegionId",
                provider.getRegion() == null || provider.getRegion().isBlank() ? DEFAULT_REGION : provider.getRegion());
        p.put("SignName", signName);
        p.put("SignatureMethod", "HMAC-SHA1");
        p.put("SignatureNonce", UUID.randomUUID().toString());
        p.put("SignatureVersion", "1.0");
        p.put("TemplateCode", templateCode);
        p.put("TemplateParam", objectMapper.writeValueAsString(params == null ? Map.of() : params));
        p.put("Timestamp", UTC_ISO.format(ZonedDateTime.now(ZoneOffset.UTC)));
        p.put("Version", "2017-05-25");
        // Correlation only: Aliyun OutId does not promise idempotent submission.
        p.put(
                "OutId",
                java.util.HexFormat.of()
                        .formatHex(java.security.MessageDigest.getInstance("SHA-256")
                                .digest(deliveryKey.getBytes(StandardCharsets.UTF_8))));

        String canonical = p.entrySet().stream()
                .map(e -> rfc3986Encode(e.getKey()) + "=" + rfc3986Encode(e.getValue()))
                .collect(Collectors.joining("&"));
        String stringToSign = "POST&" + rfc3986Encode("/") + "&" + rfc3986Encode(canonical);
        Mac mac = Mac.getInstance("HmacSHA1");
        mac.init(new SecretKeySpec((provider.getAccessSecret() + "&").getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
        String signature = java.util.Base64.getEncoder()
                .encodeToString(mac.doFinal(stringToSign.getBytes(StandardCharsets.UTF_8)));
        p.put("Signature", signature);

        String body = p.entrySet().stream()
                .map(e -> rfc3986Encode(e.getKey()) + "=" + rfc3986Encode(e.getValue()))
                .collect(Collectors.joining("&"));

        return java.net.http.HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(java.time.Duration.ofSeconds(10))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body))
                .build();
    }

    private static java.net.http.HttpResponse.BodySubscriber<byte[]> boundedResponse() {
        return new java.net.http.HttpResponse.BodySubscriber<>() {
            private final java.net.http.HttpResponse.BodySubscriber<byte[]> delegate =
                    java.net.http.HttpResponse.BodySubscribers.ofByteArray();
            private java.util.concurrent.Flow.Subscription subscription;
            private long received;
            private boolean stopped;

            @Override
            public java.util.concurrent.CompletionStage<byte[]> getBody() {
                return delegate.getBody();
            }

            @Override
            public void onSubscribe(java.util.concurrent.Flow.Subscription value) {
                subscription = value;
                delegate.onSubscribe(value);
            }

            @Override
            public void onNext(java.util.List<java.nio.ByteBuffer> buffers) {
                if (stopped) return;
                for (var buffer : buffers) received += buffer.remaining();
                if (received > 65536) {
                    stopped = true;
                    subscription.cancel();
                    delegate.onError(new java.io.IOException("SMS_RESPONSE_LIMIT"));
                } else delegate.onNext(buffers);
            }

            @Override
            public void onError(Throwable failure) {
                if (!stopped) delegate.onError(failure);
            }

            @Override
            public void onComplete() {
                if (!stopped) delegate.onComplete();
            }
        };
    }

    /** 阿里云 RPC 签名的 RFC3986 编码（* 等 7 个额外字符也要转义） */
    private static String rfc3986Encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8)
                .replace("+", "%20")
                .replace("*", "%2A")
                .replace("%7E", "~");
    }
}
