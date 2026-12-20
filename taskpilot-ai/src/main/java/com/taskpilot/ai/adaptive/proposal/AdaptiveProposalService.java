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
import com.taskpilot.ai.adaptive.proposal.AdaptiveAuthorityAndEvidenceVerifier.EligibilityFailure;
import com.taskpilot.ai.adaptive.proposal.AdaptiveAuthorityAndEvidenceVerifier.ManagerEligibilityResult;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalDtos.GenerateProposalRequest;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalDtos.PartitionMetricsDto;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalDtos.ProposalAuditEventDto;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalDtos.ProposalDetailDto;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalDtos.ProposalListResponse;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalDtos.ProposalSummaryDto;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalDtos.RollbackTargetDto;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalDtos.ScopeSummaryDto;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalDtos.WeightVectorDto;
import com.taskpilot.ai.adaptive.scoring.AdaptiveScope;
import com.taskpilot.ai.adaptive.scoring.ProjectCandidateScorer;
import com.taskpilot.ai.adaptive.training.AdaptiveEvaluationService;
import com.taskpilot.ai.adaptive.training.AdaptiveGridSearch;
import com.taskpilot.ai.adaptive.training.AdaptiveTrainingDataset;
import com.taskpilot.ai.adaptive.training.AdaptiveTrainingDatasetBuilder;
import com.taskpilot.ai.adaptive.training.AdaptiveTrainingSample;
import com.taskpilot.ai.adaptive.training.PartitionMetrics;
import com.taskpilot.ai.dto.CandidateFeatureDto;
import com.taskpilot.ai.heuristic.BaselineHeuristicSnapshot;
import com.taskpilot.ai.heuristic.BaselineHeuristicSnapshotReader;
import com.taskpilot.ai.heuristic.HeuristicConfigParser;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Generates immutable frozen TRAIN proposals, lists scoped proposals, and retrieves full detail.
 */
@Service
public class AdaptiveProposalService {

    public static final String WEIGHT_VERSION_PREFIX = "adaptive:";
    public static final int DEFAULT_PAGE_SIZE = 20;
    public static final int MAX_PAGE_SIZE = 100;

    private final AdaptiveBatchScopeRepository scopeRepository;
    private final AdaptiveBatchProposalRepository proposalRepository;
    private final AdaptiveBatchProposalSampleRepository sampleRepository;
    private final AdaptiveBatchAuditEventRepository auditEventRepository;
    private final AdaptiveTrainingDatasetBuilder datasetBuilder;
    private final AdaptiveGridSearch gridSearch;
    private final BaselineHeuristicSnapshotReader baselineSnapshotReader;
    private final AdaptiveAuthorityAndEvidenceVerifier authorityVerifier;
    private final Clock clock;
    private final TransactionTemplate generationTransaction;

    @Value("${ai.adaptive.learning-enabled:false}")
    private boolean learningEnabled = false;

