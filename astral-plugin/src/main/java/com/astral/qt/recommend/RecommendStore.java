package com.astral.qt.recommend;

import com.astral.qt.entity.QtRecEvent;
import com.astral.qt.entity.QtRecRule;
import com.astral.qt.entity.QtRecSong;
import com.astral.qt.entity.QtRecUserSong;
import com.astral.qt.mapper.QtRecEventMapper;
import com.astral.qt.mapper.QtRecEvidenceMapper;
import com.astral.qt.mapper.QtRecPreferenceMapper;
import com.astral.qt.mapper.QtRecResultMapper;
import com.astral.qt.mapper.QtRecRuleMapper;
import com.astral.qt.mapper.QtRecSongMapper;
import com.astral.qt.mapper.QtRecUserSongMapper;
import com.astral.qt.recommend.RecommendContract.RuleState;
import com.astral.qt.recommend.RecommendContract.Rules;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Parameter-bound reads/updates; all inserts go through the host's entity ID filler. */
@Repository
@Getter
@RequiredArgsConstructor
public class RecommendStore {
    public record ArchiveBatch(int scanned, int archived) {}

    private static final String PLATFORMS_SQL = """
            SELECT d.dict_value FROM sys_dict_data d
            JOIN sys_dict_type t ON t.id=d.dict_type_id
            WHERE t.dict_code=? AND t.status=1 AND d.status=1
            """;

    private static final String ANONYMOUS_PLAY_UPSERT_SQL = """
            INSERT INTO qt_rec_anonymous_song(installation_id,song_id,play_count,last_played_at) VALUES(?,?,1,?)
            ON CONFLICT(installation_id,song_id) DO UPDATE
            SET play_count=qt_rec_anonymous_song.play_count+1,
                last_played_at=GREATEST(qt_rec_anonymous_song.last_played_at,EXCLUDED.last_played_at),
                update_time=CURRENT_TIMESTAMP
            """;

    private static final String ANONYMOUS_EVIDENCE_UPSERT_SQL = """
            INSERT INTO qt_rec_anonymous_evidence(song_id,installation_id,evidence_key,analyzed_at,payload)
            VALUES(?,?,?,?,?)
            ON CONFLICT(song_id,installation_id,evidence_key) DO UPDATE
            SET analyzed_at=EXCLUDED.analyzed_at,
                payload=EXCLUDED.payload,update_time=CURRENT_TIMESTAMP
            WHERE EXCLUDED.analyzed_at>qt_rec_anonymous_evidence.analyzed_at
            """;

    private static final String FEATURE_STATUS_SQL = """
            WITH requested AS (
              SELECT * FROM jsonb_to_recordset(CAST(? AS jsonb))
                AS x(platform text,track_id text,report_id text,ord int)
            )
            SELECT r.*,h.id IS NOT NULL AS qualified,
              EXISTS(SELECT 1 FROM qt_rec_event e WHERE e.uid=? AND e.kind='feature'
                AND e.event_id=r.report_id AND e.song_id=s.id) AS received
            FROM requested r
            LEFT JOIN qt_rec_song s ON s.platform=r.platform AND s.track_id=r.track_id
            LEFT JOIN qt_rec_user_song h ON h.uid=? AND h.song_id=s.id
            ORDER BY r.ord
            """;

    private static final String RULE_UPDATE_SQL = """
            UPDATE qt_rec_rule SET version=version+1,payload=?,update_time=CURRENT_TIMESTAMP
            WHERE rule_key='active' AND version=?
            """;

    private static final String EVIDENCE_REPORTS_SQL = """
            SELECT payload FROM (
              SELECT payload,analyzed_at,id AS source_id FROM qt_rec_evidence WHERE song_id=?
              UNION ALL
              SELECT payload,analyzed_at,0 AS source_id FROM qt_rec_anonymous_evidence WHERE song_id=?
            ) e
            ORDER BY analyzed_at DESC,source_id DESC LIMIT 64
            """;

    private static final String SONG_ANALYSIS_UPDATE_SQL = """
            UPDATE qt_rec_song SET analysis_json=?,tags_json=?,energy=?,tempo_band=?,rule_version=?,
              catalog_active=CASE WHEN ? THEN TRUE ELSE catalog_active END,
              update_time=CURRENT_TIMESTAMP WHERE id=?
            """;

    private static final String EMPTY_TAG_COUNT_SQL = """
            SELECT count(*) FROM qt_rec_song
            WHERE catalog_active=TRUE AND analysis_json IS NOT NULL AND tags_json::jsonb='[]'::jsonb
            """;

    private static final String EMPTY_TAG_PENDING_SQL = """
            SELECT * FROM qt_rec_song
            WHERE catalog_active=TRUE AND analysis_json IS NOT NULL AND tags_json::jsonb='[]'::jsonb
            ORDER BY id LIMIT ?
            """;

    private static final String EMPTY_TAG_ARCHIVE_SQL = """
            UPDATE qt_rec_song SET catalog_active=FALSE,update_time=CURRENT_TIMESTAMP
            WHERE id=? AND catalog_active=TRUE AND analysis_json IS NOT NULL
              AND tags_json::jsonb='[]'::jsonb
            """;

