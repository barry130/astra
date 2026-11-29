package com.astral.checkin.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class VlessProfileTest {
    private static final String BASE = "vless://11111111-1111-4111-8111-111111111111@proxy.example:443";
    static final String ECH_CONFIG =
            "AF7+DQBaAAAgACA51i3Ssu4wUMV4FNCc8iRX5J+YC4Bhigz9sacl2lCfSQAkAAEAAQABAAIAAQADAAIAAQACAAIAAgADAAMAAQADAAIAAwADAAtleGFtcGxlLmNvbQAA";

    @Test
    void echSubscriptionsPreserveTlsSettingsAndLiteralPluses() {
        String websocket = BASE + "?encryption=none&security=tls&type=ws&fp=chrome"
                + "&sni=tls.example&host=cdn.example&path=%2Fsocket&alpn=";
        for (String ech : List.of(
                "ech.example+https://dns.example/dns-query",
                "https://dns.example/dns-query",
                "ech.example+udp://1.1.1.1:53",
                ECH_CONFIG)) {
            String raw = websocket + "&ech=" + ech;
            String encoded = websocket + "&ech=" + URLEncoder.encode(ech, StandardCharsets.UTF_8);
            var profile = VlessProfile.parse(raw);
            var stream = (Map<?, ?>) profile.outbound().get("streamSettings");
            var tls = (Map<?, ?>) stream.get("tlsSettings");
            assertThat(tls.get("echConfigList")).isEqualTo(ech);
            assertThat(tls.get("serverName")).isEqualTo("tls.example");
            assertThat(tls.get("allowInsecure")).isEqualTo(false);
            assertThat(stream.get("wsSettings"))
                    .isEqualTo(Map.of("path", "/socket", "headers", Map.of("Host", "cdn.example")));
            assertThat(VlessProfile.parse(encoded).outbound()).isEqualTo(profile.outbound());
            assertSameSubscriptionIdentity(raw, encoded);
            assertThat(ProxySubscriptionParser.identity(
                            ProxySubscriptionParser.parse(raw).getFirst()))
                    .isNotEqualTo(ProxySubscriptionParser.identity(
                            ProxySubscriptionParser.parse(websocket).getFirst()));
        }
        assertSameSubscriptionIdentity(websocket, websocket + "&ech=");
    }

    @Test
    void invalidEchIsRejectedWithoutDroppingItsSecurityRequirementOrExposingItsValue() {
        for (String parameters : List.of(
                "security=none&ech=" + ECH_CONFIG,
                "security=reality&pbk=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA&ech=" + ECH_CONFIG,
                "security=tls&ech=not-base64",
                "security=tls&ech=AAAA",
                "security=tls&ech=" + ECH_CONFIG.substring(0, ECH_CONFIG.length() - 4),
                "security=tls&ech=private.example%2Bhttp://dns.example/dns-query",
                "security=tls&ech=private.example%2Bfile:///secret",
                "security=tls&ech=relative/https://dns.example/dns-query",
                "security=tls&ech=private.example%2Bhttps://user:secret@dns.example/dns-query",
                "security=tls&ech=private.example%2Bhttps://dns.example:0/dns-query",
                "security=tls&ech=private.example%2Bhttps://dns.example:65536/dns-query",
                "security=tls&ech=private.example%2Budp://dns.example/not-dns",
                "security=tls&ech=private.example%2Budp://dns.example?secret=value",
                "security=tls&ech=private.example%2Bhttps://dns.example/dns-query%23secret",
                "security=tls&ech=bad%20name%2Bhttps://dns.example/dns-query")) {
            var entry = ProxySubscriptionParser.parse(BASE + "?" + parameters + "#ECH fixture")
                    .getFirst();
            assertThat(entry.reason()).contains("ECH").doesNotContain("private.example", "secret", "11111111");
            assertThat(entry.proxyUri()).isNull();
            assertThat(entry.name()).isEqualTo("ECH fixture");
        }
    }

    @Test
    void subscriptionDefaultsPreserveRealityVisionAndWebSocketConnections() {
        for (String fingerprint : List.of("chrome", "ios", "safari")) {
            String reality = BASE + "?type=tcp&security=reality&flow=xtls-rprx-vision&fp=" + fingerprint
                    + "&sni=tls.example&pbk=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA&sid=12ab";
            String exported = reality + "&host=&path=&serviceName=&headerType=none&quicSecurity=none&insecure=0&pcs=";
            assertThat(VlessProfile.parse(exported).outbound())
                    .isEqualTo(VlessProfile.parse(reality).outbound());
            assertSameSubscriptionIdentity(reality, exported);
        }
        String websocket = BASE + "?type=ws&security=tls&fp=chrome&sni=tls.example&host=cdn.example&path=%2Fsocket";
        String exported = websocket + "&serviceName=&headerType=none&quicSecurity=none&insecure=false&pcs=";
        assertThat(VlessProfile.parse(exported).outbound())
                .isEqualTo(VlessProfile.parse(websocket).outbound());
        assertSameSubscriptionIdentity(websocket, exported);
        assertThat(VlessProfile.parse(BASE + "?type=grpc&security=tls&serviceName=&path=&host=&pcs=")
                        .outbound())
                .isEqualTo(VlessProfile.parse(BASE + "?type=grpc&security=tls").outbound());
    }

    @Test
    void defaultsDoNotDisableCertificateChecksOrDiscardActiveUnsupportedOptions() {
        for (String parameters : List.of(
                "insecure=1",
                "insecure=true",
                "allowInsecure=1&insecure=0",
                "allowInsecure=0&insecure=1",
                "insecure=0&insecure=0",
                "headerType=http",
                "quicSecurity=aes-128-gcm",
                "pcs=certificate-value",
                "serviceName=active",
                "path=%2Factive",
                "host=active.example",
                "unknown=")) {
            assertThatThrownBy(() -> VlessProfile.parse(BASE + "?type=tcp&security=tls&" + parameters))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining("certificate-value")
                    .hasMessageNotContaining("11111111")
                    .hasMessageNotContaining("proxy.example");
        }
    }

    @Test
    void skippedNodesRetainNamesAndGiveSpecificSafeReasons() {
        var entries = ProxySubscriptionParser.parse(BASE + "?type=tcp&security=tls&insecure=1#证书设置\n"
                + BASE + "?type=xhttp&security=tls#传输类型\n"
                + BASE + "?type=tcp&headerType=http#请求头\n"
                + BASE + "?type=tcp&security=tls&unknown=sensitive-value#额外参数");
        assertThat(entries)
                .extracting(ProxySubscriptionParser.Entry::name)
                .containsExactly("证书设置", "传输类型", "请求头", "额外参数");
        assertThat(entries.getFirst().reason()).contains("证书验证");
        assertThat(entries.get(1).reason()).contains("传输类型");
        assertThat(entries.get(2).reason()).contains("headerType");
        assertThat(entries.get(3).reason()).contains("未支持的参数");
        for (var entry : entries) {
            assertThat(entry.reason()).doesNotContain("sensitive-value", "11111111", "proxy.example");
            assertThat(entry.proxyUri()).isNull();
        }
        var clash = ProxySubscriptionParser.parse("""
                proxies:
                  - name: Unsupported transport
                    type: vless
                    server: proxy.example
                    port: 443
                    uuid: 11111111-1111-4111-8111-111111111111
                    network: xhttp
                    tls: true
                """).getFirst();
        assertThat(clash.name()).isEqualTo("Unsupported transport");
        assertThat(clash.reason()).contains("传输类型");
    }

    private static void assertSameSubscriptionIdentity(String canonical, String exported) {
        var plain = ProxySubscriptionParser.parse(exported + "#Exported").getFirst();
        var encoded = ProxySubscriptionParser.parse(
                        Base64.getEncoder().encodeToString((exported + "#Exported").getBytes(StandardCharsets.UTF_8)))
                .getFirst();
        assertThat(plain.reason()).isNull();
        assertThat(encoded).isEqualTo(plain);
        assertThat(ProxySubscriptionParser.identity(plain))
                .isEqualTo(ProxySubscriptionParser.identity(
                        ProxySubscriptionParser.parse(canonical).getFirst()));
    }
}
