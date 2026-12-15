package com.taskpilot.ai.adaptive.training;

import com.taskpilot.ai.adaptive.scoring.ProjectCandidateScorer;
import com.taskpilot.ai.heuristic.HeuristicConfig;
import com.taskpilot.ai.heuristic.HeuristicNormalization;
import com.taskpilot.ai.heuristic.HeuristicNormalizationConfig;
import com.taskpilot.ai.heuristic.HeuristicWeights;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * Deterministic 1-D grid search over the Fit/Workload tradeoff while holding
 * the baseline performance weight strictly fixed.
 *
 * <p>Evaluates 21 grid values {@code alpha = k / 20.0} for {@code k = 0..20}
 * plus the exact baseline weight vector (deduplicated). Uses ONLY the frozen TRAIN
 * partition; validation data is never consulted during candidate selection.</p>
 */
@Service
public class AdaptiveGridSearch {

    public static final String ALGORITHM_VERSION = "grid-search-alpha21-v1";
    public static final int GRID_STEPS = 20;
    public static final double WEIGHT_DIFF_EPSILON = 1e-9;
    public static final double DEDUP_EPSILON = 1e-12;
    public static final double TIE_EPSILON = 1e-12;

    private final ProjectCandidateScorer scorer = new ProjectCandidateScorer();

    public enum SearchStatus {
        CANDIDATE_FOUND,
        NO_IMPROVEMENT_ON_TRAIN,
        NO_SEARCH_SPACE,
        INSUFFICIENT_TRAIN_DATA
    }

    public record SearchResult(
            SearchStatus status,
            String algorithmVersion,
            String scorerVersion,
            HeuristicWeights baselineWeights,
            HeuristicWeights candidateWeights,
            double baselineAlpha,
            double selectedAlpha,
            double l1DistanceFromBaseline,
            boolean candidateDiffersFromBaseline,
            int evaluatedCandidateCount,
            PartitionMetrics trainMetrics
    ) {
    }

    public SearchResult fit(AdaptiveTrainingDataset dataset, HeuristicConfig baseline) {
        validateBaselineConfig(baseline);
        HeuristicWeights baseWeights = baseline.weights();
        double p = baseWeights.performanceWeight();
        double remaining = 1.0 - p;

        if (remaining <= WEIGHT_DIFF_EPSILON
                || (baseWeights.fitWeight() + baseWeights.loadWeight()) <= WEIGHT_DIFF_EPSILON) {
            PartitionMetrics trainMetrics = (dataset != null && !dataset.trainSamples().isEmpty())
                    ? PartitionMetrics.compute(dataset.trainSamples(), baseWeights, baseWeights, scorer)
                    : PartitionMetrics.compute(List.of(), baseWeights, baseWeights, scorer);
            return new SearchResult(
                    SearchStatus.NO_SEARCH_SPACE,
                    ALGORITHM_VERSION,
                    ProjectCandidateScorer.SCORER_VERSION,
                    baseWeights,
                    baseWeights,
                    0.0,
                    0.0,
                    0.0,
                    false,
                    0,
                    trainMetrics);
        }

        double baselineAlpha = baseWeights.fitWeight() / remaining;

        if (dataset == null
                || dataset.truncated()
                || dataset.trainSamples().size() < AdaptiveTrainingDataset.MIN_TRAIN_SAMPLES) {
            PartitionMetrics trainMetrics = (dataset != null && !dataset.trainSamples().isEmpty())
                    ? PartitionMetrics.compute(dataset.trainSamples(), baseWeights, baseWeights, scorer)
                    : PartitionMetrics.compute(List.of(), baseWeights, baseWeights, scorer);
            return new SearchResult(
                    SearchStatus.INSUFFICIENT_TRAIN_DATA,
                    ALGORITHM_VERSION,
                    ProjectCandidateScorer.SCORER_VERSION,
                    baseWeights,
                    baseWeights,
                    baselineAlpha,
                    baselineAlpha,
                    0.0,
                    false,
                    0,
                    trainMetrics);
        }

        // Strictly read ONLY TRAIN samples — never validationSamples.
        List<AdaptiveTrainingSample> trainSamples = dataset.trainSamples();
        List<GridPoint> gridPoints = buildDeduplicatedGrid(baseWeights, p, remaining, baselineAlpha);

        EvaluatedPoint best = null;
        for (GridPoint point : gridPoints) {
            EvaluatedPoint evaluated = evaluateOnTrain(point, baseWeights, trainSamples);
            if (best == null || isStrictlyBetter(evaluated, best)) {
                best = evaluated;
            }
        }

        HeuristicWeights chosen = best.point.weights;
        double l1 = l1Distance(chosen, baseWeights);
        boolean differs = l1 > WEIGHT_DIFF_EPSILON;
        PartitionMetrics trainMetrics = PartitionMetrics.compute(trainSamples, baseWeights, chosen, scorer);

        return new SearchResult(
                differs ? SearchStatus.CANDIDATE_FOUND : SearchStatus.NO_IMPROVEMENT_ON_TRAIN,
                ALGORITHM_VERSION,
                ProjectCandidateScorer.SCORER_VERSION,
                baseWeights,
                chosen,
                baselineAlpha,
                best.point.alpha,
                l1,
                differs,
                gridPoints.size(),
                trainMetrics);
    }

