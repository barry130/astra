package com.astral.qt.recommend;

import com.astral.qt.recommend.RecommendContract.Acoustic;
import com.astral.qt.recommend.RecommendContract.Bands;
import com.astral.qt.recommend.RecommendContract.Feature;
import com.astral.qt.recommend.RecommendContract.RuleState;
import com.astral.qt.recommend.RecommendContract.Signal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Cheap, versioned heuristics. Acoustic proximity is not a semantic embedding. */
public final class FeatureAnalysis {
    private static final int MAX_RECOMMENDATION_LABELS = 5;

    private FeatureAnalysis() {}

    public record Analysis(
            Map<String, Double> labels,
            Acoustic acoustic,
            Signal<Double> bpm,
            Signal<String> vocal,
            Signal<String> language,
            Double energyScore,
            String energy,
            String tempoBand,
            String mood,
            int ruleVersion,
            int evidenceCount,
            List<String> evidenceFamilies) {}

    public static Analysis aggregate(List<Feature> reports, RuleState state) {
        // One contribution per engine family, irrespective of the number of users/devices running it.
        Map<String, List<Feature>> families = reports.stream()
                .collect(Collectors.groupingBy(
                        RecommendContract::evidenceKey, java.util.TreeMap::new, Collectors.toList()));
        Map<String, Double> labels = new LinkedHashMap<>();
        Map<String, Double> weights = new LinkedHashMap<>();
        for (List<Feature> family : families.values()) {
            Map<String, Double> sums = new LinkedHashMap<>();
            Map<String, Double> sourceWeights = new LinkedHashMap<>();
            for (Feature f : family) {
                if (f.style() == null) continue;
                for (var c : RecommendContract.list(f.style().candidates())) {
                    sums.merge(c.value(), c.score(), Double::sum);
                    sourceWeights.merge(c.value(), weight(f.style().source()), Math::max);
                }
            }
            sums.forEach((tag, score) -> {
                double w = sourceWeights.get(tag);
                labels.merge(tag, score / family.size() * w, Double::sum);
                weights.merge(tag, w, Double::sum);
            });
        }
        labels.replaceAll((k, v) -> v / weights.get(k));
        Map<String, Double> topLabels = labels.entrySet().stream()
                .filter(entry -> entry.getValue() > 0)
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed().thenComparing(Map.Entry::getKey))
                .limit(MAX_RECOMMENDATION_LABELS)
                .collect(Collectors.toMap(
                        Map.Entry::getKey, Map.Entry::getValue, (left, right) -> left, LinkedHashMap::new));
        List<Acoustic> familyAcoustics = new ArrayList<>();
        for (List<Feature> family : families.values()) {
            var inputs = family.stream()
                    .map(Feature::acoustic)
                    .filter(java.util.Objects::nonNull)
                    .toList();
            if (!inputs.isEmpty()) familyAcoustics.add(mean(inputs));
        }
        Acoustic a = familyAcoustics.isEmpty() ? null : mean(familyAcoustics);
        Signal<Double> bpm = best(reports, Feature::bpm, state.rules().bpmConfidence());
        Signal<String> vocal = best(reports, Feature::vocal, 0);
        Signal<String> lang = best(reports, Feature::language, 0);
        var r = state.rules();
        Double energy = null;
        if (a != null) {
            double sum = 0;
            double coverage = 0;
            if (a.beatStrength() != null) {
                sum += .4 * a.beatStrength();
                coverage += .4;
            }
            if (a.onsetRate() != null) {
                sum += .3 * clamp(a.onsetRate() / r.onsetScale());
                coverage += .3;
            }
            if (a.centroidHz() != null) {
                sum += .2 * clamp((a.centroidHz() - r.centroidFloor()) / r.centroidSpan());
                coverage += .2;
            }
            if (bpm != null) {
                sum += .1 * clamp((bpm.value() - 60) / 120);
                coverage += .1;
            }
            // A bright spectrum or BPM alone is not enough to infer energy.
            if (coverage >= .6) energy = sum / coverage;
        }
        String energyBand = energy == null
                ? "unknown"
                : energy < r.calmMax() ? "calm" : energy < r.energeticMin() ? "moderate" : "energetic";
        String tempo = bpm == null ? "unknown" : bpm.value() < 90 ? "slow" : bpm.value() <= 125 ? "mid" : "fast";
        return new Analysis(
                topLabels,
                a,
                bpm,
                vocal,
                lang,
                energy,
                energyBand,
                tempo,
                "unknown",
                state.version(),
                reports.size(),
                List.copyOf(families.keySet()));
    }

    private static double weight(String source) {
        return "tag".equals(source) ? 1 : "model".equals(source) ? .7 : "dsp".equals(source) ? .3 : .15;
    }

    private static <T> Signal<T> best(
            List<Feature> reports, Function<Feature, Signal<T>> field, double minimumConfidence) {
        return reports.stream()
                .filter(f -> field.apply(f) != null
                        && field.apply(f).value() != null
                        && !"unknown".equals(field.apply(f).value())
                        && !"und".equals(field.apply(f).value())
                        && (minimumConfidence == 0
                                || (field.apply(f).score() != null
                                        && field.apply(f).score() >= minimumConfidence)))
                // Filter unusable BPM first: a newer, uncertain observation must not erase a
                // qualified one. Preserve the winning signal rather than averaging half/double beats.
                .max(Comparator.<Feature>comparingDouble(
                                f -> weight(field.apply(f).source())
                                        * (field.apply(f).score() == null
                                                ? 0
                                                : field.apply(f).score()))
                        .thenComparingDouble(f -> weight(field.apply(f).source()))
                        .thenComparingLong(f -> RecommendContract.time(f.analyzedAt())))
                .map(field)
                .orElse(null);
    }

    private static Double avg(List<Acoustic> values, Function<Acoustic, Double> field) {
        var numbers = values.stream()
                .map(field)
                .filter(java.util.Objects::nonNull)
                .mapToDouble(Double::doubleValue)
                .average();
        return numbers.isPresent() ? numbers.getAsDouble() : null;
    }

    private static Acoustic mean(List<Acoustic> a) {
        var bands = a.stream().filter(v -> v.bands() != null).toList();
        Bands b = bands.isEmpty()
                ? null
                : new Bands(
                        avg(bands, x -> x.bands().subBass()),
                        avg(bands, x -> x.bands().bass()),
                        avg(bands, x -> x.bands().lowMid()),
                        avg(bands, x -> x.bands().midVocal()),
                        avg(bands, x -> x.bands().highPresence()),
                        avg(bands, x -> x.bands().air()));
        return new Acoustic(
                avg(a, Acoustic::rms),
                avg(a, Acoustic::centroidHz),
                avg(a, Acoustic::beatStrength),
                avg(a, Acoustic::crestFactor),
                avg(a, Acoustic::flatness),
                avg(a, Acoustic::onsetRate),
                b);
    }

    public static double clamp(double n) {
        return Math.max(0, Math.min(1, n));
    }

    public static double similarity(Analysis a, Analysis b) {
        if (a == null || b == null) return 0;
        double tags = 0;
        double denom = 0;
        for (var e : a.labels().entrySet()) {
            denom += e.getValue();
            tags += Math.min(e.getValue(), b.labels().getOrDefault(e.getKey(), 0d));
        }
        double sound = acousticSimilarity(a.acoustic(), b.acoustic());
        // Language is a soft hint, never a hard exclusion (text_hint may describe only the title).
        double language = a.language() != null
                        && b.language() != null
                        && a.language().value().equals(b.language().value())
                ? .05
                : 0;
        return .65 * (denom == 0 ? 0 : tags / denom) + .3 * sound + language;
    }

    private static double acousticSimilarity(Acoustic a, Acoustic b) {
        if (a == null || b == null) return 0;
        Double[] av = {a.centroidHz(), a.beatStrength(), a.crestFactor(), a.flatness(), a.onsetRate()};
        Double[] bv = {b.centroidHz(), b.beatStrength(), b.crestFactor(), b.flatness(), b.onsetRate()};
        double[] scale = {4000, 1, 11, 1, 8};
        double distance = 0;
        int count = 0;
        for (int i = 0; i < av.length; i++)
            if (av[i] != null && bv[i] != null) {
                distance += Math.pow(clamp(Math.abs(av[i] - bv[i]) / scale[i]), 2);
                count++;
            }
        if (count < 3) return 0;
        double result = 1 - Math.sqrt(distance / count);
        if (a.bands() != null && b.bands() != null) {
            Bands x = a.bands();
            Bands y = b.bands();
            double delta = Math.abs(x.subBass() - y.subBass())
                    + Math.abs(x.bass() - y.bass())
                    + Math.abs(x.lowMid() - y.lowMid())
                    + Math.abs(x.midVocal() - y.midVocal())
                    + Math.abs(x.highPresence() - y.highPresence())
                    + Math.abs(x.air() - y.air());
            result = .7 * result + .3 * (1 - delta / 2);
        }
        return result;
    }
}
