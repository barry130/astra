package com.astral.checkin.proxy;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class Hysteria2Profile implements ProxyProfile {
    private static final Set<String> PARAMETERS = Set.of(
            "sni", "insecure", "obfs", "obfs-password", "pinSHA256", "alpn", "up", "down", "mport", "hopInterval");
    private final String host;
    private final int port;
    private final Map<String, Object> outbound;

    private Hysteria2Profile(String host, int port, Map<String, Object> outbound) {
        this.host = host;
        this.port = port;
        this.outbound = outbound;
    }

    static Hysteria2Profile parse(String link) {
        try {
            return parseUri(link);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException(
                    "Hysteria2 配置无效：支持 hy2 / hysteria2 链接、TLS、Salamander 和端口跳跃；请检查认证与参数，不能关闭证书验证");
        }
    }

    private static Hysteria2Profile parseUri(String link) {
        require(link != null && link.length() <= 8192 && !link.chars().anyMatch(Character::isISOControl));
        URI uri = URI.create(link.strip());
        require(uri.getScheme() != null
                && Set.of("hy2", "hysteria2").contains(uri.getScheme().toLowerCase(Locale.ROOT)));
        require(ProxyTunnel.validHost(uri.getHost()));
        require(uri.getRawPath() == null || uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()));
        int port = uri.getPort() == -1 ? 443 : uri.getPort();
        require(port > 0 && port <= 65535);
        String auth = decode(uri.getRawUserInfo());
        require(auth != null && !auth.isBlank() && auth.length() <= 4096);
        Map<String, String> options = new LinkedHashMap<>();
        if (uri.getRawQuery() != null) {
            for (String pair : uri.getRawQuery().split("&", -1)) {
                String[] parts = pair.split("=", 2);
                String key = decode(parts[0]);
                require(PARAMETERS.contains(key) && !options.containsKey(key));
                options.put(key, parts.length == 2 ? decode(parts[1]) : "");
            }
        }
        require(Set.of("0", "false").contains(options.getOrDefault("insecure", "false")));
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        String sni = options.getOrDefault("sni", host).toLowerCase(Locale.ROOT);
        require(ProxyTunnel.validHost(sni));
        require(!options.containsKey("alpn") || "h3".equals(options.get("alpn")));
        Map<String, Object> tls = new LinkedHashMap<>();
        tls.put("serverName", sni);
        tls.put("alpn", List.of("h3"));
        if (options.containsKey("pinSHA256")) {
            String pin = options.get("pinSHA256").replace(":", "").toLowerCase(Locale.ROOT);
            require(pin.matches("[a-f0-9]{64}"));
            tls.put("pinnedPeerCertSha256", pin);
        }
        Map<String, Object> finalMask = new LinkedHashMap<>();
        List<Map<String, Object>> masks = new ArrayList<>();
        if (options.containsKey("obfs")) {
            require("salamander".equals(options.get("obfs")));
            String secret = options.get("obfs-password");
            require(secret != null && !secret.isBlank() && secret.length() <= 4096);
            masks.add(Map.of("type", "salamander", "settings", Map.of("password", secret)));
        } else {
            require(!options.containsKey("obfs-password"));
        }
        if (options.containsKey("mport")) {
            String ports = options.get("mport").replace(":", "-");
            require(ports.length() <= 512);
            for (String range : ports.split(",", -1)) {
                require(range.matches("[0-9]{1,5}(?:-[0-9]{1,5})?"));
                String[] ends = range.split("-");
                int first = Integer.parseInt(ends[0]);
                int last = Integer.parseInt(ends[ends.length - 1]);
                require(first >= 1 && last <= 65535 && first <= last);
            }
            int interval = Integer.parseInt(options.getOrDefault("hopInterval", "30"));
            require(interval >= 5 && interval <= 3600);
            masks.add(Map.of(
                    "type",
                    "udphop",
                    "settings",
                    Map.of("mode", "intervalremote", "interval", interval, "remotePorts", ports)));
        } else {
            require(!options.containsKey("hopInterval"));
        }
        if (!masks.isEmpty()) finalMask.put("udp", masks);
        Map<String, Object> quic = new LinkedHashMap<>();
        quic.put("disableChromeParrot", true);
        if (options.containsKey("up") || options.containsKey("down")) {
            require(options.containsKey("up") && options.containsKey("down"));
            quic.put("congestion", "brutal");
            quic.put("brutalUp", bandwidth(options.get("up")));
            quic.put("brutalDown", bandwidth(options.get("down")));
        }
        finalMask.put("quicParams", quic);
        return new Hysteria2Profile(
                host,
                port,
                Map.of(
                        "tag",
                        "authorized-proxy",
                        "protocol",
                        "hysteria",
                        "settings",
                        Map.of("version", 2, "address", host, "port", port),
                        "streamSettings",
                        Map.of(
                                "network",
                                "hysteria",
                                "security",
                                "tls",
                                "tlsSettings",
                                tls,
                                "hysteriaSettings",
                                Map.of("version", 2, "auth", auth),
                                "finalmask",
                                finalMask)));
    }

    private static String bandwidth(String value) {
        String normalized = value.strip().toLowerCase(Locale.ROOT);
        require(normalized.matches("[1-9][0-9]{0,5}(?:\\s*mbps)?"));
        return normalized.replaceAll("\\s*mbps$", "") + " mbps";
    }

    private static String decode(String value) {
        if (value == null) return null;
        String decoded = URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
        require(!decoded.chars().anyMatch(Character::isISOControl));
        return decoded;
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException();
    }

    @Override
    public String host() {
        return host;
    }

    @Override
    public int port() {
        return port;
    }

    @Override
    public Map<String, Object> outbound() {
        return outbound;
    }

    @Override
    public String toString() {
        return "Hysteria2Profile[redacted]";
    }
}
