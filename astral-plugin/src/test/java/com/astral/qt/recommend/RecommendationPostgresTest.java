package com.astral.qt.recommend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.astral.common.util.SqlIdentifiers;
import com.astral.qt.mapper.QtRecEventMapper;
import com.astral.qt.mapper.QtRecEvidenceMapper;
import com.astral.qt.mapper.QtRecPreferenceMapper;
import com.astral.qt.mapper.QtRecResultMapper;
import com.astral.qt.mapper.QtRecRuleMapper;
import com.astral.qt.mapper.QtRecSongMapper;
import com.astral.qt.mapper.QtRecUserSongMapper;
import com.astral.qt.recommend.RecommendContract.Batch;
import com.astral.qt.recommend.RecommendContract.Feature;
import com.astral.qt.recommend.RecommendContract.Play;
import com.astral.qt.recommend.RecommendContract.Preference;
import com.astral.qt.recommend.RecommendContract.RuleState;
import com.astral.qt.recommend.RecommendContract.Rules;
import com.astral.qt.recommend.RecommendContract.Selection;
import com.astral.qt.recommend.RecommendContract.Track;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.reflection.MetaObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.JsonNode;

/** Real PG upserts, transaction rollback, concurrent duplicate delivery and shared-corpus recommendation. */
@EnabledIfSystemProperty(named = "audit.postgres.port", matches = "[0-9]+")
class RecommendationPostgresTest {
    private static final long OLD = Instant.now().minusSeconds(86400 * 3).toEpochMilli();

    private static JsonNode node(Object value) {
        return RecommendContract.JSON.valueToTree(value);
    }

    private static Play play(String id, String track, long at) {
        return new Play(
                id,
                "qq",
                track,
                Instant.ofEpochMilli(at - 60000).toString(),
                Instant.ofEpochMilli(at).toString(),
                45000L,
                240000L,
                "user_next",
                "fm",
                null);
    }

    private static Track track(String id) {
        return new Track("qq", id, "Song " + id, List.of("Artist " + id), null, null, 240000L, null, null);
    }

    private static Feature feature(String id, String track, String style, long at) {
        return new Feature(
                id,
                "qq",
                track,
                null,
                Instant.ofEpochMilli(at).toString(),
                null,
                "tag",
                null,
                null,
                null,
                new RecommendContract.Style("tag", List.of(new RecommendContract.Candidate(style, .9))),
                null,
                null,
                null,
                null,
                null);
    }

    private static Batch batch(List<JsonNode> plays, List<JsonNode> tracks, List<JsonNode> reports) {
        return new Batch(
                2,
                UUID.randomUUID().toString(),
                "test-install",
                Instant.now().toString(),
                "Asia/Shanghai",
                plays,
                tracks,
                reports);
    }

    private static Batch song(String id, String style) {
        return batch(
                List.of(node(play("play-" + id, id, OLD))),
                List.of(node(track(id))),
                List.of(node(feature("feature-" + id, id, style, OLD))));
    }

    private static Batch platformSong(String platform, String id) {
        Batch original = song(id, "rock");
        for (JsonNode value : List.of(
                original.plays().getFirst(),
                original.tracks().getFirst(),
                original.featureReports().getFirst())) {
            ((tools.jackson.databind.node.ObjectNode) value).put("platform", platform);
        }
        return original;
    }

    @Test
    void signalConfidenceMigrationRequeuesExistingAnalysisWithoutChangingRulesOrHistory() throws Exception {
        try (Fixture f = new Fixture()) {
            f.ingest.ingest(1, song("old-analysis", "rock"));
            var before = f.store.rules();
            assertEquals(before.version(), f.store.song("qq", "old-analysis").getRuleVersion());
            f.jdbc.execute(Files.readString(Path.of(
                    System.getProperty("basedir"),
                    "..",
                    "astral-server",
                    "src",
                    "main",
                    "resources",
                    "db",
                    "migration",
                    "V20261208006__qt_recommendation_signal_confidence.sql")));
            assertEquals(before.version() + 1, f.store.rules().version());
            assertEquals(before.rules(), f.store.rules().rules());
            assertEquals(1, f.store.reanalyze(100));
            assertEquals(
                    before.version() + 1, f.store.song("qq", "old-analysis").getRuleVersion());
            assertEquals(1L, f.number("SELECT sum(play_count) FROM qt_rec_user_song"));
            assertEquals(1L, f.number("SELECT count(*) FROM qt_rec_evidence"));
        }
    }

    @Test
    void topFiveMigrationRecoversLowScoringLabelsBeforeEmptyTagCleanup() throws Exception {
        try (Fixture fixture = new Fixture()) {
            var upload = song("low-score", "pop");
            var candidate = upload.featureReports().getFirst().at("/style/candidates/0");
            ((tools.jackson.databind.node.ObjectNode) candidate).put("score", .12);
            fixture.ingest.ingest(1, upload);
            var before = fixture.store.rules();
            fixture.jdbc.update("""
                    UPDATE qt_rec_song SET tags_json='[]',
                      analysis_json=jsonb_set(analysis_json::jsonb, '{labels}', '{}')::text
                    WHERE track_id='low-score'
                    """);
            assertEquals(1L, fixture.store.emptyTagSongCount());
            fixture.jdbc.execute(Files.readString(Path.of(
                    System.getProperty("basedir"),
                    "..",
                    "astral-server",
                    "src",
                    "main",
                    "resources",
                    "db",
                    "migration",
                    "V20261212001__qt_recommendation_top_five_labels.sql")));
            assertEquals(before.version() + 1, fixture.store.rules().version());
            assertEquals(before.rules(), fixture.store.rules().rules());
            assertEquals(0L, fixture.store.emptyTagSongCount());
            assertEquals(new RecommendStore.ArchiveBatch(0, 0), fixture.store.archiveEmptyTagSongs(10));
            assertEquals(1, fixture.store.reanalyze(100));
            var restored = fixture.store.song("qq", "low-score");
            assertTrue(restored.getCatalogActive());
            assertEquals("[\"pop\"]", restored.getTagsJson());
            assertEquals(.12, RecommendationService.analysis(restored).labels().get("pop"), 1e-12);
            assertEquals(0, fixture.store.reanalyze(100));
            assertEquals(1L, fixture.number("SELECT sum(play_count) FROM qt_rec_user_song"));
            assertEquals(1L, fixture.number("SELECT count(*) FROM qt_rec_evidence"));
        }
    }

