package com.astral.qt.recommend;

import com.astral.qt.entity.QtRecPreference;
import com.astral.qt.entity.QtRecResult;
import com.astral.qt.entity.QtRecSong;
import com.astral.qt.recommend.FeatureAnalysis.Analysis;
import com.astral.qt.recommend.RecommendContract.Preference;
import com.astral.qt.recommend.RecommendContract.RuleState;
import com.astral.qt.recommend.RecommendContract.Selection;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

/** Indexed bounded retrieval over the shared corpus, followed by deterministic diverse ranking. */
@Service
@RequiredArgsConstructor
public class RecommendationService {
    private static final ZoneId DAILY_ZONE = ZoneId.of("Asia/Shanghai");
    private final RecommendStore store;

    private record Interest(QtRecSong song, long plays, long listenedMs, long lastPlayedAt, double weight) {}

    private record Ranked(QtRecSong song, double score, String reason) {}

    public record SongView(
            String songId,
            String platform,
            String trackId,
            String title,
            List<String> artists,
            String album,
            String picUrl,
            Long durationMs,
            String recordingVersion,
            String isrc,
            Analysis analysis) {}

    public record Recommended(
            String songId,
            String platform,
            String trackId,
            String title,
            List<String> artists,
            String album,
            String picUrl,
            Long durationMs,
            String recordingVersion,
            String isrc,
            double score,
            String reason) {}

    public record Recommendation(
            String recommendationId,
            String mode,
            String taste,
            String date,
            int ruleVersion,
            boolean coldStart,
            String status,
            List<Recommended> items,
            long expiresAt) {}

    public record History(SongView song, long plays, long listenedMs, long completedCount, long lastPlayedAt) {}

    public record UserAnalysis(
            String uid,
            int sampledSongs,
            Map<String, Double> interests,
            List<History> history,
            int historyPageNum,
            int historyPageSize,
            long historyTotal) {}

    public Recommendation daily(long uid, List<String> platforms, int limit) {
        return daily(uid, platforms, limit, null);
    }

    public Recommendation daily(long uid, List<String> platforms, int limit, String taste) {
        return serve(uid, "daily", new Selection(null, platforms, limit, List.of(), taste));
    }

    public Recommendation fm(long uid, Selection input) {
        return serve(uid, "fm", input);
    }

    public Recommendation preview(long uid, Selection input) {
        return preview(uid, input, null);
    }

    public Recommendation preview(long uid, Selection input, String nonce) {
        Selection normalized = normalize(input, false);
        RuleState rules = store.rules();
        String randomSeed = nonce == null || nonce.isBlank() ? UUID.randomUUID().toString() : nonce;
        RecommendContract.text(randomSeed, 64, true, "nonce");
        return rank(
                uid,
                "preview",
                normalized,
                rules,
                "preview:" + uid + ":" + RecommendContract.hash(normalized) + ":" + RecommendContract.hash(randomSeed),
                Instant.now().toEpochMilli() + 3600000);
    }

    private Recommendation serve(long uid, String mode, Selection input) {
        Selection request = normalize(input, "fm".equals(mode));
        RuleState rules = store.rules();
        String date = LocalDate.now(DAILY_ZONE).toString();
        // FM's omitted platform filter means "all enabled", not a frozen list of dictionary values.
        // Dictionary additions must not turn a retry of the same client request into an ID conflict.
        Selection identity = "fm".equals(mode) && RecommendContract.size(input.platforms()) == 0
                ? new Selection(
                        request.requestId(), List.of(), request.limit(), request.excludeSongIds(), request.taste())
                : request;
        String requestHash = RecommendContract.hash(identity);
        String key = "daily".equals(mode) ? "daily:" + date + ":" + requestHash : "fm:" + request.requestId();
        return store.transaction().execute(tx -> {
            store.lockUser(uid);
            long now = Instant.now().toEpochMilli();
            QtRecResult previous =
                    store.one(QtRecResult.class, "SELECT * FROM qt_rec_result WHERE uid=? AND cache_key=?", uid, key);
            if (previous != null && previous.getExpiresAt() > now) {
                RecommendContract.require(
                        previous.getRequestHash().equals(requestHash), "requestId reused with changed parameters");
                Recommendation result = RecommendContract.JSON.readValue(previous.getPayload(), Recommendation.class);
                // Explicit blocks take effect even within an otherwise stable daily snapshot.
                Set<Long> blocked = blocked(uid);
                Set<Long> activeSongs = activeSongIds(result.items());
                Set<Long> discoverable =
                        "explore".equals(request.taste()) ? discoverableSnapshot(uid, result.items()) : null;
                List<Recommended> items = result.items().stream()
                        .filter(s -> request.platforms().contains(s.platform())
                                && activeSongs.contains(Long.parseLong(s.songId()))
                                && !blocked.contains(Long.parseLong(s.songId()))
                                && (discoverable == null || discoverable.contains(Long.parseLong(s.songId()))))
                        .toList();
                return new Recommendation(
                        result.recommendationId(),
                        result.mode(),
                        request.taste(),
                        result.date(),
                        result.ruleVersion(),
                        result.coldStart(),
                        items.isEmpty() ? "insufficient_candidates" : result.status(),
                        items,
                        result.expiresAt());
            }
            if (previous != null) store.getJdbc().update("DELETE FROM qt_rec_result WHERE id=?", previous.getId());
            // Bound retained serving snapshots per account/time. The permanent play/report dedup ledger is not purged.
            store.getJdbc().update("DELETE FROM qt_rec_result WHERE uid=? AND expires_at<=?", uid, now - 7L * 86400000);
            int active = store.getJdbc()
                    .queryForObject(
                            "SELECT count(*) FROM qt_rec_result WHERE uid=? AND expires_at>?", Integer.class, uid, now);
            RecommendContract.require(active < 1000, "too many active recommendation requests; retry after expiry");
            long expires = "daily".equals(mode)
                    ? LocalDate.now(DAILY_ZONE)
                            .plusDays(1)
                            .atStartOfDay(DAILY_ZONE)
                            .toInstant()
                            .toEpochMilli()
                    : now + 86400000;
            Recommendation result = rank(uid, mode, request, rules, key, expires);
            // Empty results are not cached: the first metadata/report must unblock cold start immediately.
            if (!result.items().isEmpty()) {
                QtRecResult row = new QtRecResult();
                row.setUid(uid);
                row.setMode(mode);
                row.setCacheKey(key);
                row.setRequestHash(requestHash);
                row.setRecommendationId(result.recommendationId());
                row.setPayload(RecommendContract.json(result));
                row.setExpiresAt(expires);
                store.getResults().insert(row);
            }
            return result;
        });
    }

