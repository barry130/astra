package com.astral.qt.recommend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class FeatureAnalysisTest {
    private RecommendContract.Feature report(String fields) {
        return RecommendContract.JSON.readValue(
                "{\"reportId\":\"a\",\"platform\":\"qq\",\"trackId\":\"1\",\"analyzedAt\":\"" + Instant.now() + "\","
                        + fields + "}",
                RecommendContract.Feature.class);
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
}
