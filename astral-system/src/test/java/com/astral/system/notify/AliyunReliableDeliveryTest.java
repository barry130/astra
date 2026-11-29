package com.astral.system.notify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.astral.dao.entity.SysSmsProvider;
import com.astral.job.api.JobNotificationBridge.Outcome;
import com.astral.system.notify.sms.AliyunSmsProvider;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

class AliyunReliableDeliveryTest {
    @Test
    void acceptedRemoteReceiptIsRetainedAndExplicitProviderRejectionIsNotUnknown() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger submitted = new AtomicInteger();
        server.createContext("/", request -> {
            request.getRequestBody().readAllBytes();
            String response = submitted.incrementAndGet() == 1
                    ? "{\"Code\":\"OK\",\"BizId\":\"biz-123\",\"RequestId\":\"req-123\"}"
                    : "{\"Code\":\"isv.INVALID_PARAMETERS\",\"RequestId\":\"req-456\"}";
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            request.sendResponseHeaders(200, bytes.length);
            request.getResponseBody().write(bytes);
            request.close();
        });
        server.start();
        try {
            var provider = new SysSmsProvider();
            provider.setAccessKey("fixture-key");
            provider.setAccessSecret("fixture-secret");
            provider.setEndpoint("http://127.0.0.1:" + server.getAddress().getPort());
            var transport = new AliyunSmsProvider();
            ReflectionTestUtils.setField(
                    transport, "objectMapper", JsonMapper.builder().build());
            var accepted = transport.sendOnce(provider, "15500000000", "Fixture", "FROZEN", Map.of(), "delivery:0");
            assertEquals(Outcome.CONFIRMED_SENT, accepted.outcome());
            assertNotNull(accepted.remoteReceipt());
            var receipt = JsonMapper.builder().build().readTree(accepted.remoteReceipt());
            assertEquals("biz-123", receipt.path("bizId").asString());
            assertEquals("req-123", receipt.path("requestId").asString());
            var rejected = transport.sendOnce(provider, "15500000000", "Fixture", "FROZEN", Map.of(), "other:0");
            assertEquals(Outcome.CONFIRMED_REJECTED, rejected.outcome());
            assertEquals(2, submitted.get());
        } finally {
            server.stop(0);
        }
    }
}