    private Selection normalize(Selection request, boolean fm) {
        RecommendContract.require(request != null, "selection required");
        String taste = request.taste() == null ? "heart" : request.taste();
        RecommendContract.require(Set.of("heart", "familiar", "explore").contains(taste), "invalid taste");
        Set<String> enabled = store.platforms();
        RecommendContract.require(
                RecommendContract.size(request.platforms()) <= enabled.size()
                        && RecommendContract.list(request.platforms()).stream()
                                .allMatch(p -> p != null && enabled.contains(p)),
                "invalid platforms");
        List<String> platforms =
                request.platforms() == null || request.platforms().isEmpty()
                        ? enabled.stream().sorted().toList()
                        : request.platforms().stream().distinct().sorted().toList();
        int limit = request.limit() == null ? (fm ? 10 : 30) : request.limit();
        RecommendContract.require(limit >= 1 && limit <= (fm ? 20 : 50), "invalid limit");
        if (fm) RecommendContract.text(request.requestId(), 64, true, "requestId");
        List<Long> exclude = RecommendContract.list(request.excludeSongIds());
        RecommendContract.require(
                exclude.size() <= 200 && exclude.stream().allMatch(x -> x != null && x > 0), "invalid excluded songs");
        return new Selection(
                fm ? request.requestId() : null,
                platforms,
                limit,
                exclude.stream().distinct().sorted().toList(),
                taste);
    }

    /** Synced singles and playlist members share the same song table; a playlist header alone has no tracks. */
    private List<Long> favorites(long uid) {
        return store.getJdbc().queryForList("""
                SELECT f.song_id FROM (
                  SELECT s.id AS song_id,COALESCE(l.updated_at,l.create_time) AS saved_at
                  FROM qt_like_song l JOIN qt_rec_song s ON s.platform=l.platform AND s.track_id=l.sid
                  WHERE l.uid=? AND l.deleted_at IS NULL AND s.catalog_active=TRUE
                  UNION ALL
                  SELECT p.song_id,p.update_time FROM qt_rec_preference p
                  JOIN qt_rec_song s ON s.id=p.song_id
                  WHERE p.uid=? AND p.value='like' AND s.catalog_active=TRUE
                ) f
                WHERE NOT EXISTS (SELECT 1 FROM qt_rec_preference p
                                  WHERE p.uid=? AND p.song_id=f.song_id AND p.value='block')
                GROUP BY f.song_id ORDER BY max(saved_at) DESC NULLS LAST,f.song_id
                """, Long.class, uid, uid, uid);
    }

    /** All qualified history, including songs outside the bounded acoustic profile and disabled platforms. */
    private Map<String, Long> artistHistory(long uid) {
        Map<String, Long> artists = new LinkedHashMap<>();
        store.getJdbc()
                .query(
                        """
                SELECT a.value AS artist,
                       sum(CASE WHEN p.value='block' THEN 0 ELSE h.play_count END) AS plays
                FROM qt_rec_user_song h JOIN qt_rec_song s ON s.id=h.song_id
                CROSS JOIN LATERAL jsonb_array_elements_text(qt_rec_artist_keys(s.artists_json)) a(value)
                LEFT JOIN qt_rec_preference p ON p.uid=h.uid AND p.song_id=h.song_id
                WHERE h.uid=? AND h.play_count>0
                GROUP BY a.value ORDER BY plays DESC,a.value
                """,
                        rs -> {
                            artists.put(rs.getString("artist"), rs.getLong("plays"));
                        },
                        uid);
        return artists;
    }

