package com.astral.checkin.proxy;

import java.util.Map;

interface ProxyProfile {
    String host();

    int port();

    Map<String, Object> outbound();

    static boolean usesLink(String scheme) {
        return "VLESS".equals(scheme) || "HYSTERIA2".equals(scheme);
    }

    static ProxyProfile parse(String scheme, String link) {
        return switch (scheme) {
            case "VLESS" -> VlessProfile.parse(link);
            case "HYSTERIA2" -> Hysteria2Profile.parse(link);
            default -> throw new IllegalArgumentException("此协议不使用分享链接");
        };
    }
}
