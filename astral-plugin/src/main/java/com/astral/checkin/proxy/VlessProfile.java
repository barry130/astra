package com.astral.checkin.proxy;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class VlessProfile implements ProxyProfile {
    private static final Set<String> PARAMETERS = Set.of(
            "type",
            "security",
            "encryption",
            "flow",
            "sni",
            "fp",
            "pbk",
            "sid",
            "spx",
            "ech",
            "alpn",
            "host",
            "path",
            "serviceName",
            "mode",
            "allowInsecure",
            "insecure",
            "headerType",
            "quicSecurity",
            "pcs");
    private static final Set<String> OPTIONAL = Set.of(
            "flow", "sni", "fp", "pbk", "sid", "spx", "ech", "alpn", "host", "path", "serviceName", "mode", "pcs");
    private final String host;
    private final int port;
    private final Map<String, Object> outbound;

    private VlessProfile(String host, int port, Map<String, Object> outbound) {
        this.host = host;
        this.port = port;
        this.outbound = outbound;
    }

    static VlessProfile parse(String link) {
        try {
            return parseUri(link);
        } catch (InvalidConfiguration exception) {
            throw exception;
        } catch (IllegalArgumentException exception) {
            throw new InvalidConfiguration("VLESS 链接格式或参数无效，请检查地址、端口、UUID 和参数编码");
        }
    }

    private static VlessProfile parseUri(String link) {
        require(link != null && link.length() <= 8192 && !link.chars().anyMatch(Character::isISOControl));
        URI uri = URI.create(link.strip());
        require(
                "vless".equalsIgnoreCase(uri.getScheme()) && ProxyTunnel.validHost(uri.getHost()),
                "VLESS 代理地址无效，当前支持域名和 IPv4 地址");
        require(uri.getPort() > 0 && uri.getPort() <= 65535, "VLESS 端口必须为 1–65535");
        require(uri.getRawPath() == null || uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()));
        String identity = decode(uri.getRawUserInfo());
        require(identity != null && identity.matches("[a-fA-F0-9-]{36}"), "VLESS 用户标识必须为有效 UUID");
        require(UUID.fromString(identity).toString().equalsIgnoreCase(identity), "VLESS 用户标识必须为有效 UUID");
        Map<String, String> options = new LinkedHashMap<>();
        if (uri.getRawQuery() != null) {
            for (String pair : uri.getRawQuery().split("&", -1)) {
                String[] parts = pair.split("=", 2);
                String key = decode(parts[0]);
                String value = parts.length == 2 ? decode(parts[1]) : "";
                require(PARAMETERS.contains(key), "VLESS 链接包含未支持的参数");
                require(!options.containsKey(key), "VLESS 链接包含重复参数");
                options.put(key, value);
            }
        }
        require(
                Set.of("0", "false").contains(options.getOrDefault("allowInsecure", "false"))
                        && Set.of("0", "false").contains(options.getOrDefault("insecure", "false")),
                "VLESS 节点要求关闭证书验证，请开启证书验证并使用有效证书");
        require("none".equals(options.getOrDefault("headerType", "none")), "VLESS 暂不支持此 headerType，仅支持 none");
        require("none".equals(options.getOrDefault("quicSecurity", "none")), "VLESS 暂不支持此 quicSecurity，仅接受 none 占位参数");
        options.entrySet()
                .removeIf(entry ->
                        OPTIONAL.contains(entry.getKey()) && entry.getValue().isEmpty());
        require(!options.containsKey("pcs"), "VLESS 暂不支持非空 pcs 配置");
        String network = options.getOrDefault("type", "tcp");
        if ("raw".equals(network)) network = "tcp";
        String security = options.getOrDefault("security", "none");
        require(Set.of("tcp", "ws", "grpc").contains(network), "VLESS 暂不支持此传输类型，当前支持 TCP / WebSocket / gRPC");
        require(Set.of("none", "tls", "reality").contains(security), "VLESS 安全类型无效，当前支持 none / TLS / Reality");
        require(!options.containsKey("ech") || "tls".equals(security), "VLESS ECH 需要启用 TLS，不能与 none / Reality 组合");
        require("none".equals(options.getOrDefault("encryption", "none")), "VLESS 当前仅支持 encryption=none");
        String flow = options.getOrDefault("flow", "");
        require(
                flow.isEmpty() || "xtls-rprx-vision".equals(flow) && "tcp".equals(network) && !"none".equals(security),
                "VLESS flow 配置不兼容，Vision 需要 TCP 和 TLS / Reality");
        require(!"reality".equals(security) || !"ws".equals(network), "VLESS Reality 不支持 WebSocket 传输");
        Map<String, Object> stream = new LinkedHashMap<>();
        stream.put("network", network);
        stream.put("security", security);
        if (!"none".equals(security)) {
            String serverName = options.getOrDefault("sni", uri.getHost());
            require(ProxyTunnel.validHost(serverName));
            String fingerprint = options.getOrDefault("fp", "chrome");
            require(Set.of("chrome", "firefox", "safari", "ios", "android", "edge", "random", "randomized")
                    .contains(fingerprint));
            Map<String, Object> settings = new LinkedHashMap<>();
            settings.put("serverName", serverName);
            settings.put("fingerprint", fingerprint);
            if ("reality".equals(security)) {
                String publicKey = options.getOrDefault("pbk", "");
                String shortId = options.getOrDefault("sid", "");
                require(publicKey.matches("[A-Za-z0-9_-]{43}"), "VLESS Reality 公钥 pbk 格式无效或缺失");
                require(shortId.matches("(?:[a-fA-F0-9]{2}){0,8}"), "VLESS Reality 短标识 sid 格式无效");
                settings.put("publicKey", publicKey);
                settings.put("shortId", shortId);
                if (options.containsKey("spx")) settings.put("spiderX", path(options.get("spx")));
                require(!options.containsKey("alpn"));
            } else {
                settings.put("allowInsecure", false);
                if (options.containsKey("ech")) settings.put("echConfigList", echConfig(options.get("ech")));
                require(!options.containsKey("pbk") && !options.containsKey("sid") && !options.containsKey("spx"));
                if (options.containsKey("alpn")) {
                    List<String> protocols = List.of(options.get("alpn").split(",", -1));
                    require(!protocols.isEmpty() && protocols.stream().allMatch(Set.of("h2", "http/1.1")::contains));
                    settings.put("alpn", protocols);
                }
            }
            stream.put("reality".equals(security) ? "realitySettings" : "tlsSettings", settings);
        } else {
            require(Set.of("sni", "fp", "pbk", "sid", "spx", "alpn").stream().noneMatch(options::containsKey));
        }
        if ("ws".equals(network)) {
            Map<String, Object> settings = new LinkedHashMap<>();
            settings.put("path", path(options.getOrDefault("path", "/")));
            if (options.containsKey("host")) {
                require(ProxyTunnel.validHost(options.get("host")));
                settings.put("headers", Map.of("Host", options.get("host")));
            }
            stream.put("wsSettings", settings);
            require(!options.containsKey("serviceName") && !options.containsKey("mode"));
        } else if ("grpc".equals(network)) {
            String service = options.getOrDefault("serviceName", "");
            require(service.length() <= 256 && service.matches("[A-Za-z0-9._/-]*"));
            String mode = options.getOrDefault("mode", "gun");
            require(Set.of("gun", "multi").contains(mode));
            stream.put("grpcSettings", Map.of("serviceName", service, "multiMode", "multi".equals(mode)));
            require(!options.containsKey("host") && !options.containsKey("path"));
        } else {
            require(Set.of("host", "path", "serviceName", "mode").stream().noneMatch(options::containsKey));
        }
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("id", identity);
        user.put("encryption", "none");
        if (!flow.isEmpty()) user.put("flow", flow);
        Map<String, Object> outbound = Map.of(
                "tag",
                "authorized-proxy",
                "protocol",
                "vless",
                "settings",
                Map.of(
                        "vnext",
                        List.of(Map.of("address", uri.getHost(), "port", uri.getPort(), "users", List.of(user)))),
                "streamSettings",
                stream);
        return new VlessProfile(uri.getHost().toLowerCase(java.util.Locale.ROOT), uri.getPort(), outbound);
    }

    private static String path(String value) {
        require(value.startsWith("/") && value.length() <= 2048);
        return value;
    }

    private static String echConfig(String value) {
        try {
            require(value.length() <= 4096);
            if (value.contains("://")) {
                String resolver = value;
                int separator = value.indexOf('+');
                if (separator >= 0) {
                    require(ProxyTunnel.validHost(value.substring(0, separator)));
                    resolver = value.substring(separator + 1);
                }
                require(!resolver.contains("+"));
                URI uri = URI.create(resolver);
                require("https".equals(uri.getScheme()) || "udp".equals(uri.getScheme()));
                String host = uri.getHost();
                require(ProxyTunnel.validHost(host)
                        || host != null
                                && host.startsWith("[")
                                && java.net.InetAddress.ofLiteral(host) instanceof java.net.Inet6Address);
                require(uri.getRawUserInfo() == null && uri.getRawFragment() == null);
                require(uri.getPort() == -1 || uri.getPort() > 0 && uri.getPort() <= 65535);
                require(!uri.getRawAuthority().endsWith(":"));
                if ("udp".equals(uri.getScheme())) {
                    require((uri.getRawPath() == null || uri.getRawPath().isEmpty()) && uri.getRawQuery() == null);
                }
                return value;
            }
            byte[] decoded = Base64.getDecoder().decode(value);
            ByteBuffer buffer = ByteBuffer.wrap(decoded);
            require(buffer.remaining() >= 6);
            require(Short.toUnsignedInt(buffer.getShort()) == buffer.remaining());
            boolean supported = false;
            while (buffer.hasRemaining()) {
                require(buffer.remaining() >= 4);
                int version = Short.toUnsignedInt(buffer.getShort());
                int length = Short.toUnsignedInt(buffer.getShort());
                require(length > 0 && length <= buffer.remaining());
                supported |= version == 0xfe0d;
                buffer.position(buffer.position() + length);
            }
            require(supported);
            return Base64.getEncoder().encodeToString(decoded);
        } catch (IllegalArgumentException exception) {
            throw new InvalidConfiguration("VLESS ECH 配置无效，需使用 Base64 ECHConfigList、HTTPS / UDP DNS 地址或域名+DNS 地址");
        }
    }

    private static String decode(String value) {
        if (value == null) return null;
        String decoded = URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
        require(!decoded.chars().anyMatch(Character::isISOControl));
        return decoded;
    }

    private static void require(boolean condition) {
        if (!condition) throw new IllegalArgumentException();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new InvalidConfiguration(message);
    }

    static final class InvalidConfiguration extends IllegalArgumentException {
        private InvalidConfiguration(String message) {
            super(message);
        }
    }

    public String host() {
        return host;
    }

    public int port() {
        return port;
    }

    public Map<String, Object> outbound() {
        return outbound;
    }

    @Override
    public String toString() {
        return "VlessProfile[redacted]";
    }
}