    private static final String DISCOVERABLE_SQL = """
            SELECT s.id FROM qt_rec_song s
            WHERE s.catalog_active=TRUE AND s.id IN (:ids)
              AND qt_rec_artist_keys(s.artists_json)<>'[]'::jsonb
              AND NOT EXISTS (SELECT 1 FROM jsonb_array_elements_text(qt_rec_artist_keys(s.artists_json)) a(value)
                              WHERE jsonb_exists(CAST(:knownArtists AS jsonb),a.value))
              AND NOT EXISTS (SELECT 1 FROM qt_rec_user_song h WHERE h.uid=:uid AND h.song_id=s.id)
            """;

    private static final String LANE_SAVED_SQL = """
            SELECT s.* FROM qt_rec_song s
            WHERE s.catalog_active=TRUE AND s.title IS NOT NULL AND s.platform IN (:platforms)
              AND s.tags_json::jsonb<>'["non-music"]'::jsonb AND s.id NOT IN (:excluded)
              AND NOT EXISTS (SELECT 1 FROM qt_rec_preference p WHERE p.uid=:uid AND p.song_id=s.id AND p.value='block')
              AND NOT EXISTS (SELECT 1 FROM qt_rec_user_song h WHERE h.uid=:uid AND h.song_id=s.id AND h.last_played_at>:cutoff)
              AND (CAST(:explore AS boolean)=FALSE OR (
                qt_rec_artist_keys(s.artists_json)<>'[]'::jsonb
                AND NOT EXISTS (SELECT 1 FROM jsonb_array_elements_text(qt_rec_artist_keys(s.artists_json)) a(value)
                                WHERE jsonb_exists(CAST(:knownArtists AS jsonb),a.value))
                AND NOT EXISTS (SELECT 1 FROM qt_rec_user_song h2 WHERE h2.uid=:uid AND h2.song_id=s.id)))
              AND s.id IN (:saved)
            ORDER BY s.play_count DESC,s.id LIMIT 200
            """;

    private static final String LANE_ARTIST_SQL = """
            SELECT s.* FROM qt_rec_song s
            WHERE s.catalog_active=TRUE AND s.title IS NOT NULL AND s.platform IN (:platforms)
              AND s.tags_json::jsonb<>'["non-music"]'::jsonb AND s.id NOT IN (:excluded)
              AND NOT EXISTS (SELECT 1 FROM qt_rec_preference p WHERE p.uid=:uid AND p.song_id=s.id AND p.value='block')
              AND NOT EXISTS (SELECT 1 FROM qt_rec_user_song h WHERE h.uid=:uid AND h.song_id=s.id AND h.last_played_at>:cutoff)
              AND (CAST(:explore AS boolean)=FALSE OR (
                qt_rec_artist_keys(s.artists_json)<>'[]'::jsonb
                AND NOT EXISTS (SELECT 1 FROM jsonb_array_elements_text(qt_rec_artist_keys(s.artists_json)) a(value)
                                WHERE jsonb_exists(CAST(:knownArtists AS jsonb),a.value))
                AND NOT EXISTS (SELECT 1 FROM qt_rec_user_song h2 WHERE h2.uid=:uid AND h2.song_id=s.id)))
              AND qt_rec_artist_keys(s.artists_json) @> CAST(:artist AS jsonb)
            ORDER BY s.play_count DESC,s.id LIMIT 30
            """;

    private static final String LANE_POPULAR_SQL = """
            SELECT s.* FROM qt_rec_song s
            WHERE s.catalog_active=TRUE AND s.title IS NOT NULL AND s.platform IN (:platforms)
              AND s.tags_json::jsonb<>'["non-music"]'::jsonb AND s.id NOT IN (:excluded)
              AND NOT EXISTS (SELECT 1 FROM qt_rec_preference p WHERE p.uid=:uid AND p.song_id=s.id AND p.value='block')
              AND NOT EXISTS (SELECT 1 FROM qt_rec_user_song h WHERE h.uid=:uid AND h.song_id=s.id AND h.last_played_at>:cutoff)
              AND (CAST(:explore AS boolean)=FALSE OR (
                qt_rec_artist_keys(s.artists_json)<>'[]'::jsonb
                AND NOT EXISTS (SELECT 1 FROM jsonb_array_elements_text(qt_rec_artist_keys(s.artists_json)) a(value)
                                WHERE jsonb_exists(CAST(:knownArtists AS jsonb),a.value))
                AND NOT EXISTS (SELECT 1 FROM qt_rec_user_song h2 WHERE h2.uid=:uid AND h2.song_id=s.id)))
            ORDER BY s.play_count DESC,s.id LIMIT 160
            """;

    private static final String LANE_NEWEST_SQL = """
            SELECT s.* FROM qt_rec_song s
            WHERE s.catalog_active=TRUE AND s.title IS NOT NULL AND s.platform IN (:platforms)
              AND s.tags_json::jsonb<>'["non-music"]'::jsonb AND s.id NOT IN (:excluded)
              AND NOT EXISTS (SELECT 1 FROM qt_rec_preference p WHERE p.uid=:uid AND p.song_id=s.id AND p.value='block')
              AND NOT EXISTS (SELECT 1 FROM qt_rec_user_song h WHERE h.uid=:uid AND h.song_id=s.id AND h.last_played_at>:cutoff)
              AND (CAST(:explore AS boolean)=FALSE OR (
                qt_rec_artist_keys(s.artists_json)<>'[]'::jsonb
                AND NOT EXISTS (SELECT 1 FROM jsonb_array_elements_text(qt_rec_artist_keys(s.artists_json)) a(value)
                                WHERE jsonb_exists(CAST(:knownArtists AS jsonb),a.value))
                AND NOT EXISTS (SELECT 1 FROM qt_rec_user_song h2 WHERE h2.uid=:uid AND h2.song_id=s.id)))
            ORDER BY s.id DESC LIMIT 80
            """;