    @Test
    void featureReconciliationRecoversAcousticsWithoutInventingPlaysOrExposingAnotherAccount() throws Exception {
        try (Fixture f = new Fixture()) {
            var ref = new RecommendContract.FeatureRef("qq", "cached:P2", "cached-report");
            var request = new RecommendContract.FeatureStatusRequest(List.of(ref));
            assertFalse(f.ingest.featureStatus(1, request).getFirst().qualified());
            f.ingest.ingest(
                    1,
                    batch(
                            List.of(node(play("actual-play", "cached:P2", OLD))),
                            List.of(node(track("cached:P2"))),
                            List.of()));
            assertTrue(f.ingest.featureStatus(1, request).getFirst().qualified());
            assertFalse(f.ingest.featureStatus(1, request).getFirst().received());
            assertFalse(f.ingest.featureStatus(2, request).getFirst().qualified());
            var report = new Feature(
                    "cached-report",
                    "qq",
                    "cached:P2",
                    null,
                    Instant.ofEpochMilli(OLD).toString(),
                    "acoustic-v1",
                    null,
                    null,
                    null,
                    new RecommendContract.Sample(8000, 6400, 16000),
                    new RecommendContract.Style(null, List.of()),
                    new RecommendContract.Signal<>(124d, "dsp", .9),
                    null,
                    null,
                    new RecommendContract.Acoustic(
                            .12, 2300d, .7, 3.8, .16, 2.1, new RecommendContract.Bands(.1, .2, .2, .25, .18, .07)),
                    List.of());
            var upload = batch(List.of(), List.of(), List.of(node(report)));
            assertEquals(
                    "accepted",
                    f.ingest.ingest(1, upload).featureReports().getFirst().status());
            var analysis = RecommendationService.analysis(f.store.song("qq", "cached:P2"));
            assertTrue(analysis.labels().isEmpty());
            assertNotEquals("unknown", analysis.energy());
            assertEquals("mid", analysis.tempoBand());
            assertTrue(f.ingest.featureStatus(1, request).getFirst().received());
            assertFalse(f.ingest.featureStatus(2, request).getFirst().received());
            assertEquals(
                    "duplicate",
                    f.ingest.ingest(1, upload).featureReports().getFirst().status());
            assertEquals(1, f.number("SELECT play_count FROM qt_rec_user_song WHERE uid=1"));
            var differentPart = new RecommendContract.FeatureStatusRequest(
                    List.of(new RecommendContract.FeatureRef("qq", "cached:P1", "cached-report")));
            assertFalse(f.ingest.featureStatus(1, differentPart).getFirst().received());
            f.jdbc.update("UPDATE sys_dict_data SET status=0 WHERE dict_value='qq'");
            assertFalse(f.ingest.featureStatus(1, request).getFirst().qualified());
            assertThrows(
                    RuntimeException.class,
                    () -> f.ingest.featureStatus(
                            1, new RecommendContract.FeatureStatusRequest(java.util.Collections.nCopies(101, ref))));
            assertThrows(
                    RuntimeException.class,
                    () -> f.ingest.featureStatus(1, new RecommendContract.FeatureStatusRequest(List.of())));
        }
    }

    @Test
    void anonymousListeningAggregatesAcrossInstallationsAndReturnsSharedCover() throws Exception {
        try (Fixture f = new Fixture()) {
            Batch original = song("anonymous-song", "rock");
            Track withCover = new Track(
                    "qq",
                    "anonymous-song",
                    "Song anonymous-song",
                    List.of("Artist anonymous-song"),
                    null,
                    "https://images.example/anonymous-song.jpg",
                    240000L,
                    null,
                    null);
            Batch firstBatch = new Batch(
                    original.schemaVersion(),
                    original.batchId(),
                    "anonymous-install-a",
                    original.sentAt(),
                    original.timeZone(),
                    original.plays(),
                    List.of(node(withCover)),
                    original.featureReports());

            var first = f.ingest.ingestAnonymous(firstBatch);
            assertEquals("accepted", first.plays().getFirst().status());
            assertEquals("accepted", first.featureReports().getFirst().status());
            assertEquals(1L, f.number("SELECT play_count FROM qt_rec_song WHERE track_id='anonymous-song'"));
            assertEquals(0L, f.number("SELECT count(*) FROM qt_rec_user_song"));
            assertEquals(0L, f.number("SELECT count(*) FROM qt_rec_event"));
            assertEquals(2L, f.number("SELECT count(*) FROM qt_rec_anonymous_event"));
            assertEquals(1L, f.number("SELECT count(*) FROM qt_rec_anonymous_song"));
            assertEquals(1L, f.number("SELECT count(*) FROM qt_rec_anonymous_evidence"));

            var duplicate = f.ingest.ingestAnonymous(firstBatch);
            assertEquals("duplicate", duplicate.plays().getFirst().status());
            assertEquals(1L, f.number("SELECT play_count FROM qt_rec_song WHERE track_id='anonymous-song'"));

            // Another installation cannot inject tracks/evidence without its own qualified play.
            Batch unqualifiedOtherInstall = new Batch(
                    2,
                    "anonymous-batch-unqualified",
                    "anonymous-install-b",
                    original.sentAt(),
                    original.timeZone(),
                    List.of(),
                    List.of(node(withCover)),
                    List.of(node(feature("anonymous-feature-b", "anonymous-song", "jazz", OLD + 60000))));
            var unqualifiedAck = f.ingest.ingestAnonymous(unqualifiedOtherInstall);
            assertEquals("rejected", unqualifiedAck.tracks().getFirst().status());
            assertEquals(
                    "qualified_play_required",
                    unqualifiedAck.tracks().getFirst().code());
            assertEquals("retryable", unqualifiedAck.featureReports().getFirst().status());
            assertEquals(
                    "qualified_play_required",
                    unqualifiedAck.featureReports().getFirst().code());
            assertEquals(1L, f.number("SELECT count(*) FROM qt_rec_anonymous_evidence"));

            Batch secondBatch = new Batch(
                    2,
                    "anonymous-batch-b",
                    "anonymous-install-b",
                    original.sentAt(),
                    original.timeZone(),
                    List.of(node(play("anonymous-play-b", "anonymous-song", OLD))),
                    List.of(node(withCover)),
                    List.of(node(feature("anonymous-feature-b", "anonymous-song", "jazz", OLD + 60000))));
            var secondAck = f.ingest.ingestAnonymous(secondBatch);
            assertEquals("accepted", secondAck.plays().getFirst().status());
            assertEquals("accepted", secondAck.featureReports().getFirst().status());
            assertEquals(2L, f.number("SELECT play_count FROM qt_rec_song WHERE track_id='anonymous-song'"));
            assertEquals(2L, f.number("SELECT count(*) FROM qt_rec_anonymous_song"));
            assertEquals(2L, f.number("SELECT count(*) FROM qt_rec_anonymous_evidence"));
            var mergedLabels = RecommendationService.analysis(f.store.song("qq", "anonymous-song"))
                    .labels();
            assertTrue(mergedLabels.containsKey("rock"));
            assertTrue(mergedLabels.containsKey("jazz"));

            var admin = new RecommendationAdminService(f.store);
            var catalog = admin.catalog(1, 20, null, null);
            assertEquals(
                    "https://images.example/anonymous-song.jpg",
                    catalog.items().getFirst().picUrl());
            assertEquals(1, catalog.pageNum());
            assertEquals(20, catalog.pageSize());
            assertEquals(1L, catalog.total());
            var overview = admin.overview();
            assertEquals(1L, overview.songs());
            assertEquals(0L, overview.listeners());
            assertEquals(2L, overview.qualifiedPlays());
        }
    }

