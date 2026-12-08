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
import java.util.List;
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
        return jdbc
                .queryForList(
                        "SELECT d.dict_value FROM sys_dict_data d JOIN sys_dict_type t ON t.id=d.dict_type_id "
                                + "WHERE t.dict_code=? AND t.status=1 AND d.status=1",
                        String.class,
                        RecommendContract.PLATFORM_DICTIONARY)
                .stream()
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
        QtRecSong s = song(platform, trackId);
        if (s == null) {
            s = new QtRecSong();
            s.setPlatform(platform);
            s.setTrackId(trackId);
            s.setTagsJson("[]");
            s.setPlayCount(0L);
            s.setRuleVersion(0);
            songs.insert(s);
        }
        return s;
    }

    public QtRecEvent receipt(long uid, String kind, String id) {
        return one(QtRecEvent.class, "SELECT * FROM qt_rec_event WHERE uid=? AND kind=? AND event_id=?", uid, kind, id);
    }

    public QtRecUserSong history(long uid, long songId) {
        return one(QtRecUserSong.class, "SELECT * FROM qt_rec_user_song WHERE uid=? AND song_id=?", uid, songId);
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
            int changed = jdbc.update(
                    "UPDATE qt_rec_rule SET version=version+1,payload=?,update_time=CURRENT_TIMESTAMP "
                            + "WHERE rule_key='active' AND version=?",
                    RecommendContract.json(input.rules()),
                    input.version());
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
                "SELECT payload FROM qt_rec_evidence WHERE song_id=? ORDER BY analyzed_at DESC,id DESC LIMIT 64",
                (rs, n) -> RecommendContract.JSON.readValue(rs.getString(1), RecommendContract.Feature.class),
                songId);
        var analysis = FeatureAnalysis.aggregate(reports, effective);
        jdbc.update(
                "UPDATE qt_rec_song SET analysis_json=?,tags_json=?,energy=?,tempo_band=?,rule_version=?,"
                        + "update_time=CURRENT_TIMESTAMP WHERE id=?",
                RecommendContract.json(analysis),
                RecommendContract.json(analysis.labels().keySet()),
                analysis.energy(),
                analysis.tempoBand(),
                effective.version(),
                songId);
    }

    public int reanalyze(int limit) {
        RecommendContract.require(limit >= 1 && limit <= 100, "limit must be 1..100");
        RuleState state = rules();
        List<QtRecSong> pending = query(
                QtRecSong.class,
                "SELECT * FROM qt_rec_song WHERE rule_version<? ORDER BY rule_version,id LIMIT ?",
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
}