    private static final String LANE_TAG_SQL = """
            SELECT s.* FROM qt_rec_song s
            WHERE s.catalog_active=TRUE AND s.title IS NOT NULL AND s.platform IN (:platforms)
              AND s.tags_json::jsonb<>'["non-music"]'::jsonb AND s.id NOT IN (:excluded)
              AND NOT EXISTS (SELECT 1 FROM qt_rec_preference p WHERE p.uid=:uid AND p.song_id=s.id AND p.value='block')
              AND NOT EXISTS (SELECT 1 FROM qt_rec_user_song h WHERE h.uid=:uid AND h.song_id=s.id AND h.last_played_at>:cutoff)
              AND (CAST(:explore AS boolean)=FALSE OR (
                qt_rec_artist_keys(s.artists_json)<>'[]'::jsonb
                AND NOT EXISTS (SELECT 1 FROM jsonb_array_elements_text(qt_rec_artist_keys(s.artists_json)) a(value)
                                WHERE jsonb_exists(CAST(:knownArtists AS jsonb),a.value))
                AND NOT EXISTS (SELECT 1 FROM qt_rec_user_song h2 WHERE h2.uid=:uid AND h2.song_id=s.id)))
              AND s.tags_json::jsonb @> CAST(:tag AS jsonb)
            ORDER BY s.play_count DESC,s.id LIMIT 80
            """;

    private static final String LANE_ENERGY_SQL = """
            SELECT s.* FROM qt_rec_song s
            WHERE s.catalog_active=TRUE AND s.title IS NOT NULL AND s.platform IN (:platforms)
              AND s.tags_json::jsonb<>'["non-music"]'::jsonb AND s.id NOT IN (:excluded)
              AND NOT EXISTS (SELECT 1 FROM qt_rec_preference p WHERE p.uid=:uid AND p.song_id=s.id AND p.value='block')
              AND NOT EXISTS (SELECT 1 FROM qt_rec_user_song h WHERE h.uid=:uid AND h.song_id=s.id AND h.last_played_at>:cutoff)
              AND (CAST(:explore AS boolean)=FALSE OR (
                qt_rec_artist_keys(s.artists_json)<>'[]'::jsonb
                AND NOT EXISTS (SELECT 1 FROM jsonb_array_elements_text(qt_rec_artist_keys(s.artists_json)) a(value)
                                WHERE jsonb_exists(CAST(:knownArtists AS jsonb),a.value))
                AND NOT EXISTS (SELECT 1 FROM qt_rec_user_song h2 WHERE h2.uid=:uid AND h2.song_id=s.id)))
              AND s.energy=:energy
            ORDER BY s.play_count DESC,s.id LIMIT 60
            """;

    private static final String LANE_PIVOT_GE_SQL = """
            SELECT s.* FROM qt_rec_song s
            WHERE s.catalog_active=TRUE AND s.title IS NOT NULL AND s.platform IN (:platforms)
              AND s.tags_json::jsonb<>'["non-music"]'::jsonb AND s.id NOT IN (:excluded)
              AND NOT EXISTS (SELECT 1 FROM qt_rec_preference p WHERE p.uid=:uid AND p.song_id=s.id AND p.value='block')
              AND NOT EXISTS (SELECT 1 FROM qt_rec_user_song h WHERE h.uid=:uid AND h.song_id=s.id AND h.last_played_at>:cutoff)
              AND (CAST(:explore AS boolean)=FALSE OR (
                qt_rec_artist_keys(s.artists_json)<>'[]'::jsonb
                AND NOT EXISTS (SELECT 1 FROM jsonb_array_elements_text(qt_rec_artist_keys(s.artists_json)) a(value)
                                WHERE jsonb_exists(CAST(:knownArtists AS jsonb),a.value))
                AND NOT EXISTS (SELECT 1 FROM qt_rec_user_song h2 WHERE h2.uid=:uid AND h2.song_id=s.id)))
              AND s.id>=:pivot
            ORDER BY s.id LIMIT 80
            """;

