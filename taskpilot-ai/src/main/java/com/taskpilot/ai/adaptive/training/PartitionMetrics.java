package com.taskpilot.ai.adaptive.training;

import com.taskpilot.ai.adaptive.scoring.ProjectCandidateScorer;
import com.taskpilot.ai.heuristic.HeuristicWeights;

import java.util.List;

/**
 * Exact preference-ranking metrics comparing baseline vs candidate weights on a frozen partition.
 * Reports both raw counts (numerator/denominator) and derived Top-1 / MRR figures.
 */
public record PartitionMetrics(
        int sampleCount,
        int baselineTop1Count,
        double baselineTop1Accuracy,
        double baselineMrr,
        int candidateTop1Count,
        double candidateTop1Accuracy,
        double candidateMrr,
        int top1DeltaCount,
        double top1Delta,
        double mrrDelta,
        int rankingChangedCount,
        int defaultPerformanceSampleCount
) {
    public static PartitionMetrics compute(
            List<AdaptiveTrainingSample> samples,
            HeuristicWeights baselineWeights,
            HeuristicWeights candidateWeights,
            ProjectCandidateScorer scorer) {
        if (samples == null || samples.isEmpty()) {
            return new PartitionMetrics(0, 0, 0.0, 0.0, 0, 0.0, 0.0, 0, 0.0, 0.0, 0, 0);
        }

        int n = samples.size();
        int baseTop1 = 0;
        double baseMrrSum = 0.0;
        int candTop1 = 0;
        double candMrrSum = 0.0;
        int rankingChanged = 0;
        int defaultPerfCount = 0;

        for (AdaptiveTrainingSample sample : samples) {
            List<Long> baseRanking = scorer.rank(sample.candidates(), baselineWeights);
            List<Long> candRanking = scorer.rank(sample.candidates(), candidateWeights);

            int baseRank = indexOfOrThrow(baseRanking, sample.selectedCandidateId());
            int candRank = indexOfOrThrow(candRanking, sample.selectedCandidateId());

            if (baseRank == 1) {
                baseTop1++;
            }
            baseMrrSum += 1.0 / baseRank;

            if (candRank == 1) {
                candTop1++;
            }
            candMrrSum += 1.0 / candRank;

            if (!baseRanking.equals(candRanking)) {
                rankingChanged++;
            }
            if (sample.hasDefaultPerformance()) {
                defaultPerfCount++;
            }
        }

        double baseAcc = (double) baseTop1 / n;
        double baseMrr = baseMrrSum / n;
        double candAcc = (double) candTop1 / n;
        double candMrr = candMrrSum / n;

        return new PartitionMetrics(
                n,
                baseTop1,
                baseAcc,
                baseMrr,
                candTop1,
                candAcc,
                candMrr,
                candTop1 - baseTop1,
                candAcc - baseAcc,
                candMrr - baseMrr,
                rankingChanged,
                defaultPerfCount);
    }

    private static int indexOfOrThrow(List<Long> ranking, long candidateId) {
        for (int i = 0; i < ranking.size(); i++) {
            if (ranking.get(i) == candidateId) {
                return i + 1;
            }
        }
        throw new IllegalArgumentException("Selected candidate " + candidateId + " missing from ranking");
    }
}

