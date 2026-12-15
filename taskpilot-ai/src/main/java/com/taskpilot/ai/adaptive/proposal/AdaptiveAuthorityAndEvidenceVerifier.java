package com.taskpilot.ai.adaptive.proposal;

import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalEntity;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalSampleEntity;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalSampleRepository;
import com.taskpilot.ai.adaptive.scoring.ProjectCandidateScorer;
import com.taskpilot.ai.entity.AdaptiveReviewedOutcomeEntity;
import com.taskpilot.ai.heuristic.BaselineHeuristicSnapshot;
import com.taskpilot.ai.repository.AdaptiveReviewedOutcomeRepository;
import com.taskpilot.contracts.assignment.dto.UserProfileDto;
import com.taskpilot.contracts.assignment.port.out.ProjectMemberPort;
import com.taskpilot.contracts.assignment.port.out.ProjectPort;
import com.taskpilot.contracts.assignment.port.out.UserPort;
import com.taskpilot.contracts.task.TaskEvaluationJournalStatePort;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Single authoritative verifier for P9 PM scope eligibility, baseline fingerprint match,
 * scorer/normalization compatibility, and frozen TRAIN+VALIDATION evidence validity.
 *
 * <p>Uses {@link TaskEvaluationJournalStatePort#findInvalidationReasons} for direct
 * cross-module authoritative invalidation reads so task reopen/supersede/deletion takes
 * effect immediately even if the asynchronous journal consumer is lagging or failing.</p>
 */
@Service
public class AdaptiveAuthorityAndEvidenceVerifier {

    private final ProjectPort projectPort;
    private final ProjectMemberPort projectMemberPort;
    private final UserPort userPort;
    private final AdaptiveBatchProposalSampleRepository sampleRepository;
    private final AdaptiveReviewedOutcomeRepository reviewedOutcomeRepository;
    private final TaskEvaluationJournalStatePort journalStatePort;

    @Autowired
    public AdaptiveAuthorityAndEvidenceVerifier(
            ProjectPort projectPort,
            ProjectMemberPort projectMemberPort,
            UserPort userPort,
            AdaptiveBatchProposalSampleRepository sampleRepository,
            AdaptiveReviewedOutcomeRepository reviewedOutcomeRepository,
            @Autowired(required = false) TaskEvaluationJournalStatePort journalStatePort) {
        this.projectPort = projectPort;
        this.projectMemberPort = projectMemberPort;
        this.userPort = userPort;
        this.sampleRepository = sampleRepository;
        this.reviewedOutcomeRepository = reviewedOutcomeRepository;
        this.journalStatePort = journalStatePort;
    }

    public enum EligibilityFailure {
        PROJECT_NOT_FOUND,
        PROJECT_ARCHIVED,
        MANAGER_ACCOUNT_INACTIVE,
        NOT_PROJECT_MANAGER
    }

    public record ManagerEligibilityResult(boolean eligible, EligibilityFailure failure, String detail) {
        public static ManagerEligibilityResult ok() {
            return new ManagerEligibilityResult(true, null, null);
        }

        public static ManagerEligibilityResult fail(EligibilityFailure failure, String detail) {
            return new ManagerEligibilityResult(false, failure, detail);
        }
    }

    public enum EvidenceFailure {
        BASELINE_FINGERPRINT_MISMATCH,
        SCORER_VERSION_MISMATCH,
        NORMALIZATION_VERSION_MISMATCH,
        NO_FROZEN_SAMPLES,
        EVIDENCE_INVALIDATED,
        DEPENDENCY_CHECK_FAILED
    }

    public record ProposalValidityResult(boolean valid, EvidenceFailure failure, String reason) {
        public static ProposalValidityResult ok() {
            return new ProposalValidityResult(true, null, null);
        }

        public static ProposalValidityResult fail(EvidenceFailure failure, String reason) {
            return new ProposalValidityResult(false, failure, reason);
        }
    }

    /**
     * Checks full composite PM eligibility:
     * 1. Project exists
     * 2. Project is NOT archived
     * 3. User account exists and activeAccount() == true
     * 4. User holds MANAGER role in the project
     */
    public ManagerEligibilityResult checkManagerEligibility(long projectId, long managerId) {
        if (projectPort.findById(projectId).isEmpty()) {
            return ManagerEligibilityResult.fail(
                    EligibilityFailure.PROJECT_NOT_FOUND,
                    "Project " + projectId + " does not exist");
        }
        if (projectMemberPort.isProjectArchived(projectId)) {
            return ManagerEligibilityResult.fail(
                    EligibilityFailure.PROJECT_ARCHIVED,
                    "Project " + projectId + " is archived");
        }
        Optional<UserProfileDto> userOpt = userPort.findById(managerId);
        if (userOpt.isEmpty() || !userOpt.get().activeAccount()) {
            return ManagerEligibilityResult.fail(
                    EligibilityFailure.MANAGER_ACCOUNT_INACTIVE,
                    "Manager " + managerId + " account is not active");
        }
        if (!projectMemberPort.isProjectManager(projectId, managerId)) {
            return ManagerEligibilityResult.fail(
                    EligibilityFailure.NOT_PROJECT_MANAGER,
                    "User " + managerId + " is not a manager of project " + projectId);
        }
        return ManagerEligibilityResult.ok();
    }

    /**
     * Checks baseline fingerprint, scorer/normalization contract versions, and authoritative
     * validity of ALL frozen samples (both TRAIN and VALIDATION partitions).
     */
    public ProposalValidityResult checkProposalValidity(
            AdaptiveBatchProposalEntity proposal,
            BaselineHeuristicSnapshot currentBaseline) {
        if (proposal == null || currentBaseline == null) {
            return ProposalValidityResult.fail(EvidenceFailure.DEPENDENCY_CHECK_FAILED, "Missing proposal or baseline");
        }
        if (!currentBaseline.baselineFingerprint().equals(proposal.getBaselineFingerprint())) {
            return ProposalValidityResult.fail(
                    EvidenceFailure.BASELINE_FINGERPRINT_MISMATCH,
                    "BASELINE_CONFIG_CHANGED");
        }
        if (!ProjectCandidateScorer.SCORER_VERSION.equals(proposal.getScorerVersion())) {
            return ProposalValidityResult.fail(
                    EvidenceFailure.SCORER_VERSION_MISMATCH,
                    "SCORER_VERSION_CHANGED");
        }
        if (!ProjectCandidateScorer.NORMALIZATION_VERSION.equals(proposal.getNormalizationVersion())) {
            return ProposalValidityResult.fail(
                    EvidenceFailure.NORMALIZATION_VERSION_MISMATCH,
                    "NORMALIZATION_VERSION_CHANGED");
        }

        List<AdaptiveBatchProposalSampleEntity> samples =
                sampleRepository.findByProposalIdOrderByPartitionTypeAscDecisionAtAsc(proposal.getProposalId());
        if (samples.isEmpty()) {
            return ProposalValidityResult.fail(EvidenceFailure.NO_FROZEN_SAMPLES, "NO_FROZEN_SAMPLES");
        }

        Set<Long> evalIds = samples.stream()
                .map(AdaptiveBatchProposalSampleEntity::getEvaluationId)
                .collect(Collectors.toSet());

        // 1. Authoritative direct read from projects module (does NOT wait for async journal projection!)
        if (journalStatePort != null && !evalIds.isEmpty()) {
            Map<Long, String> invalidations = journalStatePort.findInvalidationReasons(evalIds);
            if (invalidations != null && !invalidations.isEmpty()) {
                for (AdaptiveBatchProposalSampleEntity sample : samples) {
                    String invReason = invalidations.get(sample.getEvaluationId());
                    if (invReason != null) {
                        return ProposalValidityResult.fail(
                                EvidenceFailure.EVIDENCE_INVALIDATED,
                                sample.getPartitionType() + "_EVIDENCE_INVALIDATED:" + invReason);
                    }
                }
            }
        }

        // 2. Also verify projected AI outcome table in batch (no N+1)
        Set<String> outcomeIds = samples.stream()
                .map(AdaptiveBatchProposalSampleEntity::getRowId)
                .collect(Collectors.toSet());
        List<AdaptiveReviewedOutcomeEntity> outcomes = reviewedOutcomeRepository.findAllById(outcomeIds);
        for (AdaptiveReviewedOutcomeEntity outcome : outcomes) {
            if (Boolean.TRUE.equals(outcome.getInvalidated())) {
                String reason = outcome.getInvalidationReason() != null
                        ? outcome.getInvalidationReason()
                        : "OUTCOME_INVALIDATED";
                return ProposalValidityResult.fail(
                        EvidenceFailure.EVIDENCE_INVALIDATED,
                        "EVIDENCE_INVALIDATED:" + reason);
            }
        }

        return ProposalValidityResult.ok();
    }
}