    private static final String LANE_PIVOT_LT_SQL = """
            SELECT s.* FROM qt_rec_song s
            WHERE s.catalog_active=TRUE AND s.title IS NOT NULL AND s.platform IN (:platforms)
              AND s.tags_json::jsonb<>'["non-music"]'::jsonb AND s.id NOT IN (:excluded)
              AND NOT EXISTS (SELECT 1 FROM qt_rec_preference p WHERE p.uid=:uid AND p.song_id=s.id AND p.value='block')
              AND NOT EXISTS (SELECT 1 FROM qt_rec_user_song h WHERE h.uid=:uid AND h.song_id=s.id AND h.last_played_at>:cutoff)
              AND (CAST(:explore AS boolean)=FALSE OR (
                qt_rec_artist_keys(s.artists_json)<>'[]'::jsonb
                AND NOT EXISTS (SELECT 1 FROM jsonb_array_elements_text(qt_rec_artist_keys(s.artists_json)) a(value)
                                WHERE jsonb_exists(CAST(:knownArtists AS jsonb),a.value))
                AND NOT EXISTS (SELECT 1 FROM qt_rec_user_song h2 WHERE h2.uid=:uid AND h2.song_id=s.id)))
              AND s.id<:pivot
            ORDER BY s.id LIMIT 80
            """;

    private static final String LANE_IDS_SQL = """
            SELECT s.* FROM qt_rec_song s
            WHERE s.catalog_active=TRUE AND s.title IS NOT NULL AND s.platform IN (:platforms)
              AND s.tags_json::jsonb<>'["non-music"]'::jsonb AND s.id NOT IN (:excluded)
              AND NOT EXISTS (SELECT 1 FROM qt_rec_preference p WHERE p.uid=:uid AND p.song_id=s.id AND p.value='block')
              AND NOT EXISTS (SELECT 1 FROM qt_rec_user_song h WHERE h.uid=:uid AND h.song_id=s.id AND h.last_played_at>:cutoff)
              AND (CAST(:explore AS boolean)=FALSE OR (
                qt_rec_artist_keys(s.artists_json)<>'[]'::jsonb
                AND NOT EXISTS (SELECT 1 FROM jsonb_array_elements_text(qt_rec_artist_keys(s.artists_json)) a(value)
                                WHERE jsonb_exists(CAST(:knownArtists AS jsonb),a.value))
                AND NOT EXISTS (SELECT 1 FROM qt_rec_user_song h2 WHERE h2.uid=:uid AND h2.song_id=s.id)))
              AND s.id IN (:ids)
            """;

    private Set<Long> discoverableSnapshot(long uid, List<Recommended> items) {
        if (items.isEmpty()) return Set.of();
        var args = new MapSqlParameterSource("uid", uid)
                .addValue("knownArtists", RecommendContract.json(artistHistory(uid)))
                .addValue(
                        "ids",
                        items.stream().map(s -> Long.parseLong(s.songId())).toList());
        return new HashSet<>(
                new NamedParameterJdbcTemplate(store.getJdbc()).queryForList(DISCOVERABLE_SQL, args, Long.class));
    }

    private Set<Long> activeSongIds(List<Recommended> items) {
        if (items.isEmpty()) return Set.of();
        List<Long> ids =
                items.stream().map(item -> Long.parseLong(item.songId())).toList();
        var args = new MapSqlParameterSource("ids", ids);
        return new HashSet<>(new NamedParameterJdbcTemplate(store.getJdbc())
                .queryForList(
                        "SELECT id FROM qt_rec_song WHERE catalog_active=TRUE AND id IN (:ids)", args, Long.class));
    }

    private List<Interest> profile(long uid, RuleState rules, List<Long> favorites) {
        long now = Instant.now().toEpochMilli();
        var args = new MapSqlParameterSource("uid", uid)
                .addValue(
                        "favorites",
                        favorites.isEmpty()
                                ? List.of(0L)
                                : favorites.stream().limit(100).toList());
        return new NamedParameterJdbcTemplate(store.getJdbc()).query("""
                WITH seeds AS (
                  (SELECT song_id FROM qt_rec_user_song WHERE uid=:uid ORDER BY last_played_at DESC LIMIT 1000)
                  UNION (SELECT song_id FROM qt_rec_user_song WHERE uid=:uid ORDER BY play_count DESC,song_id LIMIT 200)
                  UNION (SELECT id FROM qt_rec_song WHERE id IN (:favorites))
                )
                SELECT s.*,COALESCE(h.play_count,0) AS user_plays,COALESCE(h.listened_ms,0) AS user_ms,
                       COALESCE(h.last_played_at,0) AS user_last,COALESCE(p.value,'neutral') AS preference
                FROM seeds JOIN qt_rec_song s ON s.id=seeds.song_id
                LEFT JOIN qt_rec_user_song h ON h.song_id=s.id AND h.uid=:uid
                LEFT JOIN qt_rec_preference p ON p.song_id=s.id AND p.uid=:uid
                WHERE COALESCE(p.value,'neutral')<>'block'
                """, args, (rs, n) -> {
            QtRecSong song = BeanPropertyRowMapper.newInstance(QtRecSong.class).mapRow(rs, n);
            long plays = rs.getLong("user_plays");
            long last = rs.getLong("user_last");
            double decay = .15
                    + .85
                            * Math.exp(-Math.log(2)
                                    * Math.max(0, now - last)
                                    / (rules.rules().halfLifeDays() * 86400000));
            double weight = Math.log1p(plays) * decay + (favorites.contains(song.getId()) ? 2 : 0);
            return new Interest(song, plays, rs.getLong("user_ms"), last, weight);
        });
    }

