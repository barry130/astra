package com.astral.qt.recommend;

import com.astral.qt.entity.QtRecSong;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class RecommendationAdminService {
    private final RecommendStore store;

    public record Overview(
            long songs,
            long analyzedSongs,
            long listeners,
            long qualifiedPlays,
            long pendingAnalysis,
            int ruleVersion) {}

    public record Listener(String uid, String username, long songs, long plays, long lastPlayedAt) {}

    public record Page<T>(List<T> items, String nextAfter) {}

    public Overview overview() {
        int version = store.rules().version();
        Map<String, Object> songs = store.getJdbc()
                .queryForMap(
                        "SELECT count(*) AS total,count(*) FILTER (WHERE (analysis_json::jsonb->>'evidenceCount')::int>0) AS analyzed,"
                                + "count(*) FILTER (WHERE rule_version<?) AS pending FROM qt_rec_song",
                        version);
        Map<String, Object> users = store.getJdbc()
                .queryForMap(
                        "SELECT count(DISTINCT uid) AS listeners,COALESCE(sum(play_count),0) AS plays FROM qt_rec_user_song");
        return new Overview(
                ((Number) songs.get("total")).longValue(),
                ((Number) songs.get("analyzed")).longValue(),
                ((Number) users.get("listeners")).longValue(),
                ((Number) users.get("plays")).longValue(),
                ((Number) songs.get("pending")).longValue(),
                version);
    }

    public Page<Listener> users(long after, String search) {
        RecommendContract.require(after >= 0, "invalid cursor");
        String term = search == null ? "" : search.trim();
        RecommendContract.require(term.length() <= 64, "search too long");
        List<Listener> rows = store.getJdbc()
                .query(
                        """
                SELECT u.id,u.username,h.songs,h.plays,h.last_played FROM sys_user u
                CROSS JOIN LATERAL (SELECT count(*) AS songs,COALESCE(sum(play_count),0) AS plays,
                  max(last_played_at) AS last_played FROM qt_rec_user_song WHERE uid=u.id) h
                WHERE u.id>? AND (position(lower(?) in lower(u.username))>0 OR CAST(u.id AS text)=?)
                  AND h.songs>0 ORDER BY u.id LIMIT 26
                """,
                        (rs, n) -> new Listener(
                                rs.getString("id"),
                                rs.getString("username"),
                                rs.getLong("songs"),
                                rs.getLong("plays"),
                                rs.getLong("last_played")),
                        after,
                        term,
                        term);
        return new Page<>(
                rows.stream().limit(25).toList(),
                rows.size() > 25 ? rows.get(24).uid() : null);
    }

    public Page<RecommendationService.SongView> catalog(long after, String platform, String label) {
        RecommendContract.require(after >= 0, "invalid cursor");
        RecommendContract.require(platform == null || store.platforms().contains(platform), "invalid platform");
        RecommendContract.require(label == null || RecommendContract.LABELS.contains(label), "invalid label");
        String sql = "SELECT * FROM qt_rec_song WHERE id>?";
        java.util.ArrayList<Object> args = new java.util.ArrayList<>();
        args.add(after);
        if (platform != null) {
            sql += " AND platform=?";
            args.add(platform);
        }
        if (label != null) {
            sql += " AND tags_json::jsonb @> CAST(? AS jsonb)";
            args.add(RecommendContract.json(List.of(label)));
        }
        List<QtRecSong> rows = store.query(QtRecSong.class, sql + " ORDER BY id LIMIT 26", args.toArray());
        return new Page<>(
                rows.stream().limit(25).map(RecommendationService::view).toList(),
                rows.size() > 25 ? rows.get(24).getId().toString() : null);
    }
}
