package com.astral.checkin.proxy;

import com.astral.common.exception.BusinessException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import tools.jackson.databind.json.JsonMapper;

final class ProxySubscriptionParser {
    private static final int MAX_SIZE = 2 * 1024 * 1024;
    private static final int MAX_NODES = 500;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Set<String> COMMON = Set.of("name", "type", "server", "port", "udp");
    private static final Set<String> VLESS = Set.of(
            "uuid",
            "network",
            "tls",
            "servername",
            "server-name",
            "client-fingerprint",
            "flow",
            "alpn",
            "reality-opts",
            "ws-opts",
            "grpc-opts",
            "skip-cert-verify");
    private static final Set<String> SIMPLE = Set.of("username", "password", "tls", "skip-cert-verify");
    private static final Set<String> HYSTERIA2 = Set.of(
            "password",
            "sni",
            "obfs",
            "obfs-password",
            "skip-cert-verify",
            "fingerprint",
            "alpn",
            "up",
            "down",
            "ports",
            "hop-interval");
    private static final Set<String> SCHEMES = Set.of("HTTP", "HTTPS", "SOCKS5", "VLESS", "HYSTERIA2");

    static List<Entry> parse(String content) {
        if (content == null
                || content.length() > MAX_SIZE
                || content.getBytes(StandardCharsets.UTF_8).length > MAX_SIZE) {
            throw invalid("订阅内容不能超过 2 MiB");
        }
        String text = content.strip().replaceFirst("^\uFEFF", "").strip();
        if (text.matches("[A-Za-z0-9+/=_\\-\\s]+")) {
            try {
                byte[] decoded = Base64.getDecoder()
                        .decode(text.replaceAll("\\s", "").replace('-', '+').replace('_', '/'));
                text = StandardCharsets.UTF_8
                        .newDecoder()
                        .decode(ByteBuffer.wrap(decoded))
                        .toString()
                        .strip();
            } catch (IllegalArgumentException | CharacterCodingException exception) {
                throw invalid("Base64 订阅内容无效");
            }
        }
        if (text.isEmpty()) throw invalid("订阅内容为空");
        List<Entry> entries = new ArrayList<>();
        String firstLine = text.lines()
                .map(String::strip)
                .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                .findFirst()
                .orElse("");
        if (firstLine.matches("[A-Za-z][A-Za-z0-9+.-]*://.*")) {
            for (String line : text.split("\\R")) {
                String link = line.strip();
                if (link.isEmpty() || link.startsWith("#")) continue;
                checkCount(entries.size());
                try {
                    entries.add(link(link));
                } catch (IllegalArgumentException exception) {
                    entries.add(unsupported("节点 " + (entries.size() + 1), protocol(link), "链接参数无效或当前不支持该传输配置"));
                }
            }
        } else {
            LoaderOptions options = new LoaderOptions();
            options.setAllowDuplicateKeys(false);
            options.setMaxAliasesForCollections(0);
            options.setNestingDepthLimit(12);
            options.setCodePointLimit(MAX_SIZE);
            try {
                Object root = new Yaml(new SafeConstructor(options)).load(text);
                if (!(root instanceof Map<?, ?> document) || !(document.get("proxies") instanceof List<?> proxies)) {
                    throw invalid("未找到节点：请使用明文分享链接、Base64 或包含 proxies 的 Clash 订阅");
                }
                for (Object item : proxies) {
                    checkCount(entries.size());
                    if (!(item instanceof Map<?, ?>)) {
                        entries.add(unsupported("节点 " + (entries.size() + 1), "未知", "节点格式无效"));
                        continue;
                    }
                    Map<String, Object> values;
                    try {
                        values = mapping(item);
                    } catch (IllegalArgumentException exception) {
                        entries.add(unsupported("节点 " + (entries.size() + 1), "未知", "节点字段无效"));
                        continue;
                    }
                    String name = name(values.get("name"), entries.size() + 1);
                    String scheme =
                            String.valueOf(values.getOrDefault("type", "未知")).toUpperCase(Locale.ROOT);
                    if ("HY2".equals(scheme)) scheme = "HYSTERIA2";
                    if (!SCHEMES.contains(scheme)) {
                        entries.add(unsupported(name, safeProtocol(scheme), "暂不支持此协议"));
                        continue;
                    }
                    try {
                        entries.add(clash(values, name, scheme));
                    } catch (VlessProfile.InvalidConfiguration exception) {
                        entries.add(unsupported(name, scheme, exception.getMessage()));
                    } catch (IllegalArgumentException exception) {
                        entries.add(unsupported(name, scheme, "节点包含无效参数或暂不支持的传输 / 安全选项"));
                    }
                }
            } catch (BusinessException exception) {
                throw exception;
            } catch (RuntimeException exception) {
                throw invalid("Clash 订阅格式无效：不允许重复字段、别名引用或过深嵌套");
            }
        }
        if (entries.isEmpty()) throw invalid("订阅中没有节点");
        return List.copyOf(entries);
    }

