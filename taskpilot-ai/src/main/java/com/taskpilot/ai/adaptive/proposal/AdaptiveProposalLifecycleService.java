package com.taskpilot.ai.adaptive.proposal;

import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchAuditEventEntity;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchAuditEventRepository;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchAuditEventType;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalEntity;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalRepository;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalSampleEntity;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalSampleRepository;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalStatus;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchScopeEntity;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchScopeRepository;
import com.taskpilot.ai.adaptive.proposal.AdaptiveAuthorityAndEvidenceVerifier.EvidenceFailure;
import com.taskpilot.ai.adaptive.proposal.AdaptiveAuthorityAndEvidenceVerifier.ProposalValidityResult;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalDtos.ActivateProposalRequest;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalDtos.ApproveProposalRequest;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalDtos.EvaluateProposalRequest;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalDtos.ProposalDetailDto;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalDtos.RollbackScopeRequest;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalDtos.RollbackScopeResponse;
import com.taskpilot.ai.adaptive.scoring.AdaptiveScope;
import com.taskpilot.ai.adaptive.training.AdaptiveEvaluationService;
import com.taskpilot.ai.adaptive.training.AdaptiveEvaluationService.EvaluationOutcome;
import com.taskpilot.ai.adaptive.training.AdaptiveEvaluationService.EvaluationResult;
import com.taskpilot.ai.adaptive.training.AdaptiveEvaluationService.FrozenProposalSpec;
import com.taskpilot.ai.adaptive.training.AdaptiveTrainingDataset;
import com.taskpilot.ai.adaptive.training.AdaptiveTrainingDatasetBuilder;
import com.taskpilot.ai.adaptive.training.AdaptiveTrainingDatasetBuilder.HoldoutSampleIdentity;
import com.taskpilot.ai.adaptive.training.AdaptiveTrainingSample;
import com.taskpilot.ai.heuristic.BaselineHeuristicSnapshot;
import com.taskpilot.ai.heuristic.BaselineHeuristicSnapshotReader;
import com.taskpilot.ai.heuristic.HeuristicConfigParser;
import com.taskpilot.ai.heuristic.HeuristicWeights;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Transactional lifecycle state machine for P9 Adaptive Batch proposals:
 * evaluate, approve, activate (with pessimistic scope lock + revision CAS), and rollback.
 */
@Service
public class AdaptiveProposalLifecycleService {

    private final AdaptiveBatchScopeRepository scopeRepository;
    private final AdaptiveBatchProposalRepository proposalRepository;
    private final AdaptiveBatchProposalSampleRepository sampleRepository;
    private final AdaptiveBatchAuditEventRepository auditEventRepository;
    private final AdaptiveTrainingDatasetBuilder datasetBuilder;
    private final AdaptiveEvaluationService evaluationService;
    private final BaselineHeuristicSnapshotReader baselineSnapshotReader;
    private final AdaptiveAuthorityAndEvidenceVerifier authorityVerifier;
    private final AdaptiveProposalInvalidationReconciler invalidationReconciler;
    private final AdaptiveProposalService proposalService;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    @Autowired
    public AdaptiveProposalLifecycleService(
            AdaptiveBatchScopeRepository scopeRepository,
            AdaptiveBatchProposalRepository proposalRepository,
            AdaptiveBatchProposalSampleRepository sampleRepository,
            AdaptiveBatchAuditEventRepository auditEventRepository,
            AdaptiveTrainingDatasetBuilder datasetBuilder,
            AdaptiveEvaluationService evaluationService,
            BaselineHeuristicSnapshotReader baselineSnapshotReader,
            AdaptiveAuthorityAndEvidenceVerifier authorityVerifier,
            AdaptiveProposalInvalidationReconciler invalidationReconciler,
            AdaptiveProposalService proposalService,
            PlatformTransactionManager transactionManager,
            Optional<Clock> clock) {
        this.scopeRepository = scopeRepository;
        this.proposalRepository = proposalRepository;
        this.sampleRepository = sampleRepository;
        this.auditEventRepository = auditEventRepository;
        this.datasetBuilder = datasetBuilder;
        this.evaluationService = evaluationService;
        this.baselineSnapshotReader = baselineSnapshotReader;
        this.authorityVerifier = authorityVerifier;
        this.invalidationReconciler = invalidationReconciler;
        this.proposalService = proposalService;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.clock = clock != null ? clock.orElse(Clock.systemUTC()) : Clock.systemUTC();
    }

    public ProposalDetailDto evaluateProposal(long actorUserId, String proposalId, EvaluateProposalRequest request) {
        return executeWithPostTxInvalidation(() -> transactionTemplate.execute(
                status -> evaluateProposalInTx(actorUserId, proposalId, request)));
    }