    @Autowired
    public AdaptiveProposalService(
            AdaptiveBatchScopeRepository scopeRepository,
            AdaptiveBatchProposalRepository proposalRepository,
            AdaptiveBatchProposalSampleRepository sampleRepository,
            AdaptiveBatchAuditEventRepository auditEventRepository,
            AdaptiveTrainingDatasetBuilder datasetBuilder,
            AdaptiveGridSearch gridSearch,
            BaselineHeuristicSnapshotReader baselineSnapshotReader,
            AdaptiveAuthorityAndEvidenceVerifier authorityVerifier,
            Optional<Clock> clock,
            PlatformTransactionManager transactionManager) {
        this.scopeRepository = scopeRepository;
        this.proposalRepository = proposalRepository;
        this.sampleRepository = sampleRepository;
        this.auditEventRepository = auditEventRepository;
        this.datasetBuilder = datasetBuilder;
        this.gridSearch = gridSearch;
        this.baselineSnapshotReader = baselineSnapshotReader;
        this.authorityVerifier = authorityVerifier;
        this.clock = clock != null ? clock.orElse(Clock.systemUTC()) : Clock.systemUTC();
        this.generationTransaction = new TransactionTemplate(transactionManager);
        this.generationTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public boolean isLearningEnabled() {
        return learningEnabled;
    }

    public void setLearningEnabled(boolean learningEnabled) {
        this.learningEnabled = learningEnabled;
    }

    public ProposalDetailDto generateProposal(long actorUserId, GenerateProposalRequest request) {
        try {
            return generationTransaction.execute(status -> generateProposalInTx(actorUserId, request));
        } catch (DataIntegrityViolationException firstConflict) {
            // PostgreSQL aborts the losing transaction on a unique violation. Only
            // replay after TransactionTemplate has rolled it back and released locks.
            try {
                return generationTransaction.execute(status -> generateProposalInTx(actorUserId, request));
            } catch (DataIntegrityViolationException secondConflict) {
                throw new AdaptiveApiException(HttpStatus.CONFLICT.value(), "PROPOSAL_CONFLICT",
                        "Concurrent proposal generation conflict; please retry.");
            }
        }
    }

    private ProposalDetailDto generateProposalInTx(long actorUserId, GenerateProposalRequest request) {
        if (!learningEnabled) {
            throw new AdaptiveApiException(
                    HttpStatus.CONFLICT.value(),
                    "ADAPTIVE_DISABLED",
                    "Adaptive batch learning is currently disabled.");
        }
        if (request == null || request.projectId() == null || request.managerId() == null
                || request.cutoffAt() == null || request.idempotencyKey() == null
                || request.idempotencyKey().isBlank()) {
            throw new AdaptiveApiException(
                    HttpStatus.BAD_REQUEST.value(),
                    "INVALID_REQUEST",
                    "projectId, managerId, mode, cutoffAt, and idempotencyKey are required.");
        }

        String normalizedMode = normalizeModeOrThrow(request.mode());
        if (!AdaptiveScope.PILOT_MODE.equals(normalizedMode)) {
            throw new AdaptiveApiException(
                    HttpStatus.BAD_REQUEST.value(),
                    "UNSUPPORTED_MODE",
                    "Adaptive batch learning only supports BALANCED mode.",
                    Map.of("mode", normalizedMode));
        }

        String trimmedKey = request.idempotencyKey().trim();
        String expectedFp = request.expectedBaselineFingerprint() != null
                && !request.expectedBaselineFingerprint().isBlank()
                ? request.expectedBaselineFingerprint().trim()
                : null;
        Instant cutoffUtc = request.cutoffAt().truncatedTo(ChronoUnit.MICROS);
        String payloadSha = sha256Hex("GENERATE|" + request.projectId() + "|" + request.managerId()
                + "|" + normalizedMode + "|" + cutoffUtc + "|" + Objects.toString(expectedFp, ""));

        Optional<AdaptiveBatchProposalEntity> existingOpt =
                proposalRepository.findByCreatedByUserIdAndIdempotencyKey(actorUserId, trimmedKey);
        if (existingOpt.isPresent()) {
            AdaptiveBatchProposalEntity existing = existingOpt.get();
            if (!Objects.equals(existing.getRequestPayloadSha256(), payloadSha)) {
                throw new AdaptiveApiException(
                        HttpStatus.CONFLICT.value(),
                        "IDEMPOTENCY_PAYLOAD_MISMATCH",
                        "Idempotency key was already used with a different proposal generation request.");
            }
            AdaptiveBatchScopeEntity existingScope = scopeRepository.findById(existing.getScopeId()).orElse(null);
            return toDetailDto(existing, existingScope);
        }

        requireManagerEligible(request.projectId(), request.managerId());

        BaselineHeuristicSnapshot baseline = baselineSnapshotReader.read(normalizedMode);
        if (expectedFp != null && !expectedFp.equals(baseline.baselineFingerprint())) {
            throw new AdaptiveApiException(
                    HttpStatus.CONFLICT.value(),
                    "BASELINE_DRIFT",
                    "Baseline heuristic configuration changed since the client observed it; refresh and retry.",
                    Map.of("expectedBaselineFingerprint", expectedFp,
                            "currentBaselineFingerprint", baseline.baselineFingerprint()));
        }

        AdaptiveScope scope = AdaptiveScope.balanced(request.projectId(), request.managerId());
        AdaptiveTrainingDataset dataset = datasetBuilder.build(scope, cutoffUtc, null, baseline);
        if (dataset.truncated()) {
            throw new AdaptiveApiException(
                    HttpStatus.CONFLICT.value(),
                    "DATASET_LIMIT_REACHED",
                    "Scope exceeds the maximum outcome evaluation limit for training.");
        }
        if (!dataset.canGenerateProposal()) {
            throw new AdaptiveApiException(
                    HttpStatus.CONFLICT.value(),
                    "INSUFFICIENT_TRAIN_DATA",
                    "At least 20 eligible independent-reviewed training samples before cutoffAt are required.",
                    Map.of("trainCount", dataset.trainSamples().size(),
                            "requiredCount", AdaptiveTrainingDataset.MIN_TRAIN_SAMPLES));
        }

        AdaptiveGridSearch.SearchResult searchResult = gridSearch.fit(dataset, baseline.config());
        if (searchResult.status() == AdaptiveGridSearch.SearchStatus.NO_SEARCH_SPACE) {
            throw new AdaptiveApiException(
                    HttpStatus.CONFLICT.value(),
                    "NO_SEARCH_SPACE",
                    "Baseline performance weight leaves no search space for Fit/Workload tuning.");
        }

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        AdaptiveBatchScopeEntity scopeEntity = findOrCreateScope(scope, now);

        String proposalId = UUID.randomUUID().toString();
        String weightVersion = WEIGHT_VERSION_PREFIX + proposalId;

        List<String> initialLimitations = new ArrayList<>();
        initialLimitations.add(AdaptiveEvaluationService.LIMITATION_EXPLORATORY_SMALL_SAMPLE);
        if (dataset.defaultPerformanceTrainCount() > 0) {
            initialLimitations.add(AdaptiveEvaluationService.LIMITATION_DEFAULT_PERFORMANCE_PRIOR);
        }

        AdaptiveBatchProposalEntity proposal = AdaptiveBatchProposalEntity.builder()
                .proposalId(proposalId)
                .scopeId(scopeEntity.getScopeId())
                .projectId(scope.projectId())
                .managerId(scope.managerId())
                .heuristicMode(scope.mode())
                .status(AdaptiveBatchProposalStatus.WAITING_VALIDATION)
                .baselineFitWeight(searchResult.baselineWeights().fitWeight())
                .baselineLoadWeight(searchResult.baselineWeights().loadWeight())
                .baselinePerformanceWeight(searchResult.baselineWeights().performanceWeight())
                .candidateFitWeight(searchResult.candidateWeights().fitWeight())
                .candidateLoadWeight(searchResult.candidateWeights().loadWeight())
                .candidatePerformanceWeight(searchResult.candidateWeights().performanceWeight())
                .baselineAlpha(searchResult.baselineAlpha())
                .selectedAlpha(searchResult.selectedAlpha())
                .l1Distance(searchResult.l1DistanceFromBaseline())
                .candidateDiffersFromBaseline(searchResult.candidateDiffersFromBaseline())
                .baselineFingerprint(baseline.baselineFingerprint())
                .weightVersion(weightVersion)
                .manifestVersion(AdaptiveTrainingDataset.MANIFEST_VERSION)
                .scorerVersion(ProjectCandidateScorer.SCORER_VERSION)
                .normalizationVersion(ProjectCandidateScorer.NORMALIZATION_VERSION)
                .algorithmVersion(AdaptiveGridSearch.ALGORITHM_VERSION)
                .evaluationPolicyVersion(AdaptiveEvaluationService.EVALUATION_POLICY_VERSION)
                .cutoffAt(cutoffUtc)
                .evaluationAsOf(null)
                .trainSampleCount(dataset.trainSamples().size())
                .validationSampleCount(0)
                .trainManifestSha256(dataset.trainManifestSha256())
                .validationManifestSha256(null)
                .manifestSha256(dataset.manifestSha256())
                .trainMetricsJson(toMetricsMap(searchResult.trainMetrics()))
                .validationMetricsJson(null)
                .exclusionsJson(new LinkedHashMap<>(dataset.exclusionCounts()))
                .limitationsJson(initialLimitations)
                .gateReason(searchResult.candidateDiffersFromBaseline()
                        ? "WAITING_VALIDATION"
                        : "NO_TRAIN_IMPROVEMENT_WAITING_VALIDATION")
                .holdoutReused(Boolean.FALSE)
                .everActivated(Boolean.FALSE)
                .createdByUserId(actorUserId)
                .createdAt(now)
                .idempotencyKey(trimmedKey)
                .requestPayloadSha256(payloadSha)
                .build();

        proposal = proposalRepository.saveAndFlush(proposal);

        List<AdaptiveBatchProposalSampleEntity> frozenTrainSamples = toSampleEntities(
                proposalId, "TRAIN", dataset.trainSamples(), dataset.trainManifestSha256(), now);
        sampleRepository.saveAllAndFlush(frozenTrainSamples);

        auditEventRepository.saveAndFlush(AdaptiveBatchAuditEventEntity.builder()
                .eventId("ab-evt-" + UUID.randomUUID())
                .scopeId(scopeEntity.getScopeId())
                .projectId(scope.projectId())
                .managerId(scope.managerId())
                .heuristicMode(scope.mode())
                .proposalId(proposalId)
                .eventType(AdaptiveBatchAuditEventType.GENERATE)
                .actorUserId(actorUserId)
                .occurredAt(now)
                .oldActiveProposalId(scopeEntity.getActiveProposalId())
                .newActiveProposalId(scopeEntity.getActiveProposalId())
                .oldScopeRevision(scopeEntity.getScopeRevision())
                .newScopeRevision(scopeEntity.getScopeRevision())
                .idempotencyKey(trimmedKey)
                .requestPayloadSha256(payloadSha)
                .detailsJson(Map.of(
                        "trainSampleCount", dataset.trainSamples().size(),
                        "trainManifestSha256", dataset.trainManifestSha256(),
                        "baselineFingerprint", baseline.baselineFingerprint(),
                        "selectedAlpha", searchResult.selectedAlpha()))
                .build());

        return toDetailDto(proposal, scopeEntity);
    }

    @Transactional(readOnly = true)
    public ProposalListResponse listProposals(Long projectId, Long managerId, String mode, int page, int size) {
        if (page < 0 || size < 1 || size > MAX_PAGE_SIZE) {
            throw new AdaptiveApiException(
                    HttpStatus.BAD_REQUEST.value(),
                    "INVALID_PAGINATION",
                    "page must be >= 0 and size must be between 1 and " + MAX_PAGE_SIZE);
        }

        String normalizedMode = (mode == null || mode.isBlank()) ? null : normalizeModeOrThrow(mode);
        Page<AdaptiveBatchProposalEntity> proposalPage = proposalRepository.findScopedProposals(
                projectId, managerId, normalizedMode, PageRequest.of(page, size));

        String effectiveModeForScope = normalizedMode != null ? normalizedMode : AdaptiveScope.PILOT_MODE;
        ScopeSummaryDto scopeSummary = null;
        if (projectId != null && managerId != null && AdaptiveScope.PILOT_MODE.equals(effectiveModeForScope)) {
            Optional<AdaptiveBatchScopeEntity> scopeOpt = scopeRepository
                    .findByProjectIdAndManagerIdAndHeuristicMode(projectId, managerId, effectiveModeForScope);
            scopeSummary = scopeOpt.map(this::buildScopeSummary).orElseGet(() -> new ScopeSummaryDto(
                    null, projectId, managerId, effectiveModeForScope,
                    null, HeuristicConfigParser.BASELINE_WEIGHT_VERSION, 0L, null, List.of()));
        }

        String currentBaselineFp = null;
        try {
            currentBaselineFp = baselineSnapshotReader.read(AdaptiveScope.PILOT_MODE).baselineFingerprint();
        } catch (Exception ignored) {
            // Keep list endpoint resilient if baseline setting is temporarily missing
        }

        Map<String, AdaptiveBatchScopeEntity> scopesById = new LinkedHashMap<>();
        for (AdaptiveBatchProposalEntity p : proposalPage.getContent()) {
            scopesById.computeIfAbsent(p.getScopeId(), id -> scopeRepository.findById(id).orElse(null));
        }

        List<ProposalSummaryDto> summaries = proposalPage.getContent().stream()
                .map(p -> toSummaryDto(p, scopesById.get(p.getScopeId())))
                .toList();

        return new ProposalListResponse(
                learningEnabled,
                currentBaselineFp,
                scopeSummary,
                summaries,
                proposalPage.getNumber(),
                proposalPage.getSize(),
                proposalPage.getTotalElements(),
                proposalPage.getTotalPages());
    }

    @Transactional(readOnly = true)
    public ProposalDetailDto getProposalDetail(String proposalId) {
        if (proposalId == null || proposalId.isBlank()) {
            throw new AdaptiveApiException(HttpStatus.BAD_REQUEST.value(), "INVALID_REQUEST", "proposalId is required");
        }
        AdaptiveBatchProposalEntity proposal = proposalRepository.findById(proposalId.trim())
                .orElseThrow(() -> new AdaptiveApiException(
                        HttpStatus.NOT_FOUND.value(),
                        "PROPOSAL_NOT_FOUND",
                        "Adaptive proposal not found: " + proposalId));
        AdaptiveBatchScopeEntity scope = scopeRepository.findById(proposal.getScopeId()).orElse(null);
        return toDetailDto(proposal, scope);
    }

    ScopeSummaryDto buildScopeSummary(AdaptiveBatchScopeEntity scope) {
        String activeWeightVersion = HeuristicConfigParser.BASELINE_WEIGHT_VERSION;
        if (scope.getActiveProposalId() != null) {
            activeWeightVersion = proposalRepository.findById(scope.getActiveProposalId())
                    .map(AdaptiveBatchProposalEntity::getWeightVersion)
                    .orElse(HeuristicConfigParser.BASELINE_WEIGHT_VERSION);
        }
        List<AdaptiveBatchProposalEntity> allInScope = proposalRepository.findScopedProposals(
                scope.getProjectId(), scope.getManagerId(), scope.getHeuristicMode(), PageRequest.of(0, 100)).getContent();
        List<RollbackTargetDto> rollbackTargets = allInScope.stream()
                .filter(p -> Boolean.TRUE.equals(p.getEverActivated()))
                .filter(p -> p.getStatus() != AdaptiveBatchProposalStatus.INVALIDATED)
                .filter(p -> !Objects.equals(p.getProposalId(), scope.getActiveProposalId()))
                .map(p -> new RollbackTargetDto(
                        p.getProposalId(),
                        p.getWeightVersion(),
                        p.getStatus(),
                        p.getActivatedAt(),
                        new WeightVectorDto(
                                p.getCandidateFitWeight(),
                                p.getCandidateLoadWeight(),
                                p.getCandidatePerformanceWeight())))
                .toList();
        return new ScopeSummaryDto(
                scope.getScopeId(),
                scope.getProjectId(),
                scope.getManagerId(),
                scope.getHeuristicMode(),
                scope.getActiveProposalId(),
                activeWeightVersion,
                scope.getScopeRevision(),
                scope.getUpdatedAt(),
                rollbackTargets);
    }

    ProposalDetailDto toDetailDto(AdaptiveBatchProposalEntity p, AdaptiveBatchScopeEntity scope) {
        List<ProposalAuditEventDto> audits = auditEventRepository
                .findByProposalIdOrderByOccurredAtDescEventIdDesc(p.getProposalId())
                .stream()
                .limit(25)
                .map(a -> new ProposalAuditEventDto(
                        a.getEventId(),
                        a.getProposalId(),
                        a.getEventType(),
                        a.getActorUserId(),
                        a.getOccurredAt(),
                        a.getReason(),
                        a.getOldActiveProposalId(),
                        a.getNewActiveProposalId(),
                        a.getOldScopeRevision(),
                        a.getNewScopeRevision()))
                .toList();

        boolean activeInScope = scope != null && Objects.equals(scope.getActiveProposalId(), p.getProposalId());
        long scopeRev = scope != null ? scope.getScopeRevision() : 0L;

        return new ProposalDetailDto(
                p.getProposalId(),
                p.getScopeId(),
                p.getProjectId(),
                p.getManagerId(),
                p.getHeuristicMode(),
                p.getStatus(),
                p.getWeightVersion(),
                p.getBaselineFingerprint(),
                p.getManifestVersion(),
                p.getScorerVersion(),
                p.getNormalizationVersion(),
                p.getAlgorithmVersion(),
                p.getEvaluationPolicyVersion(),
                new WeightVectorDto(p.getBaselineFitWeight(), p.getBaselineLoadWeight(), p.getBaselinePerformanceWeight()),
                new WeightVectorDto(p.getCandidateFitWeight(), p.getCandidateLoadWeight(), p.getCandidatePerformanceWeight()),
                p.getBaselineAlpha(),
                p.getSelectedAlpha(),
                p.getL1Distance(),
                Boolean.TRUE.equals(p.getCandidateDiffersFromBaseline()),
                p.getCutoffAt(),
                p.getEvaluationAsOf(),
                p.getTrainSampleCount(),
                p.getValidationSampleCount(),
                p.getTrainManifestSha256(),
                p.getValidationManifestSha256(),
                p.getManifestSha256(),
                fromMetricsMap(p.getTrainMetricsJson()),
                fromMetricsMap(p.getValidationMetricsJson()),
                p.getExclusionsJson() == null ? Map.of() : p.getExclusionsJson(),
                p.getLimitationsJson() == null ? List.of() : p.getLimitationsJson(),
                p.getGateReason(),
                Boolean.TRUE.equals(p.getHoldoutReused()),
                Boolean.TRUE.equals(p.getEverActivated()),
                activeInScope,
                p.getCreatedByUserId(),
                p.getCreatedAt(),
                p.getEvaluatedByUserId(),
                p.getEvaluatedAt(),
                p.getApprovedByUserId(),
                p.getApprovedAt(),
                p.getApprovalReason(),
                p.getActivatedByUserId(),
                p.getActivatedAt(),
                p.getInvalidatedAt(),
                p.getInvalidationReason(),
                p.getVersion() != null ? p.getVersion() : 0L,
                scopeRev,
                learningEnabled,
                audits);
    }

    ProposalSummaryDto toSummaryDto(AdaptiveBatchProposalEntity p, AdaptiveBatchScopeEntity scope) {
        boolean activeInScope = scope != null && Objects.equals(scope.getActiveProposalId(), p.getProposalId());
        long scopeRev = scope != null ? scope.getScopeRevision() : 0L;
        return new ProposalSummaryDto(
                p.getProposalId(),
                p.getScopeId(),
                p.getProjectId(),
                p.getManagerId(),
                p.getHeuristicMode(),
                p.getStatus(),
                p.getWeightVersion(),
                p.getBaselineFingerprint(),
                new WeightVectorDto(p.getBaselineFitWeight(), p.getBaselineLoadWeight(), p.getBaselinePerformanceWeight()),
                new WeightVectorDto(p.getCandidateFitWeight(), p.getCandidateLoadWeight(), p.getCandidatePerformanceWeight()),
                Boolean.TRUE.equals(p.getCandidateDiffersFromBaseline()),
                p.getCutoffAt(),
                p.getEvaluationAsOf(),
                p.getTrainSampleCount(),
                p.getValidationSampleCount(),
                fromMetricsMap(p.getTrainMetricsJson()),
                fromMetricsMap(p.getValidationMetricsJson()),
                p.getGateReason(),
                Boolean.TRUE.equals(p.getHoldoutReused()),
                Boolean.TRUE.equals(p.getEverActivated()),
                activeInScope,
                p.getVersion() != null ? p.getVersion() : 0L,
                scopeRev,
                p.getCreatedAt(),
                p.getEvaluatedAt(),
                p.getApprovedAt(),
                p.getActivatedAt(),
                p.getInvalidatedAt(),
                p.getInvalidationReason());
    }

    void requireManagerEligible(long projectId, long managerId) {
        ManagerEligibilityResult result = authorityVerifier.checkManagerEligibility(projectId, managerId);
        if (result.eligible()) {
            return;
        }
        if (result.failure() == EligibilityFailure.PROJECT_NOT_FOUND) {
            throw new AdaptiveApiException(
                    HttpStatus.NOT_FOUND.value(),
                    "PROJECT_NOT_FOUND",
                    result.detail(),
                    Map.of("projectId", projectId));
        }
        if (result.failure() == EligibilityFailure.PROJECT_ARCHIVED) {
            throw new AdaptiveApiException(
                    HttpStatus.CONFLICT.value(),
                    "PROJECT_ARCHIVED",
                    result.detail(),
                    Map.of("projectId", projectId));
        }
        throw new AdaptiveApiException(
                HttpStatus.CONFLICT.value(),
                "MANAGER_INELIGIBLE",
                result.detail(),
                Map.of("projectId", projectId, "managerId", managerId));
    }

    private AdaptiveBatchScopeEntity findOrCreateScope(AdaptiveScope scope, Instant now) {
        Optional<AdaptiveBatchScopeEntity> existing = scopeRepository.findForUpdate(
                scope.projectId(), scope.managerId(), scope.mode());
        if (existing.isPresent()) {
            return existing.get();
        }
        return scopeRepository.saveAndFlush(AdaptiveBatchScopeEntity.builder()
                    .scopeId("ab-scope-" + UUID.randomUUID())
                    .projectId(scope.projectId())
                    .managerId(scope.managerId())
                    .heuristicMode(scope.mode())
                    .activeProposalId(null)
                    .scopeRevision(0L)
                    .createdAt(now)
                    .updatedAt(now)
                    .build());
    }

    static List<AdaptiveBatchProposalSampleEntity> toSampleEntities(
            String proposalId,
            String partitionType,
            List<AdaptiveTrainingSample> samples,
            String manifestDigest,
            Instant now) {
        List<AdaptiveBatchProposalSampleEntity> entities = new ArrayList<>(samples.size());
        for (AdaptiveTrainingSample s : samples) {
            List<Map<String, Object>> features = s.candidates().stream()
                    .map(AdaptiveProposalService::toFeatureMap)
                    .toList();
            entities.add(AdaptiveBatchProposalSampleEntity.builder()
                    .sampleId("ab-smp-" + UUID.randomUUID())
                    .proposalId(proposalId)
                    .projectId(s.projectId())
                    .partitionType(partitionType)
                    .rowId(s.rowId())
                    .snapshotId(s.snapshotId())
                    .decisionId(s.decisionId())
                    .taskId(s.taskId())
                    .evaluationId(s.evaluationId())
                    .evaluationVersion(s.evaluationVersion())
                    .decisionAt(s.decisionAt())
                    .reviewedAt(s.reviewedAt())
                    .selectedCandidateId(s.selectedCandidateId())
                    .recommendedCandidateId(s.recommendedCandidateId())
                    .decisionType(s.decisionType() != null ? s.decisionType().name() : "UNKNOWN")
                    .sourceWeightVersion(s.sourceWeightVersion())
                    .sourceBaselineFingerprint(s.sourceBaselineFingerprint())
                    .sourceScoringModelVersion(s.sourceScoringModelVersion())
                    .sourceNormalizationContract(s.sourceNormalizationContract())
                    .hasDefaultPerformance(s.hasDefaultPerformance())
                    .chosenQualityRating(s.chosenQualityRating())
                    .chosenOnTime(s.chosenOnTime())
                    .featuresJson(features)
                    .manifestDigest(manifestDigest)
                    .createdAt(now)
                    .build());
        }
        return entities;
    }

    private static Map<String, Object> toFeatureMap(CandidateFeatureDto c) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("candidateId", c.candidateId());
        map.put("fit", c.fit());
        map.put("load", c.load());
        map.put("performanceInput", c.performanceInput());
        map.put("performanceStatus", c.performanceStatus());
        map.put("recommended", c.recommended());
        map.put("selected", c.selected());
        return map;
    }