    private final JdbcTemplate jdbc;
    private final QtRecSongMapper songs;
    private final QtRecEventMapper events;
    private final QtRecUserSongMapper userSongs;
    private final QtRecEvidenceMapper evidence;
    private final QtRecResultMapper results;
    private final QtRecPreferenceMapper preferences;
    private final QtRecRuleMapper ruleRows;
    private final PlatformTransactionManager transactionManager;

    /** One small dictionary read per request/batch; dictionary edits take effect on the next request. */
    public Set<String> platforms() {
        return jdbc.queryForList(PLATFORMS_SQL, String.class, RecommendContract.PLATFORM_DICTIONARY).stream()
                .filter(value -> value != null && !value.isBlank() && value.length() <= 16)
                .collect(Collectors.toUnmodifiableSet());
    }

    public TransactionTemplate transaction() {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setTimeout(30);
        return tx;
    }

    public void lock(String key) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> {}, "qt-recommend:" + key);
    }

    public void lockUser(long uid) {
        lock("user:" + uid);
    }

    public <T> List<T> query(Class<T> type, String sql, Object... args) {
        return jdbc.query(sql, BeanPropertyRowMapper.newInstance(type), args);
    }

    public <T> T one(Class<T> type, String sql, Object... args) {
        var rows = query(type, sql, args);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public QtRecSong song(String platform, String trackId) {
        return one(QtRecSong.class, "SELECT * FROM qt_rec_song WHERE platform=? AND track_id=?", platform, trackId);
    }

    public QtRecSong ensureSong(String platform, String trackId) {
        // All batch callers sort the same platform/track keys before locking them.
        lock("song:" + platform + ":" + trackId);
        return ensureSongLocked(platform, trackId);
    }

    public QtRecSong ensureSongLocked(String platform, String trackId) {
        QtRecSong s = song(platform, trackId);
        if (s == null) {
            s = new QtRecSong();
            s.setPlatform(platform);
            s.setTrackId(trackId);
            s.setTagsJson("[]");
            s.setCatalogActive(true);
            s.setPlayCount(0L);
            s.setRuleVersion(0);
            songs.insert(s);
        }
        return s;
    }

    public QtRecEvent receipt(long uid, String kind, String id) {
        return one(QtRecEvent.class, "SELECT * FROM qt_rec_event WHERE uid=? AND kind=? AND event_id=?", uid, kind, id);
    }

    public String receiptHash(long uid, String kind, String id) {
        return jdbc.query(
                "SELECT payload_hash FROM qt_rec_event WHERE uid=? AND kind=? AND event_id=?",
                rs -> rs.next() ? rs.getString(1) : null,
                uid,
                kind,
                id);
    }

    public String anonymousReceiptHash(String installationId, String kind, String id) {
        return jdbc.query(
                "SELECT payload_hash FROM qt_rec_anonymous_event WHERE installation_id=? AND kind=? AND event_id=?",
                rs -> rs.next() ? rs.getString(1) : null,
                installationId,
                kind,
                id);
    }

    public void lockAnonymousInstallation(String installationId) {
        lock("anonymous-installation:" + installationId);
    }

    public void recordAnonymousReceipt(String installationId, String kind, String id, String hash) {
        jdbc.update(
                "INSERT INTO qt_rec_anonymous_event(installation_id,kind,event_id,payload_hash) VALUES(?,?,?,?)",
                installationId,
                kind,
                id,
                hash);
    }

    public boolean hasAnonymousHistory(String installationId, long songId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM qt_rec_anonymous_song WHERE installation_id=? AND song_id=?)",
                Boolean.class,
                installationId,
                songId));
    }

    public void recordAnonymousPlay(String installationId, long songId, long playedAt) {
        jdbc.update(ANONYMOUS_PLAY_UPSERT_SQL, installationId, songId, playedAt);
    }

    public int upsertAnonymousEvidence(
            long songId, String installationId, String evidenceKey, long analyzedAt, String payload) {
        return jdbc.update(ANONYMOUS_EVIDENCE_UPSERT_SQL, songId, installationId, evidenceKey, analyzedAt, payload);
    }

    public QtRecUserSong history(long uid, long songId) {
        return one(QtRecUserSong.class, "SELECT * FROM qt_rec_user_song WHERE uid=? AND song_id=?", uid, songId);
    }

    /** Reconcile only locally known reports; never expose or enumerate a user's listening history. */
    public List<RecommendContract.FeatureStatus> featureStatus(long uid, RecommendContract.FeatureStatusRequest input) {
        RecommendContract.require(input != null && input.items() != null, "items required");
        var items = input.items();
        RecommendContract.require(!items.isEmpty() && items.size() <= 100, "1..100 items required");
        for (var item : items) {
            RecommendContract.require(item != null, "item required");
            RecommendContract.text(item.platform(), 16, true, "platform");
            RecommendContract.text(item.trackId(), 256, true, "trackId");
            RecommendContract.text(item.reportId(), 64, true, "reportId");
        }
        var enabled = platforms();
        List<Map<String, Object>> requested = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            var item = items.get(i);
            requested.add(Map.of(
                    "platform", item.platform(),
                    "track_id", item.trackId(),
                    "report_id", item.reportId(),
                    "ord", i));
        }
        return jdbc.query(
                FEATURE_STATUS_SQL,
                (rs, n) -> new RecommendContract.FeatureStatus(
                        rs.getString("platform"),
                        rs.getString("track_id"),
                        rs.getString("report_id"),
                        enabled.contains(rs.getString("platform")) && rs.getBoolean("qualified"),
                        rs.getBoolean("received")),
                RecommendContract.json(requested),
                uid,
                uid);
    }

    public RuleState rules() {
        QtRecRule current = one(QtRecRule.class, "SELECT * FROM qt_rec_rule WHERE rule_key='active'");
        if (current != null)
            return new RuleState(
                    current.getVersion(), RecommendContract.JSON.readValue(current.getPayload(), Rules.class));
        return transaction().execute(status -> {
            lock("rules");
            QtRecRule row = one(QtRecRule.class, "SELECT * FROM qt_rec_rule WHERE rule_key='active'");
            if (row == null) {
                row = new QtRecRule();
                row.setRuleKey("active");
                row.setVersion(1);
                row.setPayload(RecommendContract.json(Rules.defaults()));
                ruleRows.insert(row);
            }
            return new RuleState(row.getVersion(), RecommendContract.JSON.readValue(row.getPayload(), Rules.class));
        });
    }

    public RuleState saveRules(RuleState input) {
        RecommendContract.require(input != null, "rules required");
        RecommendContract.validate(input.rules());
        rules();
        return transaction().execute(status -> {
            lock("rules");
            int changed = jdbc.update(RULE_UPDATE_SQL, RecommendContract.json(input.rules()), input.version());
            RecommendContract.require(changed == 1, "rules changed; reload before saving");
            return new RuleState(input.version() + 1, input.rules());
        });
    }

    public void analyze(long songId, RuleState state) {
        // The caller already owns the song lock. A rule edit may have committed while it waited;
        // read without taking the rule lock so maintenance and uploads cannot invert lock order.
        QtRecRule active = one(QtRecRule.class, "SELECT * FROM qt_rec_rule WHERE rule_key='active'");
        RuleState effective = active != null && active.getVersion() > state.version()
                ? new RuleState(active.getVersion(), RecommendContract.JSON.readValue(active.getPayload(), Rules.class))
                : state;
        List<RecommendContract.Feature> reports = jdbc.query(
                EVIDENCE_REPORTS_SQL,
                (rs, n) -> RecommendContract.JSON.readValue(rs.getString(1), RecommendContract.Feature.class),
                songId,
                songId);
        var analysis = FeatureAnalysis.aggregate(reports, effective);
        jdbc.update(
                SONG_ANALYSIS_UPDATE_SQL,
                RecommendContract.json(analysis),
                RecommendContract.json(analysis.labels().keySet()),
                analysis.energy(),
                analysis.tempoBand(),
                effective.version(),
                !analysis.labels().isEmpty(),
                songId);
    }

    public int reanalyze(int limit) {
        RecommendContract.require(limit >= 1 && limit <= 100, "limit must be 1..100");
        RuleState state = rules();
        List<QtRecSong> pending = query(
                QtRecSong.class,
                "SELECT * FROM qt_rec_song WHERE catalog_active=TRUE AND rule_version<? ORDER BY rule_version,id LIMIT ?",
                state.version(),
                limit);
        // Maintenance may run inside an outer transaction, retaining every song lock until commit.
        // Match the upload order, independently of DB collation and rule/version selection order.
        for (QtRecSong song : pending.stream()
                .sorted(java.util.Comparator.comparing(s -> s.getPlatform() + "\0" + s.getTrackId()))
                .toList())
            transaction().executeWithoutResult(tx -> {
                lock("song:" + song.getPlatform() + ":" + song.getTrackId());
                analyze(song.getId(), state);
            });
        return pending.size();
    }

    public long emptyTagSongCount() {
        return jdbc.queryForObject(EMPTY_TAG_COUNT_SQL, Long.class);
    }

    public ArchiveBatch archiveEmptyTagSongs(int limit) {
        RecommendContract.require(limit >= 1 && limit <= 500, "limit must be 1..500");
        return transaction().execute(status -> {
            List<QtRecSong> pending = query(QtRecSong.class, EMPTY_TAG_PENDING_SQL, limit);
            int archived = 0;
            for (QtRecSong song : pending.stream()
                    .sorted(java.util.Comparator.comparing(s -> s.getPlatform() + "\0" + s.getTrackId()))
                    .toList()) {
                lock("song:" + song.getPlatform() + ":" + song.getTrackId());
                archived += jdbc.update(EMPTY_TAG_ARCHIVE_SQL, song.getId());
            }
            return new ArchiveBatch(pending.size(), archived);
        });
    }
}
