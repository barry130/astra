package com.astral.checkin;

import com.astral.checkin.CheckinDtos.CookieEntry;
import com.astral.checkin.CheckinDtos.CookieImport;
import com.astral.checkin.CheckinDtos.DeviceFlowAvailability;
import com.astral.checkin.CheckinDtos.SameSite;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.apache.hc.client5.http.psl.PublicSuffixMatcherLoader;

/** Bounded input validation only. A network adapter must enforce the outbox-free read-only egress contract. */
final class CheckinAuthPolicy {

    private static final int MAX_COOKIES = 100;
    private static final int MAX_JAR_CHARS = 65_536;
    private static final Pattern COOKIE_NAME = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]{1,256}");
    private static final Pattern COOKIE_VALUE =
            Pattern.compile("[\\x21\\x23-\\x2B\\x2D-\\x3A\\x3C-\\x5B\\x5D-\\x7E]{0,4096}");
    private static final Pattern COOKIE_PATH = Pattern.compile("/[\\x20-\\x3A\\x3C-\\x7E]{0,1023}");
    private static final Pattern HOST = Pattern.compile(
            "(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?");

    private CheckinAuthPolicy() {}

    static String origin(String raw) {
        URI uri = httpsUri(raw);
        if (uri.getRawQuery() != null || !(uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()))) {
            throw invalidOrigin();
        }
        return originOf(uri);
    }

    static String originOf(URI uri) {
        return "https://" + uri.getHost().toLowerCase(Locale.ROOT)
                + (uri.getPort() == -1 || uri.getPort() == 443 ? "" : ":" + uri.getPort());
    }

    static URI httpsUri(String raw) {
        if (raw == null || raw.length() > 2048) {
            throw invalidOrigin();
        }
        URI uri;
        try {
            uri = URI.create(raw);
        } catch (IllegalArgumentException ex) {
            throw invalidOrigin();
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())
                || uri.getHost() == null
                || uri.getRawUserInfo() != null
                || uri.getRawFragment() != null
                || uri.getPort() == 0
                || uri.getPort() > 65535
                || !HOST.matcher(uri.getHost().toLowerCase(Locale.ROOT)).matches()) {
            throw invalidOrigin();
        }
        return uri;
    }

    static CookieCandidate candidate(CookieImport input, Set<String> allowedOrigins, Instant now) {
        if (input == null || (input.header() == null) == (input.cookies() == null)) {
            throw badCookie();
        }
        String targetOrigin = origin(input.targetOrigin());
        if (!allowedOrigins.contains(targetOrigin)) {
            throw invalidOrigin();
        }
        String host = URI.create(targetOrigin).getHost();
        List<CookieEntry> entries = input.header() == null ? input.cookies() : headerCookies(input.header(), host);
        if (entries.isEmpty() || entries.size() > MAX_COOKIES) {
            throw badCookie();
        }
        Set<String> allowedHosts = new HashSet<>();
        for (String allowed : allowedOrigins) {
            allowedHosts.add(URI.create(allowed).getHost());
        }
        Set<CookieKey> keys = new HashSet<>();
        List<CookieEntry> jar = new ArrayList<>();
        int size = 0;
        for (CookieEntry cookie : entries) {
            CookieEntry scoped = normalize(cookie, host, allowedHosts);
            if (!keys.add(new CookieKey(scoped.name(), scoped.domain(), scoped.path()))) {
                throw badCookie();
            }
            size += scoped.name().length()
                    + scoped.value().length()
                    + scoped.domain().length()
                    + scoped.path().length();
            if (size > MAX_JAR_CHARS) {
                throw badCookie();
            }
            if (scoped.expiresAt() == null || scoped.expiresAt().isAfter(now)) {
                jar.add(scoped);
            }
        }
        if (jar.isEmpty()) {
            throw badCookie();
        }
        return new CookieCandidate(targetOrigin, List.copyOf(jar));
    }

    private static List<CookieEntry> headerCookies(String header, String host) {
        if (header.length() > MAX_JAR_CHARS || header.chars().anyMatch(ch -> ch < 0x20 || ch == 0x7f)) {
            throw badCookie();
        }
        String[] pairs = header.split(";", MAX_COOKIES + 1);
        if (pairs.length > MAX_COOKIES) {
            throw badCookie();
        }
        List<CookieEntry> entries = new ArrayList<>();
        for (String pair : pairs) {
            String member = pair.strip();
            int delimiter = member.indexOf('=');
            if (delimiter <= 0) {
                throw badCookie();
            }
            entries.add(new CookieEntry(
                    member.substring(0, delimiter),
                    member.substring(delimiter + 1),
                    host,
                    "/",
                    true,
                    true,
                    false,
                    null,
                    null));
        }
        return entries;
    }

    static CookieEntry normalize(CookieEntry cookie, String host, Set<String> allowedHosts) {
        if (cookie == null
                || cookie.name() == null
                || !COOKIE_NAME.matcher(cookie.name()).matches()
                || cookie.value() == null
                || !COOKIE_VALUE.matcher(cookie.value()).matches()
                || cookie.path() == null
                || !COOKIE_PATH.matcher(cookie.path()).matches()
                || cookie.domain() == null
                || cookie.hostOnly() == null
                || cookie.secure() == null
                || cookie.httpOnly() == null) {
            throw badCookie();
        }
        String domain = cookie.domain().toLowerCase(Locale.ROOT);
        if (!cookie.hostOnly() && domain.startsWith(".")) {
            domain = domain.substring(1);
        }
        if (!HOST.matcher(domain).matches()
                || !allowedHosts.contains(domain)
                || (cookie.hostOnly() && !host.equals(domain))
                || (!cookie.hostOnly() && (!host.equals(domain) && !host.endsWith("." + domain)))
                || (!cookie.hostOnly() && PublicSuffixMatcherLoader.getDefault().matches(domain))) {
            throw badCookie();
        }
        if ((cookie.sameSite() == SameSite.NONE
                                || cookie.name().startsWith("__Secure-")
                                || cookie.name().startsWith("__Host-"))
                        && !cookie.secure()
                || cookie.name().startsWith("__Host-") && (!cookie.hostOnly() || !"/".equals(cookie.path()))) {
            throw badCookie();
        }
        return new CookieEntry(
                cookie.name(),
                cookie.value(),
                domain,
                cookie.path(),
                cookie.hostOnly(),
                cookie.secure(),
                cookie.httpOnly(),
                cookie.sameSite(),
                cookie.expiresAt());
    }

    static DeviceFlowAvailability deviceFlow(
            boolean configured,
            boolean enabled,
            boolean registeredProvider,
            boolean declaredDeviceFlow,
            boolean directTargetApi,
            boolean sessionExchange,
            boolean usesProxy,
            boolean transportRegistered) {
        if (!configured) {
            return DeviceFlowAvailability.NOT_CONFIGURED;
        }
        if (!enabled) {
            return DeviceFlowAvailability.DISABLED;
        }
        if (!registeredProvider || !declaredDeviceFlow) {
            return DeviceFlowAvailability.MISSING_PROVIDER_CAPABILITY;
        }
        if (!directTargetApi && !sessionExchange) {
            return DeviceFlowAvailability.MISSING_TARGET_BRIDGE;
        }
        if (usesProxy) {
            return DeviceFlowAvailability.ROUTING_UNAVAILABLE;
        }
        return transportRegistered ? DeviceFlowAvailability.AVAILABLE : DeviceFlowAvailability.TRANSPORT_UNAVAILABLE;
    }

    static URI verificationUri(String responseUri, Set<String> registeredOrigins) {
        URI uri = httpsUri(responseUri);
        if (!registeredOrigins.contains(originOf(uri))) {
            throw invalidOrigin();
        }
        return uri;
    }

    private static IllegalArgumentException invalidOrigin() {
        return new IllegalArgumentException("Invalid or disallowed HTTPS origin");
    }

    private static IllegalArgumentException badCookie() {
        return new IllegalArgumentException("Invalid or disallowed Cookie candidate");
    }

    record CookieCandidate(String origin, List<CookieEntry> entries) {
        @Override
        public String toString() {
            return "CookieCandidate[redacted]";
        }
    }

    private record CookieKey(String name, String domain, String path) {}
}
