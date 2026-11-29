package com.astral.checkin.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.astral.common.exception.BusinessException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;

class ProxySubscriptionParserTest {
    private static final String VLESS =
            "vless://11111111-1111-4111-8111-111111111111@proxy.example:443?security=tls&type=ws&path=%2Fproxy#Tokyo";

    @Test
    void hysteria2LinksAliasesBase64AndClashPreserveTheSameConnection() {
        String link =
                "hysteria2://fixture%2Bsecret@proxy.example:443?sni=tls.example&obfs=salamander&obfs-password=mask#Hy2";
        var plain = ProxySubscriptionParser.parse(link).getFirst();
        var alias = ProxySubscriptionParser.parse(link.replace("hysteria2://", "hy2://"))
                .getFirst();
        var encoded = ProxySubscriptionParser.parse(
                        Base64.getEncoder().encodeToString(link.getBytes(StandardCharsets.UTF_8)))
                .getFirst();
        var clash = ProxySubscriptionParser.parse("""
                proxies:
                  - name: Hy2
                    type: hysteria2
                    server: proxy.example
                    port: 443
                    password: fixture+secret
                    sni: tls.example
                    obfs: salamander
                    obfs-password: mask
                    udp: true
                """).getFirst();
        assertThat(plain.reason()).isNull();
        assertThat(plain.scheme()).isEqualTo("HYSTERIA2");
        assertThat(alias.reason()).isNull();
        assertThat(clash.reason()).isNull();
        assertThat(encoded).isEqualTo(plain);
        assertThat(ProxySubscriptionParser.identity(alias)).isEqualTo(ProxySubscriptionParser.identity(plain));
        assertThat(ProxySubscriptionParser.identity(clash)).isEqualTo(ProxySubscriptionParser.identity(plain));
        assertThat(plain.toString()).doesNotContain("fixture+secret", "mask");
    }

    @Test
    void rawUnicodeNamesWithSpacesRemainUsableWithoutChangingTheConnection() {
        var nodes = ProxySubscriptionParser.parse(
                "socks5://proxy.example:1080#本地测试 SOCKS5\n" + VLESS.replace("#Tokyo", "#香港 测试 + 01"));
        assertThat(nodes).allMatch(entry -> entry.reason() == null);
        assertThat(nodes.getFirst().name()).isEqualTo("本地测试 SOCKS5");
        assertThat(nodes.get(1).name()).isEqualTo("香港 测试 + 01");
        assertThat(ProxySubscriptionParser.identity(nodes.get(1)))
                .isEqualTo(ProxySubscriptionParser.identity(
                        ProxySubscriptionParser.parse(VLESS).getFirst()));
    }

    @Test
    void commentsInvalidClashEntriesAndCredentialLimitsPreserveUsableNeighbors() {
        assertThat(ProxySubscriptionParser.parse("# subscription\n# refreshed\n\nhttp://proxy.example:80"))
                .hasSize(1);
        var clash = ProxySubscriptionParser.parse(
                "proxies:\n - invalid\n - {type: http, server: proxy.example, port: 80}\n");
        assertThat(clash.getFirst().reason()).isNotNull();
        assertThat(clash.get(1).reason()).isNull();
        String longSecret = "a".repeat(300);
        assertThat(ProxySubscriptionParser.parse("http://alice:" + longSecret + "@proxy.example:80")
                        .getFirst()
                        .reason())
                .isNull();
        assertThat(ProxySubscriptionParser.parse("socks5://alice:" + longSecret + "@proxy.example:80")
                        .getFirst()
                        .reason())
                .isNotNull();
        assertThat(ProxySubscriptionParser.parse("socks5://%20:%20@proxy.example:80")
                        .getFirst()
                        .reason())
                .isNotNull();
        assertThat(ProxySubscriptionParser.identity(
                        ProxySubscriptionParser.parse(VLESS).getFirst()))
                .isEqualTo(ProxySubscriptionParser.identity(
                        ProxySubscriptionParser.parse(VLESS.replace("proxy.example", "PROXY.example"))
                                .getFirst()));
    }