    private ProposalDetailDto evaluateProposalInTx(long actorUserId, String proposalId, EvaluateProposalRequest request) {
        requireLearningEnabled();
        if (request == null || request.evaluationAsOf() == null || request.expectedVersion() == null
                || request.idempotencyKey() == null || request.idempotencyKey().isBlank()) {
            throw new AdaptiveApiException(
                    HttpStatus.BAD_REQUEST.value(),
                    "INVALID_REQUEST",
                    "evaluationAsOf, expectedVersion, and idempotencyKey are required.");
        }

        AdaptiveBatchProposalEntity proposal = lockProposalOr404(proposalId);
        AdaptiveBatchScopeEntity scope = scopeRepository.findById(proposal.getScopeId())
                .orElseThrow(() -> new AdaptiveApiException(HttpStatus.NOT_FOUND.value(), "SCOPE_NOT_FOUND", "Scope not found"));

        Instant evalAsOfUtc = request.evaluationAsOf().truncatedTo(ChronoUnit.MICROS);
        String trimmedKey = request.idempotencyKey().trim();
        String payloadSha = AdaptiveProposalService.sha256Hex(
                "EVALUATE|" + proposal.getProposalId() + "|" + evalAsOfUtc + "|" + request.expectedVersion());

        Optional<AdaptiveBatchAuditEventEntity> replay = findIdempotentAuditOrThrowConflict(
                scope.getScopeId(), AdaptiveBatchAuditEventType.EVALUATE, actorUserId, trimmedKey, payloadSha);
        if (replay.isPresent()) {
            return proposalService.toDetailDto(proposal, scope);
        }

        requireExpectedProposalVersion(proposal, request.expectedVersion());

        if (evalAsOfUtc.isBefore(proposal.getCutoffAt())) {
            throw new AdaptiveApiException(
                    HttpStatus.BAD_REQUEST.value(),
                    "INVALID_REQUEST",
                    "evaluationAsOf must be on or after proposal cutoffAt.");
        }

        if (proposal.getStatus() == AdaptiveBatchProposalStatus.INVALIDATED) {
            throw new AdaptiveApiException(
                    HttpStatus.CONFLICT.value(),
                    "INVALID_STATE_TRANSITION",
                    "Invalidated proposals cannot be evaluated.");
        }

        // If validation holdout is ALREADY frozen (REVIEWABLE / NO_IMPROVEMENT), re-evaluation is strictly idempotent
        // and never silently replaces the frozen validation partition with newer data.
        if (proposal.getValidationManifestSha256() != null
                && (proposal.getStatus() == AdaptiveBatchProposalStatus.REVIEWABLE
                        || proposal.getStatus() == AdaptiveBatchProposalStatus.NO_IMPROVEMENT)) {
            verifyScopeAndProposalValidOrInvalidate(proposal, actorUserId);
            Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
            recordAudit(scope, proposal.getProposalId(), AdaptiveBatchAuditEventType.EVALUATE, actorUserId, now,
                    "IDEMPOTENT_FROZEN_HOLDOUT_REEVALUATE",
                    scope.getActiveProposalId(), scope.getActiveProposalId(),
                    scope.getScopeRevision(), scope.getScopeRevision(),
                    trimmedKey, payloadSha,
                    Map.of("validationManifestSha256", proposal.getValidationManifestSha256(),
                            "status", proposal.getStatus().name()));
            return proposalService.toDetailDto(proposal, scope);
        }

        if (proposal.getStatus() != AdaptiveBatchProposalStatus.WAITING_VALIDATION) {
            throw new AdaptiveApiException(
                    HttpStatus.CONFLICT.value(),
                    "INVALID_STATE_TRANSITION",
                    "Proposal in status " + proposal.getStatus() + " cannot be evaluated.",
                    Map.of("status", proposal.getStatus().name()));
        }

        BaselineHeuristicSnapshot currentBaseline = verifyScopeAndProposalValidOrInvalidate(proposal, actorUserId);

        AdaptiveScope adaptiveScope = AdaptiveScope.balanced(proposal.getProjectId(), proposal.getManagerId());
        AdaptiveTrainingDataset dataset = datasetBuilder.build(
                adaptiveScope, proposal.getCutoffAt(), evalAsOfUtc, currentBaseline);
        if (dataset.truncated()) {
            throw new AdaptiveApiException(
                    HttpStatus.CONFLICT.value(),
                    "DATASET_LIMIT_REACHED",
                    "Scope exceeds the maximum outcome evaluation limit.");
        }

        Set<Long> frozenTrainTaskIds = sampleRepository
                .findByProposalIdAndPartitionTypeOrderByDecisionAtAscDecisionIdAsc(proposal.getProposalId(), "TRAIN")
                .stream()
                .map(AdaptiveBatchProposalSampleEntity::getTaskId)
                .collect(Collectors.toSet());

        List<AdaptiveTrainingSample> validationCandidates = dataset.validationSamples().stream()
                .filter(s -> !frozenTrainTaskIds.contains(s.taskId()))
                .limit(AdaptiveTrainingDataset.MAX_VALIDATION_SAMPLES)
                .toList();

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        FrozenProposalSpec spec = new FrozenProposalSpec(
                proposal.getProposalId(),
                new HeuristicWeights(proposal.getBaselineFitWeight(), proposal.getBaselineLoadWeight(), proposal.getBaselinePerformanceWeight()),
                new HeuristicWeights(proposal.getCandidateFitWeight(), proposal.getCandidateLoadWeight(), proposal.getCandidatePerformanceWeight()));

        if (validationCandidates.size() < AdaptiveTrainingDataset.MIN_VALIDATION_SAMPLES) {
            EvaluationResult partial = evaluationService.evaluate(spec, validationCandidates, false);
            proposal.setEvaluationAsOf(evalAsOfUtc);
            proposal.setValidationSampleCount(validationCandidates.size());
            proposal.setValidationMetricsJson(AdaptiveProposalService.toMetricsMap(partial.validationMetrics()));
            proposal.setLimitationsJson(new ArrayList<>(partial.limitations()));
            proposal.setGateReason(partial.gateReason());
            proposal.setEvaluatedByUserId(actorUserId);
            proposal.setEvaluatedAt(now);
            proposal = proposalRepository.saveAndFlush(proposal);

            recordAudit(scope, proposal.getProposalId(), AdaptiveBatchAuditEventType.EVALUATE, actorUserId, now,
                    "WAITING_VALIDATION",
                    scope.getActiveProposalId(), scope.getActiveProposalId(),
                    scope.getScopeRevision(), scope.getScopeRevision(),
                    trimmedKey, payloadSha,
                    Map.of("validationSampleCount", validationCandidates.size(),
                            "requiredCount", AdaptiveTrainingDataset.MIN_VALIDATION_SAMPLES,
                            "outcome", EvaluationOutcome.WAITING_VALIDATION.name()));
            return proposalService.toDetailDto(proposal, scope);
        }

        // First eligible evaluation (>= 5 validation samples): freeze validation partition immutably!
        String valManifestSha = AdaptiveTrainingDatasetBuilder.computePartitionDigest(
                adaptiveScope, currentBaseline.baselineFingerprint(), proposal.getCutoffAt(),
                evalAsOfUtc, "VALIDATION", validationCandidates);
        // Timestamp-independent holdout sample-set identity detects reuse even when cutoffAt/evaluationAsOf differ!
        String holdoutSampleSetSha = AdaptiveTrainingDatasetBuilder.computeHoldoutSampleSetDigestFromSamples(
                validationCandidates);
        boolean holdoutReused = hasReusedHoldoutSampleSetInScope(
                scope.getScopeId(), proposal.getProposalId(), holdoutSampleSetSha)
                || proposalRepository.existsByScopeIdAndValidationManifestSha256AndProposalIdNot(
                        scope.getScopeId(), valManifestSha, proposal.getProposalId());

        List<AdaptiveBatchProposalSampleEntity> frozenValEntities = AdaptiveProposalService.toSampleEntities(
                proposal.getProposalId(), "VALIDATION", validationCandidates, valManifestSha, now);
        sampleRepository.saveAllAndFlush(frozenValEntities);

        EvaluationResult evalResult = evaluationService.evaluate(spec, validationCandidates, holdoutReused);
        AdaptiveBatchProposalStatus nextStatus = evalResult.outcome() == EvaluationOutcome.REVIEWABLE
                ? AdaptiveBatchProposalStatus.REVIEWABLE
                : AdaptiveBatchProposalStatus.NO_IMPROVEMENT;

        proposal.setStatus(nextStatus);
        proposal.setEvaluationAsOf(evalAsOfUtc);
        proposal.setValidationSampleCount(validationCandidates.size());
        proposal.setValidationManifestSha256(valManifestSha);
        proposal.setValidationMetricsJson(AdaptiveProposalService.toMetricsMap(evalResult.validationMetrics()));
        proposal.setLimitationsJson(new ArrayList<>(evalResult.limitations()));
        proposal.setGateReason(evalResult.gateReason());
        proposal.setHoldoutReused(holdoutReused);
        proposal.setEvaluatedByUserId(actorUserId);
        proposal.setEvaluatedAt(now);
        proposal = proposalRepository.saveAndFlush(proposal);

        recordAudit(scope, proposal.getProposalId(), AdaptiveBatchAuditEventType.EVALUATE, actorUserId, now,
                evalResult.gateReason(),
                scope.getActiveProposalId(), scope.getActiveProposalId(),
                scope.getScopeRevision(), scope.getScopeRevision(),
                trimmedKey, payloadSha,
                Map.of("validationSampleCount", validationCandidates.size(),
                        "validationManifestSha256", valManifestSha,
                        "holdoutSampleSetSha256", holdoutSampleSetSha,
                        "holdoutReused", holdoutReused,
                        "outcome", nextStatus.name()));

        return proposalService.toDetailDto(proposal, scope);
    }

