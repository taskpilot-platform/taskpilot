package com.taskpilot.ai.adaptive.training;

import com.taskpilot.ai.adaptive.scoring.ProjectCandidateScorer;
import com.taskpilot.ai.heuristic.HeuristicWeights;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Evaluates a frozen weight proposal on a frozen temporal holdout partition.
 *
 * <p>Technical gate for {@link EvaluationOutcome#REVIEWABLE}:
 * candidate weights differ from baseline, candidate Top-1 beats baseline by at least 1
 * correct manager choice, and candidate MRR does not regress below baseline.</p>
 */
@Service
public class AdaptiveEvaluationService {

    public static final String EVALUATION_POLICY_VERSION = "temporal-holdout-20-5-v1";
    public static final String LIMITATION_EXPLORATORY_SMALL_SAMPLE = "EXPLORATORY_SMALL_SAMPLE";
    public static final String LIMITATION_DEFAULT_PERFORMANCE_PRIOR = "DEFAULT_PERFORMANCE_PRIOR_PRESENT";
    public static final String LIMITATION_HOLDOUT_REUSED = "HOLDOUT_REUSED";

    private static final double MRR_REGRESSION_EPSILON = 1e-12;

    private final ProjectCandidateScorer scorer = new ProjectCandidateScorer();

    public enum EvaluationOutcome {
        WAITING_VALIDATION,
        REVIEWABLE,
        NO_IMPROVEMENT
    }

    public record FrozenProposalSpec(
            String proposalId,
            HeuristicWeights baselineWeights,
            HeuristicWeights candidateWeights
    ) {
        public FrozenProposalSpec {
            Objects.requireNonNull(baselineWeights, "baselineWeights must not be null");
            Objects.requireNonNull(candidateWeights, "candidateWeights must not be null");
            ProjectCandidateScorer.validateWeights(baselineWeights);
            ProjectCandidateScorer.validateWeights(candidateWeights);
        }
    }

    public record EvaluationResult(
            EvaluationOutcome outcome,
            String policyVersion,
            String scorerVersion,
            boolean candidateDiffersFromBaseline,
            PartitionMetrics validationMetrics,
            List<String> limitations,
            String gateReason
    ) {
        public EvaluationResult {
            limitations = limitations == null ? List.of() : List.copyOf(limitations);
        }
    }

    public EvaluationResult evaluate(
            FrozenProposalSpec proposal,
            List<AdaptiveTrainingSample> validationSamples) {
        return evaluate(proposal, validationSamples, false);
    }

    public EvaluationResult evaluate(
            FrozenProposalSpec proposal,
            List<AdaptiveTrainingSample> validationSamples,
            boolean holdoutReused) {
        Objects.requireNonNull(proposal, "proposal must not be null");
        List<AdaptiveTrainingSample> samples = validationSamples == null ? List.of() : validationSamples;

        boolean differs = AdaptiveGridSearch.l1Distance(
                proposal.candidateWeights(), proposal.baselineWeights()) > AdaptiveGridSearch.WEIGHT_DIFF_EPSILON;

        List<String> limitations = new ArrayList<>();
        limitations.add(LIMITATION_EXPLORATORY_SMALL_SAMPLE);
        if (holdoutReused) {
            limitations.add(LIMITATION_HOLDOUT_REUSED);
        }

        if (samples.size() < AdaptiveTrainingDataset.MIN_VALIDATION_SAMPLES) {
            PartitionMetrics partial = PartitionMetrics.compute(
                    samples, proposal.baselineWeights(), proposal.candidateWeights(), scorer);
            if (partial.defaultPerformanceSampleCount() > 0) {
                limitations.add(LIMITATION_DEFAULT_PERFORMANCE_PRIOR);
            }
            return new EvaluationResult(
                    EvaluationOutcome.WAITING_VALIDATION,
                    EVALUATION_POLICY_VERSION,
                    ProjectCandidateScorer.SCORER_VERSION,
                    differs,
                    partial,
                    limitations,
                    "INSUFFICIENT_VALIDATION_SAMPLES");
        }

        PartitionMetrics metrics = PartitionMetrics.compute(
                samples, proposal.baselineWeights(), proposal.candidateWeights(), scorer);
        if (metrics.defaultPerformanceSampleCount() > 0) {
            limitations.add(LIMITATION_DEFAULT_PERFORMANCE_PRIOR);
        }

        if (!differs) {
            return new EvaluationResult(
                    EvaluationOutcome.NO_IMPROVEMENT,
                    EVALUATION_POLICY_VERSION,
                    ProjectCandidateScorer.SCORER_VERSION,
                    false,
                    metrics,
                    limitations,
                    "CANDIDATE_EQUALS_BASELINE");
        }

        if (metrics.top1DeltaCount() < 1) {
            return new EvaluationResult(
                    EvaluationOutcome.NO_IMPROVEMENT,
                    EVALUATION_POLICY_VERSION,
                    ProjectCandidateScorer.SCORER_VERSION,
                    true,
                    metrics,
                    limitations,
                    "TOP1_NO_IMPROVEMENT");
        }

        if (metrics.mrrDelta() < -MRR_REGRESSION_EPSILON) {
            return new EvaluationResult(
                    EvaluationOutcome.NO_IMPROVEMENT,
                    EVALUATION_POLICY_VERSION,
                    ProjectCandidateScorer.SCORER_VERSION,
                    true,
                    metrics,
                    limitations,
                    "MRR_REGRESSION");
        }

        return new EvaluationResult(
                EvaluationOutcome.REVIEWABLE,
                EVALUATION_POLICY_VERSION,
                ProjectCandidateScorer.SCORER_VERSION,
                true,
                metrics,
                limitations,
                "HOLDOUT_PREFERENCE_IMPROVED");
    }
}

