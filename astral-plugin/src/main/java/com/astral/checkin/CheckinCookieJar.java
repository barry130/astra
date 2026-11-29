package com.astral.checkin;

import com.astral.checkin.CheckinDtos.CookieEntry;
import com.astral.checkin.CheckinDtos.SameSite;
import java.net.URI;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** An execution or candidate keeps its own in-memory, origin-scoped session. */
final class CheckinCookieJar {
    private static final int MAX_COUNT = 100;
    private static final int MAX_CHARS = 65_536;
    private final Set<String> origins;
    private final Map<Key, CookieEntry> entries = new LinkedHashMap<>();

    CheckinCookieJar(Set<String> origins, List<CookieEntry> initial) {
        this.origins = Set.copyOf(origins);
        for (CookieEntry cookie : initial) {
            entries.put(new Key(cookie), cookie);
        }
    }

    String header(URI uri, Instant now, boolean crossOrigin) {
        if (!origins.contains(CheckinAuthPolicy.originOf(uri))) {
            return "";
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        String path = uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        return entries.values().stream()
                .filter(c -> c.expiresAt() == null || c.expiresAt().isAfter(now))
                .filter(c -> host.equals(c.domain()) || !c.hostOnly() && host.endsWith("." + c.domain()))
                .filter(c ->
                        path.equals(c.path()) || path.startsWith(c.path().endsWith("/") ? c.path() : c.path() + "/"))
                .filter(c -> !crossOrigin || c.sameSite() == SameSite.NONE)
                .sorted(Comparator.comparingInt((CookieEntry c) -> c.path().length())
                        .reversed())
                .map(c -> c.name() + "=" + c.value())
                .collect(Collectors.joining("; "));
    }

    void accept(URI uri, List<String> headers, Instant now) {
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        Set<String> hosts =
                origins.stream().map(origin -> URI.create(origin).getHost()).collect(Collectors.toUnmodifiableSet());
        for (String header : headers) {
            if (header.length() > 8192) {
                continue;
            }
            try {
                CookieEntry cookie = CheckinAuthPolicy.normalize(parse(uri, header, now), host, hosts);
                Key key = new Key(cookie);
                if (cookie.expiresAt() != null && !cookie.expiresAt().isAfter(now)) {
                    entries.remove(key);
                } else if ((entries.size() < MAX_COUNT || entries.containsKey(key)) && bounded(key, cookie)) {
                    entries.put(key, cookie);
                }
            } catch (IllegalArgumentException ex) {
                // Ignore an individual malformed Set-Cookie, like a browser; never include its value in logs.
            }
        }
    }

    void clearOrigin(URI uri) {
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        entries.values().removeIf(c -> host.equals(c.domain()) || !c.hostOnly() && host.endsWith("." + c.domain()));
    }

    List<CookieEntry> snapshot() {
        return List.copyOf(new ArrayList<>(entries.values()));
    }

    private boolean bounded(Key key, CookieEntry replacement) {
        return size(replacement)
                        + entries.entrySet().stream()
                                .filter(entry -> !entry.getKey().equals(key))
                                .mapToInt(entry -> size(entry.getValue()))
                                .sum()
                <= MAX_CHARS;
    }

    private static int size(CookieEntry cookie) {
        return cookie.name().length()
                + cookie.value().length()
                + cookie.path().length()
                + cookie.domain().length();
    }

    private static CookieEntry parse(URI uri, String header, Instant now) {
        String[] parts = header.split(";", -1);
        int delimiter = parts[0].indexOf('=');
        if (delimiter < 1) {
            throw new IllegalArgumentException("Invalid response cookie");
        }
        String name = parts[0].substring(0, delimiter).strip();
        String value = parts[0].substring(delimiter + 1).strip();
        String domain = uri.getHost();
        String path = uri.getRawPath();
        int slash = path.lastIndexOf('/');
        path = slash <= 0 ? "/" : path.substring(0, slash);
        boolean hostOnly = true;
        boolean secure = false;
        boolean httpOnly = false;
        Instant expires = null;
        Long maxAge = null;
        SameSite sameSite = null;
        for (int i = 1; i < parts.length; i++) {
            String[] attribute = parts[i].strip().split("=", 2);
            String attrValue = attribute.length == 2 ? attribute[1].strip() : "";
            switch (attribute[0].strip().toLowerCase(Locale.ROOT)) {
                case "domain" -> {
                    if (!attrValue.isEmpty()) {
                        domain = attrValue;
                        hostOnly = false;
                    }
                }
                case "path" -> {
                    if (attrValue.startsWith("/")) {
                        path = attrValue;
                    }
                }
                case "secure" -> secure = true;
                case "httponly" -> httpOnly = true;
                case "samesite" -> {
                    String policy = attrValue.toUpperCase(Locale.ROOT);
                    if (Set.of("STRICT", "LAX", "NONE").contains(policy)) {
                        sameSite = SameSite.valueOf(policy);
                    }
                }
                case "expires" -> {
                    try {
                        expires = ZonedDateTime.parse(attrValue, DateTimeFormatter.RFC_1123_DATE_TIME)
                                .toInstant();
                    } catch (DateTimeParseException ex) {
                        // Invalid expiry is ignored; it is not proof of an active session.
                    }
                }
                case "max-age" -> {
                    try {
                        maxAge = Long.parseLong(attrValue);
                    } catch (NumberFormatException ex) {
                        // Unrecognized Max-Age falls back to Expires.
                    }
                }
                default -> {}
            }
        }
        if (maxAge != null) {
            expires = maxAge <= 0 ? Instant.EPOCH : now.plusSeconds(Math.min(maxAge, 34_560_000));
        }
        return new CookieEntry(name, value, domain, path, hostOnly, secure, httpOnly, sameSite, expires);
    }

    private record Key(String name, String domain, String path) {
        Key(CookieEntry cookie) {
            this(cookie.name(), cookie.domain(), cookie.path());
        }
    }
}
