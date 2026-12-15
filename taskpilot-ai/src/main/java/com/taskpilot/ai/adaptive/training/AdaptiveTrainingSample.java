package com.taskpilot.ai.adaptive.training;

import com.taskpilot.ai.dto.CandidateFeatureDto;
import com.taskpilot.ai.dto.RecommendationDecisionType;

import java.time.Instant;
import java.util.List;

/**
 * Immutable training or validation sample frozen at proposal generation / evaluation time.
 * Features are copied verbatim from the original recommendation snapshot and never
 * recomputed from mutable current user skills or workload.
 */
public record AdaptiveTrainingSample(
        String rowId,
        String snapshotId,
        String decisionId,
        long taskId,
        long evaluationId,
        int evaluationVersion,
        long projectId,
        long managerId,
        String heuristicMode,
        Instant decisionAt,
        Instant reviewedAt,
        long selectedCandidateId,
        Long recommendedCandidateId,
        RecommendationDecisionType decisionType,
        String sourceWeightVersion,
        String sourceBaselineFingerprint,
        String sourceScoringModelVersion,
        String sourceNormalizationContract,
        String sourcePresentationContractVersion,
        List<CandidateFeatureDto> candidates,
        boolean hasDefaultPerformance,
        Integer chosenQualityRating,
        Boolean chosenOnTime
) {
    public AdaptiveTrainingSample {
        candidates = candidates == null ? List.of() : List.copyOf(candidates);
    }
}