    public ProposalDetailDto approveProposal(long actorUserId, String proposalId, ApproveProposalRequest request) {
        return executeWithPostTxInvalidation(() -> transactionTemplate.execute(
                status -> approveProposalInTx(actorUserId, proposalId, request)));
    }

    private ProposalDetailDto approveProposalInTx(long actorUserId, String proposalId, ApproveProposalRequest request) {
        requireLearningEnabled();
        if (request == null || request.expectedVersion() == null
                || request.idempotencyKey() == null || request.idempotencyKey().isBlank()
                || request.reason() == null || request.reason().isBlank()) {
            throw new AdaptiveApiException(
                    HttpStatus.BAD_REQUEST.value(),
                    "INVALID_REQUEST",
                    "expectedVersion, idempotencyKey, and reason are required.");
        }

        AdaptiveBatchProposalEntity proposal = lockProposalOr404(proposalId);
        AdaptiveBatchScopeEntity scope = scopeRepository.findById(proposal.getScopeId())
                .orElseThrow(() -> new AdaptiveApiException(HttpStatus.NOT_FOUND.value(), "SCOPE_NOT_FOUND", "Scope not found"));

        String trimmedKey = request.idempotencyKey().trim();
        String trimmedReason = request.reason().trim();
        String payloadSha = AdaptiveProposalService.sha256Hex(
                "APPROVE|" + proposal.getProposalId() + "|" + request.expectedVersion() + "|" + trimmedReason);

        Optional<AdaptiveBatchAuditEventEntity> replay = findIdempotentAuditOrThrowConflict(
                scope.getScopeId(), AdaptiveBatchAuditEventType.APPROVE, actorUserId, trimmedKey, payloadSha);
        if (replay.isPresent()) {
            return proposalService.toDetailDto(proposal, scope);
        }

        requireExpectedProposalVersion(proposal, request.expectedVersion());

        if (proposal.getStatus() != AdaptiveBatchProposalStatus.REVIEWABLE) {
            throw new AdaptiveApiException(
                    HttpStatus.CONFLICT.value(),
                    "INVALID_STATE_TRANSITION",
                    "Only REVIEWABLE proposals can be approved; current status is " + proposal.getStatus(),
                    Map.of("status", proposal.getStatus().name()));
        }

        verifyScopeAndProposalValidOrInvalidate(proposal, actorUserId);

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        proposal.setStatus(AdaptiveBatchProposalStatus.APPROVED);
        proposal.setApprovedByUserId(actorUserId);
        proposal.setApprovedAt(now);
        proposal.setApprovalReason(trimmedReason);
        proposal = proposalRepository.saveAndFlush(proposal);

        recordAudit(scope, proposal.getProposalId(), AdaptiveBatchAuditEventType.APPROVE, actorUserId, now,
                trimmedReason,
                scope.getActiveProposalId(), scope.getActiveProposalId(),
                scope.getScopeRevision(), scope.getScopeRevision(),
                trimmedKey, payloadSha,
                Map.of("proposalVersionAfter", proposal.getVersion()));

        return proposalService.toDetailDto(proposal, scope);
    }

