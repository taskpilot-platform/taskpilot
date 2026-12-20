package com.taskpilot.ai.adaptive.scoring;

import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalEntity;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalRepository;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalStatus;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchScopeEntity;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchScopeRepository;
import com.taskpilot.ai.adaptive.proposal.AdaptiveAuthorityAndEvidenceVerifier;
import com.taskpilot.ai.adaptive.proposal.AdaptiveAuthorityAndEvidenceVerifier.EligibilityFailure;
import com.taskpilot.ai.adaptive.proposal.AdaptiveAuthorityAndEvidenceVerifier.ManagerEligibilityResult;
import com.taskpilot.ai.adaptive.proposal.AdaptiveAuthorityAndEvidenceVerifier.ProposalValidityResult;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalInvalidationReconciler;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalService;
import com.taskpilot.ai.adaptive.scoring.ResolvedHeuristicContext.FallbackReason;
import com.taskpilot.ai.heuristic.BalancedHeuristicStrategy;
import com.taskpilot.ai.heuristic.BaselineHeuristicSnapshot;
import com.taskpilot.ai.heuristic.BaselineHeuristicSnapshotReader;
import com.taskpilot.ai.heuristic.HeuristicConfig;
import com.taskpilot.ai.heuristic.HeuristicConfigParser;
import com.taskpilot.ai.heuristic.HeuristicStrategy;
import com.taskpilot.ai.heuristic.HeuristicStrategyFactory;
import com.taskpilot.ai.heuristic.HeuristicWeights;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Objects;
import java.util.Optional;