    @Test
    void emptyTagArchivalOnlyArchivesAnalyzedSongsDoesNotPingPongOnReplayAndReactivatesOnLabels() throws Exception {
        try (Fixture f = new Fixture()) {
            // Unanalyzed song (waiting for async feature report) must NOT be archived.
            f.ingest.ingest(
                    1,
                    batch(
                            List.of(node(play("p-unanalyzed", "unanalyzed", OLD))),
                            List.of(node(track("unanalyzed"))),
                            List.of()));
            assertEquals(0L, f.store.emptyTagSongCount());
            assertEquals(new RecommendStore.ArchiveBatch(0, 0), f.store.archiveEmptyTagSongs(10));

            // Analyzed song with empty labels IS archived.
            var emptyStyleReport = new Feature(
                    "r-empty",
                    "qq",
                    "analyzed-empty",
                    null,
                    Instant.ofEpochMilli(OLD).toString(),
                    "acoustic-v1",
                    null,
                    null,
                    null,
                    new RecommendContract.Sample(8000, 6400, 16000),
                    new RecommendContract.Style(null, List.of()),
                    new RecommendContract.Signal<>(120d, "dsp", .9),
                    null,
                    null,
                    new RecommendContract.Acoustic(.12, 2300d, .7, 3.8, .16, 2.1, null),
                    List.of());
            f.ingest.ingest(
                    1,
                    batch(
                            List.of(node(play("p-empty", "analyzed-empty", OLD))),
                            List.of(node(track("analyzed-empty"))),
                            List.of(node(emptyStyleReport))));
            assertEquals(1L, f.store.emptyTagSongCount());
            assertEquals(new RecommendStore.ArchiveBatch(1, 1), f.store.archiveEmptyTagSongs(10));
            assertEquals(0L, f.store.emptyTagSongCount());
            assertFalse(f.store.song("qq", "analyzed-empty").getCatalogActive());

            // Replaying an archived song must NOT reactivate catalog_active.
            f.ingest.ingest(
                    2, batch(List.of(node(play("p-empty-2", "analyzed-empty", OLD + 1000))), List.of(), List.of()));
            assertFalse(f.store.song("qq", "analyzed-empty").getCatalogActive());
            assertEquals(2L, f.store.song("qq", "analyzed-empty").getPlayCount());

            // Archived songs stay out of admin catalog, favorites, and reanalyze queue.
            var admin = new RecommendationAdminService(f.store);
            assertEquals(1L, admin.catalog(1, 20, null, null).total());
            f.recommend.preference(1, new Preference("qq", "analyzed-empty", "like"));
            assertTrue(f.recommend.preview(1, new Selection(null, List.of(), 10, List.of(), "heart")).items().stream()
                    .noneMatch(item -> "analyzed-empty".equals(item.trackId())));

            // Adding real labels via feature report reactivates the song automatically.
            f.ingest.ingest(
                    2,
                    batch(
                            List.of(),
                            List.of(),
                            List.of(node(feature("r-labeled", "analyzed-empty", "rock", OLD + 2000)))));
            assertTrue(f.store.song("qq", "analyzed-empty").getCatalogActive());
            assertEquals(2L, admin.catalog(1, 20, null, null).total());
        }
    }

    @Test
    void pureNonMusicIsExcludedFromRecommendationsAndAdminUsersPaginationWorks() throws Exception {
        try (Fixture f = new Fixture()) {
            f.ingest.ingest(1, song("seed-pop", "pop"));
            f.ingest.ingest(2, song("spoken-only", "non-music"));
            var mixed = new Feature(
                    "r-mixed",
                    "qq",
                    "pop-with-intro",
                    null,
                    Instant.ofEpochMilli(OLD).toString(),
                    null,
                    "model",
                    "discogs-effnet",
                    "v1",
                    null,
                    new RecommendContract.Style(
                            "model",
                            List.of(
                                    new RecommendContract.Candidate("pop", .7),
                                    new RecommendContract.Candidate("non-music", .3))),
                    null,
                    null,
                    null,
                    null,
                    null);
            f.ingest.ingest(
                    2,
                    batch(
                            List.of(node(play("p-mixed", "pop-with-intro", OLD))),
                            List.of(node(track("pop-with-intro"))),
                            List.of(node(mixed))));

            var preview = f.recommend.preview(1, new Selection(null, List.of("qq"), 10, List.of()));
            assertTrue(preview.items().stream().noneMatch(item -> "spoken-only".equals(item.trackId())));
            assertTrue(preview.items().stream().anyMatch(item -> "pop-with-intro".equals(item.trackId())));

            var admin = new RecommendationAdminService(f.store);
            assertEquals(3L, admin.catalog(1, 20, null, null).total());
            assertEquals(
                    1L,
                    admin.catalog(1, 20, null, "non-music").items().stream()
                            .filter(item -> "spoken-only".equals(item.trackId()))
                            .count());
            var allUsers = admin.users(1, 10, "");
            assertEquals(2L, allUsers.total());
            assertEquals(2, allUsers.items().size());
            var filtered = admin.users(1, 10, "bob");
            assertEquals(1L, filtered.total());
            assertEquals("2", filtered.items().getFirst().uid());
        }
    }

    @Test
    void adminEditsCatalogMetadataAndArchivesInsteadOfDeletingSharedRows() throws Exception {
        try (Fixture f = new Fixture()) {
            f.ingest.ingest(1, song("edit-me", "rock"));
            var admin = new RecommendationAdminService(f.store);
            var before = f.store.song("qq", "edit-me");
            var updated = admin.updateSong(
                    before.getId(),
                    new RecommendContract.CatalogEdit(
                            "Renamed song",
                            List.of("Artist A", "Artist B"),
                            "Remastered",
                            "https://images.example/cover.jpg",
                            210000L,
                            "live",
                            "US-ABC-26-00001"));
            assertEquals("Renamed song", updated.title());
            assertEquals(List.of("Artist A", "Artist B"), updated.artists());
            assertEquals("Remastered", updated.album());
            assertEquals(210000L, updated.durationMs());
            assertEquals("live", updated.recordingVersion());
            assertEquals("US-ABC-26-00001", updated.isrc());
            var reloaded = f.store.song("qq", "edit-me");
            assertEquals("Renamed song", reloaded.getTitle());

            assertTrue(admin.deleteSong(before.getId()));
            assertFalse(f.store.song("qq", "edit-me").getCatalogActive());
            assertEquals(0L, admin.catalog(1, 20, null, null).total());
            assertThrows(
                    RuntimeException.class,
                    () -> admin.updateSong(
                            before.getId(),
                            new RecommendContract.CatalogEdit("Gone", List.of(), null, null, null, null, null)));
            // The history and dedup ledger stay intact even though the catalog row is archived.
            assertEquals(1L, f.number("SELECT count(*) FROM qt_rec_user_song WHERE song_id=?", before.getId()));
            assertTrue(f.number("SELECT count(*) FROM qt_rec_event") > 0);
        }
    }

