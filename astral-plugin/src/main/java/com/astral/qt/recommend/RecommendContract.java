package com.astral.qt.recommend;

import com.astral.common.exception.BusinessException;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Frozen v2 wire contract; unknown fields are never persisted. */
public final class RecommendContract {
    public static final String PLATFORM_DICTIONARY = "qt_rec_platform";
    public static final Set<String> LABELS = Set.of(
            "pop",
            "ballad",
            "rock",
            "metal",
            "punk",
            "indie",
            "electronic",
            "dance",
            "lofi",
            "ambient",
            "hiphop",
            "rnb",
            "soul",
            "funk",
            "folk",
            "country",
            "guofeng",
            "acg",
            "jazz",
            "blues",
            "reggae",
            "latin",
            "classical",
            "soundtrack",
            "instrumental",
            "brass-military",
            "children",
            "folk-world-country",
            "funk-soul",
            "hip-hop",
            "non-music",
            "stage-screen");
    public static final JsonMapper JSON = JsonMapper.builder().build();

    private RecommendContract() {}

    public record Batch(
            Integer schemaVersion,
            String batchId,
            String installationId,
            String sentAt,
            String timeZone,
            List<JsonNode> plays,
            List<JsonNode> tracks,
            List<JsonNode> featureReports) {}

    public record Track(
            String platform,
            String trackId,
            String title,
            List<String> artists,
            String album,
            String picUrl,
            Long durationMs,
            String recordingVersion,
            String isrc) {}

    public record Play(
            String eventId,
            String platform,
            String trackId,
            String startedAt,
            String endedAt,
            Long listenedMs,
            Long trackDurationMs,
            String endReason,
            String playSource,
            String recommendationId) {}

    public record Candidate(String value, Double score) {}

    public record Style(String source, List<Candidate> candidates) {}

    public record Signal<T>(T value, String source, Double score) {}

    public record Sample(Integer offsetMs, Integer durationMs, Integer sampleRateHz) {}

    public record Bands(Double subBass, Double bass, Double lowMid, Double midVocal, Double highPresence, Double air) {}

    public record Acoustic(
            Double rms,
            Double centroidHz,
            Double beatStrength,
            Double crestFactor,
            Double flatness,
            Double onsetRate,
            Bands bands) {}

    public record RawTag(String id, String value, Double score) {}

    public record Feature(
            String reportId,
            String platform,
            String trackId,
            String picUrl,
            String analyzedAt,
            String featureVersion,
            String source,
            String modelId,
            String modelVersion,
            Sample sample,
            Style style,
            Signal<Double> bpm,
            Signal<String> vocal,
            Signal<String> language,
            Acoustic acoustic,
            List<RawTag> rawTags) {}

    public record Ack(int index, String id, String status, String code, String message) {}

    public record BatchAck(String batchId, List<Ack> plays, List<Ack> featureReports, List<Ack> tracks) {}

    public record FeatureRef(String platform, String trackId, String reportId) {}

    public record FeatureStatusRequest(List<FeatureRef> items) {}

    public record FeatureStatus(
            String platform, String trackId, String reportId, boolean qualified, boolean received) {}

    public record Selection(
            String requestId, List<String> platforms, Integer limit, List<Long> excludeSongIds, String taste) {
        public Selection(String requestId, List<String> platforms, Integer limit, List<Long> excludeSongIds) {
            this(requestId, platforms, limit, excludeSongIds, null);
        }
    }

    public record Preference(String platform, String trackId, String value) {}

    public record CatalogEdit(
            String title,
            List<String> artists,
            String album,
            String picUrl,
            Long durationMs,
            String recordingVersion,
            String isrc) {}

    public record HistoryEdit(Long playCount, Long listenedMs, Long completedCount) {}

    public record Rules(
            double calmMax,
            double energeticMin,
            double bpmConfidence,
            double centroidFloor,
            double centroidSpan,
            double onsetScale,
            double halfLifeDays) {
        public static Rules defaults() {
            return new Rules(.35, .65, .3, 800, 2700, 6, 45);
        }
    }

    public record RuleState(int version, Rules rules) {}

    public static <T> T decode(JsonNode node, Class<T> type) {
        require(node != null && node.isObject(), "item must be an object");
        try {
            return JSON.treeToValue(node, type);
        } catch (RuntimeException ex) {
            throw invalid("invalid item structure");
        }
    }

    public static String json(Object object) {
        return JSON.writeValueAsString(object);
    }