    private Map<String, Double> interests(List<Interest> history) {
        Map<String, Double> tags = new HashMap<>();
        for (Interest h : history) {
            Analysis a = analysis(h.song());
            if (a != null) a.labels().forEach((tag, score) -> tags.merge(tag, score * h.weight(), Double::sum));
        }
        double total = tags.values().stream().mapToDouble(Double::doubleValue).sum();
        Map<String, Double> sorted = new LinkedHashMap<>();
        tags.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                .forEach(e -> sorted.put(e.getKey(), total > 0 ? e.getValue() / total : 0));
        return sorted;
    }

    public UserAnalysis userAnalysis(long uid) {
        return userAnalysis(uid, 1, 100);
    }

    public UserAnalysis userAnalysis(long uid, int pageNum, int pageSize) {
        RecommendContract.require(uid > 0, "valid user required");
        RecommendContract.require(pageNum >= 1, "pageNum must be positive");
        RecommendContract.require(pageSize >= 1 && pageSize <= 100, "pageSize must be 1..100");
        List<Interest> history = profile(uid, store.rules(), favorites(uid));
        long total =
                store.getJdbc().queryForObject("SELECT count(*) FROM qt_rec_user_song WHERE uid=?", Long.class, uid);
        List<History> page = store.getJdbc()
                .query(
                        """
                        SELECT s.*,h.play_count AS history_play_count,h.listened_ms AS history_listened_ms,
                               h.completed_count AS history_completed_count,h.last_played_at AS history_last_played_at
                        FROM qt_rec_user_song h JOIN qt_rec_song s ON s.id=h.song_id
                        WHERE h.uid=? ORDER BY h.last_played_at DESC,h.song_id LIMIT ? OFFSET ?
                        """,
                        (rs, rowNum) -> {
                            QtRecSong song = BeanPropertyRowMapper.newInstance(QtRecSong.class)
                                    .mapRow(rs, rowNum);
                            return new History(
                                    view(song),
                                    rs.getLong("history_play_count"),
                                    rs.getLong("history_listened_ms"),
                                    rs.getLong("history_completed_count"),
                                    rs.getLong("history_last_played_at"));
                        },
                        uid,
                        pageSize,
                        (long) (pageNum - 1) * pageSize);
        return new UserAnalysis(Long.toString(uid), history.size(), interests(history), page, pageNum, pageSize, total);
    }