    @Test
    void adminEditsAndDeletesUserListeningEvidenceWithoutTouchingTheSharedCatalog() throws Exception {
        try (Fixture f = new Fixture()) {
            f.ingest.ingest(1, song("evidence", "rock"));
            var admin = new RecommendationAdminService(f.store);
            long songId = f.store.song("qq", "evidence").getId();
            var edited = admin.updateHistory(1, songId, new RecommendContract.HistoryEdit(7L, 350000L, 5L));
            assertEquals(7L, edited.plays());
            assertEquals(350000L, edited.listenedMs());
            assertEquals(5L, edited.completedCount());
            assertEquals(
                    5L, f.number("SELECT completed_count FROM qt_rec_user_song WHERE uid=1 AND song_id=?", songId));

            assertTrue(admin.deleteHistory(1, songId));
            assertEquals(0L, f.number("SELECT count(*) FROM qt_rec_user_song WHERE uid=1 AND song_id=?", songId));
            assertEquals(0L, f.number("SELECT count(*) FROM qt_rec_evidence WHERE uid=1 AND song_id=?", songId));
            assertTrue(f.store.song("qq", "evidence").getCatalogActive());
            assertThrows(
                    RuntimeException.class,
                    () -> admin.updateHistory(1, songId, new RecommendContract.HistoryEdit(1L, 1L, 0L)));
        }
    }

    @Test
    void userAnalysisPaginatesEvidenceByLastPlayedAt() throws Exception {
        try (Fixture f = new Fixture()) {
            for (int i = 0; i < 3; i++) f.ingest.ingest(1, song("history-" + i, "rock"));
            var first = f.recommend.userAnalysis(1, 1, 2);
            assertEquals(3L, first.historyTotal());
            assertEquals(1, first.historyPageNum());
            assertEquals(2, first.historyPageSize());
            assertEquals(2, first.history().size());
            var second = f.recommend.userAnalysis(1, 2, 2);
            assertEquals(1, second.history().size());
            assertTrue(second.history().stream()
                    .noneMatch(h -> first.history().stream()
                            .anyMatch(a -> a.song().songId().equals(h.song().songId()))));
            assertThrows(RuntimeException.class, () -> f.recommend.userAnalysis(1, 0, 20));
            assertThrows(RuntimeException.class, () -> f.recommend.userAnalysis(1, 1, 101));
        }
    }

    @Test
    void previewNonceMakesResultsReproducibleAndRefreshable() throws Exception {
        try (Fixture f = new Fixture()) {
            for (int i = 0; i < 12; i++) f.ingest.ingest(2, song("nonce-" + i, "rock"));
            var request = new Selection(null, List.of("qq"), 5, List.of(), "heart");
            var first = f.recommend.preview(1, request, "preview-nonce-a");
            var replay = f.recommend.preview(1, request, "preview-nonce-a");
            var refreshed = f.recommend.preview(1, request, "preview-nonce-b");
            assertEquals(first.items(), replay.items());
            assertNotEquals(first.recommendationId(), refreshed.recommendationId());
            assertNotEquals(
                    first.items().stream()
                            .map(RecommendationService.Recommended::songId)
                            .toList(),
                    refreshed.items().stream()
                            .map(RecommendationService.Recommended::songId)
                            .toList());
        }
    }

    @Test
    void platformDictionaryChangesApplyToUploadsRecommendationsAndAdminWithoutRestart() throws Exception {
        try (Fixture f = new Fixture()) {
            // No product code mentions this platform; adding dictionary data enables every entry point.
            Batch future = platformSong("future", "dynamic-song");
            var rejected = f.ingest.ingest(2, future);
            assertEquals("rejected", rejected.plays().getFirst().status());
            assertEquals("rejected", rejected.tracks().getFirst().status());
            assertEquals("rejected", rejected.featureReports().getFirst().status());
            assertEquals(0, f.number("SELECT count(*) FROM qt_rec_song"));
            f.jdbc.update("INSERT INTO sys_dict_data(dict_type_id,dict_value,status) VALUES(1,?,1)", "future");
            var accepted = f.ingest.ingest(2, future);
            assertEquals("accepted", accepted.plays().getFirst().status());
            assertEquals("accepted", accepted.tracks().getFirst().status());
            assertEquals("accepted", accepted.featureReports().getFirst().status());
            assertEquals(
                    "duplicate", f.ingest.ingest(2, future).plays().getFirst().status());
            assertEquals(
                    "rock",
                    RecommendationService.analysis(f.store.song("future", "dynamic-song"))
                            .labels()
                            .keySet()
                            .iterator()
                            .next());
            assertEquals(
                    "future",
                    f.recommend
                            .daily(1, List.of("future"), 5)
                            .items()
                            .getFirst()
                            .platform());
            assertEquals(
                    "future",
                    f.recommend.daily(1, List.of(), 5).items().getFirst().platform());
            assertEquals(
                    "future",
                    f.recommend
                            .daily(1, f.store.platforms().stream().sorted().toList(), 5)
                            .items()
                            .getFirst()
                            .platform());
            var fmInput = new Selection("dynamic-fm", List.of(), 5, List.of());
            var fm = f.recommend.fm(1, fmInput);
            assertEquals("future", fm.items().getFirst().platform());
            f.jdbc.update("INSERT INTO sys_dict_data(dict_type_id,dict_value,status) VALUES(1,?,1)", "next");
            assertEquals(fm, f.recommend.fm(1, fmInput));
            assertEquals(
                    "future",
                    f.recommend
                            .preview(1, new Selection(null, List.of("future"), 5, List.of()))
                            .items()
                            .getFirst()
                            .platform());
            var admin = new RecommendationAdminService(f.store);
            assertEquals(1, admin.catalog(1, 20, "future", null).items().size());
            f.recommend.preference(1, new Preference("future", "dynamic-song", "like"));
            f.jdbc.update("UPDATE sys_dict_data SET status=0 WHERE dict_value=?", "future");
            assertTrue(f.recommend.fm(1, fmInput).items().isEmpty());
            assertTrue(f.recommend.daily(1, List.of(), 5).items().isEmpty());
            assertThrows(RuntimeException.class, () -> f.recommend.daily(1, List.of("future"), 5));
            assertThrows(RuntimeException.class, () -> admin.catalog(1, 20, "future", null));
            assertThrows(
                    RuntimeException.class,
                    () -> f.recommend.preference(1, new Preference("future", "dynamic-song", "like")));
            assertEquals(
                    "rejected",
                    f.ingest
                            .ingest(2, platformSong("future", "disabled-song"))
                            .plays()
                            .getFirst()
                            .status());
            assertEquals(1, f.number("SELECT count(*) FROM qt_rec_song"));
            f.jdbc.update("UPDATE sys_dict_data SET status=0");
            assertTrue(f.recommend.daily(3, List.of(), 5).items().isEmpty());
            assertTrue(f.recommend
                    .fm(3, new Selection("empty", List.of(), 5, List.of()))
                    .items()
                    .isEmpty());
        }
    }

