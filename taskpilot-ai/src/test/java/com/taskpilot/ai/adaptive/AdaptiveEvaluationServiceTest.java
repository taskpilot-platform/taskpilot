package com.taskpilot.ai.adaptive;

import com.taskpilot.ai.adaptive.training.AdaptiveEvaluationService;
import com.taskpilot.ai.adaptive.training.AdaptiveEvaluationService.EvaluationOutcome;
import com.taskpilot.ai.adaptive.training.AdaptiveEvaluationService.EvaluationResult;
import com.taskpilot.ai.adaptive.training.AdaptiveEvaluationService.FrozenProposalSpec;
import com.taskpilot.ai.adaptive.training.AdaptiveTrainingSample;
import com.taskpilot.ai.dto.CandidateFeatureDto;
import com.taskpilot.ai.dto.RecommendationDecisionType;
import com.taskpilot.ai.heuristic.HeuristicWeights;
import com.taskpilot.ai.heuristic.NormalizedScores;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class AdaptiveEvaluationServiceTest {

    private static final HeuristicWeights BASELINE = new HeuristicWeights(0.30, 0.50, 0.20);
    private static final HeuristicWeights CANDIDATE = new HeuristicWeights(0.64, 0.16, 0.20);
    private static final Instant BASE_TIME = Instant.parse("2026-12-12T00:00:00Z");

    private final AdaptiveEvaluationService evaluationService = new AdaptiveEvaluationService();

    @Test
    void fewerThanFiveValidationSamplesRemainsWaitingValidation() {
        List<AdaptiveTrainingSample> fourSamples = new ArrayList<>();
        for (int i = 1; i <= 4; i++) {
            fourSamples.add(twoCandidateSample(i, 101L, false));
        }

        EvaluationResult res = evaluationService.evaluate(
                new FrozenProposalSpec("prop-1", BASELINE, CANDIDATE), fourSamples);

        assertThat(res.outcome()).isEqualTo(EvaluationOutcome.WAITING_VALIDATION);
        assertThat(res.validationMetrics().sampleCount()).isEqualTo(4);
        assertThat(res.limitations()).contains(AdaptiveEvaluationService.LIMITATION_EXPLORATORY_SMALL_SAMPLE);
    }

    @Test
    void passesReviewableGateWhenTop1ImprovesByAtLeastOneAndMrrDoesNotRegress() {
        // 5 validation samples where candidate gets 4/5 Top-1 and baseline gets 1/5 Top-1
        List<AdaptiveTrainingSample> samples = List.of(
                twoCandidateSample(1, 101L, true),  // candidate wins (rank 1 vs baseline rank 2), has DEFAULT perf
                twoCandidateSample(2, 101L, false), // candidate wins
                twoCandidateSample(3, 101L, false), // candidate wins
                twoCandidateSample(4, 101L, false), // candidate wins
                twoCandidateSample(5, 102L, false)  // baseline wins
        );

        EvaluationResult res = evaluationService.evaluate(
                new FrozenProposalSpec("prop-2", BASELINE, CANDIDATE), samples, true);

        assertThat(res.outcome()).isEqualTo(EvaluationOutcome.REVIEWABLE);
        assertThat(res.validationMetrics().sampleCount()).isEqualTo(5);
        assertThat(res.validationMetrics().baselineTop1Count()).isEqualTo(1);
        assertThat(res.validationMetrics().candidateTop1Count()).isEqualTo(4);
        assertThat(res.validationMetrics().top1DeltaCount()).isEqualTo(3);
        assertThat(res.validationMetrics().top1Delta()).isCloseTo(0.60, within(1e-12));
        assertThat(res.validationMetrics().baselineMrr()).isCloseTo((1.0 + 4 * 0.5) / 5.0, within(1e-12));
        assertThat(res.validationMetrics().candidateMrr()).isCloseTo((4 * 1.0 + 0.5) / 5.0, within(1e-12));
        assertThat(res.validationMetrics().mrrDelta()).isGreaterThan(0.0);
        assertThat(res.validationMetrics().rankingChangedCount()).isEqualTo(5);
        assertThat(res.validationMetrics().defaultPerformanceSampleCount()).isEqualTo(1);
        assertThat(res.limitations()).containsExactlyInAnyOrder(
                AdaptiveEvaluationService.LIMITATION_EXPLORATORY_SMALL_SAMPLE,
                AdaptiveEvaluationService.LIMITATION_DEFAULT_PERFORMANCE_PRIOR,
                AdaptiveEvaluationService.LIMITATION_HOLDOUT_REUSED);
    }

    @Test
    void tieOrCandidateEqualsBaselineReturnsNoImprovement() {
        // Tie on Top-1 (both 3/5? No, 2 candidate wins, 2 baseline wins, 1 both rank 1) -> delta=0 -> NO_IMPROVEMENT
        List<AdaptiveTrainingSample> tied = List.of(
                twoCandidateSample(1, 101L, false),
                twoCandidateSample(2, 101L, false),
                twoCandidateSample(3, 102L, false),
                twoCandidateSample(4, 102L, false),
                dominantCandidateSample(5)
        );
        EvaluationResult tieRes = evaluationService.evaluate(
                new FrozenProposalSpec("prop-tie", BASELINE, CANDIDATE), tied);
        assertThat(tieRes.outcome()).isEqualTo(EvaluationOutcome.NO_IMPROVEMENT);
        assertThat(tieRes.validationMetrics().top1DeltaCount()).isZero();

        // Candidate equals baseline -> NO_IMPROVEMENT
        EvaluationResult sameRes = evaluationService.evaluate(
                new FrozenProposalSpec("prop-same", BASELINE, BASELINE), tied);
        assertThat(sameRes.outcome()).isEqualTo(EvaluationOutcome.NO_IMPROVEMENT);
        assertThat(sameRes.candidateDiffersFromBaseline()).isFalse();
    }

    @Test
    void mrrRegressionBlocksReviewableEvenWhenTop1ImprovesByOne() {
        // 5 samples with 4 candidates each:
        // Sample 1: selected moves from rank 2 (baseline, 0.5) to rank 1 (candidate, 1.0) -> Top1 +1, MRR +0.5
        // Samples 2..5: selected moves from rank 2 (baseline, 0.5) to rank 4 (candidate, 0.25) -> Top1 +0, MRR -0.25 each (-1.0 total)
        // Net: Top1 delta = +1, MRR delta = (0.5 - 1.0)/5 = -0.10 -> MUST be NO_IMPROVEMENT!
        AdaptiveTrainingSample gainSample = twoCandidateSample(1, 101L, false);

        // For samples 2..5, construct 4 candidates where under BASELINE (0.30, 0.50, 0.20) selected (202) is rank 2,
        // and under CANDIDATE (0.64, 0.16, 0.20) selected (202) drops to rank 4!
        // Candidate 201 (top for both): fit=1.00, load=0 (norm 0.00), perf=0.90 -> base=0.48, cand=0.82 (rank 1 in both)
        // Candidate 202 (selected):     fit=0.20, load=0 (norm 0.00), perf=0.50 -> base=0.16, cand=0.228
        // Candidate 203:                fit=0.75, load=5 (norm 0.50), perf=0.50 -> base=0.075, cand=0.50
        // Candidate 204:                fit=0.80, load=5 (norm 0.50), perf=0.50 -> base=0.090, cand=0.532
        // Check BASELINE order: 201(0.48) > 202(0.16) > 204(0.09) > 203(0.075) -> selected 202 is rank 2!
        // Check CANDIDATE order: 201(0.82) > 204(0.532) > 203(0.50) > 202(0.228) -> selected 202 is rank 4!
        List<AdaptiveTrainingSample> samples = new ArrayList<>();
        samples.add(gainSample);
        for (int i = 2; i <= 5; i++) {
            samples.add(new AdaptiveTrainingSample(
                    "out-" + i, "snap-" + i, "dec-" + i, i, i, 1, 10L, 3L, "BALANCED",
                    BASE_TIME.plusSeconds(i * 60L), BASE_TIME.plusSeconds(i * 60L + 30L),
                    202L, 201L, RecommendationDecisionType.OVERRIDDEN,
                    "baseline-v1", "fp-1", NormalizedScores.PROJECT_RANKING_VERSION,
                    "normalize-v2-fixed-scale", "allowlisted-view-v3",
                    List.of(
                            new CandidateFeatureDto(201L, 1.00, 0L, 0.90, "MEASURED", true, false),
                            new CandidateFeatureDto(202L, 0.20, 0L, 0.50, "MEASURED", false, true),
                            new CandidateFeatureDto(203L, 0.75, 5L, 0.50, "MEASURED", false, false),
                            new CandidateFeatureDto(204L, 0.80, 5L, 0.50, "MEASURED", false, false)),
                    false, 4, true));
        }

        EvaluationResult res = evaluationService.evaluate(
                new FrozenProposalSpec("prop-mrr-regress", BASELINE, CANDIDATE), samples);

        assertThat(res.validationMetrics().top1DeltaCount()).isEqualTo(1);
        assertThat(res.validationMetrics().mrrDelta()).isLessThan(0.0);
        assertThat(res.outcome()).isEqualTo(EvaluationOutcome.NO_IMPROVEMENT);
        assertThat(res.gateReason()).isEqualTo("MRR_REGRESSION");
    }

    private static AdaptiveTrainingSample twoCandidateSample(int id, long selectedId, boolean defaultPerf) {
        String perfStatus = defaultPerf ? "DEFAULT" : "MEASURED";
        return new AdaptiveTrainingSample(
                "out-" + id, "snap-" + id, "dec-" + id, id, id, 1, 10L, 3L, "BALANCED",
                BASE_TIME.plusSeconds(id * 60L), BASE_TIME.plusSeconds(id * 60L + 30L),
                selectedId, 102L, RecommendationDecisionType.OVERRIDDEN,
                "baseline-v1", "fp-1", NormalizedScores.PROJECT_RANKING_VERSION,
                "normalize-v2-fixed-scale", "allowlisted-view-v3",
                List.of(
                        new CandidateFeatureDto(101L, 0.95, 5L, 0.50, perfStatus, false, selectedId == 101L),
                        new CandidateFeatureDto(102L, 0.50, 0L, 0.50, "MEASURED", true, selectedId == 102L)),
                defaultPerf, 5, true);
    }

    private static AdaptiveTrainingSample dominantCandidateSample(int id) {
        return new AdaptiveTrainingSample(
                "out-" + id, "snap-" + id, "dec-" + id, id, id, 1, 10L, 3L, "BALANCED",
                BASE_TIME.plusSeconds(id * 60L), BASE_TIME.plusSeconds(id * 60L + 30L),
                101L, 101L, RecommendationDecisionType.ACCEPTED,
                "baseline-v1", "fp-1", NormalizedScores.PROJECT_RANKING_VERSION,
                "normalize-v2-fixed-scale", "allowlisted-view-v3",
                List.of(
                        new CandidateFeatureDto(101L, 0.95, 0L, 0.80, "MEASURED", true, true),
                        new CandidateFeatureDto(102L, 0.20, 8L, 0.50, "MEASURED", false, false)),
                false, 5, true);
    }
}

