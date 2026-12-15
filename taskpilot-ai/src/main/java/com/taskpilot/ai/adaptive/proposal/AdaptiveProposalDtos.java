package com.taskpilot.ai.adaptive.proposal;

import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchAuditEventType;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalStatus;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * REST request and response contracts for P9 Adaptive Batch Learning admin endpoints.
 */
public final class AdaptiveProposalDtos {

    private AdaptiveProposalDtos() {
    }

    public record GenerateProposalRequest(
            @NotNull @Positive Long projectId,
            @NotNull @Positive Long managerId,
            @NotBlank String mode,
            @NotNull Instant cutoffAt,
            @NotBlank @Size(max = 128) String idempotencyKey,
            @Size(max = 64) String expectedBaselineFingerprint
    ) {
    }

    public record EvaluateProposalRequest(
            @NotNull Instant evaluationAsOf,
            @NotNull @PositiveOrZero Long expectedVersion,
            @NotBlank @Size(max = 128) String idempotencyKey
    ) {
    }

    public record ApproveProposalRequest(
            @NotNull @PositiveOrZero Long expectedVersion,
            @NotBlank @Size(max = 128) String idempotencyKey,
            @NotBlank @Size(max = 500) String reason
    ) {
    }

    public record ActivateProposalRequest(
            @NotNull @PositiveOrZero Long expectedVersion,
            @NotNull @PositiveOrZero Long expectedScopeRevision,
            @NotBlank @Size(max = 128) String idempotencyKey
    ) {
    }

    public record RollbackScopeRequest(
            @NotNull @Positive Long projectId,
            @NotNull @Positive Long managerId,
            @NotBlank String mode,
            @Size(max = 64) String targetProposalId,
            @NotNull @PositiveOrZero Long expectedScopeRevision,
            @NotBlank @Size(max = 128) String idempotencyKey,
            @NotBlank @Size(max = 500) String reason
    ) {
    }

    public record WeightVectorDto(
            double fitWeight,
            double loadWeight,
            double performanceWeight
    ) {
    }

    public record PartitionMetricsDto(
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
    }

    public record ScopeSummaryDto(
            String scopeId,
            Long projectId,
            Long managerId,
            String heuristicMode,
            String activeProposalId,
            String activeWeightVersion,
            long scopeRevision,
            Instant updatedAt,
            List<RollbackTargetDto> rollbackTargets
    ) {
    }

    public record RollbackTargetDto(
            String proposalId,
            String weightVersion,
            AdaptiveBatchProposalStatus status,
            Instant activatedAt,
            WeightVectorDto candidateWeights
    ) {
    }

    public record ProposalAuditEventDto(
            String eventId,
            String proposalId,
            AdaptiveBatchAuditEventType eventType,
            Long actorUserId,
            Instant occurredAt,
            String reason,
            String oldActiveProposalId,
            String newActiveProposalId,
            Long oldScopeRevision,
            Long newScopeRevision
    ) {
    }

    public record ProposalSummaryDto(
            String proposalId,
            String scopeId,
            long projectId,
            long managerId,
            String heuristicMode,
            AdaptiveBatchProposalStatus status,
            String weightVersion,
            String baselineFingerprint,
            WeightVectorDto baselineWeights,
            WeightVectorDto candidateWeights,
            boolean candidateDiffersFromBaseline,
            Instant cutoffAt,
            Instant evaluationAsOf,
            int trainSampleCount,
            int validationSampleCount,
            PartitionMetricsDto trainMetrics,
            PartitionMetricsDto validationMetrics,
            String gateReason,
            boolean holdoutReused,
            boolean everActivated,
            boolean activeInScope,
            long version,
            long scopeRevision,
            Instant createdAt,
            Instant evaluatedAt,
            Instant approvedAt,
            Instant activatedAt,
            Instant invalidatedAt,
            String invalidationReason
    ) {
    }

    public record ProposalDetailDto(
            String proposalId,
            String scopeId,
            long projectId,
            long managerId,
            String heuristicMode,
            AdaptiveBatchProposalStatus status,
            String weightVersion,
            String baselineFingerprint,
            String manifestVersion,
            String scorerVersion,
            String normalizationVersion,
            String algorithmVersion,
            String evaluationPolicyVersion,
            WeightVectorDto baselineWeights,
            WeightVectorDto candidateWeights,
            double baselineAlpha,
            double selectedAlpha,
            double l1Distance,
            boolean candidateDiffersFromBaseline,
            Instant cutoffAt,
            Instant evaluationAsOf,
            int trainSampleCount,
            int validationSampleCount,
            String trainManifestSha256,
            String validationManifestSha256,
            String manifestSha256,
            PartitionMetricsDto trainMetrics,
            PartitionMetricsDto validationMetrics,
            Map<String, Long> exclusions,
            List<String> limitations,
            String gateReason,
            boolean holdoutReused,
            boolean everActivated,
            boolean activeInScope,
            Long createdByUserId,
            Instant createdAt,
            Long evaluatedByUserId,
            Instant evaluatedAt,
            Long approvedByUserId,
            Instant approvedAt,
            String approvalReason,
            Long activatedByUserId,
            Instant activatedAt,
            Instant invalidatedAt,
            String invalidationReason,
            long version,
            long scopeRevision,
            boolean learningEnabled,
            List<ProposalAuditEventDto> auditEvents
    ) {
    }

    public record ProposalListResponse(
            boolean learningEnabled,
            String currentBaselineFingerprint,
            ScopeSummaryDto scope,
            List<ProposalSummaryDto> proposals,
            int page,
            int size,
            long totalElements,
            int totalPages
    ) {
    }

    public record RollbackScopeResponse(
            ScopeSummaryDto scope,
            String previousActiveProposalId,
            String currentActiveProposalId,
            String currentWeightVersion,
            boolean rolledBackToBaseline,
            ProposalDetailDto targetProposal
    ) {
    }
}