    private Recommendation rank(long uid, String mode, Selection request, RuleState rules, String seed, long expires) {
        List<Long> saved = favorites(uid);
        Set<Long> favoriteIds = new HashSet<>(saved);
        List<Interest> history = profile(uid, rules, saved);
        Map<String, Long> artistPlays = artistHistory(uid);
        boolean familiar = "familiar".equals(request.taste());
        boolean explore = "explore".equals(request.taste());
        boolean preview = "preview".equals(mode);
        boolean coldStart = familiar ? artistPlays.values().stream().noneMatch(p -> p > 0) : history.isEmpty();
        if (request.platforms().isEmpty()) return result(mode, request.taste(), rules, coldStart, List.of(), expires);
        List<Interest> anchors = history.stream()
                .sorted(Comparator.comparingDouble(Interest::weight).reversed())
                .limit(40)
                .toList();
        Map<String, Double> tags = interests(history);
        long now = Instant.now().toEpochMilli();
        Set<Long> excluded = new HashSet<>(request.excludeSongIds());
        if ("fm".equals(mode)) {
            var recent = store.getJdbc()
                    .queryForList(
                            "SELECT payload FROM qt_rec_result WHERE uid=? AND mode='fm' AND expires_at>? ORDER BY id DESC LIMIT 20",
                            String.class,
                            uid,
                            now);
            for (String row : recent)
                for (var item : RecommendContract.JSON.readTree(row).path("items"))
                    excluded.add(item.path("songId").asLong());
        }
        Map<Long, QtRecSong> candidates = new LinkedHashMap<>();
        NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(store.getJdbc());
        MapSqlParameterSource args = new MapSqlParameterSource("platforms", request.platforms())
                .addValue("uid", uid)
                .addValue("cutoff", now - 86400000)
                .addValue("excluded", excluded.isEmpty() ? List.of(0L) : excluded)
                .addValue("knownArtists", RecommendContract.json(artistPlays))
                .addValue("explore", explore);
        // Eligibility is applied BEFORE every lane's LIMIT, so a crowded familiar catalog cannot hide discoveries.
        ConsumerRows retrieval = new ConsumerRows(named, args, candidates);
        if ("heart".equals(request.taste()) && !saved.isEmpty()) {
            args.addValue("saved", saved.stream().limit(200).toList());
            retrieval.add(LANE_SAVED_SQL);
        }
        if (familiar) {
            for (String artist : artistPlays.entrySet().stream()
                    .filter(e -> e.getValue() > 0)
                    .limit(12)
                    .map(Map.Entry::getKey)
                    .toList()) {
                args.addValue("artist", RecommendContract.json(List.of(artist)));
                retrieval.add(LANE_ARTIST_SQL);
            }
        }
        retrieval.add(LANE_POPULAR_SQL);
        retrieval.add(LANE_NEWEST_SQL);
        for (String tag : tags.keySet().stream().limit(6).toList()) {
            args.addValue("tag", RecommendContract.json(List.of(tag)));
            retrieval.add(LANE_TAG_SQL);
        }
        for (String energy : anchors.stream()
                .map(h -> h.song().getEnergy())
                .filter(e -> e != null && !"unknown".equals(e))
                .distinct()
                .limit(2)
                .toList()) {
            args.addValue("energy", energy);
            retrieval.add(LANE_ENERGY_SQL);
        }
        Long max =
                store.getJdbc().queryForObject("SELECT max(id) FROM qt_rec_song WHERE catalog_active=TRUE", Long.class);
        if (max != null && max > 0) {
            Long min = store.getJdbc()
                    .queryForObject("SELECT min(id) FROM qt_rec_song WHERE catalog_active=TRUE", Long.class);
            long span = max - min + 1;
            long pivotOffset =
                    Long.parseUnsignedLong(RecommendContract.hash(seed).substring(0, 8), 16) % span;
            args.addValue("pivot", min + pivotOffset);
            retrieval.add(LANE_PIVOT_GE_SQL);
            retrieval.add(LANE_PIVOT_LT_SQL);
        }
        Map<Long, Integer> coListen = coListening(uid, anchors);
        if (!coListen.isEmpty()) {
            args.addValue("ids", coListen.keySet());
            retrieval.add(LANE_IDS_SQL);
        }
        Set<Long> heard = new HashSet<>();
        if (!candidates.isEmpty()) {
            args.addValue("candidateIds", candidates.keySet());
            heard.addAll(named.queryForList(
                    "SELECT song_id FROM qt_rec_user_song WHERE uid=:uid AND song_id IN (:candidateIds)",
                    args,
                    Long.class));
        }
        Map<Long, Analysis> anchorFeatures = new HashMap<>();
        anchors.forEach(h -> anchorFeatures.put(h.song().getId(), analysis(h.song())));
        double maxArtist = Math.log1p(
                artistPlays.values().stream().mapToLong(Long::longValue).max().orElse(0));
        List<Ranked> ranked = new ArrayList<>();
        for (QtRecSong song : candidates.values()) {
            Analysis feature = analysis(song);
            double affinity = 0;
            for (Interest anchor : anchors)
                affinity = Math.max(
                        affinity,
                        FeatureAnalysis.similarity(
                                        anchorFeatures.get(anchor.song().getId()), feature)
                                * Math.min(1, .5 + anchor.weight() / 4));
            double artist = artistKeys(song).stream()
                            .mapToDouble(a -> Math.log1p(artistPlays.getOrDefault(a, 0L)))
                            .max()
                            .orElse(0)
                    / Math.max(1, maxArtist);
            double collaborative = Math.min(1, coListen.getOrDefault(song.getId(), 0) / 5d);
            double popularity = Math.min(1, Math.log1p(song.getPlayCount()) / 12);
            // Use a cryptographic digest instead of String.hashCode: the seed is a prefix, and
            // hashCode would only shift every song by a constant, leaving the order unchanged.
            double jitter = Math.floorMod(
                            Integer.parseUnsignedInt(
                                    RecommendContract.hash(seed + ":" + song.getId())
                                            .substring(0, 8),
                                    16),
                            10000)
                    / 10000d;
            double score;
            String reason;
            if (familiar) {
                score = .55 * artist
                        + .3 * affinity
                        + .07 * collaborative
                        + .05 * popularity
                        + (preview ? .18 : .03) * jitter;
                reason = artist > 0 ? "familiar_artist" : affinity > .25 ? "taste" : "popular";
            } else if (explore) {
                score = .5 * affinity + .15 * collaborative + .1 * popularity + (preview ? .3 : .25) * jitter;
                reason = "explore";
            } else {
                score = .45 * affinity
                        + (favoriteIds.contains(song.getId()) ? .35 : 0)
                        + .1 * collaborative
                        + .06 * popularity
                        + (preview ? .18 : .04) * jitter;
                reason = favoriteIds.contains(song.getId())
                        ? "favorite"
                        : affinity > .25 ? "taste" : collaborative > 0 ? "co_listen" : "popular";
            }
            if (heard.contains(song.getId()) && !favoriteIds.contains(song.getId())) score *= .85;
            ranked.add(new Ranked(song, score, reason));
        }
        ranked.sort(Comparator.comparingDouble(Ranked::score)
                .reversed()
                .thenComparing(r -> r.song().getId()));
        List<Recommended> chosen = new ArrayList<>();
        Set<Long> chosenIds = new HashSet<>();
        Map<String, Integer> artists = new HashMap<>();
        int artistCap = familiar ? 4 : explore ? 1 : 2;
        for (int i = 0; i < request.limit(); i++) {
            Ranked next = pick(ranked, chosenIds, artists, artistCap);
            if (next == null) break;
            SongView v = view(next.song());
            chosenIds.add(next.song().getId());
            for (String artist : artistKeys(next.song())) artists.merge(artist, 1, Integer::sum);
            chosen.add(new Recommended(
                    v.songId(),
                    v.platform(),
                    v.trackId(),
                    v.title(),
                    v.artists(),
                    v.album(),
                    v.picUrl(),
                    v.durationMs(),
                    v.recordingVersion(),
                    v.isrc(),
                    Math.round(next.score() * 10000) / 10000d,
                    next.reason()));
        }
        return result(mode, request.taste(), rules, coldStart, chosen, expires);
    }