/**
 * Runtime heuristic context resolver for P9 Adaptive Batch Learning.
 *
 * <p>Resolves a single immutable {@link ResolvedHeuristicContext} per recommendation request
 * (no cross-request caching of active pointers or validity in v1). Always reads BALANCED
 * baseline config + fingerprint atomically via {@link BaselineHeuristicSnapshotReader} so
 * setting changes invalidate active adaptive proposals immediately without waiting for TTL.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ScopedHeuristicResolver {

    private final HeuristicStrategyFactory strategyFactory;
    private final BaselineHeuristicSnapshotReader baselineSnapshotReader;
    private final AdaptiveBatchScopeRepository scopeRepository;
    private final AdaptiveBatchProposalRepository proposalRepository;
    private final AdaptiveAuthorityAndEvidenceVerifier authorityVerifier;
    private final AdaptiveProposalInvalidationReconciler invalidationReconciler;
    private final AdaptiveProposalService proposalService;

    public ResolvedHeuristicContext resolve(long projectId, long requestingUserId, String mode) {
        String normalizedMode = HeuristicConfigParser.normalizeMode(mode);

        // Non-BALANCED modes (URGENT, TRAINING) remain on existing cached baseline path.
        if (!AdaptiveScope.PILOT_MODE.equals(normalizedMode)) {
            HeuristicStrategy strategy = strategyFactory.resolve(normalizedMode);
            String weightVersion = strategyFactory.resolveWeightVersion(normalizedMode);
            return ResolvedHeuristicContext.baseline(
                    null, strategy, weightVersion, null, null, FallbackReason.UNSUPPORTED_MODE);
        }

        // BALANCED always uses uncached atomic REPEATABLE_READ snapshot reader (even on fallback).
        BaselineHeuristicSnapshot baseline = baselineSnapshotReader.read(normalizedMode);
        HeuristicStrategy baselineStrategy = new BalancedHeuristicStrategy(baseline.config());
        AdaptiveScope scope = AdaptiveScope.balanced(projectId, requestingUserId);

        if (!proposalService.isLearningEnabled()) {
            return ResolvedHeuristicContext.baseline(
                    scope, baselineStrategy, baseline.weightVersion(), baseline.baselineFingerprint(),
                    null, FallbackReason.FEATURE_DISABLED);
        }

        try {
            Optional<AdaptiveBatchScopeEntity> scopeOpt = scopeRepository
                    .findByProjectIdAndManagerIdAndHeuristicMode(projectId, requestingUserId, normalizedMode);
            if (scopeOpt.isEmpty() || scopeOpt.get().getActiveProposalId() == null) {
                return ResolvedHeuristicContext.baseline(
                        scope, baselineStrategy, baseline.weightVersion(), baseline.baselineFingerprint(),
                        scopeOpt.map(AdaptiveBatchScopeEntity::getScopeRevision).orElse(null),
                        FallbackReason.NO_ACTIVE_PROPOSAL);
            }

            AdaptiveBatchScopeEntity scopeEntity = scopeOpt.get();
            String activeProposalId = scopeEntity.getActiveProposalId();
            Optional<AdaptiveBatchProposalEntity> proposalOpt = proposalRepository.findById(activeProposalId);
            if (proposalOpt.isEmpty()) {
                return ResolvedHeuristicContext.baseline(
                        scope, baselineStrategy, baseline.weightVersion(), baseline.baselineFingerprint(),
                        scopeEntity.getScopeRevision(), FallbackReason.NO_ACTIVE_PROPOSAL);
            }

            AdaptiveBatchProposalEntity proposal = proposalOpt.get();
            if (proposal.getStatus() != AdaptiveBatchProposalStatus.ACTIVE
                    || !Objects.equals(proposal.getScopeId(), scopeEntity.getScopeId())) {
                return ResolvedHeuristicContext.baseline(
                        scope, baselineStrategy, baseline.weightVersion(), baseline.baselineFingerprint(),
                        scopeEntity.getScopeRevision(), FallbackReason.NO_ACTIVE_PROPOSAL);
            }

            // Composite PM eligibility: role MANAGER + project not archived + user activeAccount()
            ManagerEligibilityResult eligibility = authorityVerifier.checkManagerEligibility(projectId, requestingUserId);
            if (!eligibility.eligible()) {
                FallbackReason reason = eligibility.failure() == EligibilityFailure.PROJECT_ARCHIVED
                        ? FallbackReason.PROJECT_ARCHIVED
                        : FallbackReason.MANAGER_INELIGIBLE;
                return ResolvedHeuristicContext.baseline(
                        scope, baselineStrategy, baseline.weightVersion(), baseline.baselineFingerprint(),
                        scopeEntity.getScopeRevision(), reason);
            }

            // Authoritative baseline fingerprint, scorer/normalization contract, and TRAIN+VALIDATION evidence check
            ProposalValidityResult validity = authorityVerifier.checkProposalValidity(proposal, baseline);
            if (!validity.valid()) {
                reconcileInvalidationSafely(proposal.getProposalId(), validity.reason());
                FallbackReason reason = mapFallbackReason(validity.failure());
                return ResolvedHeuristicContext.baseline(
                        scope, baselineStrategy, baseline.weightVersion(), baseline.baselineFingerprint(),
                        scopeEntity.getScopeRevision(), reason);
            }

            HeuristicWeights adaptiveWeights = new HeuristicWeights(
                    proposal.getCandidateFitWeight(),
                    proposal.getCandidateLoadWeight(),
                    proposal.getCandidatePerformanceWeight());
            ProjectCandidateScorer.validateWeights(adaptiveWeights);

            HeuristicStrategy adaptiveStrategy = new BalancedHeuristicStrategy(
                    new HeuristicConfig(adaptiveWeights, baseline.normalization()));

            return ResolvedHeuristicContext.adaptive(
                    scope,
                    adaptiveStrategy,
                    proposal.getWeightVersion(),
                    baseline.baselineFingerprint(),
                    scopeEntity.getScopeRevision());
        } catch (Exception ex) {
            // Fail closed to baseline — never silently use adaptive weights if DB authority/validity check fails.
            log.warn("[AdaptiveBatch] Failing back to baseline for project={} user={} due to dependency check error: {}",
                    projectId, requestingUserId, ex.getMessage());
            return ResolvedHeuristicContext.baseline(
                    scope, baselineStrategy, baseline.weightVersion(), baseline.baselineFingerprint(),
                    null, FallbackReason.DEPENDENCY_CHECK_FAILED);
        }
    }

    private void reconcileInvalidationSafely(String proposalId, String reason) {
        try {
            invalidationReconciler.invalidateProposalIfNeeded(proposalId, reason, null);
        } catch (Exception ex) {
            log.warn("[AdaptiveBatch] Deferred invalidation reconciliation failed for proposal={}: {}",
                    proposalId, ex.getMessage());
        }
    }

    private static FallbackReason mapFallbackReason(AdaptiveAuthorityAndEvidenceVerifier.EvidenceFailure failure) {
        if (failure == null) {
            return FallbackReason.DEPENDENCY_CHECK_FAILED;
        }
        return switch (failure) {
            case BASELINE_FINGERPRINT_MISMATCH -> FallbackReason.BASELINE_FINGERPRINT_MISMATCH;
            case SCORER_VERSION_MISMATCH, NORMALIZATION_VERSION_MISMATCH -> FallbackReason.SCORER_VERSION_MISMATCH;
            case EVIDENCE_INVALIDATED, NO_FROZEN_SAMPLES -> FallbackReason.EVIDENCE_INVALIDATED;
            case DEPENDENCY_CHECK_FAILED -> FallbackReason.DEPENDENCY_CHECK_FAILED;
        };
    }
}

