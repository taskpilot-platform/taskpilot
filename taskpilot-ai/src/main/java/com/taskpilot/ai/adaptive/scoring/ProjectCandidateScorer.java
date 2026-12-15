package com.taskpilot.ai.adaptive.scoring;

import com.taskpilot.ai.dto.CandidateFeatureDto;
import com.taskpilot.ai.heuristic.HeuristicWeights;
import com.taskpilot.ai.heuristic.NormalizedScores;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Single pure candidate scorer shared by production recommendation ranking,
 * batch grid search, and holdout evaluation.
 *
 * <p>Uses {@link NormalizedScores#forProjectTasks(double, long, double)} and exact
 * double arithmetic without rounding prior to ranking:
 * {@code score = wFit * fit - wLoad * normalized.load + wPerf * performance}.
 * Ties are broken deterministically by ascending {@code candidateId}.</p>
 */
public final class ProjectCandidateScorer {

    public static final String SCORER_VERSION = "project-candidate-scorer-v1";
    public static final String NORMALIZATION_VERSION = NormalizedScores.PROJECT_RANKING_VERSION;
    public static final double WEIGHT_SUM_TOLERANCE = 1e-6;

    private static final Comparator<ScoredCandidate> RANK_ORDER = Comparator
            .comparingDouble(ScoredCandidate::score).reversed()
            .thenComparingLong(ScoredCandidate::candidateId);

    public double score(CandidateFeatureDto candidate, HeuristicWeights weights) {
        if (candidate == null) {
            throw new IllegalArgumentException("candidate must not be null");
        }
        return score(candidate.fit(), candidate.load(), candidate.performanceInput(), weights);
    }

    public double score(double fit, long activeTaskCount, double performance, HeuristicWeights weights) {
        validateFeatures(fit, activeTaskCount, performance);
        validateWeights(weights);

        NormalizedScores normalized = NormalizedScores.forProjectTasks(fit, activeTaskCount, performance);
        double result = (weights.fitWeight() * normalized.fit())
                - (weights.loadWeight() * normalized.load())
                + (weights.performanceWeight() * normalized.performance());
        if (!Double.isFinite(result)) {
            throw new IllegalArgumentException("Computed score is non-finite");
        }
        return result;
    }

    public List<Long> rank(List<CandidateFeatureDto> candidates, HeuristicWeights weights) {
        return scoreAndRank(candidates, weights).stream()
                .map(ScoredCandidate::candidateId)
                .toList();
    }

    public List<ScoredCandidate> scoreAndRank(List<CandidateFeatureDto> candidates, HeuristicWeights weights) {
        if (candidates == null) {
            throw new IllegalArgumentException("candidates must not be null");
        }
        validateWeights(weights);
        if (candidates.isEmpty()) {
            return List.of();
        }

        List<ScoredCandidate> scored = new ArrayList<>(candidates.size());
        Set<Long> seenIds = new HashSet<>(candidates.size());
        for (CandidateFeatureDto candidate : candidates) {
            if (candidate == null || candidate.candidateId() == null) {
                throw new IllegalArgumentException("candidate and candidateId must not be null");
            }
            if (!seenIds.add(candidate.candidateId())) {
                throw new IllegalArgumentException("Duplicate candidateId in candidate pool: " + candidate.candidateId());
            }
            double s = score(candidate, weights);
            scored.add(new ScoredCandidate(candidate.candidateId(), s));
        }

        scored.sort(RANK_ORDER);
        return List.copyOf(scored);
    }

    /**
     * Returns the 1-based rank of {@code targetCandidateId} in the ranked candidate pool.
     */
    public int rankOf(List<CandidateFeatureDto> candidates, long targetCandidateId, HeuristicWeights weights) {
        List<Long> ranked = rank(candidates, weights);
        for (int i = 0; i < ranked.size(); i++) {
            if (Objects.equals(ranked.get(i), targetCandidateId)) {
                return i + 1;
            }
        }
        throw new IllegalArgumentException("Target candidateId " + targetCandidateId + " not found in candidate pool");
    }

    public static void validateFeatures(double fit, long activeTaskCount, double performance) {
        if (!Double.isFinite(fit) || fit < 0.0 || fit > 1.0) {
            throw new IllegalArgumentException("fit must be finite and within [0.0, 1.0], got: " + fit);
        }
        if (activeTaskCount < 0L) {
            throw new IllegalArgumentException("activeTaskCount must be >= 0, got: " + activeTaskCount);
        }
        if (!Double.isFinite(performance) || performance < 0.0 || performance > 1.0) {
            throw new IllegalArgumentException("performance must be finite and within [0.0, 1.0], got: " + performance);
        }
    }

    public static void validateWeights(HeuristicWeights weights) {
        if (weights == null) {
            throw new IllegalArgumentException("weights must not be null");
        }
        double wFit = weights.fitWeight();
        double wLoad = weights.loadWeight();
        double wPerf = weights.performanceWeight();
        if (!Double.isFinite(wFit) || !Double.isFinite(wLoad) || !Double.isFinite(wPerf)) {
            throw new IllegalArgumentException("weights must be finite");
        }
        if (wFit < 0.0 || wLoad < 0.0 || wPerf < 0.0) {
            throw new IllegalArgumentException("weights must be non-negative");
        }
        double sum = wFit + wLoad + wPerf;
        if (!Double.isFinite(sum) || Math.abs(sum - 1.0) > WEIGHT_SUM_TOLERANCE) {
            throw new IllegalArgumentException("weights must sum to 1.0 within tolerance, got sum=" + sum);
        }
    }

    public record ScoredCandidate(long candidateId, double score) {
    }
}