    private Recommendation result(
            String mode, String taste, RuleState rules, boolean coldStart, List<Recommended> items, long expires) {
        return new Recommendation(
                UUID.randomUUID().toString(),
                mode,
                taste,
                LocalDate.now(DAILY_ZONE).toString(),
                rules.version(),
                coldStart,
                items.isEmpty() ? "insufficient_candidates" : "ready",
                items,
                expires);
    }

    private record ConsumerRows(
            NamedParameterJdbcTemplate jdbc, MapSqlParameterSource args, Map<Long, QtRecSong> target) {
        void add(String sql) {
            jdbc.query(sql, args, BeanPropertyRowMapper.newInstance(QtRecSong.class))
                    .forEach(s -> target.put(s.getId(), s));
        }
    }

    private Map<Long, Integer> coListening(long uid, List<Interest> anchors) {
        Map<Long, Integer> peers = new HashMap<>();
        for (Interest seed : anchors.stream().limit(10).toList()) {
            store.getJdbc()
                    .queryForList(
                            "SELECT uid FROM qt_rec_user_song WHERE song_id=? AND uid>0 AND uid<>? ORDER BY play_count DESC,uid LIMIT 20",
                            Long.class,
                            seed.song().getId(),
                            uid)
                    .forEach(peer -> peers.merge(peer, 1, Integer::sum));
        }
        Map<Long, Integer> scores = new HashMap<>();
        peers.entrySet().stream()
                .sorted(Map.Entry.<Long, Integer>comparingByValue().reversed())
                .limit(30)
                .forEach(peer -> {
                    store.getJdbc()
                            .queryForList(
                                    "SELECT song_id FROM qt_rec_user_song WHERE uid=? ORDER BY last_played_at DESC LIMIT 30",
                                    Long.class,
                                    peer.getKey())
                            .forEach(song -> scores.merge(song, 1, Integer::sum));
                });
        return scores.entrySet().stream()
                .sorted(Map.Entry.<Long, Integer>comparingByValue().reversed())
                .limit(200)
                .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private Ranked pick(List<Ranked> from, Set<Long> chosen, Map<String, Integer> artists, int cap) {
        return from.stream()
                .filter(r -> !chosen.contains(r.song().getId())
                        && artistKeys(r.song()).stream().noneMatch(a -> artists.getOrDefault(a, 0) >= cap))
                .findFirst()
                .orElse(null);
    }

    private Set<Long> blocked(long uid) {
        return new HashSet<>(store.getJdbc()
                .queryForList("SELECT song_id FROM qt_rec_preference WHERE uid=? AND value='block'", Long.class, uid));
    }

    public void preference(long uid, Preference input) {
        RecommendContract.require(input != null, "preference required");
        RecommendContract.key(input.platform(), input.trackId(), store.platforms());
        RecommendContract.require(
                Set.of("like", "block", "neutral").contains(input.value() == null ? "" : input.value()),
                "invalid preference");
        store.transaction().executeWithoutResult(tx -> {
            store.lockUser(uid);
            QtRecSong song = store.song(input.platform(), input.trackId());
            RecommendContract.require(song != null, "song not in catalog");
            QtRecPreference existing = store.one(
                    QtRecPreference.class,
                    "SELECT * FROM qt_rec_preference WHERE uid=? AND song_id=?",
                    uid,
                    song.getId());
            if ("neutral".equals(input.value())) {
                if (existing != null) store.getPreferences().deleteById(existing.getId());
            } else if (existing != null)
                store.getJdbc()
                        .update(
                                "UPDATE qt_rec_preference SET value=?,update_time=CURRENT_TIMESTAMP WHERE id=?",
                                input.value(),
                                existing.getId());
            else {
                QtRecPreference p = new QtRecPreference();
                p.setUid(uid);
                p.setSongId(song.getId());
                p.setValue(input.value());
                store.getPreferences().insert(p);
            }
        });
    }

    public static Analysis analysis(QtRecSong s) {
        return s.getAnalysisJson() == null
                ? null
                : RecommendContract.JSON.readValue(s.getAnalysisJson(), Analysis.class);
    }

    private static List<String> artistKeys(QtRecSong s) {
        return artists(s).stream()
                .map(a -> a.trim().toLowerCase(Locale.ROOT))
                .filter(a -> !a.isEmpty())
                .distinct()
                .toList();
    }

    private static List<String> artists(QtRecSong s) {
        if (s.getArtistsJson() == null) return List.of();
        return List.of(RecommendContract.JSON.readValue(s.getArtistsJson(), String[].class));
    }

    public static SongView view(QtRecSong s) {
        return new SongView(
                s.getId().toString(),
                s.getPlatform(),
                s.getTrackId(),
                s.getTitle(),
                artists(s),
                s.getAlbum(),
                s.getPicUrl(),
                s.getDurationMs(),
                s.getRecordingVersion(),
                s.getIsrc(),
                analysis(s));
    }
}