    public ProposalDetailDto activateProposal(long actorUserId, String proposalId, ActivateProposalRequest request) {
        return executeWithPostTxInvalidation(() -> transactionTemplate.execute(
                status -> activateProposalInTx(actorUserId, proposalId, request)));
    }

    private ProposalDetailDto activateProposalInTx(long actorUserId, String proposalId, ActivateProposalRequest request) {
        requireLearningEnabled();
        if (request == null || request.expectedVersion() == null || request.expectedScopeRevision() == null
                || request.idempotencyKey() == null || request.idempotencyKey().isBlank()) {
            throw new AdaptiveApiException(
                    HttpStatus.BAD_REQUEST.value(),
                    "INVALID_REQUEST",
                    "expectedVersion, expectedScopeRevision, and idempotencyKey are required.");
        }

        AdaptiveBatchProposalEntity peek = proposalRepository.findById(proposalId.trim())
                .orElseThrow(() -> new AdaptiveApiException(
                        HttpStatus.NOT_FOUND.value(),
                        "PROPOSAL_NOT_FOUND",
                        "Adaptive proposal not found: " + proposalId));

        // Lock scope FIRST, then proposal (consistent lock order prevents deadlocks across activate/rollback/invalidate)
        AdaptiveBatchScopeEntity scope = scopeRepository.findByIdForUpdate(peek.getScopeId())
                .orElseThrow(() -> new AdaptiveApiException(HttpStatus.NOT_FOUND.value(), "SCOPE_NOT_FOUND", "Scope not found"));
        AdaptiveBatchProposalEntity proposal = lockProposalOr404(proposalId);

        String trimmedKey = request.idempotencyKey().trim();
        String payloadSha = AdaptiveProposalService.sha256Hex(
                "ACTIVATE|" + proposal.getProposalId() + "|" + request.expectedVersion()
                        + "|" + request.expectedScopeRevision());

        Optional<AdaptiveBatchAuditEventEntity> replay = findIdempotentAuditOrThrowConflict(
                scope.getScopeId(), AdaptiveBatchAuditEventType.ACTIVATE, actorUserId, trimmedKey, payloadSha);
        if (replay.isPresent()) {
            return proposalService.toDetailDto(proposal, scope);
        }

        requireExpectedScopeRevision(scope, request.expectedScopeRevision());
        requireExpectedProposalVersion(proposal, request.expectedVersion());

        if (proposal.getStatus() != AdaptiveBatchProposalStatus.APPROVED) {
            throw new AdaptiveApiException(
                    HttpStatus.CONFLICT.value(),
                    "INVALID_STATE_TRANSITION",
                    "Only APPROVED proposals can be activated; current status is " + proposal.getStatus(),
                    Map.of("status", proposal.getStatus().name()));
        }

        verifyScopeAndProposalValidOrInvalidate(proposal, actorUserId);

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        String oldActiveId = scope.getActiveProposalId();
        long oldRev = scope.getScopeRevision();

        if (oldActiveId != null && !oldActiveId.equals(proposal.getProposalId())) {
            proposalRepository.findByIdForUpdate(oldActiveId).ifPresent(oldActive -> {
                if (oldActive.getStatus() == AdaptiveBatchProposalStatus.ACTIVE) {
                    oldActive.setStatus(AdaptiveBatchProposalStatus.SUPERSEDED);
                    proposalRepository.saveAndFlush(oldActive);
                }
            });
        }

        proposal.setStatus(AdaptiveBatchProposalStatus.ACTIVE);
        proposal.setEverActivated(Boolean.TRUE);
        proposal.setActivatedByUserId(actorUserId);
        proposal.setActivatedAt(now);
        proposal = proposalRepository.saveAndFlush(proposal);

        scope.setActiveProposalId(proposal.getProposalId());
        scope.setScopeRevision(oldRev + 1L);
        scope.setUpdatedAt(now);
        scope = scopeRepository.saveAndFlush(scope);

        recordAudit(scope, proposal.getProposalId(), AdaptiveBatchAuditEventType.ACTIVATE, actorUserId, now,
                "ACTIVATED",
                oldActiveId, proposal.getProposalId(),
                oldRev, scope.getScopeRevision(),
                trimmedKey, payloadSha,
                Map.of("weightVersion", proposal.getWeightVersion()));

        return proposalService.toDetailDto(proposal, scope);
    }