    public static String hash(Object object) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256")
                            .digest(json(object).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    public static void require(boolean ok, String message) {
        if (!ok) throw invalid(message);
    }

    public static BusinessException invalid(String message) {
        return BusinessException.of(320, message);
    }

    public static void text(String value, int max, boolean required, String name) {
        require(
                value != null ? (!value.isBlank() && value.length() <= max && value.indexOf('\0') < 0) : !required,
                "invalid " + name);
    }

    public static void key(String platform, String trackId, Set<String> platforms) {
        text(platform, 16, true, "platform");
        require(platforms.contains(platform), "unsupported or disabled platform");
        text(trackId, 256, true, "trackId");
    }

    public static long time(String value) {
        try {
            long ms = OffsetDateTime.parse(value).toInstant().toEpochMilli();
            require(ms >= 946684800000L && ms <= Instant.now().toEpochMilli() + 300000, "timestamp out of range");
            return ms;
        } catch (RuntimeException ex) {
            throw invalid("invalid timestamp (ISO-8601 with offset required)");
        }
    }

    public static void validate(Batch b) {
        require(b != null && Integer.valueOf(2).equals(b.schemaVersion()), "schemaVersion must be 2");
        text(b.batchId(), 64, true, "batchId");
        text(b.installationId(), 64, true, "installationId");
        time(b.sentAt());
        try {
            ZoneId.of(b.timeZone());
        } catch (RuntimeException ex) {
            throw invalid("invalid timeZone");
        }
        require(
                size(b.plays()) <= 200 && size(b.featureReports()) <= 100 && size(b.tracks()) <= 200,
                "batch limit: 200 plays / 100 reports / 200 tracks");
        require(size(b.plays()) + size(b.featureReports()) > 0, "empty batch");
        require(json(b).length() <= 524288, "batch exceeds 512 KiB");
    }

    public static int size(List<?> values) {
        return values == null ? 0 : values.size();
    }

    public static <T> List<T> list(List<T> values) {
        return values == null ? List.of() : values;
    }

    public static void validate(Track t, Set<String> platforms) {
        key(t.platform(), t.trackId(), platforms);
        text(t.title(), 512, false, "title");
        text(t.album(), 512, false, "album");
        imageUrl(t.picUrl());
        text(t.recordingVersion(), 128, false, "recordingVersion");
        text(t.isrc(), 32, false, "isrc");
        require(size(t.artists()) <= 20, "too many artists");
        list(t.artists()).forEach(a -> text(a, 256, true, "artist"));
        duration(t.durationMs());
    }

    public static void validate(CatalogEdit input) {
        require(input != null, "catalog edit required");
        text(input.title(), 512, false, "title");
        text(input.album(), 512, false, "album");
        imageUrl(input.picUrl());
        text(input.recordingVersion(), 128, false, "recordingVersion");
        text(input.isrc(), 32, false, "isrc");
        require(size(input.artists()) <= 20, "too many artists");
        list(input.artists()).forEach(artist -> text(artist, 256, true, "artist"));
        duration(input.durationMs());
    }

    public static void validate(HistoryEdit input) {
        require(input != null, "history edit required");
        require(
                input.playCount() != null && input.playCount() >= 1 && input.playCount() <= 1_000_000_000L,
                "invalid playCount");
        require(
                input.listenedMs() != null && input.listenedMs() >= 0 && input.listenedMs() <= 1_000_000_000_000L,
                "invalid listenedMs");
        require(
                input.completedCount() != null
                        && input.completedCount() >= 0
                        && input.completedCount() <= input.playCount(),
                "invalid completedCount");
    }

    private static void imageUrl(String value) {
        text(value, 2048, false, "picUrl");
        if (value == null) return;
        for (int index = 0; index < value.length(); index++) {
            char ch = value.charAt(index);
            require(ch > 0x20 && ch != 0x7f, "invalid picUrl");
        }
        try {
            URI uri = URI.create(value);
            require(
                    ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                            && uri.getRawUserInfo() == null
                            && uri.getHost() != null
                            && isPublicImageHost(uri.getHost()),
                    "invalid picUrl");
        } catch (IllegalArgumentException ex) {
            throw invalid("invalid picUrl");
        }
    }

    private static boolean isPublicImageHost(String rawHost) {
        String host = rawHost.toLowerCase(Locale.ROOT);
        if (host.startsWith("[") && host.endsWith("]") && host.length() > 2) {
            host = host.substring(1, host.length() - 1);
        }
        while (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        if (host.isEmpty()) return false;
        if ("localhost".equals(host)
                || host.endsWith(".localhost")
                || host.endsWith(".local")
                || host.endsWith(".internal")
                || host.endsWith(".lan")
                || host.endsWith(".home.arpa")) {
            return false;
        }
        if (host.indexOf(':') >= 0) {
            return isPublicIpLiteral(host);
        }
        if (host.indexOf('.') < 0) {
            return false;
        }
        if (looksLikeNumericHost(host)) {
            return isPublicIpLiteral(host);
        }
        return true;
    }

    private static boolean looksLikeNumericHost(String host) {
        String[] parts = host.split("\\.", -1);
        for (String part : parts) {
            if (part.isEmpty()) return true;
            boolean decimal = true;
            boolean hex = part.startsWith("0x") && part.length() > 2;
            for (int index = hex ? 2 : 0; index < part.length(); index++) {
                char ch = part.charAt(index);
                if (hex) {
                    if (!((ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f'))) {
                        hex = false;
                        decimal = false;
                        break;
                    }
                } else if (ch < '0' || ch > '9') {
                    decimal = false;
                    break;
                }
            }
            if (!decimal && !hex) return false;
        }
        return true;
    }

    private static boolean isPublicIpLiteral(String host) {
        if (host.indexOf(':') < 0) {
            String[] parts = host.split("\\.", -1);
            if (parts.length != 4) return false;
            for (String part : parts) {
                if (part.isEmpty() || (part.length() > 1 && part.charAt(0) == '0')) return false;
            }
        }
        InetAddress address;
        try {
            address = InetAddress.ofLiteral(host);
        } catch (IllegalArgumentException ex) {
            return false;
        }
        if (address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return false;
        }
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            int b0 = bytes[0] & 0xff;
            int b1 = bytes[1] & 0xff;
            if (b0 == 0 || b0 >= 240) return false;
            if (b0 == 100 && (b1 & 0xc0) == 64) return false;
            if (b0 == 198 && (b1 == 18 || b1 == 19)) return false;
            return true;
        }
        if (bytes.length == 16) {
            if ((bytes[0] & 0xfe) == 0xfc) return false;
            boolean mappedV4 = true;
            for (int index = 0; index < 10; index++) {
                if (bytes[index] != 0) {
                    mappedV4 = false;
                    break;
                }
            }
            if (mappedV4 && (bytes[10] & 0xff) == 0xff && (bytes[11] & 0xff) == 0xff) return false;
            return true;
        }
        return false;
    }

    public static void duration(Long n) {
        require(n == null || (n > 0 && n <= 86400000), "invalid durationMs");
    }

    public static void validate(Play p, Set<String> platforms) {
        key(p.platform(), p.trackId(), platforms);
        text(p.eventId(), 64, true, "eventId");
        duration(p.trackDurationMs());
        long start = time(p.startedAt());
        long end = time(p.endedAt());
        require(
                p.listenedMs() != null && p.listenedMs() >= 30000 && p.listenedMs() <= 86400000,
                "listenedMs must be 30000..86400000");
        require(end >= start && p.listenedMs() <= end - start + 2000, "inconsistent playback interval");
        require(
                Set.of("completed", "user_next", "user_stop", "playback_error", "interrupted")
                        .contains(p.endReason() == null ? "" : p.endReason()),
                "invalid endReason");
        require(
                Set.of("manual", "playlist", "daily_recommend", "fm", "other")
                        .contains(p.playSource() == null ? "" : p.playSource()),
                "invalid playSource");
        text(p.recommendationId(), 64, false, "recommendationId");
    }

    public static void number(Double v, double min, double max, String name) {
        require(v == null || (Double.isFinite(v) && v >= min && v <= max), "invalid " + name);
    }

    private static void signal(Signal<?> s) {
        if (s == null) return;
        source(s.source(), true);
        number(s.score(), 0, 1, "score");
        require(s.value() == null || "unknown".equals(s.value()) || s.source() != null, "signal source required");
    }

    public static void source(String s, boolean optional) {
        require(
                s == null
                        ? optional
                        : Set.of("tag", "model", "dsp", "text_hint").contains(s),
                "invalid automatic source");
    }

    public static String evidenceKey(Feature f) {
        return f.modelId() != null
                ? "model:" + f.modelId()
                : f.style() != null && "tag".equals(f.style().source()) ? "tag" : "dsp";
    }

    public static void validate(Feature f, Set<String> platforms) {
        key(f.platform(), f.trackId(), platforms);
        imageUrl(f.picUrl());
        text(f.reportId(), 64, true, "reportId");
        time(f.analyzedAt());
        source(f.source(), true);
        require(!"text_hint".equals(f.source()), "text_hint is only allowed for language");
        require(f.featureVersion() == null || "acoustic-v1".equals(f.featureVersion()), "unsupported featureVersion");
        if (f.modelId() != null) {
            require(
                    Set.of("ced-tiny", "apple-sound-analysis", "discogs-effnet").contains(f.modelId()),
                    "unsupported modelId");
            text(f.modelVersion(), 128, true, "modelVersion");
        } else require(f.modelVersion() == null, "modelId required");
        if (f.style() != null) {
            // An empty style carries no claim to attribute; acoustic/BPM reports remain useful.
            source(f.style().source(), size(f.style().candidates()) == 0);
            require(!"text_hint".equals(f.style().source()), "text cannot infer genre");
            require(size(f.style().candidates()) <= 15, "at most 15 style candidates");
            Set<String> seen = new java.util.HashSet<>();
            for (Candidate c : list(f.style().candidates())) {
                require(
                        c != null && c.value() != null && LABELS.contains(c.value()) && seen.add(c.value()),
                        "invalid/duplicate style");
                require(c.score() != null, "style score required");
                number(c.score(), 0, 1, "style score");
                require(
                        !Set.of("acg", "guofeng").contains(c.value())
                                || "tag".equals(f.style().source()),
                        "explicit tag required");
                require(
                        !"instrumental".equals(c.value())
                                || !"dsp".equals(f.style().source()),
                        "DSP cannot establish instrumental");
            }
        }
        signal(f.bpm());
        signal(f.vocal());
        signal(f.language());
        require(f.bpm() == null || !"text_hint".equals(f.bpm().source()), "text cannot establish BPM");
        require(f.vocal() == null || !"text_hint".equals(f.vocal().source()), "text cannot establish vocal");
        if (f.bpm() != null) number(f.bpm().value(), 30, 300, "bpm");
        if (f.vocal() != null && f.vocal().value() != null) {
            require(
                    Set.of("unknown", "vocal", "instrumental", "mixed")
                            .contains(f.vocal().value()),
                    "invalid vocal");
            require(!"dsp".equals(f.vocal().source()), "DSP vocal must be unknown with null source");
            if ("unknown".equals(f.vocal().value()))
                require(
                        f.vocal().source() == null && f.vocal().score() == null,
                        "unknown vocal must have null source/score");
        }
        if (f.language() != null && f.language().value() != null)
            require(Set.of("zh", "ja", "ko", "en", "und").contains(f.language().value()), "invalid language");
        boolean model = "model".equals(f.source())
                || (f.style() != null && "model".equals(f.style().source()))
                || (f.vocal() != null && "model".equals(f.vocal().source()))
                || (f.bpm() != null && "model".equals(f.bpm().source()))
                || (f.language() != null && "model".equals(f.language().source()));
        require(!model || f.modelId() != null, "model identity required");
        require(size(f.rawTags()) <= 12 && (size(f.rawTags()) == 0 || f.modelId() != null), "invalid rawTags");
        for (RawTag tag : list(f.rawTags())) {
            require(tag != null, "invalid rawTag");
            text(tag.id(), 128, false, "tag.id");
            text(tag.value(), 128, true, "tag.value");
            require(tag.score() != null, "tag score required");
            number(tag.score(), 0, 1, "tag score");
        }
        if (f.acoustic() != null || f.sample() != null) {
            require("acoustic-v1".equals(f.featureVersion()) && f.sample() != null, "acoustic-v1 sample required");
            Sample s = f.sample();
            require(
                    Integer.valueOf(16000).equals(s.sampleRateHz())
                            && Integer.valueOf(6400).equals(s.durationMs())
                            && s.offsetMs() != null
                            && s.offsetMs() >= 0
                            && s.offsetMs() <= 86400000,
                    "invalid acoustic-v1 sample");
        }
        Acoustic a = f.acoustic();
        if (a != null) {
            number(a.rms(), 0, 1, "rms");
            number(a.centroidHz(), 0, 7734.375, "centroidHz");
            number(a.beatStrength(), 0, 1, "beatStrength");
            number(a.crestFactor(), 1, 12, "crestFactor");
            number(a.flatness(), 0, 1, "flatness");
            number(a.onsetRate(), 0, 62.5, "onsetRate");
            if (a.bands() != null) {
                Bands b = a.bands();
                Double[] values = {b.subBass(), b.bass(), b.lowMid(), b.midVocal(), b.highPresence(), b.air()};
                double sum = 0;
                for (Double v : values) {
                    require(v != null, "all 6 bands required");
                    number(v, 0, 1, "band");
                    sum += v;
                }
                require(Math.abs(sum - 1) <= .001, "bands must sum to 1");
            }
        }
        require(json(f).length() <= 16384, "report too large");
    }

    public static void validate(Rules r) {
        require(r != null, "rules required");
        number(r.calmMax(), .05, .8, "calmMax");
        number(r.energeticMin(), .1, .95, "energeticMin");
        require(r.energeticMin() > r.calmMax(), "energy thresholds reversed");
        number(r.bpmConfidence(), .1, 1, "bpmConfidence");
        number(r.centroidFloor(), 0, 4000, "centroidFloor");
        number(r.centroidSpan(), 100, 8000, "centroidSpan");
        number(r.onsetScale(), 1, 30, "onsetScale");
        number(r.halfLifeDays(), 7, 365, "halfLifeDays");
    }
}