    static Map<String, Object> toMetricsMap(PartitionMetrics m) {
        if (m == null) {
            return null;
        }
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("sampleCount", m.sampleCount());
        map.put("baselineTop1Count", m.baselineTop1Count());
        map.put("baselineTop1Accuracy", m.baselineTop1Accuracy());
        map.put("baselineMrr", m.baselineMrr());
        map.put("candidateTop1Count", m.candidateTop1Count());
        map.put("candidateTop1Accuracy", m.candidateTop1Accuracy());
        map.put("candidateMrr", m.candidateMrr());
        map.put("top1DeltaCount", m.top1DeltaCount());
        map.put("top1Delta", m.top1Delta());
        map.put("mrrDelta", m.mrrDelta());
        map.put("rankingChangedCount", m.rankingChangedCount());
        map.put("defaultPerformanceSampleCount", m.defaultPerformanceSampleCount());
        return map;
    }

    static PartitionMetricsDto fromMetricsMap(Map<String, Object> map) {
        if (map == null || map.isEmpty()) {
            return null;
        }
        return new PartitionMetricsDto(
                asInt(map.get("sampleCount")),
                asInt(map.get("baselineTop1Count")),
                asDouble(map.get("baselineTop1Accuracy")),
                asDouble(map.get("baselineMrr")),
                asInt(map.get("candidateTop1Count")),
                asDouble(map.get("candidateTop1Accuracy")),
                asDouble(map.get("candidateMrr")),
                asInt(map.get("top1DeltaCount")),
                asDouble(map.get("top1Delta")),
                asDouble(map.get("mrrDelta")),
                asInt(map.get("rankingChangedCount")),
                asInt(map.get("defaultPerformanceSampleCount")));
    }

    static String normalizeModeOrThrow(String mode) {
        if (mode == null || mode.isBlank()) {
            throw new AdaptiveApiException(HttpStatus.BAD_REQUEST.value(), "INVALID_REQUEST", "mode is required");
        }
        String normalized = mode.trim().toUpperCase(Locale.ROOT);
        if (!normalized.equals("BALANCED") && !normalized.equals("URGENT") && !normalized.equals("TRAINING")) {
            throw new AdaptiveApiException(
                    HttpStatus.BAD_REQUEST.value(),
                    "UNSUPPORTED_MODE",
                    "Unsupported heuristic mode: " + mode,
                    Map.of("mode", normalized));
        }
        return normalized;
    }

    static String sha256Hex(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static int asInt(Object value) {
        return value instanceof Number n ? n.intValue() : 0;
    }

    private static double asDouble(Object value) {
        return value instanceof Number n ? n.doubleValue() : 0.0;
    }
}