    public RollbackScopeResponse rollbackScope(long actorUserId, RollbackScopeRequest request) {
        return executeWithPostTxInvalidation(() -> transactionTemplate.execute(
                status -> rollbackScopeInTx(actorUserId, request)));
    }

    private RollbackScopeResponse rollbackScopeInTx(long actorUserId, RollbackScopeRequest request) {
        requireLearningEnabled();
        if (request == null || request.projectId() == null || request.managerId() == null
                || request.expectedScopeRevision() == null
                || request.idempotencyKey() == null || request.idempotencyKey().isBlank()
                || request.reason() == null || request.reason().isBlank()) {
            throw new AdaptiveApiException(
                    HttpStatus.BAD_REQUEST.value(),
                    "INVALID_REQUEST",
                    "projectId, managerId, mode, expectedScopeRevision, idempotencyKey, and reason are required.");
        }

        String normalizedMode = AdaptiveProposalService.normalizeModeOrThrow(request.mode());
        if (!AdaptiveScope.PILOT_MODE.equals(normalizedMode)) {
            throw new AdaptiveApiException(
                    HttpStatus.BAD_REQUEST.value(),
                    "UNSUPPORTED_MODE",
                    "Adaptive batch learning only supports BALANCED mode.",
                    Map.of("mode", normalizedMode));
        }

        AdaptiveBatchScopeEntity scope = scopeRepository.findForUpdate(
                request.projectId(), request.managerId(), normalizedMode)
                .orElseThrow(() -> new AdaptiveApiException(
                        HttpStatus.NOT_FOUND.value(),
                        "SCOPE_NOT_FOUND",
                        "Adaptive scope not found for project=" + request.projectId()
                                + ", manager=" + request.managerId() + ", mode=" + normalizedMode));

        String targetId = (request.targetProposalId() == null || request.targetProposalId().isBlank())
                ? null
                : request.targetProposalId().trim();
        String trimmedKey = request.idempotencyKey().trim();
        String trimmedReason = request.reason().trim();
        String payloadSha = AdaptiveProposalService.sha256Hex(
                "ROLLBACK|" + request.projectId() + "|" + request.managerId() + "|" + normalizedMode
                        + "|" + Objects.toString(targetId, "BASELINE")
                        + "|" + request.expectedScopeRevision() + "|" + trimmedReason);

        Optional<AdaptiveBatchAuditEventEntity> replay = findIdempotentAuditOrThrowConflict(
                scope.getScopeId(), AdaptiveBatchAuditEventType.ROLLBACK, actorUserId, trimmedKey, payloadSha);
        if (replay.isPresent()) {
            AdaptiveBatchAuditEventEntity ev = replay.get();
            final AdaptiveBatchScopeEntity currentScope = scope;
            ProposalDetailDto targetDto = ev.getNewActiveProposalId() != null
                    ? proposalRepository.findById(ev.getNewActiveProposalId())
                            .map(p -> proposalService.toDetailDto(p, currentScope)).orElse(null)
                    : null;
            return new RollbackScopeResponse(
                    proposalService.buildScopeSummary(scope),
                    ev.getOldActiveProposalId(),
                    ev.getNewActiveProposalId(),
                    targetDto != null ? targetDto.weightVersion() : HeuristicConfigParser.BASELINE_WEIGHT_VERSION,
                    ev.getNewActiveProposalId() == null,
                    targetDto);
        }

        requireExpectedScopeRevision(scope, request.expectedScopeRevision());

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        String oldActiveId = scope.getActiveProposalId();
        long oldRev = scope.getScopeRevision();

        if (targetId == null) {
            // Rollback to baseline (even if already at baseline -> audited no-op, no fake active history)
            if (oldActiveId != null) {
                proposalRepository.findByIdForUpdate(oldActiveId).ifPresent(oldActive -> {
                    if (oldActive.getStatus() == AdaptiveBatchProposalStatus.ACTIVE) {
                        oldActive.setStatus(AdaptiveBatchProposalStatus.SUPERSEDED);
                        proposalRepository.saveAndFlush(oldActive);
                    }
                });
            }
            scope.setActiveProposalId(null);
            scope.setScopeRevision(oldRev + 1L);
            scope.setUpdatedAt(now);
            scope = scopeRepository.saveAndFlush(scope);

            recordAudit(scope, oldActiveId, AdaptiveBatchAuditEventType.ROLLBACK, actorUserId, now,
                    trimmedReason,
                    oldActiveId, null,
                    oldRev, scope.getScopeRevision(),
                    trimmedKey, payloadSha,
                    Map.of("target", "BASELINE", "noOp", oldActiveId == null));

            return new RollbackScopeResponse(
                    proposalService.buildScopeSummary(scope),
                    oldActiveId,
                    null,
                    HeuristicConfigParser.BASELINE_WEIGHT_VERSION,
                    true,
                    null);
        }

        // Rollback to a previously activated proposal in the exact same scope
        AdaptiveBatchProposalEntity target = lockProposalOr404(targetId);
        if (!Objects.equals(target.getScopeId(), scope.getScopeId())) {
            throw new AdaptiveApiException(
                    HttpStatus.CONFLICT.value(),
                    "INVALID_ROLLBACK_TARGET",
                    "Rollback target proposal belongs to a different scope.");
        }
        if (!Boolean.TRUE.equals(target.getEverActivated())) {
            throw new AdaptiveApiException(
                    HttpStatus.CONFLICT.value(),
                    "INVALID_ROLLBACK_TARGET",
                    "Rollback target proposal was never activated previously.");
        }
        if (target.getStatus() == AdaptiveBatchProposalStatus.INVALIDATED) {
            throw new AdaptiveApiException(
                    HttpStatus.CONFLICT.value(),
                    "INVALID_ROLLBACK_TARGET",
                    "Rollback target proposal has been invalidated.");
        }

        // Revalidate PM eligibility & target evidence/baseline BEFORE touching old active pointer!
        proposalService.requireManagerEligible(scope.getProjectId(), scope.getManagerId());
        BaselineHeuristicSnapshot currentBaseline = baselineSnapshotReader.read(scope.getHeuristicMode());
        ProposalValidityResult validity = authorityVerifier.checkProposalValidity(target, currentBaseline);
        if (!validity.valid()) {
            throw new PendingProposalInvalidationException(
                    target.getProposalId(),
                    validity.reason(),
                    actorUserId,
                    "INVALID_ROLLBACK_TARGET",
                    "Rollback target proposal is no longer valid: " + validity.reason(),
                    Map.of("reason", validity.reason()));
        }

        if (oldActiveId != null && !oldActiveId.equals(target.getProposalId())) {
            proposalRepository.findByIdForUpdate(oldActiveId).ifPresent(oldActive -> {
                if (oldActive.getStatus() == AdaptiveBatchProposalStatus.ACTIVE) {
                    oldActive.setStatus(AdaptiveBatchProposalStatus.SUPERSEDED);
                    proposalRepository.saveAndFlush(oldActive);
                }
            });
        }

        target.setStatus(AdaptiveBatchProposalStatus.ACTIVE);
        target = proposalRepository.saveAndFlush(target);

        scope.setActiveProposalId(target.getProposalId());
        scope.setScopeRevision(oldRev + 1L);
        scope.setUpdatedAt(now);
        scope = scopeRepository.saveAndFlush(scope);

        recordAudit(scope, target.getProposalId(), AdaptiveBatchAuditEventType.ROLLBACK, actorUserId, now,
                trimmedReason,
                oldActiveId, target.getProposalId(),
                oldRev, scope.getScopeRevision(),
                trimmedKey, payloadSha,
                Map.of("targetProposalId", target.getProposalId(), "noOp", Objects.equals(oldActiveId, target.getProposalId())));

        return new RollbackScopeResponse(
                proposalService.buildScopeSummary(scope),
                oldActiveId,
                target.getProposalId(),
                target.getWeightVersion(),
                false,
                proposalService.toDetailDto(target, scope));
    }