    public static double l1Distance(HeuristicWeights a, HeuristicWeights b) {
        return Math.abs(a.fitWeight() - b.fitWeight())
                + Math.abs(a.loadWeight() - b.loadWeight())
                + Math.abs(a.performanceWeight() - b.performanceWeight());
    }

    private List<GridPoint> buildDeduplicatedGrid(
            HeuristicWeights baseWeights, double p, double remaining, double baselineAlpha) {
        List<GridPoint> points = new ArrayList<>(GRID_STEPS + 2);
        // Always include the exact baseline vector first so dedup preserves exact baseline floating-point values.
        points.add(new GridPoint(baselineAlpha, baseWeights));

        for (int k = 0; k <= GRID_STEPS; k++) {
            double alpha = (double) k / GRID_STEPS;
            double wFit = remaining * alpha;
            double wLoad = remaining * (1.0 - alpha);
            HeuristicWeights candidate = new HeuristicWeights(wFit, wLoad, p);
            ProjectCandidateScorer.validateWeights(candidate);
            if (Math.abs(candidate.performanceWeight() - p) > DEDUP_EPSILON) {
                throw new IllegalStateException("Performance weight drifted from fixed baseline p=" + p);
            }
            if (!containsNearDuplicate(points, candidate)) {
                points.add(new GridPoint(alpha, candidate));
            }
        }
        return points;
    }

    private boolean containsNearDuplicate(List<GridPoint> points, HeuristicWeights candidate) {
        for (GridPoint existing : points) {
            if (Math.abs(existing.weights.fitWeight() - candidate.fitWeight()) <= DEDUP_EPSILON
                    && Math.abs(existing.weights.loadWeight() - candidate.loadWeight()) <= DEDUP_EPSILON
                    && Math.abs(existing.weights.performanceWeight() - candidate.performanceWeight()) <= DEDUP_EPSILON) {
                return true;
            }
        }
        return false;
    }

    private EvaluatedPoint evaluateOnTrain(
            GridPoint point,
            HeuristicWeights baselineWeights,
            List<AdaptiveTrainingSample> trainSamples) {
        int top1Count = 0;
        double mrrSum = 0.0;
        for (AdaptiveTrainingSample sample : trainSamples) {
            int rank = scorer.rankOf(sample.candidates(), sample.selectedCandidateId(), point.weights);
            if (rank == 1) {
                top1Count++;
            }
            mrrSum += 1.0 / rank;
        }
        double mrr = mrrSum / trainSamples.size();
        double l1 = l1Distance(point.weights, baselineWeights);
        return new EvaluatedPoint(point, top1Count, mrr, l1);
    }

    /**
     * Deterministic selection comparator on TRAIN:
     * 1. Highest Top-1 count
     * 2. Highest MRR
     * 3. Smallest L1 distance to baseline (ties prefer baseline)
     * 4. Smallest alpha
     */
    private static boolean isStrictlyBetter(EvaluatedPoint candidate, EvaluatedPoint incumbent) {
        if (candidate.top1Count != incumbent.top1Count) {
            return candidate.top1Count > incumbent.top1Count;
        }
        if (Math.abs(candidate.mrr - incumbent.mrr) > TIE_EPSILON) {
            return candidate.mrr > incumbent.mrr;
        }
        if (Math.abs(candidate.l1Distance - incumbent.l1Distance) > TIE_EPSILON) {
            return candidate.l1Distance < incumbent.l1Distance;
        }
        return candidate.point.alpha < incumbent.point.alpha;
    }

    private static void validateBaselineConfig(HeuristicConfig baseline) {
        if (baseline == null || baseline.weights() == null || baseline.normalization() == null) {
            throw new IllegalArgumentException("baseline HeuristicConfig is required");
        }
        ProjectCandidateScorer.validateWeights(baseline.weights());
        HeuristicNormalizationConfig norm = baseline.normalization();
        if (norm.fit() != HeuristicNormalization.BENCHMARK_BENEFIT
                || norm.load() != HeuristicNormalization.BENCHMARK_BENEFIT
                || norm.performance() != HeuristicNormalization.BENCHMARK_BENEFIT) {
            throw new IllegalArgumentException(
                    "Adaptive batch learning requires BENCHMARK_BENEFIT normalization for all criteria");
        }
    }

    private record GridPoint(double alpha, HeuristicWeights weights) {
    }

    private record EvaluatedPoint(GridPoint point, int top1Count, double mrr, double l1Distance) {
    }
}

