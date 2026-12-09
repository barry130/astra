package com.astral.qt.recommend;

import com.astral.common.exception.BusinessException;
import com.astral.qt.entity.QtRecEvent;
import com.astral.qt.entity.QtRecEvidence;
import com.astral.qt.entity.QtRecSong;
import com.astral.qt.entity.QtRecUserSong;
import com.astral.qt.recommend.RecommendContract.Ack;
import com.astral.qt.recommend.RecommendContract.Batch;
import com.astral.qt.recommend.RecommendContract.BatchAck;
import com.astral.qt.recommend.RecommendContract.Feature;
import com.astral.qt.recommend.RecommendContract.Play;
import com.astral.qt.recommend.RecommendContract.Track;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

/** Valid items share one durable transaction; bad items get their own acknowledgments. */
@Service
@RequiredArgsConstructor
public class ListeningIngestionService {
    private final RecommendStore store;

    private record Item<T>(int index, String id, T value) {}

    public List<RecommendContract.FeatureStatus> featureStatus(long uid, RecommendContract.FeatureStatusRequest input) {
        return store.featureStatus(uid, input);
    }

    public BatchAck ingest(long uid, Batch batch) {
        RecommendContract.validate(batch);
        var platforms = store.platforms();
        var ruleState = store.rules();
        List<Ack> plays = new ArrayList<>();
        List<Ack> reports = new ArrayList<>();
        List<Ack> tracks = new ArrayList<>();
        var validPlays =
                parse(batch.plays(), Play.class, "eventId", p -> RecommendContract.validate(p, platforms), plays);
        var validReports = parse(
                batch.featureReports(),
                Feature.class,
                "reportId",
                f -> RecommendContract.validate(f, platforms),
                reports);
        var validTracks =
                parse(batch.tracks(), Track.class, "trackId", t -> RecommendContract.validate(t, platforms), tracks);
        return store.transaction().execute(tx -> {
            store.lockUser(uid);
            Map<String, String> batchPlayHashes = new HashMap<>();
            var pendingPlays = validPlays.stream()
                    .filter(item -> {
                        String hash = RecommendContract.hash(item.value());
                        Ack prior = duplicate(uid, "play", item.index(), item.id(), hash);
                        if (prior == null) {
                            String inBatch = batchPlayHashes.putIfAbsent(item.id(), hash);
                            if (inBatch != null) {
                                boolean same = inBatch.equals(hash);
                                prior = ack(
                                        item,
                                        same ? "duplicate" : "rejected",
                                        same ? null : "id_conflict",
                                        same ? null : "ID reused with changed payload");
                            }
                        }
                        if (prior != null) plays.add(prior);
                        return prior == null;
                    })
                    .toList();
            Map<String, String[]> keys = new TreeMap<>();
            pendingPlays.forEach(p -> keys.put(
                    key(p.value().platform(), p.value().trackId()),
                    new String[] {p.value().platform(), p.value().trackId()}));
            validTracks.forEach(p -> {
                var s = store.song(p.value().platform(), p.value().trackId());
                if (s != null && store.history(uid, s.getId()) != null)
                    keys.put(key(s.getPlatform(), s.getTrackId()), new String[] {s.getPlatform(), s.getTrackId()});
            });
            // A feature-only batch must already have qualified history. Do not create arbitrary catalog rows.
            validReports.forEach(p -> {
                var s = store.song(p.value().platform(), p.value().trackId());
                if (s != null && store.history(uid, s.getId()) != null)
                    keys.put(key(s.getPlatform(), s.getTrackId()), new String[] {s.getPlatform(), s.getTrackId()});
            });
            Map<String, QtRecSong> songs = new LinkedHashMap<>();
            keys.forEach((k, v) -> songs.put(k, store.ensureSong(v[0], v[1])));
            Map<Long, Boolean> changed = new HashMap<>();
            for (Item<Play> item : pendingPlays) {
                Play p = item.value();
                QtRecSong s = songs.get(key(p.platform(), p.trackId()));
                String hash = RecommendContract.hash(p);
                Ack existing = duplicate(uid, "play", item.index(), p.eventId(), hash);
                if (existing != null) {
                    plays.add(existing);
                    continue;
                }
                // Attribution is accepted only for a recommendation actually served to this account/song.
                String rec = verifiedRecommendation(uid, p.recommendationId(), s.getId());
                Play stored = new Play(
                        p.eventId(),
                        p.platform(),
                        p.trackId(),
                        p.startedAt(),
                        p.endedAt(),
                        p.listenedMs(),
                        p.trackDurationMs(),
                        p.endReason(),
                        p.playSource(),
                        rec);
                receipt(uid, "play", p.eventId(), hash, s.getId(), RecommendContract.json(stored));
                long time = RecommendContract.time(p.endedAt());
                QtRecUserSong h = store.history(uid, s.getId());
                long completed = "completed".equals(p.endReason()) ? 1 : 0;
                if (h == null) {
                    h = new QtRecUserSong();
                    h.setUid(uid);
                    h.setSongId(s.getId());
                    h.setPlayCount(1L);
                    h.setListenedMs(p.listenedMs());
                    h.setCompletedCount(completed);
                    h.setFirstPlayedAt(time);
                    h.setLastPlayedAt(time);
                    store.getUserSongs().insert(h);
                } else
                    store.getJdbc()
                            .update(
                                    "UPDATE qt_rec_user_song SET play_count=play_count+1,listened_ms=listened_ms+?,"
                                            + "completed_count=completed_count+?,first_played_at=LEAST(first_played_at,?),"
                                            + "last_played_at=GREATEST(last_played_at,?),update_time=CURRENT_TIMESTAMP WHERE id=?",
                                    p.listenedMs(),
                                    completed,
                                    time,
                                    time,
                                    h.getId());
                store.getJdbc()
                        .update(
                                "UPDATE qt_rec_song SET play_count=play_count+1,last_played_at=GREATEST(COALESCE(last_played_at,0),?),"
                                        + "update_time=CURRENT_TIMESTAMP WHERE id=?",
                                time,
                                s.getId());
                plays.add(ack(item, "accepted", null, null));
            }
            for (Item<Track> item : validTracks) {
                Track t = item.value();
                QtRecSong s = songs.get(key(t.platform(), t.trackId()));
                if (s == null || store.history(uid, s.getId()) == null) {
                    tracks.add(ack(item, "rejected", "qualified_play_required", "metadata needs an accepted play"));
                    continue;
                }
                // Fill gaps only: a client cannot repeatedly overwrite another user's metadata.
                store.getJdbc()
                        .update(
                                "UPDATE qt_rec_song SET title=COALESCE(title,?),artists_json=COALESCE(artists_json,?),"
                                        + "album=COALESCE(album,?),duration_ms=COALESCE(duration_ms,?),recording_version=COALESCE(recording_version,?),"
                                        + "isrc=COALESCE(isrc,?),update_time=CURRENT_TIMESTAMP WHERE id=?",
                                t.title(),
                                RecommendContract.size(t.artists()) == 0 ? null : RecommendContract.json(t.artists()),
                                t.album(),
                                t.durationMs(),
                                t.recordingVersion(),
                                t.isrc(),
                                s.getId());
                tracks.add(ack(item, "accepted", null, null));
            }
            for (Item<Feature> item : validReports) {
                Feature f = item.value();
                String hash = RecommendContract.hash(f);
                Ack existing = duplicate(uid, "feature", item.index(), f.reportId(), hash);
                if (existing != null) {
                    reports.add(existing);
                    continue;
                }
                QtRecSong s = songs.get(key(f.platform(), f.trackId()));
                if (s == null || store.history(uid, s.getId()) == null) {
                    reports.add(ack(item, "retryable", "qualified_play_required", "send the qualified play first"));
                    continue;
                }
                String family = RecommendContract.evidenceKey(f);
                long analyzed = RecommendContract.time(f.analyzedAt());
                QtRecEvidence e = store.one(
                        QtRecEvidence.class,
                        "SELECT * FROM qt_rec_evidence WHERE song_id=? AND uid=? AND evidence_key=?",
                        s.getId(),
                        uid,
                        family);
                receipt(uid, "feature", f.reportId(), hash, s.getId(), null);
                if (e == null) {
                    e = new QtRecEvidence();
                    e.setUid(uid);
                    e.setSongId(s.getId());
                    e.setEvidenceKey(family);
                    e.setAnalyzedAt(analyzed);
                    e.setPayload(RecommendContract.json(f));
                    store.getEvidence().insert(e);
                    changed.put(s.getId(), true);
                } else if (analyzed > e.getAnalyzedAt()) {
                    store.getJdbc()
                            .update(
                                    "UPDATE qt_rec_evidence SET analyzed_at=?,payload=?,update_time=CURRENT_TIMESTAMP WHERE id=?",
                                    analyzed,
                                    RecommendContract.json(f),
                                    e.getId());
                    changed.put(s.getId(), true);
                }
                reports.add(ack(item, "accepted", null, null));
            }
            changed.keySet().forEach(id -> store.analyze(id, ruleState));
            return new BatchAck(batch.batchId(), sort(plays), sort(reports), sort(tracks));
        });
    }