    private void requireLearningEnabled() {
        if (!proposalService.isLearningEnabled()) {
            throw new AdaptiveApiException(
                    HttpStatus.CONFLICT.value(),
                    "ADAPTIVE_DISABLED",
                    "Adaptive batch learning is currently disabled.");
        }
    }

    private AdaptiveBatchProposalEntity lockProposalOr404(String proposalId) {
        if (proposalId == null || proposalId.isBlank()) {
            throw new AdaptiveApiException(HttpStatus.BAD_REQUEST.value(), "INVALID_REQUEST", "proposalId is required");
        }
        return proposalRepository.findByIdForUpdate(proposalId.trim())
                .orElseThrow(() -> new AdaptiveApiException(
                        HttpStatus.NOT_FOUND.value(),
                        "PROPOSAL_NOT_FOUND",
                        "Adaptive proposal not found: " + proposalId));
    }

    private <T> T executeWithPostTxInvalidation(Supplier<T> txAction) {
        try {
            return txAction.get();
        } catch (PendingProposalInvalidationException pending) {
            // Outer transaction has rolled back and released all proposal/scope row locks.
            // Reconcile invalidation now in a clean REQUIRES_NEW transaction without self-blocking.
            invalidationReconciler.invalidateProposalIfNeeded(
                    pending.proposalId, pending.invalidationReason, pending.actorUserId);
            throw new AdaptiveApiException(
                    HttpStatus.CONFLICT.value(),
                    pending.errorCode,
                    pending.message,
                    pending.params);
        }
    }