    @Test
    void partialAcknowledgmentsDurableDedupConflictAndAccountIsolation() throws Exception {
        try (Fixture f = new Fixture()) {
            JsonNode bad = RecommendContract.JSON.readTree("{\"reportId\":\"bad\",\"acoustic\":\"wrong\"}");
            Batch b = batch(List.of(node(play("first", "a", OLD))), List.of(node(track("a"))), List.of(bad));
            var first = f.ingest.ingest(1, b);
            assertEquals("accepted", first.plays().getFirst().status());
            assertEquals("rejected", first.featureReports().getFirst().status());
            assertEquals("duplicate", f.ingest.ingest(1, b).plays().getFirst().status());
            var conflict = f.ingest.ingest(1, batch(List.of(node(play("first", "b", OLD))), List.of(), List.of()));
            assertEquals("id_conflict", conflict.plays().getFirst().code());
            assertNull(f.store.song("qq", "b"));
            f.ingest.ingest(1, batch(List.of(node(play("second", "a", OLD + 100000))), List.of(), List.of()));
            f.ingest.ingest(2, b);
            assertEquals(3, f.number("SELECT sum(play_count) FROM qt_rec_user_song"));
            assertEquals(3, f.number("SELECT play_count FROM qt_rec_song"));
            assertEquals(90000, f.number("SELECT listened_ms FROM qt_rec_user_song WHERE uid=1"));
            assertEquals(3, f.number("SELECT count(*) FROM qt_rec_event"));
            assertEquals(
                    "Artist a",
                    RecommendationService.view(f.store.song("qq", "a"))
                            .artists()
                            .getFirst());
            var repeated = f.ingest.ingest(
                    1,
                    batch(
                            List.of(
                                    node(play("same-batch", "a", OLD)),
                                    node(play("same-batch", "a", OLD)),
                                    node(play("same-batch", "never-qualified", OLD))),
                            List.of(),
                            List.of()));
            assertEquals(
                    List.of("accepted", "duplicate", "rejected"),
                    repeated.plays().stream().map(RecommendContract.Ack::status).toList());
            assertNull(f.store.song("qq", "never-qualified"));
            assertEquals(4, f.number("SELECT sum(play_count) FROM qt_rec_user_song"));
        }
    }

    @Test
    void delayedReportsCannotCreateUnheardSongsAndKeepOnlyLatestEvidence() throws Exception {
        try (Fixture f = new Fixture()) {
            Batch report = batch(List.of(), List.of(), List.of(node(feature("r1", "a", "rock", OLD))));
            assertEquals(
                    "retryable",
                    f.ingest.ingest(1, report).featureReports().getFirst().status());
            assertEquals(0, f.number("SELECT count(*) FROM qt_rec_song"));
            f.ingest.ingest(1, song("a", "pop"));
            assertEquals(
                    "accepted",
                    f.ingest.ingest(1, report).featureReports().getFirst().status());
            f.ingest.ingest(1, batch(List.of(), List.of(), List.of(node(feature("r2", "a", "jazz", OLD + 1000)))));
            assertEquals(1, f.number("SELECT count(*) FROM qt_rec_evidence"));
            var a = RecommendationService.analysis(f.store.song("qq", "a"));
            assertEquals(List.of("jazz"), a.labels().keySet().stream().toList());
            assertEquals("unknown", a.energy());
            assertNull(a.energyScore());
            assertEquals("unknown", a.mood());
            assertEquals(
                    "duplicate",
                    f.ingest.ingest(1, report).featureReports().getFirst().status());
            assertEquals(
                    "retryable",
                    f.ingest.ingest(2, report).featureReports().getFirst().status());
        }
    }

    @Test
    void thirtySecondBoundaryAndInvalidSelectionDoNotPolluteHistory() throws Exception {
        try (Fixture f = new Fixture()) {
            var shortPlay = (tools.jackson.databind.node.ObjectNode) node(play("short", "a", OLD));
            shortPlay.put("listenedMs", 29999);
            var qualified = (tools.jackson.databind.node.ObjectNode) node(play("qualified", "b", OLD));
            qualified.put("listenedMs", 30000);
            var result = f.ingest.ingest(1, batch(List.of(shortPlay, qualified), List.of(), List.of()));
            assertEquals("rejected", result.plays().getFirst().status());
            assertEquals("accepted", result.plays().get(1).status());
            assertNull(f.store.song("qq", "a"));
            assertEquals(1, f.number("SELECT count(*) FROM qt_rec_event"));
            assertEquals(30000, f.number("SELECT listened_ms FROM qt_rec_user_song"));
            assertThrows(
                    com.astral.common.exception.BusinessException.class,
                    () -> f.recommend.fm(1, new Selection("bad", java.util.Arrays.asList("qq", null), 10, List.of())));
        }
    }

    @Test
    void concurrentRetriesAndCrossUserSharedSongAreCountedOncePerEvent() throws Exception {
        try (Fixture f = new Fixture();
                var workers = Executors.newFixedThreadPool(4)) {
            f.store.rules();
            for (boolean reverse : List.of(false, true)) {
                String name = reverse ? "reversed" : "forward";
                Batch b = song(name, "rock");
                CountDownLatch ready = new CountDownLatch(4), start = new CountDownLatch(1);
                var futures = java.util.stream.IntStream.range(0, 4)
                        .mapToObj(i -> workers.submit(() -> {
                            ready.countDown();
                            assertTrue(start.await(10, TimeUnit.SECONDS));
                            return f.ingest.ingest((reverse ? 3 - i : i) % 2 + 1, b);
                        }))
                        .toList();
                assertTrue(ready.await(10, TimeUnit.SECONDS));
                start.countDown();
                int accepted = 0, duplicates = 0;
                for (var future : futures) {
                    var status =
                            future.get(15, TimeUnit.SECONDS).plays().getFirst().status();
                    if ("accepted".equals(status)) accepted++;
                    else if ("duplicate".equals(status)) duplicates++;
                }
                assertEquals(2, accepted);
                assertEquals(2, duplicates);
            }
            assertEquals(4, f.number("SELECT sum(play_count) FROM qt_rec_song"));
            assertEquals(4, f.number("SELECT count(*) FROM qt_rec_user_song"));
        }
    }

    @Test
    void databaseFailureRollsBackDedupAndCountsTogether() throws Exception {
        try (Fixture f = new Fixture()) {
            f.store.rules();
            f.jdbc.execute("ALTER TABLE qt_rec_user_song ADD CONSTRAINT reject_test CHECK (play_count<1)");
            Batch b = song("a", "rock");
            assertThrows(RuntimeException.class, () -> f.ingest.ingest(1, b));
            assertEquals(0, f.number("SELECT count(*) FROM qt_rec_event"));
            assertEquals(0, f.number("SELECT count(*) FROM qt_rec_song"));
            f.jdbc.execute("ALTER TABLE qt_rec_user_song DROP CONSTRAINT reject_test");
            assertEquals("accepted", f.ingest.ingest(1, b).plays().getFirst().status());
        }
    }

