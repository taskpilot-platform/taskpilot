package com.taskpilot.ai.adaptive;

import com.taskpilot.ai.adaptive.scoring.AdaptiveScope;
import com.taskpilot.ai.adaptive.scoring.ProjectCandidateScorer;
import com.taskpilot.ai.adaptive.training.AdaptiveGridSearch;
import com.taskpilot.ai.adaptive.training.AdaptiveGridSearch.SearchResult;
import com.taskpilot.ai.adaptive.training.AdaptiveGridSearch.SearchStatus;
import com.taskpilot.ai.adaptive.training.AdaptiveTrainingDataset;
import com.taskpilot.ai.adaptive.training.AdaptiveTrainingDataset.EligibilityStatus;
import com.taskpilot.ai.adaptive.training.AdaptiveTrainingSample;
import com.taskpilot.ai.dto.CandidateFeatureDto;
import com.taskpilot.ai.dto.RecommendationDecisionType;
import com.taskpilot.ai.heuristic.HeuristicConfig;
import com.taskpilot.ai.heuristic.HeuristicNormalization;
import com.taskpilot.ai.heuristic.HeuristicNormalizationConfig;
import com.taskpilot.ai.heuristic.HeuristicWeights;
import com.taskpilot.ai.heuristic.NormalizedScores;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class AdaptiveGridSearchTest {

    private static final AdaptiveScope SCOPE = AdaptiveScope.balanced(10L, 3L);
    private static final Instant CUTOFF = Instant.parse("2026-12-10T00:00:00Z");
    private static final Instant EVAL_AS_OF = Instant.parse("2026-12-15T00:00:00Z");
    private static final HeuristicNormalizationConfig BENEFIT_NORM = new HeuristicNormalizationConfig(
            HeuristicNormalization.BENCHMARK_BENEFIT,
            HeuristicNormalization.BENCHMARK_BENEFIT,
            HeuristicNormalization.BENCHMARK_BENEFIT);

    private final AdaptiveGridSearch gridSearch = new AdaptiveGridSearch();

    @Test
    void evaluatesTwentyOneAlphaPointsPlusOffGridBaselineDedupAndKeepsPerformanceFixed() {
        // Off-grid baseline: p = 0.20, remaining = 0.80, wFit = 0.30 -> alpha = 0.375 (not a multiple of 0.05) -> 22 unique points
        HeuristicConfig offGridBaseline = new HeuristicConfig(new HeuristicWeights(0.30, 0.50, 0.20), BENEFIT_NORM);
        // On-grid baseline: p = 0.20, remaining = 0.80, wFit = 0.40 -> alpha = 0.50 (k=10) -> 21 unique points
        HeuristicConfig onGridBaseline = new HeuristicConfig(new HeuristicWeights(0.40, 0.40, 0.20), BENEFIT_NORM);

        // Manager strongly prefers high skill fit even under higher load
        List<AdaptiveTrainingSample> fitPreferringTrain = buildSkillPreferringSamples(20, 1);

        SearchResult offGridRes = gridSearch.fit(dataset(fitPreferringTrain, List.of()), offGridBaseline);
        assertThat(offGridRes.status()).isEqualTo(SearchStatus.CANDIDATE_FOUND);
        assertThat(offGridRes.evaluatedCandidateCount()).isEqualTo(22);
        assertThat(offGridRes.candidateWeights().performanceWeight()).isCloseTo(0.20, within(1e-12));
        assertThat(offGridRes.candidateWeights().fitWeight()
                + offGridRes.candidateWeights().loadWeight()
                + offGridRes.candidateWeights().performanceWeight()).isCloseTo(1.0, within(1e-12));
        assertThat(offGridRes.candidateWeights().fitWeight()).isGreaterThan(offGridBaseline.weights().fitWeight());
        assertThat(offGridRes.trainMetrics().candidateTop1Count()).isEqualTo(20);
        assertThat(offGridRes.trainMetrics().baselineTop1Count()).isEqualTo(0);

        SearchResult onGridRes = gridSearch.fit(dataset(fitPreferringTrain, List.of()), onGridBaseline);
        assertThat(onGridRes.evaluatedCandidateCount()).isEqualTo(21);
        assertThat(onGridRes.candidateWeights().performanceWeight()).isCloseTo(0.20, within(1e-12));
    }

    @Test
    void validationPartitionHasZeroInfluenceOnCandidateSelectionAndIsReproducible() {
        HeuristicConfig baseline = new HeuristicConfig(new HeuristicWeights(0.30, 0.50, 0.20), BENEFIT_NORM);
        List<AdaptiveTrainingSample> train = buildSkillPreferringSamples(20, 1);

        // Adversarial validation set that strongly prefers low load (opposite of train)
        List<AdaptiveTrainingSample> oppositeValidation = buildLoadPreferringSamples(10, 100);
        // Allied validation set that strongly prefers high fit
        List<AdaptiveTrainingSample> alliedValidation = buildSkillPreferringSamples(10, 200);

        SearchResult resWithOppositeVal = gridSearch.fit(dataset(train, oppositeValidation), baseline);
        SearchResult resWithAlliedVal = gridSearch.fit(dataset(train, alliedValidation), baseline);
        SearchResult resWithEmptyVal = gridSearch.fit(dataset(train, List.of()), baseline);

        assertThat(resWithOppositeVal.candidateWeights()).isEqualTo(resWithAlliedVal.candidateWeights());
        assertThat(resWithOppositeVal.candidateWeights()).isEqualTo(resWithEmptyVal.candidateWeights());
        assertThat(resWithOppositeVal.selectedAlpha()).isEqualTo(resWithEmptyVal.selectedAlpha());
        assertThat(resWithOppositeVal.trainMetrics()).isEqualTo(resWithEmptyVal.trainMetrics());
    }

    @Test
    void tieBreakPrefersHighestTop1ThenMrrThenClosestL1ToBaselineThenLowestAlpha() {
        // Baseline already achieves 20/20 Top1 and MRR=1.0 -> L1=0 tie-break MUST keep baseline!
        HeuristicConfig baseline = new HeuristicConfig(new HeuristicWeights(0.40, 0.40, 0.20), BENEFIT_NORM);
        List<AdaptiveTrainingSample> baselinePerfect = new ArrayList<>();
        for (int i = 1; i <= 20; i++) {
            // Candidate 101 dominates candidate 102 on BOTH fit and load, so every alpha in (0,1) scores 20/20
            baselinePerfect.add(sample(i, 101L, List.of(
                    new CandidateFeatureDto(101L, 0.90, 0L, 0.60, "MEASURED", true, true),
                    new CandidateFeatureDto(102L, 0.20, 8L, 0.60, "MEASURED", false, false))));
        }

        SearchResult perfectRes = gridSearch.fit(dataset(baselinePerfect, List.of()), baseline);
        assertThat(perfectRes.status()).isEqualTo(SearchStatus.NO_IMPROVEMENT_ON_TRAIN);
        assertThat(perfectRes.candidateDiffersFromBaseline()).isFalse();
        assertThat(perfectRes.candidateWeights()).isEqualTo(baseline.weights());
        assertThat(perfectRes.l1DistanceFromBaseline()).isCloseTo(0.0, within(1e-12));

        // Symmetric L1 distance tie: baseline at alpha=0.50, both alpha=0.25 and alpha=0.75 tied?
        // Construct samples where any alpha in [0.65..1.00] achieves 20/20 while alpha=0.50 gets 0/20.
        // Closest to baseline (alpha=0.50) among [0.65..1.00] is the smallest alpha that crosses the threshold!
        List<AdaptiveTrainingSample> thresholdSamples = new ArrayList<>();
        for (int i = 1; i <= 20; i++) {
            // Candidate 101: fit=0.80, load=5 (norm=0.50), perf=0.50
            // Candidate 102: fit=0.20, load=0 (norm=0.00), perf=0.50
            // diff(101 - 102) = wFit*(0.60) - wLoad*(0.50) = 0.8 * (0.6*alpha - 0.5*(1-alpha)) = 0.8*(1.1*alpha - 0.5)
            // Positive when alpha > 0.5/1.1 = 0.4545... Wait: with baseline at alpha=0.20 (wFit=0.16, wLoad=0.64),
            // baseline picks 102 (0/20), while alpha >= 0.50 picks 101 (20/20). Closest L1 to 0.20 is alpha=0.50!
            thresholdSamples.add(sample(i, 101L, List.of(
                    new CandidateFeatureDto(101L, 0.80, 5L, 0.50, "MEASURED", false, true),
                    new CandidateFeatureDto(102L, 0.20, 0L, 0.50, "MEASURED", true, false))));
        }
        HeuristicConfig loadHeavyBaseline = new HeuristicConfig(new HeuristicWeights(0.16, 0.64, 0.20), BENEFIT_NORM);
        SearchResult thresholdRes = gridSearch.fit(dataset(thresholdSamples, List.of()), loadHeavyBaseline);
        assertThat(thresholdRes.status()).isEqualTo(SearchStatus.CANDIDATE_FOUND);
        assertThat(thresholdRes.selectedAlpha()).isCloseTo(0.50, within(1e-12));
        assertThat(thresholdRes.candidateWeights().fitWeight()).isCloseTo(0.40, within(1e-12));
        assertThat(thresholdRes.candidateWeights().loadWeight()).isCloseTo(0.40, within(1e-12));
        assertThat(thresholdRes.candidateWeights().performanceWeight()).isCloseTo(0.20, within(1e-12));
    }

    @Test
    void performanceWeightOneReturnsNoSearchSpaceAndInsufficientTrainReturnsInsufficientStatus() {
        HeuristicConfig noSpaceBaseline = new HeuristicConfig(new HeuristicWeights(0.0, 0.0, 1.0), BENEFIT_NORM);
        SearchResult noSpace = gridSearch.fit(dataset(buildSkillPreferringSamples(20, 1), List.of()), noSpaceBaseline);
        assertThat(noSpace.status()).isEqualTo(SearchStatus.NO_SEARCH_SPACE);
        assertThat(noSpace.candidateDiffersFromBaseline()).isFalse();
        assertThat(noSpace.evaluatedCandidateCount()).isZero();

        HeuristicConfig normalBaseline = new HeuristicConfig(new HeuristicWeights(0.40, 0.40, 0.20), BENEFIT_NORM);
        SearchResult insufficient = gridSearch.fit(dataset(buildSkillPreferringSamples(19, 1), List.of()), normalBaseline);
        assertThat(insufficient.status()).isEqualTo(SearchStatus.INSUFFICIENT_TRAIN_DATA);
        assertThat(insufficient.candidateDiffersFromBaseline()).isFalse();
    }

    private static List<AdaptiveTrainingSample> buildSkillPreferringSamples(int count, int startTaskId) {
        List<AdaptiveTrainingSample> samples = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            // Candidate 101: high fit (0.95), higher load (5 -> norm 0.50), same perf (0.50)
            // Candidate 102: lower fit (0.50), zero load (0 -> norm 0.00), same perf (0.50)
            // Under baseline (0.30, 0.50, 0.20): 101 -> 0.285 - 0.25 + 0.10 = 0.135; 102 -> 0.15 - 0 + 0.10 = 0.25 -> 102 wins
            // Under fit-heavy (alpha=0.80 -> 0.64, 0.16, 0.20): 101 -> 0.608 - 0.08 + 0.10 = 0.628; 102 -> 0.32 + 0.10 = 0.42 -> 101 wins
            samples.add(sample(startTaskId + i, 101L, List.of(
                    new CandidateFeatureDto(101L, 0.95, 5L, 0.50, "MEASURED", false, true),
                    new CandidateFeatureDto(102L, 0.50, 0L, 0.50, "MEASURED", true, false))));
        }
        return samples;
    }

    private static List<AdaptiveTrainingSample> buildLoadPreferringSamples(int count, int startTaskId) {
        List<AdaptiveTrainingSample> samples = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            samples.add(sample(startTaskId + i, 102L, List.of(
                    new CandidateFeatureDto(101L, 0.95, 5L, 0.50, "MEASURED", false, false),
                    new CandidateFeatureDto(102L, 0.50, 0L, 0.50, "MEASURED", true, true))));
        }
        return samples;
    }

    private static AdaptiveTrainingSample sample(int id, long selectedId, List<CandidateFeatureDto> candidates) {
        Instant at = CUTOFF.minusSeconds(3600L + id);
        return new AdaptiveTrainingSample(
                "out-" + id, "snap-" + id, "dec-" + id, id, id, 1,
                SCOPE.projectId(), SCOPE.managerId(), SCOPE.mode(),
                at, at.plusSeconds(60), selectedId, 102L, RecommendationDecisionType.OVERRIDDEN,
                "baseline-v1", "fp-1", NormalizedScores.PROJECT_RANKING_VERSION,
                "normalize-v2-fixed-scale", "allowlisted-view-v3",
                candidates, false, 5, true);
    }

    private static AdaptiveTrainingDataset dataset(
            List<AdaptiveTrainingSample> train, List<AdaptiveTrainingSample> val) {
        return new AdaptiveTrainingDataset(
                AdaptiveTrainingDataset.MANIFEST_VERSION,
                SCOPE,
                CUTOFF,
                EVAL_AS_OF,
                "fp-1",
                ProjectCandidateScorer.SCORER_VERSION,
                ProjectCandidateScorer.NORMALIZATION_VERSION,
                train,
                val,
                val.size(),
                0,
                0,
                Map.of(),
                "train-sha",
                val.size() >= 5 ? "val-sha" : null,
                "manifest-sha",
                false,
                train.size() < 20 ? EligibilityStatus.INSUFFICIENT_TRAIN_DATA
                        : (val.size() < 5 ? EligibilityStatus.WAITING_VALIDATION : EligibilityStatus.READY_FOR_EVALUATION));
    }
}