    private static String key(String platform, String id) {
        return platform + "\0" + id;
    }

    private static List<Ack> sort(List<Ack> items) {
        return items.stream()
                .sorted(java.util.Comparator.comparingInt(Ack::index))
                .toList();
    }

    private static <T> Ack ack(Item<T> item, String status, String code, String message) {
        return new Ack(item.index(), item.id(), status, code, message);
    }

    private static <T> List<Item<T>> parse(
            List<JsonNode> nodes, Class<T> type, String idField, Consumer<T> validate, List<Ack> acks) {
        List<Item<T>> result = new ArrayList<>();
        int index = 0;
        for (JsonNode node : RecommendContract.list(nodes)) {
            String id = node != null && node.path(idField).isString()
                    ? node.path(idField).asString()
                    : null;
            if (id != null && id.length() > 256) id = null;
            try {
                T value = RecommendContract.decode(node, type);
                validate.accept(value);
                result.add(new Item<>(index, id, value));
            } catch (BusinessException ex) {
                acks.add(new Ack(index, id, "rejected", "invalid_item", ex.getMessage()));
            }
            index++;
        }
        return result;
    }

    private Ack duplicate(long uid, String kind, int index, String id, String hash) {
        QtRecEvent prior = store.receipt(uid, kind, id);
        if (prior == null) return null;
        boolean same = hash.equals(prior.getPayloadHash());
        return new Ack(
                index,
                id,
                same ? "duplicate" : "rejected",
                same ? null : "id_conflict",
                same ? null : "ID reused with changed payload");
    }

    private void receipt(long uid, String kind, String id, String hash, long songId, String detail) {
        QtRecEvent e = new QtRecEvent();
        e.setUid(uid);
        e.setKind(kind);
        e.setEventId(id);
        e.setPayloadHash(hash);
        e.setSongId(songId);
        e.setDetails(detail);
        store.getEvents().insert(e);
    }

    private String verifiedRecommendation(long uid, String id, long songId) {
        if (id == null) return null;
        var rows = store.getJdbc()
                .queryForList(
                        "SELECT payload FROM qt_rec_result WHERE uid=? AND recommendation_id=?", String.class, uid, id);
        if (rows.isEmpty()) return null;
        JsonNode result = RecommendContract.JSON.readTree(rows.getFirst());
        for (JsonNode song : result.path("items")) if (song.path("songId").asLong() == songId) return id;
        return null;
    }
}
