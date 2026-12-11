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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

/** Valid items share one durable transaction; bad items get their own acknowledgments. */
@Service
@RequiredArgsConstructor
public class ListeningIngestionService {
    private final RecommendStore store;

    private record Item<T>(int index, String id, T value) {}

    private record PendingItem<T>(int index, String id, T value, String hash) {}

    private record ParsedBatch(
            List<Item<Play>> plays,
            List<Item<Feature>> reports,
            List<Item<Track>> tracks,
            List<Ack> playAcks,
            List<Ack> reportAcks,
            List<Ack> trackAcks) {}

    public List<RecommendContract.FeatureStatus> featureStatus(long uid, RecommendContract.FeatureStatusRequest input) {
        return store.featureStatus(uid, input);
    }

    public BatchAck ingest(long uid, Batch batch) {
        RecommendContract.require(uid > 0, "valid user required");
        RecommendContract.validate(batch);
        var platforms = store.platforms();
        var ruleState = store.rules();
        ParsedBatch parsed = parseBatch(batch, platforms);
        return store.transaction().execute(tx -> {
            store.lockUser(uid);
            List<PendingItem<Play>> pendingPlays =
                    filterPendingPlays(parsed.plays(), id -> store.receiptHash(uid, "play", id), parsed.playAcks());
            Set<String> playKeys = new HashSet<>();
            Map<String, String[]> keys = new TreeMap<>();
            pendingPlays.forEach(p -> {
                String songKey = key(p.value().platform(), p.value().trackId());
                playKeys.add(songKey);
                keys.put(songKey, new String[] {p.value().platform(), p.value().trackId()});
            });
            Set<Long> qualifiedSongs = new HashSet<>();
            // A feature-only or track-only item must already have qualified history. Do not create arbitrary catalog
            // rows.
            parsed.tracks().forEach(p -> {
                var s = store.song(p.value().platform(), p.value().trackId());
                if (s != null && store.history(uid, s.getId()) != null) {
                    qualifiedSongs.add(s.getId());
                    keys.put(key(s.getPlatform(), s.getTrackId()), new String[] {s.getPlatform(), s.getTrackId()});
                }
            });
            parsed.reports().forEach(p -> {
                var s = store.song(p.value().platform(), p.value().trackId());
                if (s != null && store.history(uid, s.getId()) != null) {
                    qualifiedSongs.add(s.getId());
                    keys.put(key(s.getPlatform(), s.getTrackId()), new String[] {s.getPlatform(), s.getTrackId()});
                }
            });
            Map<String, QtRecSong> songs = lockAndLoadSongs(keys, playKeys);
            for (PendingItem<Play> item : pendingPlays) {
                Play p = item.value();
                QtRecSong s = songs.get(key(p.platform(), p.trackId()));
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
                receipt(uid, "play", p.eventId(), item.hash(), s.getId(), RecommendContract.json(stored));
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
                } else {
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
                }
                qualifiedSongs.add(s.getId());
                incrementSongPlay(s.getId(), time);
                parsed.playAcks().add(new Ack(item.index(), item.id(), "accepted", null, null));
            }
            for (Item<Track> item : parsed.tracks()) {
                Track t = item.value();
                QtRecSong s = songs.get(key(t.platform(), t.trackId()));
                if (s == null || !qualifiedSongs.contains(s.getId())) {
                    parsed.trackAcks()
                            .add(ack(item, "rejected", "qualified_play_required", "metadata needs an accepted play"));
                    continue;
                }
                fillTrackMetadata(s, t);
                parsed.trackAcks().add(ack(item, "accepted", null, null));
            }
            Map<Long, Boolean> changed = new HashMap<>();
            Map<String, String> batchFeatureHashes = new HashMap<>();
            for (Item<Feature> item : parsed.reports()) {
                Feature f = item.value();
                String hash = RecommendContract.hash(f);
                String priorHash = batchFeatureHashes.get(f.reportId());
                if (priorHash == null) priorHash = store.receiptHash(uid, "feature", f.reportId());
                Ack existing = duplicateAck(item.index(), f.reportId(), priorHash, hash);
                if (existing != null) {
                    parsed.reportAcks().add(existing);
                    continue;
                }
                QtRecSong s = songs.get(key(f.platform(), f.trackId()));
                if (s == null || !qualifiedSongs.contains(s.getId())) {
                    parsed.reportAcks()
                            .add(ack(item, "retryable", "qualified_play_required", "send the qualified play first"));
                    continue;
                }
                fillSongPicUrl(s, f.picUrl());
                String family = RecommendContract.evidenceKey(f);
                long analyzed = RecommendContract.time(f.analyzedAt());
                QtRecEvidence e = store.one(
                        QtRecEvidence.class,
                        "SELECT * FROM qt_rec_evidence WHERE song_id=? AND uid=? AND evidence_key=?",
                        s.getId(),
                        uid,
                        family);
                receipt(uid, "feature", f.reportId(), hash, s.getId(), null);
                batchFeatureHashes.put(f.reportId(), hash);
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
                parsed.reportAcks().add(ack(item, "accepted", null, null));
            }
            changed.keySet().forEach(id -> store.analyze(id, ruleState));
            return new BatchAck(
                    batch.batchId(), sort(parsed.playAcks()), sort(parsed.reportAcks()), sort(parsed.trackAcks()));
        });
    }

    public BatchAck ingestAnonymous(Batch batch) {
        RecommendContract.validate(batch);
        var platforms = store.platforms();
        var rules = store.rules();
        ParsedBatch parsed = parseBatch(batch, platforms);
        String installationId = RecommendContract.hash(batch.installationId());
        return store.transaction().execute(tx -> {
            store.lockAnonymousInstallation(installationId);
            List<PendingItem<Play>> pendingPlays = filterPendingPlays(
                    parsed.plays(), id -> store.anonymousReceiptHash(installationId, "play", id), parsed.playAcks());

            Set<String> playKeys = new HashSet<>();
            Map<String, String[]> keys = new TreeMap<>();
            pendingPlays.forEach(item -> {
                String songKey = key(item.value().platform(), item.value().trackId());
                playKeys.add(songKey);
                keys.put(
                        songKey,
                        new String[] {item.value().platform(), item.value().trackId()});
            });
            Set<Long> qualifiedSongs = new HashSet<>();
            parsed.tracks().forEach(item -> {
                var song = store.song(item.value().platform(), item.value().trackId());
                if (song != null && store.hasAnonymousHistory(installationId, song.getId())) {
                    qualifiedSongs.add(song.getId());
                    keys.put(
                            key(song.getPlatform(), song.getTrackId()),
                            new String[] {song.getPlatform(), song.getTrackId()});
                }
            });
            parsed.reports().forEach(item -> {
                var song = store.song(item.value().platform(), item.value().trackId());
                if (song != null && store.hasAnonymousHistory(installationId, song.getId())) {
                    qualifiedSongs.add(song.getId());
                    keys.put(
                            key(song.getPlatform(), song.getTrackId()),
                            new String[] {song.getPlatform(), song.getTrackId()});
                }
            });

            Map<String, QtRecSong> songs = lockAndLoadSongs(keys, playKeys);
            for (PendingItem<Play> item : pendingPlays) {
                Play play = item.value();
                QtRecSong song = songs.get(key(play.platform(), play.trackId()));
                store.recordAnonymousReceipt(installationId, "play", play.eventId(), item.hash());
                long playedAt = RecommendContract.time(play.endedAt());
                store.recordAnonymousPlay(installationId, song.getId(), playedAt);
                qualifiedSongs.add(song.getId());
                incrementSongPlay(song.getId(), playedAt);
                parsed.playAcks().add(new Ack(item.index(), item.id(), "accepted", null, null));
            }

            for (Item<Track> item : parsed.tracks()) {
                Track track = item.value();
                QtRecSong song = songs.get(key(track.platform(), track.trackId()));
                if (song == null || !qualifiedSongs.contains(song.getId())) {
                    parsed.trackAcks()
                            .add(ack(item, "rejected", "qualified_play_required", "metadata needs an accepted play"));
                    continue;
                }
                fillTrackMetadata(song, track);
                parsed.trackAcks().add(ack(item, "accepted", null, null));
            }

            Map<Long, Boolean> changed = new HashMap<>();
            Map<String, String> batchFeatureHashes = new HashMap<>();
            for (Item<Feature> item : parsed.reports()) {
                Feature feature = item.value();
                String hash = RecommendContract.hash(feature);
                String priorHash = batchFeatureHashes.get(feature.reportId());
                if (priorHash == null) {
                    priorHash = store.anonymousReceiptHash(installationId, "feature", feature.reportId());
                }
                Ack prior = duplicateAck(item.index(), feature.reportId(), priorHash, hash);
                if (prior != null) {
                    parsed.reportAcks().add(prior);
                    continue;
                }
                QtRecSong song = songs.get(key(feature.platform(), feature.trackId()));
                if (song == null || !qualifiedSongs.contains(song.getId())) {
                    parsed.reportAcks()
                            .add(ack(item, "retryable", "qualified_play_required", "send the qualified play first"));
                    continue;
                }
                fillSongPicUrl(song, feature.picUrl());
                store.recordAnonymousReceipt(installationId, "feature", feature.reportId(), hash);
                batchFeatureHashes.put(feature.reportId(), hash);
                int updated = store.upsertAnonymousEvidence(
                        song.getId(),
                        installationId,
                        RecommendContract.evidenceKey(feature),
                        RecommendContract.time(feature.analyzedAt()),
                        RecommendContract.json(feature));
                if (updated > 0) changed.put(song.getId(), true);
                parsed.reportAcks().add(ack(item, "accepted", null, null));
            }
            changed.keySet().forEach(songId -> store.analyze(songId, rules));
            return new BatchAck(
                    batch.batchId(), sort(parsed.playAcks()), sort(parsed.reportAcks()), sort(parsed.trackAcks()));
        });
    }

    private static ParsedBatch parseBatch(Batch batch, Set<String> platforms) {
        List<Ack> playAcks = new ArrayList<>();
        List<Ack> reportAcks = new ArrayList<>();
        List<Ack> trackAcks = new ArrayList<>();
        var validPlays =
                parse(batch.plays(), Play.class, "eventId", p -> RecommendContract.validate(p, platforms), playAcks);
        var validReports = parse(
                batch.featureReports(),
                Feature.class,
                "reportId",
                f -> RecommendContract.validate(f, platforms),
                reportAcks);
        var validTracks =
                parse(batch.tracks(), Track.class, "trackId", t -> RecommendContract.validate(t, platforms), trackAcks);
        return new ParsedBatch(validPlays, validReports, validTracks, playAcks, reportAcks, trackAcks);
    }

    private static List<PendingItem<Play>> filterPendingPlays(
            List<Item<Play>> validPlays, Function<String, String> priorHashLookup, List<Ack> playAcks) {
        Map<String, String> batchHashes = new HashMap<>();
        List<PendingItem<Play>> pending = new ArrayList<>();
        for (Item<Play> item : validPlays) {
            String hash = RecommendContract.hash(item.value());
            String priorHash = batchHashes.get(item.id());
            if (priorHash == null) priorHash = priorHashLookup.apply(item.id());
            Ack duplicate = duplicateAck(item.index(), item.id(), priorHash, hash);
            if (duplicate != null) {
                playAcks.add(duplicate);
            } else {
                batchHashes.put(item.id(), hash);
                pending.add(new PendingItem<>(item.index(), item.id(), item.value(), hash));
            }
        }
        return pending;
    }

    private Map<String, QtRecSong> lockAndLoadSongs(Map<String, String[]> keys, Set<String> ensureKeys) {
        keys.values().forEach(v -> store.lock("song:" + v[0] + ":" + v[1]));
        Map<String, QtRecSong> songs = new LinkedHashMap<>();
        keys.forEach((k, v) ->
                songs.put(k, ensureKeys.contains(k) ? store.ensureSongLocked(v[0], v[1]) : store.song(v[0], v[1])));
        return songs;
    }

    private void incrementSongPlay(long songId, long playedAt) {
        store.getJdbc()
                .update(
                        "UPDATE qt_rec_song SET play_count=play_count+1,last_played_at=GREATEST(COALESCE(last_played_at,0),?),"
                                + "update_time=CURRENT_TIMESTAMP WHERE id=?",
                        playedAt,
                        songId);
    }

    private void fillTrackMetadata(QtRecSong song, Track track) {
        String artistsJson =
                RecommendContract.size(track.artists()) == 0 ? null : RecommendContract.json(track.artists());
        boolean needsUpdate = (song.getTitle() == null && track.title() != null)
                || (song.getArtistsJson() == null && artistsJson != null)
                || (song.getAlbum() == null && track.album() != null)
                || (song.getDurationMs() == null && track.durationMs() != null)
                || (song.getRecordingVersion() == null && track.recordingVersion() != null)
                || (song.getIsrc() == null && track.isrc() != null)
                || (song.getPicUrl() == null && track.picUrl() != null);
        if (!needsUpdate) return;
        // Fill gaps only: a client cannot repeatedly overwrite another user's metadata.
        store.getJdbc()
                .update(
                        "UPDATE qt_rec_song SET title=COALESCE(title,?),artists_json=COALESCE(artists_json,?),"
                                + "album=COALESCE(album,?),duration_ms=COALESCE(duration_ms,?),"
                                + "recording_version=COALESCE(recording_version,?),isrc=COALESCE(isrc,?),"
                                + "pic_url=COALESCE(pic_url,?),update_time=CURRENT_TIMESTAMP WHERE id=?",
                        track.title(),
                        artistsJson,
                        track.album(),
                        track.durationMs(),
                        track.recordingVersion(),
                        track.isrc(),
                        track.picUrl(),
                        song.getId());
        if (song.getTitle() == null && track.title() != null) song.setTitle(track.title());
        if (song.getArtistsJson() == null && artistsJson != null) song.setArtistsJson(artistsJson);
        if (song.getAlbum() == null && track.album() != null) song.setAlbum(track.album());
        if (song.getDurationMs() == null && track.durationMs() != null) song.setDurationMs(track.durationMs());
        if (song.getRecordingVersion() == null && track.recordingVersion() != null) {
            song.setRecordingVersion(track.recordingVersion());
        }
        if (song.getIsrc() == null && track.isrc() != null) song.setIsrc(track.isrc());
        if (song.getPicUrl() == null && track.picUrl() != null) song.setPicUrl(track.picUrl());
    }

    private void fillSongPicUrl(QtRecSong song, String picUrl) {
        if (picUrl == null || song.getPicUrl() != null) return;
        store.getJdbc()
                .update(
                        "UPDATE qt_rec_song SET pic_url=?,update_time=CURRENT_TIMESTAMP WHERE id=? AND pic_url IS NULL",
                        picUrl,
                        song.getId());
        song.setPicUrl(picUrl);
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

    private static Ack duplicateAck(int index, String id, String priorHash, String hash) {
        if (priorHash == null) return null;
        boolean same = hash.equals(priorHash);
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