    private static Entry link(String value) {
        require(value.length() <= 8192 && !value.chars().anyMatch(Character::isISOControl));
        int fragment = value.indexOf('#');
        if (fragment >= 0) {
            value = value.substring(0, fragment + 1) + encode(decode(value.substring(fragment + 1)));
        }
        URI uri = URI.create(value);
        String scheme = protocol(value);
        String name = name(uri.getRawFragment() == null ? null : decode(uri.getRawFragment()), 0);
        if (!SCHEMES.contains(scheme)) {
            return unsupported(name, scheme, "暂不支持此协议");
        }
        if (ProxyProfile.usesLink(scheme)) {
            try {
                ProxyProfile profile = ProxyProfile.parse(scheme, value);
                return new Entry(
                        displayName(name, profile.host()),
                        scheme,
                        profile.host(),
                        profile.port(),
                        null,
                        null,
                        value,
                        null);
            } catch (VlessProfile.InvalidConfiguration exception) {
                return unsupported(name, scheme, exception.getMessage());
            }
        }
        require(ProxyTunnel.validHost(uri.getHost()) && uri.getPort() > 0 && uri.getPort() <= 65535);
        require(uri.getRawQuery() == null && (uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath())));
        String user = null;
        String secret = null;
        if (uri.getRawUserInfo() != null) {
            String[] credentials = uri.getRawUserInfo().split(":", 2);
            require(credentials.length == 2);
            user = decode(credentials[0]);
            secret = decode(credentials[1]);
            credentials(scheme, user, secret);
        }
        return new Entry(
                displayName(name, uri.getHost()),
                scheme,
                uri.getHost().toLowerCase(Locale.ROOT),
                uri.getPort(),
                user,
                secret,
                null,
                null);
    }

    private static Entry clash(Map<String, Object> values, String name, String scheme) {
        Set<String> allowed = switch (scheme) {
            case "VLESS" -> VLESS;
            case "HYSTERIA2" -> HYSTERIA2;
            default -> SIMPLE;
        };
        for (String key : values.keySet()) require(COMMON.contains(key) || allowed.contains(key));
        if (bool(values, "skip-cert-verify", false)) {
            return unsupported(name, scheme, "节点要求跳过证书验证，请改用有效证书或证书指纹，并开启证书验证");
        }
        String host = string(values, "server", null);
        require(ProxyTunnel.validHost(host));
        int port = Integer.parseInt(String.valueOf(values.get("port")));
        require(port > 0 && port <= 65535);
        if ("HYSTERIA2".equals(scheme)) {
            Map<String, String> options = new LinkedHashMap<>();
            copy(values, options, "sni", "sni");
            copy(values, options, "obfs", "obfs");
            copy(values, options, "obfs-password", "obfs-password");
            copy(values, options, "fingerprint", "pinSHA256");
            copy(values, options, "ports", "mport");
            for (String key : List.of("up", "down", "hop-interval")) {
                if (values.containsKey(key)) {
                    Object value = values.get(key);
                    require(value instanceof Number || value instanceof String);
                    options.put("hop-interval".equals(key) ? "hopInterval" : key, String.valueOf(value));
                }
            }
            if (values.containsKey("alpn")) {
                require(values.get("alpn") instanceof List<?> alpn && alpn.equals(List.of("h3")));
                options.put("alpn", "h3");
            }
            String uri = "hysteria2://" + encode(string(values, "password", "")) + "@" + host + ":" + port;
            if (!options.isEmpty())
                uri += "?"
                        + String.join(
                                "&",
                                options.entrySet().stream()
                                        .map(pair -> pair.getKey() + "=" + encode(pair.getValue()))
                                        .toList());
            Hysteria2Profile.parse(uri);
            return new Entry(name, scheme, host.toLowerCase(Locale.ROOT), port, null, null, uri, null);
        }
        if (!"VLESS".equals(scheme)) {
            boolean tls = bool(values, "tls", "HTTPS".equals(scheme));
            require(!"SOCKS5".equals(scheme) || !tls);
            if ("HTTP".equals(scheme) && tls) scheme = "HTTPS";
            require(!"HTTPS".equals(scheme) || tls);
            String user = string(values, "username", null);
            String secret = string(values, "password", null);
            credentials(scheme, user, secret);
            return new Entry(name, scheme, host.toLowerCase(Locale.ROOT), port, user, secret, null, null);
        }
        Map<String, String> query = new LinkedHashMap<>();
        query.put("type", string(values, "network", "tcp"));
        query.put(
                "security",
                values.containsKey("reality-opts") ? "reality" : bool(values, "tls", false) ? "tls" : "none");
        if (values.containsKey("reality-opts")) {
            require(bool(values, "tls", false));
            Map<String, Object> reality = only(values.get("reality-opts"), Set.of("public-key", "short-id"));
            query.put("pbk", string(reality, "public-key", ""));
            query.put("sid", string(reality, "short-id", ""));
        }
        require(!(values.containsKey("servername") && values.containsKey("server-name")));
        copy(values, query, "servername", "sni");
        copy(values, query, "server-name", "sni");
        copy(values, query, "client-fingerprint", "fp");
        copy(values, query, "flow", "flow");
        if (values.containsKey("alpn")) {
            require(values.get("alpn") instanceof List<?>);
            var alpn = (List<?>) values.get("alpn");
            require(alpn.stream().allMatch(item -> item instanceof String));
            query.put(
                    "alpn", String.join(",", alpn.stream().map(String::valueOf).toList()));
        }
        if (values.containsKey("ws-opts")) {
            require("ws".equals(query.get("type")));
            var websocket = only(values.get("ws-opts"), Set.of("path", "headers"));
            copy(websocket, query, "path", "path");
            if (websocket.containsKey("headers")) {
                var headers = only(websocket.get("headers"), Set.of("Host"));
                copy(headers, query, "Host", "host");
            }
        }
        if (values.containsKey("grpc-opts")) {
            require("grpc".equals(query.get("type")));
            var grpc = only(values.get("grpc-opts"), Set.of("grpc-service-name"));
            copy(grpc, query, "grpc-service-name", "serviceName");
        }
        String uri = "vless://" + encode(string(values, "uuid", "")) + "@" + host + ":" + port + "?"
                + String.join(
                        "&",
                        query.entrySet().stream()
                                .map(pair -> pair.getKey() + "=" + encode(pair.getValue()))
                                .toList());
        VlessProfile.parse(uri);
        return new Entry(name, scheme, host.toLowerCase(Locale.ROOT), port, null, null, uri, null);
    }

    static String identity(Entry entry) {
        Object config = entry.proxyUri() == null
                ? ""
                : sorted(ProxyProfile.parse(entry.scheme(), entry.proxyUri()).outbound());
        return JSON.writeValueAsString(List.of(
                entry.scheme(),
                entry.host().toLowerCase(Locale.ROOT),
                entry.port(),
                entry.username() == null ? "" : entry.username(),
                entry.secret() == null ? "" : entry.secret(),
                config));
    }

    private static Object sorted(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new TreeMap<>();
            map.forEach((key, child) -> result.put(
                    String.valueOf(key),
                    Set.of("address", "id", "serverName").contains(key) && child instanceof String text
                            ? text.toLowerCase(Locale.ROOT)
                            : sorted(child)));
            return result;
        }
        if (value instanceof List<?> list)
            return list.stream().map(ProxySubscriptionParser::sorted).toList();
        return value;
    }

    private static void credentials(String scheme, String user, String secret) {
        require((user == null) == (secret == null));
        if (user != null) {
            require(!user.isBlank() && !secret.isBlank() && user.length() <= 256 && secret.length() <= 4096);
            require("SOCKS5".equals(scheme) || !user.contains(":"));
            require(!"SOCKS5".equals(scheme)
                    || user.getBytes(StandardCharsets.UTF_8).length <= 255
                            && secret.getBytes(StandardCharsets.UTF_8).length <= 255);
            require(!(user + secret).chars().anyMatch(Character::isISOControl));
        }
    }

    private static Map<String, Object> mapping(Object value) {
        require(value instanceof Map<?, ?>);
        Map<String, Object> result = new LinkedHashMap<>();
        ((Map<?, ?>) value).forEach((key, item) -> {
            require(key instanceof String);
            result.put((String) key, item);
        });
        return result;
    }

    private static Map<String, Object> only(Object value, Set<String> allowed) {
        Map<String, Object> values = mapping(value);
        require(allowed.containsAll(values.keySet()));
        return values;
    }

    private static String string(Map<String, Object> values, String key, String fallback) {
        if (!values.containsKey(key)) return fallback;
        require(values.get(key) instanceof String);
        return (String) values.get(key);
    }

    private static boolean bool(Map<String, Object> values, String key, boolean fallback) {
        if (!values.containsKey(key)) return fallback;
        require(values.get(key) instanceof Boolean);
        return (boolean) values.get(key);
    }

    private static void copy(Map<String, Object> source, Map<String, String> target, String from, String to) {
        if (source.containsKey(from)) target.put(to, string(source, from, ""));
    }

    private static String name(Object value, int index) {
        if (!(value instanceof String text) || text.isBlank()) return index == 0 ? "" : "节点 " + index;
        return text.replaceAll("\\p{Cntrl}", "")
                .substring(0, Math.min(128, text.replaceAll("\\p{Cntrl}", "").length()));
    }

    private static String displayName(String name, String host) {
        return name.isEmpty() ? host : name;
    }

    private static String protocol(String link) {
        int separator = link.indexOf("://");
        String value = safeProtocol(separator > 0 ? link.substring(0, separator).toUpperCase(Locale.ROOT) : "");
        return "HY2".equals(value) ? "HYSTERIA2" : value;
    }

    private static String safeProtocol(String value) {
        return value.matches("[A-Z0-9+-]{1,20}") ? value : "未知";
    }

    private static String decode(String value) {
        return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static Entry unsupported(String name, String scheme, String reason) {
        return new Entry(name.isBlank() ? "未支持节点" : name, scheme, null, null, null, null, null, reason);
    }

    private static void checkCount(int count) {
        if (count >= MAX_NODES) throw invalid("单次最多导入 500 个节点，请拆分订阅");
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid subscription node");
    }

    private static BusinessException invalid(String message) {
        return BusinessException.of(message);
    }

    record Entry(
            String name,
            String scheme,
            String host,
            Integer port,
            String username,
            String secret,
            String proxyUri,
            String reason) {
        @Override
        public String toString() {
            return "SubscriptionEntry[redacted]";
        }
    }
}