    private boolean hasReusedHoldoutSampleSetInScope(
            String scopeId, String proposalId, String currentHoldoutSampleSetSha) {
        List<AdaptiveBatchProposalSampleEntity> otherSamples = sampleRepository
                .findOtherScopeValidationSamples(scopeId, proposalId);
        if (otherSamples.isEmpty()) {
            return false;
        }
        Map<String, List<HoldoutSampleIdentity>> byProposal = new LinkedHashMap<>();
        for (AdaptiveBatchProposalSampleEntity sample : otherSamples) {
            byProposal.computeIfAbsent(sample.getProposalId(), ignored -> new ArrayList<>())
                    .add(new HoldoutSampleIdentity(
                            sample.getDecisionId(),
                            sample.getSnapshotId(),
                            sample.getTaskId(),
                            sample.getEvaluationId(),
                            sample.getEvaluationVersion()));
        }
        for (List<HoldoutSampleIdentity> identities : byProposal.values()) {
            String priorDigest = AdaptiveTrainingDatasetBuilder.computeHoldoutSampleSetDigest(identities);
            if (Objects.equals(priorDigest, currentHoldoutSampleSetSha)) {
                return true;
            }
        }
        return false;
    }

    private BaselineHeuristicSnapshot verifyScopeAndProposalValidOrInvalidate(
            AdaptiveBatchProposalEntity proposal, long actorUserId) {
        proposalService.requireManagerEligible(proposal.getProjectId(), proposal.getManagerId());
        BaselineHeuristicSnapshot currentBaseline = baselineSnapshotReader.read(proposal.getHeuristicMode());
        ProposalValidityResult validity = authorityVerifier.checkProposalValidity(proposal, currentBaseline);
        if (!validity.valid()) {
            String errorCode = mapEvidenceErrorCode(validity.failure());
            throw new PendingProposalInvalidationException(
                    proposal.getProposalId(),
                    validity.reason(),
                    actorUserId,
                    errorCode,
                    "Proposal is no longer valid and has been invalidated: " + validity.reason(),
                    Map.of("proposalId", proposal.getProposalId(), "reason", validity.reason()));
        }
        return currentBaseline;
    }

