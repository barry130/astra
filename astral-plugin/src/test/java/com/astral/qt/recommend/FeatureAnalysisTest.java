package com.astral.qt.recommend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.astral.common.exception.BusinessException;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class FeatureAnalysisTest {
    private RecommendContract.Feature report(String fields) {
        return report(fields, Instant.now());
    }

    private RecommendContract.Feature report(String fields, Instant analyzedAt) {
        return RecommendContract.JSON.readValue(
                "{\"reportId\":\"a\",\"platform\":\"qq\",\"trackId\":\"1\",\"analyzedAt\":\"" + analyzedAt + "\","
                        + fields + "}",
                RecommendContract.Feature.class);
    }

    @Test
    void uncertainBpmCannotHideAnExistingQualifiedSignal() {
        var reliable = report(
                "\"bpm\":{\"value\":124,\"source\":\"dsp\",\"score\":0.9}",
                Instant.now().minusSeconds(60));
        for (String source : List.of("dsp", "tag")) {
            var uncertain = report("\"bpm\":{\"value\":62,\"source\":\"" + source + "\",\"score\":0.1}");
            var rules = new RecommendContract.RuleState(1, RecommendContract.Rules.defaults());
            var analysis = FeatureAnalysis.aggregate(List.of(reliable, uncertain), rules);
            assertEquals(reliable.bpm(), analysis.bpm());
            assertEquals("mid", analysis.tempoBand());
            assertNull(FeatureAnalysis.aggregate(List.of(uncertain), rules).bpm());
        }
    }

    @Test
    void signalSelectionUsesSourceWeightAndConfidenceBeforeRecency() {
        var reliable = report("""
                "modelId":"ced-tiny","modelVersion":"test",
                "vocal":{"value":"vocal","source":"model","score":0.9},
                "language":{"value":"zh","source":"model","score":0.9}
                """, Instant.now().minusSeconds(60));
        var uncertain = report("""
                "vocal":{"value":"instrumental","source":"tag","score":0.1},
                "language":{"value":"en","source":"tag","score":0.1}
                """);
        for (var reports : List.of(List.of(reliable, uncertain), List.of(uncertain, reliable))) {
            reports.forEach(f -> RecommendContract.validate(f, java.util.Set.of("qq")));
            var analysis = FeatureAnalysis.aggregate(
                    reports, new RecommendContract.RuleState(1, RecommendContract.Rules.defaults()));
            assertEquals(reliable.vocal(), analysis.vocal());
            assertEquals(reliable.language(), analysis.language());
        }
    }

    @Test
    void unknownMissingEvidenceAndSilenceNeverBecomeInventedMood() {
        var empty = FeatureAnalysis.aggregate(
                List.of(), new RecommendContract.RuleState(1, RecommendContract.Rules.defaults()));
        assertNull(empty.energyScore());
        assertEquals("unknown", empty.energy());
        assertEquals("unknown", empty.mood());
        assertNull(empty.bpm());
        assertNull(empty.vocal());
    }

    @Test
    void bandMathAndSourceIsolationAreValidated() {
        for (String source : List.of("server", "manual")) {
            var f = report("\"source\":\"" + source + "\"");
            assertThrows(RuntimeException.class, () -> RecommendContract.validate(f, java.util.Set.of("qq")));
        }
        for (String style : List.of("acg", "guofeng", "instrumental")) {
            var f = report(
                    "\"style\":{\"source\":\"dsp\",\"candidates\":[{\"value\":\"" + style + "\",\"score\":0.9}]}");
            assertThrows(RuntimeException.class, () -> RecommendContract.validate(f, java.util.Set.of("qq")));
        }
        var f = report("\"vocal\":{\"value\":\"instrumental\",\"source\":\"dsp\",\"score\":0.9}");
        assertThrows(RuntimeException.class, () -> RecommendContract.validate(f, java.util.Set.of("qq")));
    }

    @Test
    void acousticReportsWithoutGenreCandidatesStillProduceListeningCharacteristics() {
        for (String style : List.of(
                "null",
                "{}",
                "{\"source\":null,\"candidates\":[]}",
                "{\"candidates\":[]}",
                "{\"source\":null,\"candidates\":null}",
                "{\"source\":\"dsp\",\"candidates\":[]}")) {
            var f = report("\"style\":" + style + "," + """
                    "featureVersion":"acoustic-v1",
                    "sample":{"offsetMs":8000,"durationMs":6400,"sampleRateHz":16000},
                    "bpm":{"value":124,"source":"dsp","score":0.8},
                    "acoustic":{"rms":0.12,"centroidHz":2300,"beatStrength":0.7,
                      "crestFactor":3.8,"flatness":0.16,"onsetRate":4}
                    """);
            RecommendContract.validate(f, java.util.Set.of("qq"));
            var analysis = FeatureAnalysis.aggregate(
                    List.of(f), new RecommendContract.RuleState(1, RecommendContract.Rules.defaults()));
            assertTrue(analysis.labels().isEmpty(), style);
            assertEquals("moderate", analysis.energy(), style);
            assertEquals("mid", analysis.tempoBand(), style);
            assertEquals(1, analysis.evidenceCount(), style);
        }
    }

    @Test
    void emptyGenreCandidatesDoNotAllowForbiddenSourcesOrUnattributedLabels() {
        for (String source : List.of("manual", "server", "text_hint", "invalid", "")) {
            var f = report("\"style\":{\"source\":\"" + source + "\",\"candidates\":[]}");
            assertThrows(BusinessException.class, () -> RecommendContract.validate(f, java.util.Set.of("qq")));
        }
        for (String source : List.of("\"source\":null,", "")) {
            var f = report("\"style\":{" + source + "\"candidates\":[{\"value\":\"rock\",\"score\":0.8}]}");
            assertThrows(BusinessException.class, () -> RecommendContract.validate(f, java.util.Set.of("qq")));
        }
    }

    @Test
    void rawAcousticDerivesEnergyButSameEngineRepeatsDoNotIncreaseConfidence() {
        var f = report("""
                "featureVersion":"acoustic-v1","modelId":"ced-tiny","modelVersion":"test",
                "sample":{"offsetMs":8000,"durationMs":6400,"sampleRateHz":16000},
                "style":{"source":"model","candidates":[{"value":"rock","score":0.8}]},
                "bpm":{"value":124,"source":"dsp","score":0.8},
                "acoustic":{"rms":0.12,"centroidHz":2300,"beatStrength":0.7,"crestFactor":3.8,"flatness":0.16,"onsetRate":4,
                  "bands":{"subBass":0.1,"bass":0.2,"lowMid":0.24,"midVocal":0.28,"highPresence":0.12,"air":0.06}}
                """);
        RecommendContract.validate(f, java.util.Set.of("qq"));
        var rules = new RecommendContract.RuleState(1, RecommendContract.Rules.defaults());
        var a = FeatureAnalysis.aggregate(List.of(f), rules);
        var b = FeatureAnalysis.aggregate(List.of(f, f, f), rules);
        assertEquals(a.labels().keySet(), b.labels().keySet());
        assertEquals(a.labels().get("rock"), b.labels().get("rock"), 1e-12);
        assertEquals(a.energyScore(), b.energyScore(), 1e-12);
        assertTrue(a.energyScore() > 0);
        assertEquals("mid", a.tempoBand());
        assertEquals("unknown", a.mood());
        assertEquals(1, b.evidenceFamilies().size());
        var bad = report(RecommendContract.json(f)
                .replaceFirst("^\\{", "")
                .replaceFirst("}$", "")
                .replace("\"air\":0.06", "\"air\":0.8"));
        assertThrows(RuntimeException.class, () -> RecommendContract.validate(bad, java.util.Set.of("qq")));
    }

    @Test
    void discogsEffNetAcceptsFifteenRootStylesButKeepsFiveStableLabels() {
        var labels = List.of(
                "blues",
                "brass-military",
                "children",
                "classical",
                "electronic",
                "folk-world-country",
                "funk-soul",
                "hip-hop",
                "jazz",
                "latin",
                "non-music",
                "pop",
                "reggae",
                "rock",
                "stage-screen");
        String candidates = labels.stream()
                .map(label -> "{\"value\":\"" + label + "\",\"score\":0.5}")
                .collect(java.util.stream.Collectors.joining(","));
        var legacyReport = report("\"modelId\":\"discogs-effnet\",\"modelVersion\":\"v1\","
                + "\"style\":{\"source\":\"model\",\"candidates\":[" + candidates + "]}");
        RecommendContract.validate(legacyReport, java.util.Set.of("qq"));
        var analysis = FeatureAnalysis.aggregate(
                List.of(legacyReport), new RecommendContract.RuleState(1, RecommendContract.Rules.defaults()));
        assertEquals(labels.subList(0, 5), List.copyOf(analysis.labels().keySet()));

        var tooMany = report("\"modelId\":\"discogs-effnet\",\"modelVersion\":\"v1\","
                + "\"style\":{\"source\":\"model\",\"candidates\":[" + candidates
                + ",{\"value\":\"metal\",\"score\":0.5}]}");
        assertThrows(BusinessException.class, () -> RecommendContract.validate(tooMany, java.util.Set.of("qq")));
    }

    @Test
    void positiveScoresBelowOldCutoffSurviveAndTopFiveAreSelectedAfterMerging() {
        var lowConfidence = report("\"modelId\":\"discogs-effnet\",\"modelVersion\":\"v1\","
                + "\"style\":{\"source\":\"model\",\"candidates\":["
                + "{\"value\":\"rock\",\"score\":0.1},"
                + "{\"value\":\"pop\",\"score\":0.12},"
                + "{\"value\":\"jazz\",\"score\":0.14},"
                + "{\"value\":\"blues\",\"score\":0.16},"
                + "{\"value\":\"latin\",\"score\":0.18}]}");
        RecommendContract.validate(lowConfidence, java.util.Set.of("qq"));
        var rules = new RecommendContract.RuleState(1, RecommendContract.Rules.defaults());
        var lowAnalysis = FeatureAnalysis.aggregate(List.of(lowConfidence), rules);
        assertEquals(
                List.of("latin", "blues", "jazz", "pop", "rock"),
                List.copyOf(lowAnalysis.labels().keySet()));

        var extra = report("""
                "style":{"source":"tag","candidates":[{"value":"reggae","score":0.7},
                  {"value":"rock","score":0.9},{"value":"electronic","score":0.4}]}
                """);
        RecommendContract.validate(extra, java.util.Set.of("qq"));
        for (var reports : List.of(List.of(lowConfidence, extra), List.of(extra, lowConfidence))) {
            var merged = FeatureAnalysis.aggregate(reports, rules);
            assertEquals(
                    List.of("reggae", "rock", "electronic", "latin", "blues"),
                    List.copyOf(merged.labels().keySet()));
        }
    }

    @Test
    void legacyZeroScoreIsAcceptedButDoesNotCreateARecommendationLabel() {
        var zeroScore = report("""
                "style":{"source":"tag","candidates":[{"value":"pop","score":0}]}
                """);
        RecommendContract.validate(zeroScore, java.util.Set.of("qq"));
        var analysis = FeatureAnalysis.aggregate(
                List.of(zeroScore), new RecommendContract.RuleState(1, RecommendContract.Rules.defaults()));
        assertTrue(analysis.labels().isEmpty());
    }

    @Test
    void imageUrlAllowsPublicHttpAndHttpsAndRejectsInternalOrMalformedUrls() {
        for (String valid : List.of(
                "https://p1.music.126.net/cover.jpg",
                "http://y.gtimg.cn/music/photo_new/T002R300x300M000abc.jpg",
                "https://8.8.8.8/cover.png")) {
            var track =
                    new RecommendContract.Track("qq", "1", "Song", List.of("Artist"), null, valid, 200000L, null, null);
            RecommendContract.validate(track, java.util.Set.of("qq"));
            var feature = report("\"picUrl\":\"" + valid + "\"");
            RecommendContract.validate(feature, java.util.Set.of("qq"));
        }
        for (String invalid : List.of(
                "https://user:pass@images.example/a.jpg",
                "http://localhost/a.jpg",
                "http://sub.localhost/a.jpg",
                "http://printer.local/a.jpg",
                "http://metadata/latest",
                "http://127.0.0.1/a.jpg",
                "http://0177.0.0.1/a.jpg",
                "http://10.0.0.1/a.jpg",
                "http://192.168.1.1/a.jpg",
                "http://169.254.169.254/latest/meta-data/",
                "http://100.64.0.1/a.jpg",
                "http://[::1]/a.jpg",
                "http://[fc00::1]/a.jpg",
                "http://[::ffff:127.0.0.1]/a.jpg",
                "file:///etc/passwd",
                "javascript:alert(1)",
                "https://images.example/a b.jpg",
                "https://images.example/a\nb.jpg")) {
            var track = new RecommendContract.Track(
                    "qq", "1", "Song", List.of("Artist"), null, invalid, 200000L, null, null);
            assertThrows(
                    BusinessException.class, () -> RecommendContract.validate(track, java.util.Set.of("qq")), invalid);
        }
    }
}
