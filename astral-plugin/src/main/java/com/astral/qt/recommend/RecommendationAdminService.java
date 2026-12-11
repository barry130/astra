package com.astral.qt.recommend;

import com.astral.qt.entity.QtRecSong;
import com.astral.qt.entity.QtRecUserSong;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class RecommendationAdminService {
    private final RecommendStore store;

    private static final String OVERVIEW_SONGS_SQL = """
            SELECT count(*) AS total,
                   count(*) FILTER (WHERE (analysis_json::jsonb->>'evidenceCount')::int>0) AS analyzed,
                   count(*) FILTER (WHERE rule_version<?) AS pending
            FROM qt_rec_song WHERE catalog_active=TRUE
            """;

    private static final String OVERVIEW_USERS_SQL = """
            SELECT (SELECT count(DISTINCT uid) FROM qt_rec_user_song) AS listeners,
                   (COALESCE((SELECT sum(play_count) FROM qt_rec_user_song), 0) +
                    (SELECT count(*) FROM qt_rec_anonymous_event WHERE kind='play')) AS plays
            """;

    private static final String USER_SEARCH_COUNT_SQL = """
            SELECT count(*) FROM sys_user u
            WHERE (position(lower(?) in lower(u.username))>0 OR CAST(u.id AS text)=?)
              AND EXISTS (SELECT 1 FROM qt_rec_user_song h WHERE h.uid=u.id)
            """;

    private static final String USER_SEARCH_ROWS_SQL = """
            SELECT u.id,u.username,h.songs,h.plays,h.last_played FROM sys_user u
            CROSS JOIN LATERAL (
              SELECT count(*) AS songs,COALESCE(sum(play_count),0) AS plays,max(last_played_at) AS last_played
              FROM qt_rec_user_song WHERE uid=u.id) h
            WHERE (position(lower(?) in lower(u.username))>0 OR CAST(u.id AS text)=?)
              AND EXISTS (SELECT 1 FROM qt_rec_user_song x WHERE x.uid=u.id)
            ORDER BY u.id LIMIT ? OFFSET ?
            """;

    private static final String CATALOG_COUNT_SQL = """
            SELECT count(*) FROM qt_rec_song
            WHERE catalog_active=TRUE
              AND (CAST(? AS text)='' OR platform=CAST(? AS text))
              AND (CAST(? AS jsonb)='[]'::jsonb OR tags_json::jsonb @> CAST(? AS jsonb))
            """;

    private static final String CATALOG_PAGE_SQL = """
            SELECT * FROM qt_rec_song
            WHERE catalog_active=TRUE
              AND (CAST(? AS text)='' OR platform=CAST(? AS text))
              AND (CAST(? AS jsonb)='[]'::jsonb OR tags_json::jsonb @> CAST(? AS jsonb))
            ORDER BY id LIMIT ? OFFSET ?
            """;

    public record Overview(
            long songs,
            long analyzedSongs,
            long listeners,
            long qualifiedPlays,
            long pendingAnalysis,
            int ruleVersion) {}

    public record Listener(String uid, String username, long songs, long plays, long lastPlayedAt) {}

    public record Page<T>(List<T> items, int pageNum, int pageSize, long total) {}

    public Overview overview() {
        int version = store.rules().version();
        Map<String, Object> songs = store.getJdbc().queryForMap(OVERVIEW_SONGS_SQL, version);
        Map<String, Object> users = store.getJdbc().queryForMap(OVERVIEW_USERS_SQL);
        return new Overview(
                ((Number) songs.get("total")).longValue(),
                ((Number) songs.get("analyzed")).longValue(),
                ((Number) users.get("listeners")).longValue(),
                ((Number) users.get("plays")).longValue(),
                ((Number) songs.get("pending")).longValue(),
                version);
    }

    public Page<Listener> users(int pageNum, int pageSize, String search) {
        validatePage(pageNum, pageSize);
        String term = search == null ? "" : search.trim();
        RecommendContract.require(term.length() <= 64, "search too long");
        long offset = (long) (pageNum - 1) * pageSize;
        long total;
        List<Listener> rows;
        if (term.isEmpty()) {
            total = store.getJdbc()
                    .queryForObject(
                            "SELECT count(*) FROM sys_user u WHERE EXISTS (SELECT 1 FROM qt_rec_user_song h WHERE h.uid=u.id)",
                            Long.class);
            rows = store.getJdbc()
                    .query(
                            """
                    SELECT u.id,u.username,h.songs,h.plays,h.last_played FROM sys_user u
                    CROSS JOIN LATERAL (SELECT count(*) AS songs,COALESCE(sum(play_count),0) AS plays,
                      max(last_played_at) AS last_played FROM qt_rec_user_song WHERE uid=u.id) h
                    WHERE EXISTS (SELECT 1 FROM qt_rec_user_song x WHERE x.uid=u.id)
                    ORDER BY u.id LIMIT ? OFFSET ?
                    """,
                            (rs, n) -> new Listener(
                                    rs.getString("id"),
                                    rs.getString("username"),
                                    rs.getLong("songs"),
                                    rs.getLong("plays"),
                                    rs.getLong("last_played")),
                            pageSize,
                            offset);
        } else {
            total = store.getJdbc().queryForObject(USER_SEARCH_COUNT_SQL, Long.class, term, term);
            rows = store.getJdbc()
                    .query(
                            USER_SEARCH_ROWS_SQL,
                            (rs, n) -> new Listener(
                                    rs.getString("id"),
                                    rs.getString("username"),
                                    rs.getLong("songs"),
                                    rs.getLong("plays"),
                                    rs.getLong("last_played")),
                            term,
                            term,
                            pageSize,
                            offset);
        }
        return new Page<>(rows, pageNum, pageSize, total);
    }

    public Page<RecommendationService.SongView> catalog(int pageNum, int pageSize, String platform, String label) {
        validatePage(pageNum, pageSize);
        RecommendContract.require(platform == null || store.platforms().contains(platform), "invalid platform");
        RecommendContract.require(label == null || RecommendContract.LABELS.contains(label), "invalid label");
        String platformFilter = platform == null ? "" : platform;
        String labelJson = label == null ? "[]" : RecommendContract.json(List.of(label));
        long total = store.getJdbc()
                .queryForObject(CATALOG_COUNT_SQL, Long.class, platformFilter, platformFilter, labelJson, labelJson);
        List<QtRecSong> rows = store.query(
                QtRecSong.class,
                CATALOG_PAGE_SQL,
                platformFilter,
                platformFilter,
                labelJson,
                labelJson,
                pageSize,
                (long) (pageNum - 1) * pageSize);
        return new Page<>(rows.stream().map(RecommendationService::view).toList(), pageNum, pageSize, total);
    }

    public RecommendationService.SongView updateSong(long songId, RecommendContract.CatalogEdit input) {
        RecommendContract.require(songId > 0, "invalid songId");
        RecommendContract.validate(input);
        return store.transaction().execute(tx -> {
            QtRecSong song = activeSong(songId);
            store.lock("song:" + song.getPlatform() + ":" + song.getTrackId());
            song = activeSong(songId);
            List<String> artists = input.artists() == null
                    ? List.of()
                    : input.artists().stream()
                            .map(String::trim)
                            .filter(value -> !value.isEmpty())
                            .distinct()
                            .toList();
            int changed = store.getJdbc()
                    .update(
                            """
                            UPDATE qt_rec_song SET title=?,artists_json=?,album=?,pic_url=?,duration_ms=?,
                              recording_version=?,isrc=?,update_time=CURRENT_TIMESTAMP
                            WHERE id=? AND catalog_active=TRUE
                            """,
                            text(input.title()),
                            artists.isEmpty() ? null : RecommendContract.json(artists),
                            text(input.album()),
                            text(input.picUrl()),
                            input.durationMs(),
                            text(input.recordingVersion()),
                            text(input.isrc()),
                            songId);
            RecommendContract.require(changed == 1, "song changed; reload before saving");
            return RecommendationService.view(activeSong(songId));
        });
    }

    public boolean deleteSong(long songId) {
        RecommendContract.require(songId > 0, "invalid songId");
        return store.transaction().execute(tx -> {
            QtRecSong song = activeSong(songId);
            store.lock("song:" + song.getPlatform() + ":" + song.getTrackId());
            int changed = store.getJdbc()
                    .update(
                            """
                            UPDATE qt_rec_song SET catalog_active=FALSE,update_time=CURRENT_TIMESTAMP
                            WHERE id=? AND catalog_active=TRUE
                            """,
                            songId);
            RecommendContract.require(changed == 1, "song already archived");
            return true;
        });
    }

    public RecommendationService.History updateHistory(long uid, long songId, RecommendContract.HistoryEdit input) {
        RecommendContract.require(uid > 0, "valid user required");
        RecommendContract.require(songId > 0, "invalid songId");
        RecommendContract.validate(input);
        return store.transaction().execute(tx -> {
            store.lockUser(uid);
            QtRecUserSong history = store.history(uid, songId);
            RecommendContract.require(history != null, "history not found");
            int changed = store.getJdbc()
                    .update(
                            """
                            UPDATE qt_rec_user_song SET play_count=?,listened_ms=?,completed_count=?,
                              update_time=CURRENT_TIMESTAMP WHERE id=?
                            """,
                            input.playCount(),
                            input.listenedMs(),
                            input.completedCount(),
                            history.getId());
            RecommendContract.require(changed == 1, "history changed; reload before saving");
            QtRecSong song = store.one(QtRecSong.class, "SELECT * FROM qt_rec_song WHERE id=?", songId);
            RecommendContract.require(song != null, "song not found");
            return new RecommendationService.History(
                    RecommendationService.view(song),
                    input.playCount(),
                    input.listenedMs(),
                    input.completedCount(),
                    history.getLastPlayedAt());
        });
    }

    public boolean deleteHistory(long uid, long songId) {
        RecommendContract.require(uid > 0, "valid user required");
        RecommendContract.require(songId > 0, "invalid songId");
        return store.transaction().execute(tx -> {
            store.lockUser(uid);
            QtRecUserSong history = store.history(uid, songId);
            RecommendContract.require(history != null, "history not found");
            store.getJdbc().update("DELETE FROM qt_rec_user_song WHERE id=?", history.getId());
            int evidence = store.getJdbc().update("DELETE FROM qt_rec_evidence WHERE uid=? AND song_id=?", uid, songId);
            if (evidence > 0) store.analyze(songId, store.rules());
            return true;
        });
    }

    private QtRecSong activeSong(long songId) {
        QtRecSong song =
                store.one(QtRecSong.class, "SELECT * FROM qt_rec_song WHERE id=? AND catalog_active=TRUE", songId);
        RecommendContract.require(song != null, "song not found or archived");
        return song;
    }

    private static String text(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static void validatePage(int pageNum, int pageSize) {
        RecommendContract.require(pageNum >= 1, "pageNum must be positive");
        RecommendContract.require(pageSize >= 1 && pageSize <= 100, "pageSize must be 1..100");
    }
}