    private static final class PendingProposalInvalidationException extends RuntimeException {
        final String proposalId;
        final String invalidationReason;
        final Long actorUserId;
        final String errorCode;
        final String message;
        final Map<String, Object> params;

        PendingProposalInvalidationException(
                String proposalId,
                String invalidationReason,
                Long actorUserId,
                String errorCode,
                String message,
                Map<String, Object> params) {
            super(message);
            this.proposalId = proposalId;
            this.invalidationReason = invalidationReason;
            this.actorUserId = actorUserId;
            this.errorCode = errorCode;
            this.message = message;
            this.params = params;
        }
    }

    private static String mapEvidenceErrorCode(EvidenceFailure failure) {
        if (failure == null) {
            return "EVIDENCE_INVALIDATED";
        }
        return switch (failure) {
            case BASELINE_FINGERPRINT_MISMATCH -> "BASELINE_DRIFT";
            case SCORER_VERSION_MISMATCH, NORMALIZATION_VERSION_MISMATCH -> "SCORER_VERSION_MISMATCH";
            default -> "EVIDENCE_INVALIDATED";
        };
    }

    private Optional<AdaptiveBatchAuditEventEntity> findIdempotentAuditOrThrowConflict(
            String scopeId,
            AdaptiveBatchAuditEventType type,
            long actorUserId,
            String idempotencyKey,
            String payloadSha) {
        Optional<AdaptiveBatchAuditEventEntity> existing = auditEventRepository
                .findByScopeIdAndEventTypeAndActorUserIdAndIdempotencyKey(scopeId, type, actorUserId, idempotencyKey);
        if (existing.isPresent() && !Objects.equals(existing.get().getRequestPayloadSha256(), payloadSha)) {
            throw new AdaptiveApiException(
                    HttpStatus.CONFLICT.value(),
                    "IDEMPOTENCY_PAYLOAD_MISMATCH",
                    "Idempotency key was already used with a different request payload.");
        }
        return existing;
    }

    private static void requireExpectedProposalVersion(AdaptiveBatchProposalEntity proposal, Long expectedVersion) {
        long actual = proposal.getVersion() != null ? proposal.getVersion() : 0L;
        if (!Objects.equals(expectedVersion, actual)) {
            throw new AdaptiveApiException(
                    HttpStatus.CONFLICT.value(),
                    "STALE_PROPOSAL_VERSION",
                    "Proposal version is stale; refresh and retry.",
                    Map.of("expectedVersion", expectedVersion, "actualVersion", actual));
        }
    }

    private static void requireExpectedScopeRevision(AdaptiveBatchScopeEntity scope, Long expectedRevision) {
        long actual = scope.getScopeRevision() != null ? scope.getScopeRevision() : 0L;
        if (!Objects.equals(expectedRevision, actual)) {
            throw new AdaptiveApiException(
                    HttpStatus.CONFLICT.value(),
                    "STALE_SCOPE_REVISION",
                    "Scope revision is stale; refresh and retry.",
                    Map.of("expectedScopeRevision", expectedRevision, "actualScopeRevision", actual));
        }
    }

    private void recordAudit(
            AdaptiveBatchScopeEntity scope,
            String proposalId,
            AdaptiveBatchAuditEventType type,
            Long actorUserId,
            Instant occurredAt,
            String reason,
            String oldActiveId,
            String newActiveId,
            Long oldRev,
            Long newRev,
            String idempotencyKey,
            String payloadSha,
            Map<String, Object> details) {
        auditEventRepository.saveAndFlush(AdaptiveBatchAuditEventEntity.builder()
                .eventId("ab-evt-" + UUID.randomUUID())
                .scopeId(scope.getScopeId())
                .projectId(scope.getProjectId())
                .managerId(scope.getManagerId())
                .heuristicMode(scope.getHeuristicMode())
                .proposalId(proposalId)
                .eventType(type)
                .actorUserId(actorUserId)
                .occurredAt(occurredAt)
                .reason(reason)
                .oldActiveProposalId(oldActiveId)
                .newActiveProposalId(newActiveId)
                .oldScopeRevision(oldRev)
                .newScopeRevision(newRev)
                .idempotencyKey(idempotencyKey)
                .requestPayloadSha256(payloadSha)
                .detailsJson(details == null ? null : new LinkedHashMap<>(details))
                .build());
    }
}