    @Test
    void dailyAndFmUseOtherUsersCatalogRemainStableAndRespectExplicitBlocks() throws Exception {
        try (Fixture f = new Fixture()) {
            f.ingest.ingest(1, song("seed", "rock"));
            for (int i = 0; i < 15; i++) f.ingest.ingest(2, song("other" + i, i < 10 ? "rock" : "classical"));
            var daily = f.recommend.daily(1, List.of("qq"), 6);
            assertEquals(6, daily.items().size());
            assertFalse(daily.coldStart());
            assertTrue(daily.items().stream().anyMatch(s -> s.trackId().startsWith("other")));
            assertEquals(daily, f.recommend.daily(1, List.of("qq"), 6));
            var blocked = daily.items().getFirst();
            f.recommend.preference(1, new Preference(blocked.platform(), blocked.trackId(), "block"));
            assertFalse(f.recommend.daily(1, List.of("qq"), 6).items().stream()
                    .anyMatch(s -> s.songId().equals(blocked.songId())));
            var fmRequest = new Selection("req1", List.of("qq"), 4, List.of());
            var fm = f.recommend.fm(1, fmRequest);
            assertEquals(fm, f.recommend.fm(1, fmRequest));
            assertThrows(
                    RuntimeException.class,
                    () -> f.recommend.fm(1, new Selection("req1", List.of("qq"), 5, List.of())));
            var next = f.recommend.fm(1, new Selection("req2", List.of("qq"), 4, List.of()));
            assertTrue(next.items().stream()
                    .noneMatch(s -> fm.items().stream().anyMatch(p -> s.songId().equals(p.songId()))));
            assertEquals(0, f.recommend.daily(1, List.of("wyy"), 6).items().size());
            long snapshots = f.number("SELECT count(*) FROM qt_rec_result");
            f.recommend.preview(1, new Selection(null, List.of(), 6, List.of()));
            assertEquals(snapshots, f.number("SELECT count(*) FROM qt_rec_result"));
            assertTrue(f.recommend.daily(3, List.of("qq"), 5).coldStart());
        }
    }

    @Test
    void rulesUseOptimisticVersionAndReanalyzeWithoutRewritingRawEvidence() throws Exception {
        try (Fixture f = new Fixture()) {
            f.ingest.ingest(1, song("seed", "rock"));
            String raw = f.jdbc.queryForObject("SELECT payload FROM qt_rec_evidence", String.class);
            RuleState old = f.store.rules();
            RuleState next = f.store.saveRules(new RuleState(old.version(), new Rules(.3, .7, .4, 900, 3000, 7, 60)));
            assertNotEquals(old.version(), next.version());
            assertThrows(RuntimeException.class, () -> f.store.saveRules(old));
            assertEquals(1, f.store.reanalyze(10));
            assertEquals(0, f.store.reanalyze(10));
            assertEquals(
                    next.version(),
                    RecommendationService.analysis(f.store.song("qq", "seed")).ruleVersion());
            // A request holding an older rule snapshot must not downgrade a newly analyzed song.
            f.store.transaction().executeWithoutResult(tx -> {
                f.store.lock("song:qq:seed");
                f.store.analyze(f.store.song("qq", "seed").getId(), old);
            });
            assertEquals(
                    next.version(),
                    RecommendationService.analysis(f.store.song("qq", "seed")).ruleVersion());
            assertEquals(raw, f.jdbc.queryForObject("SELECT payload FROM qt_rec_evidence", String.class));
        }
    }

    @Test
    void heartUsesFavoritesAsTasteSignalsWithoutInventingListensAndHonorsRemovalAndBlocks() throws Exception {
        try (Fixture f = new Fixture()) {
            f.ingest.ingest(2, song("saved", "jazz"));
            f.ingest.ingest(2, song("similar", "jazz"));
            f.ingest.ingest(2, song("deleted", "classical"));
            f.jdbc.update("INSERT INTO qt_like_song(uid,platform,sid) VALUES(1,'qq','saved'),(1,'qq','saved')");
            f.jdbc.update(
                    "INSERT INTO qt_like_song(uid,platform,sid,deleted_at) VALUES(1,'qq','deleted',CURRENT_TIMESTAMP)");
            var request = new Selection(null, List.of(), 3, List.of(), "heart");
            var heart = f.recommend.preview(1, request);
            assertEquals(3, heart.items().size());
            assertTrue(heart.items().stream().anyMatch(item -> item.trackId().equals("saved")));
            assertTrue(heart.items().stream().noneMatch(item -> item.reason().equals("favorite")));
            assertEquals("taste", heart.items().getFirst().reason());
            assertFalse(heart.coldStart());
            assertEquals(1, f.recommend.userAnalysis(1).sampledSongs());
            assertEquals(0, f.number("SELECT count(*) FROM qt_rec_user_song WHERE uid=1"));
            f.jdbc.update("UPDATE qt_like_song SET deleted_at=CURRENT_TIMESTAMP WHERE sid='saved'");
            assertTrue(f.recommend.preview(1, request).coldStart());
            assertEquals(0, f.recommend.userAnalysis(1).sampledSongs());
            f.recommend.preference(1, new Preference("qq", "saved", "like"));
            assertEquals(
                    "taste", f.recommend.preview(1, request).items().getFirst().reason());
            assertTrue(f.recommend.userAnalysis(1).interests().containsKey("jazz"));
            f.jdbc.update("UPDATE qt_like_song SET deleted_at=NULL WHERE sid='saved'");
            f.recommend.preference(1, new Preference("qq", "saved", "block"));
            assertTrue(f.recommend.preview(1, request).items().stream()
                    .noneMatch(s -> s.trackId().equals("saved")));
            assertEquals(0, f.recommend.userAnalysis(1).sampledSongs());
        }
    }

