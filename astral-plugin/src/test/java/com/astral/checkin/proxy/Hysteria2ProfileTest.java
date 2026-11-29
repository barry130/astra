package com.astral.checkin.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class Hysteria2ProfileTest {
    @Test
    void normalizesAliasesDefaultPortAuthenticationAndObfuscationWithoutLeaking() {
        var profile = Hysteria2Profile.parse(
                "hy2://user%3Ap+ss@PROXY.example?sni=tls.example&obfs=salamander&obfs-password=" + "mask");
        assertThat(profile.host()).isEqualTo("proxy.example");
        assertThat(profile.port()).isEqualTo(443);
        String outbound = JsonMapper.builder().build().writeValueAsString(profile.outbound());
        assertThat(outbound).contains("user:p+ss", "mask", "hysteria", "tls.example", "\"version\":2");
        assertThat(outbound).doesNotContain("\"allowInsecure\":true");
        assertThat(profile.toString()).doesNotContain("user", "mask");
    }

    @Test
    void invalidSecurityUnknownParametersAndMalformedLinksAreRejected() {
        String base = "hysteria2://fixture@proxy.example";
        for (String link : List.of(
                "",
                "wrong",
                "hysteria2://proxy.example",
                "vless://fixture@proxy.example",
                base + "?insecure=1",
                base + "?insecure=true",
                base + "?sni=first&sni=other",
                base + "?obfs=unknown",
                base + "?obfs=salamander",
                base + "?obfs-password={{SECRET_qdlugw0g}}",
                base + "?pinSHA256=invalid",
                base + "?alpn=h2",
                base + "?unknown=fixture",
                base + ":0",
                base + ":65536",
                base + "?mport=0-20",
                base + "?mport=8-4",
                base + "?mport=443,444&hopInterval=1",
                base + "?up=10",
                base + "?up=-1&down=1",
                "hy2://secret%0A@proxy.example")) {
            assertThatThrownBy(() -> Hysteria2Profile.parse(link))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Hysteria2 配置无效")
                    .hasMessageNotContaining("secret");
        }
    }

    @Test
    void clashPortHoppingBandwidthAndCertificatePinsSurviveImportAndIdentity() {
        String pin = "ab".repeat(32);
        var entries = ProxySubscriptionParser.parse("""
                proxies:
                  - name: Hy2
                    type: hysteria2
                    server: proxy.example
                    port: 443
                    password: fixture
                    sni: tls.example
                    ports: 443,8443-8450
                    hop-interval: 30
                    up: 20
                    down: 100 Mbps
                    alpn: [h3]
                    fingerprint: %s
                  - {type: hysteria2, server: proxy.example, port: 443, password: fixture, skip-cert-verify: true}
                  - {type: hysteria2, server: proxy.example, port: 443, password: fixture, unknown: true}
                  - {type: socks5, server: proxy.example, port: 1080}
                """.formatted(pin));
        assertThat(entries.getFirst().reason()).isNull();
        assertThat(entries.get(1).reason()).isNotNull();
        assertThat(entries.get(2).reason()).isNotNull();
        assertThat(entries.get(3).reason()).isNull();
        var link = ProxySubscriptionParser.parse(
                        "hy2://fixture@proxy.example:443?sni=tls.example&mport=443,8443-8450&hopInterval=30&up=20&down=100&pinSHA256="
                                + pin)
                .getFirst();
        assertThat(ProxySubscriptionParser.identity(entries.getFirst()))
                .isEqualTo(ProxySubscriptionParser.identity(link))
                .contains("udphop", "brutal", pin);
    }
}