    @Test
    void parsesPlainAndBase64AndKeepsNamesWithoutExposingCredentials() {
        String text = "socks5://alice:secret@proxy.example:1080#Primary\n" + VLESS
                + "\ntrojan://secret@proxy.example:443#Unsupported";
        var plain = ProxySubscriptionParser.parse(text);
        var encoded = ProxySubscriptionParser.parse(
                Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8)));
        assertThat(encoded).isEqualTo(plain);
        assertThat(plain).hasSize(3);
        assertThat(plain.getFirst().name()).isEqualTo("Primary");
        assertThat(plain.getFirst().username()).isEqualTo("alice");
        assertThat(plain.getFirst().secret()).isEqualTo("secret");
        assertThat(plain.get(1).scheme()).isEqualTo("VLESS");
        assertThat(plain.get(2).reason()).isEqualTo("暂不支持此协议");
        assertThat(plain.toString()).doesNotContain("secret", "11111111");
    }

    @Test
    void clashAndLinksHaveTheSameIdentityAndUnknownOptionsAreVisible() {
        var entries = ProxySubscriptionParser.parse("""
                proxies:
                  - name: Tokyo
                    type: vless
                    server: proxy.example
                    port: 443
                    uuid: 11111111-1111-4111-8111-111111111111
                    network: ws
                    tls: true
                    ws-opts:
                      path: /proxy
                  - {name: Local, type: socks5, server: proxy.example, port: 1080, username: alice, password: secret}
                  - {name: Unsupported, type: vmess, server: proxy.example, port: 443}
                  - {name: Unsafe, type: http, server: proxy.example, port: 443, tls: true, skip-cert-verify: true}
                  - {name: Chained, type: http, server: proxy.example, port: 8080, dialer-proxy: Other}
                """);
        assertThat(ProxySubscriptionParser.identity(entries.getFirst()))
                .isEqualTo(ProxySubscriptionParser.identity(
                        ProxySubscriptionParser.parse(VLESS).getFirst()));
        assertThat(entries.get(1).reason()).isNull();
        assertThat(entries.subList(2, 5)).allMatch(entry -> entry.reason() != null);
    }

    @Test
    void decodesCredentialsAndDoesNotDeduplicateDifferentSecrets() {
        var nodes = ProxySubscriptionParser.parse(
                "https://alice:p%2B%3Ass@proxy.example:443#A\nhttps://alice:different@proxy.example:443#B");
        assertThat(nodes.getFirst().secret()).isEqualTo("p+:ss");
        assertThat(ProxySubscriptionParser.identity(nodes.getFirst()))
                .isNotEqualTo(ProxySubscriptionParser.identity(nodes.get(1)));
    }

    @Test
    void rejectsUnsafeYamlDuplicateKeysAndOversizedSubscriptions() {
        for (String value : new String[] {
            "proxies: !!java.net.URL [https://bad.example]",
            "proxies: []\nproxies: []",
            "proxies: [&node {type: http, server: proxy.example, port: 80}, *node]",
            " ".repeat(2 * 1024 * 1024 + 1),
            "http://proxy.example:80\n".repeat(501)
        }) {
            assertThatThrownBy(() -> ProxySubscriptionParser.parse(value)).isInstanceOf(BusinessException.class);
        }
    }

    @Test
    void malformedNodesNeverReturnTheirRawLinksAndValidNeighborsSurvive() {
        var entries =
                ProxySubscriptionParser.parse("socks5://user:token@proxy.example:99999#bad\nhttp://proxy.example:8080");
        assertThat(entries.getFirst().reason()).isNotNull();
        assertThat(entries.getFirst().name()).doesNotContain("token");
        assertThat(entries.get(1).reason()).isNull();
        assertThat(ProxySubscriptionParser.parse("vless://secret@proxy.example:443")
                        .getFirst()
                        .reason())
                .isNotNull();
    }

    @Test
    void supportsClashRealityAndGrpcWithoutLosingTransportSettings() {
        var entries = ProxySubscriptionParser.parse("""
                proxies:
                  - name: Reality
                    type: vless
                    server: proxy.example
                    port: 443
                    uuid: 11111111-1111-4111-8111-111111111111
                    tls: true
                    flow: xtls-rprx-vision
                    reality-opts:
                      public-key: AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA
                      short-id: abcd
                  - name: Grpc
                    type: vless
                    server: proxy.example
                    port: 443
                    uuid: 11111111-1111-4111-8111-111111111111
                    network: grpc
                    tls: true
                    grpc-opts:
                      grpc-service-name: tunnel
                """);
        assertThat(entries).allMatch(entry -> entry.reason() == null);
        assertThat(ProxySubscriptionParser.identity(entries.getFirst())).contains("reality", "xtls-rprx-vision");
        assertThat(ProxySubscriptionParser.identity(entries.get(1))).contains("grpc", "tunnel");
    }
}