    @Test
    void recentPlaysAndFavoritesRemainEligibleFromTheActiveSharedCatalog() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.ingest.ingest(1, song("recent", "rock"));
            fixture.ingest.ingest(2, song("shared", "rock"));
            fixture.ingest.ingest(2, song("archived", "rock"));
            fixture.jdbc.update("UPDATE qt_rec_song SET catalog_active=FALSE WHERE track_id='archived'");
            fixture.jdbc.update(
                    "UPDATE qt_rec_user_song SET last_played_at=? WHERE uid=1",
                    Instant.now().toEpochMilli());
            fixture.jdbc.update("""
                    INSERT INTO qt_like_song(uid,platform,sid)
                    VALUES (1,'qq','recent'),(1,'qq','archived'),(1,'qq','private-only')
                    """);
            var request = new Selection("shared-pool", List.of("qq"), 5, List.of(), "heart");
            for (var result : List.of(
                    fixture.recommend.daily(1, List.of("qq"), 5),
                    fixture.recommend.fm(1, request),
                    fixture.recommend.preview(1, request, "shared-pool"),
                    fixture.recommend.preview(1, new Selection(null, List.of(), 5, List.of(), "familiar")))) {
                assertEquals(
                        List.of("recent", "shared"),
                        result.items().stream()
                                .map(RecommendationService.Recommended::trackId)
                                .sorted()
                                .toList());
            }
            assertTrue(fixture.recommend
                    .fm(1, new Selection("next", List.of(), 5, List.of()))
                    .items()
                    .isEmpty());
        }
    }

    @Test
    void heartPrefersTheDominantStyleWhenBothNewSongsMatchAnInterest() throws Exception {
        try (Fixture fixture = new Fixture()) {
            for (int index = 0; index < 8; index++) fixture.ingest.ingest(1, song("rock-" + index, "rock"));
            fixture.ingest.ingest(1, song("jazz", "jazz"));
            fixture.ingest.ingest(2, song("new-jazz", "jazz"));
            fixture.ingest.ingest(2, song("new-rock", "rock"));
            var daily = fixture.recommend.daily(1, List.of("qq"), 20);
            assertEquals(
                    List.of("new-rock", "new-jazz"),
                    daily.items().stream()
                            .map(RecommendationService.Recommended::trackId)
                            .filter(track -> track.startsWith("new-"))
                            .toList());
        }
    }

    @Test
    void familiarRecallsFrequentArtistsAndTasteControlsArtistDiversity() throws Exception {
        try (Fixture f = new Fixture()) {
            f.ingest.ingest(1, song("seed", "rock"));
            f.jdbc.update("UPDATE qt_rec_song SET artists_json='[\" AC/DC \" ]'");
            f.jdbc.update(
                    "UPDATE qt_rec_user_song SET play_count=30,last_played_at=?",
                    Instant.now().toEpochMilli());
            for (int i = 0; i < 8; i++) {
                String trackId = "band-%d".formatted(i);
                f.ingest.ingest(2, song(trackId, "rock"));
                f.jdbc.update("UPDATE qt_rec_song SET artists_json=? WHERE track_id=?", "[\"ac/dc\"]", trackId);
                f.ingest.ingest(2, song("stranger-" + i, "rock"));
            }
            var familiar = f.recommend.preview(1, new Selection(null, List.of(), 6, List.of(), "familiar"));
            assertEquals("familiar_artist", familiar.items().getFirst().reason());
            assertEquals(
                    4,
                    familiar.items().stream()
                            .filter(item -> item.artists().stream()
                                    .anyMatch(artist -> artist.trim().equalsIgnoreCase("ac/dc")))
                            .count());
            assertEquals(6, familiar.items().size());
            var heart = f.recommend.preview(1, new Selection(null, List.of(), 10, List.of(), "heart"));
            assertEquals(
                    2,
                    heart.items().stream()
                            .filter(item -> item.artists().stream()
                                    .anyMatch(artist -> artist.trim().equalsIgnoreCase("ac/dc")))
                            .count());
            var explore = f.recommend.preview(1, new Selection(null, List.of(), 10, List.of(), "explore"));
            assertTrue(explore.items().stream().allMatch(s -> s.trackId().startsWith("stranger-")));
            assertEquals(8, explore.items().size());
        }
    }

    @Test
    void exploreChecksEntireHistoryBeforeRecallLimitsAndRechecksCachedDiscoveries() throws Exception {
        try (Fixture f = new Fixture()) {
            // Old rare artist is outside BOTH the recent 1000 and high-frequency 200 profile samples.
            f.jdbc.update("""
                    INSERT INTO qt_rec_song(id,platform,track_id,title,artists_json,play_count)
                    SELECT 2000000+i,'qq','history-'||i,'History '||i,
                           CASE WHEN i=0 THEN '["Old artist"]' ELSE '["Frequent artist"]' END,2
                    FROM generate_series(0,1100) i
                    """);
            f.jdbc.update("""
                    INSERT INTO qt_rec_user_song(id,uid,song_id,play_count,first_played_at,last_played_at)
                    SELECT 3000000+i,1,2000000+i,CASE WHEN i=0 THEN 1 ELSE 2 END,?,?+i
                    FROM generate_series(0,1100) i
                    """, OLD, OLD);
            assertTrue(f.recommend.userAnalysis(1).history().stream()
                    .noneMatch(h -> h.song().trackId().equals("history-0")));
            f.ingest.ingest(2, platformSong("bd", "old-artist-new-song"));
            f.jdbc.update("UPDATE qt_rec_song SET artists_json=? WHERE platform=?", "[\" OLD ARTIST \"]", "bd");
            f.ingest.ingest(2, song("collaboration", "rock"));
            f.jdbc.update(
                    "UPDATE qt_rec_song SET artists_json='[\"New singer\",\"old artist\"]' WHERE track_id='collaboration'");
            f.ingest.ingest(2, song("missing-artist", "rock"));
            f.jdbc.update("UPDATE qt_rec_song SET artists_json=NULL WHERE track_id=?", "missing-artist");
            f.ingest.ingest(2, song("discovery", "rock"));
            f.ingest.ingest(2, song("discovery-other", "rock"));
            f.jdbc.update(
                    "UPDATE qt_rec_song SET artists_json='[\"Artist discovery\"]' WHERE track_id='discovery-other'");
            f.ingest.ingest(2, song("second-artist", "rock"));
            var daily = f.recommend.daily(1, List.of(), 10, "explore");
            assertEquals(2, daily.items().size());
            assertTrue(daily.items().stream()
                    .allMatch(s ->
                            s.trackId().startsWith("discovery") || s.trackId().equals("second-artist")));
            var first = daily.items().getFirst();
            var fmRequest = new Selection("discover", List.of(), 10, List.of(), "explore");
            var fm = f.recommend.fm(1, fmRequest);
            f.ingest.ingest(
                    1,
                    batch(
                            List.of(node(play(
                                    "heard-discovery",
                                    first.trackId(),
                                    Instant.now().toEpochMilli()))),
                            List.of(),
                            List.of()));
            var retry = f.recommend.daily(1, List.of(), 10, "explore");
            assertEquals(daily.recommendationId(), retry.recommendationId());
            assertTrue(retry.items().stream().noneMatch(s -> s.artists().equals(first.artists())));
            var fmRetry = f.recommend.fm(1, fmRequest);
            assertEquals(fm.recommendationId(), fmRetry.recommendationId());
            assertTrue(fmRetry.items().stream().noneMatch(s -> s.artists().equals(first.artists())));
        }
    }

    @Test
    void tasteIsValidatedDefaultedAndIncludedInDailyCacheAndFmIdempotency() throws Exception {
        try (Fixture f = new Fixture()) {
            for (int i = 0; i < 15; i++) f.ingest.ingest(2, song("candidate-" + i, "rock"));
            var heart = f.recommend.daily(1, List.of(), 5);
            assertEquals("heart", heart.taste());
            assertTrue(heart.coldStart());
            assertEquals(heart, f.recommend.daily(1, List.of(), 5, "heart"));
            var familiar = f.recommend.daily(1, List.of(), 5, "familiar");
            var explore = f.recommend.daily(1, List.of(), 5, "explore");
            assertNotEquals(heart.recommendationId(), familiar.recommendationId());
            assertNotEquals(heart.recommendationId(), explore.recommendationId());
            assertEquals("familiar", familiar.taste());
            assertEquals("explore", explore.taste());
            assertTrue(familiar.coldStart());
            for (String invalid : List.of("", "daily", "HEART", "other")) {
                assertThrows(RuntimeException.class, () -> f.recommend.daily(1, List.of(), 5, invalid));
                assertThrows(
                        RuntimeException.class,
                        () -> f.recommend.fm(1, new Selection("invalid", List.of(), 5, List.of(), invalid)));
                assertThrows(
                        RuntimeException.class,
                        () -> f.recommend.preview(1, new Selection(null, List.of(), 5, List.of(), invalid)));
            }
            var fm = f.recommend.fm(1, new Selection("same", List.of(), 5, List.of()));
            assertEquals(fm, f.recommend.fm(1, new Selection("same", List.of(), 5, List.of(), "heart")));
            assertThrows(
                    RuntimeException.class,
                    () -> f.recommend.fm(1, new Selection("same", List.of(), 5, List.of(), "explore")));
            assertEquals(
                    "explore",
                    f.recommend
                            .fm(1, new Selection("next", List.of(), 5, List.of(), "explore"))
                            .taste());
            f.jdbc.update("UPDATE qt_rec_song SET artists_json=?", "[]");
            assertTrue(f.recommend.daily(3, List.of(), 5, "explore").items().isEmpty());
            assertTrue(f.recommend.daily(3, List.of(), 5, "familiar").coldStart());
        }
    }

    private static final class Fixture implements AutoCloseable {
        final String schema = "qt_rec_" + UUID.randomUUID().toString().replace("-", "");
        final JdbcTemplate admin, jdbc;
        final RecommendStore store;
        final ListeningIngestionService ingest;
        final RecommendationService recommend;

        Fixture() throws Exception {
            String url = "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/"
                    + SqlIdentifiers.requireSafe(System.getProperty("audit.postgres.database", "postgres"));
            String user = System.getProperty("audit.postgres.user", "astral_audit");
            admin = new JdbcTemplate(new DriverManagerDataSource(url, user, ""));
            admin.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
            var source = new DriverManagerDataSource(url + "?currentSchema=" + schema, user, "");
            jdbc = new JdbcTemplate(source);
            jdbc.execute("CREATE TABLE sys_dict_type(id BIGINT PRIMARY KEY,dict_code TEXT,status INTEGER)");
            jdbc.execute("CREATE TABLE sys_dict_data(dict_type_id BIGINT,dict_value TEXT,status INTEGER)");
            jdbc.update("INSERT INTO sys_dict_type VALUES(1,?,1)", RecommendContract.PLATFORM_DICTIONARY);
            for (String platform : List.of("qq", "wyy", "kg", "kw", "bili", "bd")) {
                jdbc.update("INSERT INTO sys_dict_data VALUES(1,?,1)", platform);
            }
            jdbc.execute("CREATE TABLE sys_user(id BIGINT PRIMARY KEY,username TEXT)");
            jdbc.execute("INSERT INTO sys_user VALUES (1,'alice'),(2,'bob'),(3,'charlie')");
            jdbc.execute("""
                    CREATE TABLE qt_like_song(uid BIGINT,platform TEXT,sid TEXT,deleted_at TIMESTAMP,
                      updated_at TIMESTAMP,create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP)
                    """);
            String migration = Files.readString(Path.of(
                    System.getProperty("basedir"),
                    "..",
                    "astral-server",
                    "src",
                    "main",
                    "resources",
                    "db",
                    "migration",
                    "V20261208001__qt_recommendation.sql"));
            try (var c = source.getConnection();
                    var statement = c.createStatement()) {
                statement.execute(migration);
                String anonymousUploads = Files.readString(Path.of(
                        System.getProperty("basedir"),
                        "..",
                        "astral-server",
                        "src",
                        "main",
                        "resources",
                        "db",
                        "migration",
                        "V20261211001__qt_recommend_anonymous_uploads_and_covers.sql"));
                statement.execute(
                        anonymousUploads.substring(0, anonymousUploads.indexOf("DO $qt_recommend_cleanup_seed$")));
                String tastes = Files.readString(Path.of(
                        System.getProperty("basedir"),
                        "..",
                        "astral-server",
                        "src",
                        "main",
                        "resources",
                        "db",
                        "migration",
                        "V20261208004__qt_recommendation_tastes.sql"));
                // The full dictionary migration is covered by FreshDatabaseMigrationTest.
                statement.execute(tastes.substring(0, tastes.indexOf("DO $seed$")));
            }
            var config = new MybatisConfiguration();
            config.setMapUnderscoreToCamelCase(true);
            config.setEnvironment(new Environment("recommend", new SpringManagedTransactionFactory(), source));
            var global = new GlobalConfig().setDbConfig(new GlobalConfig.DbConfig());
            AtomicLong ids = new AtomicLong(1000000);
            global.setMetaObjectHandler(new MetaObjectHandler() {
                @Override
                public void insertFill(MetaObject meta) {
                    if (meta.getValue("id") == null) meta.setValue("id", ids.incrementAndGet());
                    if (meta.getValue("createTime") == null) meta.setValue("createTime", LocalDateTime.now());
                    if (meta.getValue("updateTime") == null) meta.setValue("updateTime", LocalDateTime.now());
                }

                @Override
                public void updateFill(MetaObject meta) {}
            });
            GlobalConfigUtils.setGlobalConfig(config, global);
            for (Class<?> type : List.of(
                    QtRecSongMapper.class,
                    QtRecEventMapper.class,
                    QtRecUserSongMapper.class,
                    QtRecEvidenceMapper.class,
                    QtRecResultMapper.class,
                    QtRecPreferenceMapper.class,
                    QtRecRuleMapper.class)) config.addMapper(type);
            var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
            store = new RecommendStore(
                    jdbc,
                    session.getMapper(QtRecSongMapper.class),
                    session.getMapper(QtRecEventMapper.class),
                    session.getMapper(QtRecUserSongMapper.class),
                    session.getMapper(QtRecEvidenceMapper.class),
                    session.getMapper(QtRecResultMapper.class),
                    session.getMapper(QtRecPreferenceMapper.class),
                    session.getMapper(QtRecRuleMapper.class),
                    new DataSourceTransactionManager(source));
            ingest = new ListeningIngestionService(store);
            recommend = new RecommendationService(store);
        }

        long number(String sql, Object... args) {
            return jdbc.queryForObject(sql, Long.class, args);
        }

        @Override
        public void close() {
            admin.execute(String.format("DROP SCHEMA %s CASCADE", SqlIdentifiers.requireSafe(schema)));
        }
    }
}
