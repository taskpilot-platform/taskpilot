package com.taskpilot.ai.adaptive.training;

import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.taskpilot.ai.adaptive.scoring.AdaptiveScope;
import com.taskpilot.ai.adaptive.scoring.ProjectCandidateScorer;
import com.taskpilot.ai.adaptive.training.AdaptiveTrainingDataset.EligibilityStatus;
import com.taskpilot.ai.assignment.port.out.RecommendationDecisionEventPort;
import com.taskpilot.ai.assignment.port.out.RecommendationSnapshotPort;
import com.taskpilot.ai.dto.AdaptiveDatasetQualityReportDto;
import com.taskpilot.ai.dto.AdaptiveDatasetRowDto;
import com.taskpilot.ai.dto.CandidateFeatureDto;
import com.taskpilot.ai.dto.ChosenTaskOutcomeDiagnosticsDto;
import com.taskpilot.ai.entity.RecommendationDecisionEventEntity;
import com.taskpilot.ai.entity.RecommendationSnapshotEntity;
import com.taskpilot.ai.heuristic.BaselineHeuristicSnapshot;
import com.taskpilot.ai.heuristic.BaselineHeuristicSnapshotReader;
import com.taskpilot.ai.heuristic.HeuristicConfigParser;
import com.taskpilot.ai.heuristic.NormalizedScores;
import com.taskpilot.ai.service.AdaptiveDatasetService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Deterministic temporal dataset builder for P9 batch learning (adaptive-training-v1).
 *
 * <p>Reuses {@link AdaptiveDatasetService#buildDataset} eligible rows (never paginated sampleRows),
 * enriches decision/snapshot provenance in batch without N+1 queries, enforces zero-leakage
 * temporal splitting at {@code cutoffAt} and {@code evaluationAsOf}, deduplicates tasks across
 * partitions, and computes canonical SHA-256 digests without any random timestamps.</p>
 */
@Service
@RequiredArgsConstructor
public class AdaptiveTrainingDatasetBuilder {

    public static final String EXCLUSION_UNSUPPORTED_MODE = "UNSUPPORTED_PILOT_MODE";
    public static final String EXCLUSION_DATASET_LIMIT_REACHED = "DATASET_LIMIT_REACHED";
    public static final String EXCLUSION_MISSING_PROVENANCE = "MISSING_PROVENANCE";
    public static final String EXCLUSION_SYNTHETIC = "SYNTHETIC_EXCLUDED";
    public static final String EXCLUSION_SCOPE_MISMATCH = "SCOPE_MISMATCH";
    public static final String EXCLUSION_INCOMPATIBLE_VERSION = "INCOMPATIBLE_CONTRACT_VERSION";
    public static final String EXCLUSION_NON_BASELINE_WEIGHT_VERSION = "NON_BASELINE_WEIGHT_VERSION";
    public static final String EXCLUSION_MISSING_BASELINE_FINGERPRINT = "MISSING_BASELINE_FINGERPRINT";
    public static final String EXCLUSION_BASELINE_FINGERPRINT_MISMATCH = "BASELINE_FINGERPRINT_MISMATCH";
    public static final String EXCLUSION_INVALID_CANDIDATE_POOL = "INVALID_CANDIDATE_POOL";
    public static final String EXCLUSION_DUPLICATE_TASK = "DUPLICATE_TASK_EXCLUDED";
    public static final String EXCLUSION_DELAYED_REVIEW = "DELAYED_REVIEW_AFTER_CUTOFF";
    public static final String EXCLUSION_EVALUATION_WINDOW_NOT_SET = "EVALUATION_WINDOW_NOT_SET";
    public static final String EXCLUSION_AFTER_EVALUATION_AS_OF = "REVIEWED_AFTER_EVALUATION_AS_OF";

    private static final ObjectMapper CANONICAL_MAPPER = JsonMapper.builder()
            .addModule(new JavaTimeModule())
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
            .configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, true)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .build();

    private static final Comparator<AdaptiveTrainingSample> CHRONOLOGICAL_ORDER = Comparator
            .comparing(AdaptiveTrainingSample::decisionAt)
            .thenComparing(AdaptiveTrainingSample::decisionId)
            .thenComparingLong(AdaptiveTrainingSample::taskId)
            .thenComparingLong(AdaptiveTrainingSample::evaluationId)
            .thenComparingInt(AdaptiveTrainingSample::evaluationVersion)
            .thenComparing(AdaptiveTrainingSample::rowId);

    private final AdaptiveDatasetService datasetService;
    private final RecommendationDecisionEventPort decisionPort;
    private final RecommendationSnapshotPort snapshotPort;
    private final BaselineHeuristicSnapshotReader baselineSnapshotReader;

    @Transactional(readOnly = true)
    public AdaptiveTrainingDataset build(AdaptiveScope scope, Instant cutoffAt, Instant evaluationAsOf) {
        if (scope == null) {
            throw new IllegalArgumentException("scope must not be null");
        }
        BaselineHeuristicSnapshot baseline = baselineSnapshotReader.read(scope.mode());
        return build(scope, cutoffAt, evaluationAsOf, baseline);
    }

    @Transactional(readOnly = true)
    public AdaptiveTrainingDataset build(
            AdaptiveScope scope,
            Instant cutoffAt,
            Instant evaluationAsOf,
            BaselineHeuristicSnapshot baseline) {
        if (scope == null) {
            throw new IllegalArgumentException("scope must not be null");
        }
        if (cutoffAt == null) {
            throw new IllegalArgumentException("cutoffAt must not be null");
        }
        if (evaluationAsOf != null && evaluationAsOf.isBefore(cutoffAt)) {
            throw new IllegalArgumentException("evaluationAsOf must be >= cutoffAt");
        }
        if (baseline == null || baseline.baselineFingerprint() == null || baseline.baselineFingerprint().isBlank()) {
            throw new IllegalArgumentException("baseline snapshot with fingerprint is required");
        }

        Map<String, Long> exclusions = new TreeMap<>();

        if (!scope.isPilotMode()) {
            increment(exclusions, EXCLUSION_UNSUPPORTED_MODE);
            return buildEmptyDataset(scope, cutoffAt, evaluationAsOf, baseline.baselineFingerprint(),
                    exclusions, false, EligibilityStatus.UNSUPPORTED_MODE);
        }

        // Explicitly request page=0, limit=1 to guarantee we rely ONLY on datasetResult.eligibleRows(),
        // never on paginated report.sampleRows().
        AdaptiveDatasetService.DatasetResult datasetResult = datasetService.buildDataset(
                scope.projectId(), scope.managerId(), scope.mode(), 0, 1);
        AdaptiveDatasetQualityReportDto report = datasetResult.qualityReport();
        if (report != null && report.exclusionBreakdown() != null) {
            report.exclusionBreakdown().forEach((k, v) -> {
                if (k != null && v != null && v > 0) {
                    exclusions.merge(k, v, Long::sum);
                }
            });
        }

        boolean truncated = report != null && "DATASET_LIMIT_REACHED".equals(report.readinessStatus());
        if (truncated) {
            increment(exclusions, EXCLUSION_DATASET_LIMIT_REACHED);
            return buildEmptyDataset(scope, cutoffAt, evaluationAsOf, baseline.baselineFingerprint(),
                    exclusions, true, EligibilityStatus.DATASET_LIMIT_REACHED);
        }

        List<AdaptiveDatasetRowDto> eligibleRows = datasetResult.eligibleRows();
        if (eligibleRows == null || eligibleRows.isEmpty()) {
            return buildFinalDataset(scope, cutoffAt, evaluationAsOf, baseline.baselineFingerprint(),
                    List.of(), List.of(), 0, exclusions, false);
        }

        // Batch-load decisions and snapshots (zero N+1)
        Set<String> decisionIds = eligibleRows.stream()
                .map(AdaptiveDatasetRowDto::decisionId)
                .filter(id -> id != null && !id.isBlank())
                .collect(Collectors.toSet());
        Map<String, RecommendationDecisionEventEntity> decisionsById = decisionIds.isEmpty()
                ? Map.of()
                : decisionPort.findAllByIds(decisionIds).stream()
                        .collect(Collectors.toMap(
                                RecommendationDecisionEventEntity::getDecisionId,
                                Function.identity(),
                                (a, b) -> a));

        Set<String> snapshotIds = eligibleRows.stream()
                .map(AdaptiveDatasetRowDto::snapshotId)
                .filter(id -> id != null && !id.isBlank())
                .collect(Collectors.toSet());
        Map<String, RecommendationSnapshotEntity> snapshotsById = snapshotIds.isEmpty()
                ? Map.of()
                : snapshotPort.findAllByIds(snapshotIds).stream()
                        .collect(Collectors.toMap(
                                RecommendationSnapshotEntity::getSnapshotId,
                                Function.identity(),
                                (a, b) -> a));

        // Convert valid provenance-verified rows into candidate samples
        List<AdaptiveTrainingSample> verifiedSamples = new ArrayList<>();
        for (AdaptiveDatasetRowDto row : eligibleRows) {
            AdaptiveTrainingSample sample = validateAndBuildSample(
                    row, scope, baseline.baselineFingerprint(), decisionsById, snapshotsById, exclusions);
            if (sample != null) {
                verifiedSamples.add(sample);
            }
        }

        // Sort deterministically before task deduplication and temporal splitting
        verifiedSamples.sort(CHRONOLOGICAL_ORDER);

        // Enforce at most one decision/outcome per task across both TRAIN and VALIDATION (zero task leakage)
        Set<Long> seenTaskIds = new HashSet<>();
        List<AdaptiveTrainingSample> trainSamples = new ArrayList<>();
        List<AdaptiveTrainingSample> allValidationCandidates = new ArrayList<>();

        for (AdaptiveTrainingSample sample : verifiedSamples) {
            if (!seenTaskIds.add(sample.taskId())) {
                increment(exclusions, EXCLUSION_DUPLICATE_TASK);
                continue;
            }

            Instant decisionAt = sample.decisionAt();
            Instant reviewedAt = sample.reviewedAt();

            if (!decisionAt.isAfter(cutoffAt)) {
                // Decision <= cutoffAt: eligible for TRAIN ONLY if review also arrived <= cutoffAt.
                if (!reviewedAt.isAfter(cutoffAt)) {
                    trainSamples.add(sample);
                } else {
                    // Delayed review arrived after cutoffAt -> strictly excluded to prevent temporal leakage.
                    increment(exclusions, EXCLUSION_DELAYED_REVIEW);
                }
            } else {
                // Decision > cutoffAt: candidate for VALIDATION ONLY when evaluationAsOf is set and reviewedAt <= evaluationAsOf.
                if (evaluationAsOf == null) {
                    increment(exclusions, EXCLUSION_EVALUATION_WINDOW_NOT_SET);
                } else if (reviewedAt.isAfter(evaluationAsOf)) {
                    increment(exclusions, EXCLUSION_AFTER_EVALUATION_AS_OF);
                } else {
                    allValidationCandidates.add(sample);
                }
            }
        }

        trainSamples.sort(CHRONOLOGICAL_ORDER);
        allValidationCandidates.sort(CHRONOLOGICAL_ORDER);

        int totalAvailableValidation = allValidationCandidates.size();
        List<AdaptiveTrainingSample> frozenValidation = allValidationCandidates.size() > AdaptiveTrainingDataset.MAX_VALIDATION_SAMPLES
                ? List.copyOf(allValidationCandidates.subList(0, AdaptiveTrainingDataset.MAX_VALIDATION_SAMPLES))
                : List.copyOf(allValidationCandidates);

        return buildFinalDataset(scope, cutoffAt, evaluationAsOf, baseline.baselineFingerprint(),
                trainSamples, frozenValidation, totalAvailableValidation, exclusions, false);
    }

    private AdaptiveTrainingSample validateAndBuildSample(
            AdaptiveDatasetRowDto row,
            AdaptiveScope scope,
            String expectedBaselineFingerprint,
            Map<String, RecommendationDecisionEventEntity> decisionsById,
            Map<String, RecommendationSnapshotEntity> snapshotsById,
            Map<String, Long> exclusions) {
        if (row == null || row.rowId() == null || row.taskId() == null
                || row.decisionId() == null || row.snapshotId() == null
                || row.selectedCandidateId() == null) {
            increment(exclusions, EXCLUSION_MISSING_PROVENANCE);
            return null;
        }
        ChosenTaskOutcomeDiagnosticsDto diag = row.outcomeDiagnostics();
        if (diag == null || diag.reviewedAt() == null || !"INDEPENDENT_ACCEPTED".equals(diag.evidenceStatus())) {
            increment(exclusions, EXCLUSION_MISSING_PROVENANCE);
            return null;
        }
        if (!Objects.equals(row.projectId(), scope.projectId())
                || !Objects.equals(row.managerId(), scope.managerId())
                || row.heuristicMode() == null
                || !scope.mode().equalsIgnoreCase(row.heuristicMode().trim())) {
            increment(exclusions, EXCLUSION_SCOPE_MISMATCH);
            return null;
        }

        RecommendationDecisionEventEntity decision = decisionsById.get(row.decisionId());
        RecommendationSnapshotEntity snapshot = snapshotsById.get(row.snapshotId());
        if (decision == null || snapshot == null || decision.getCreatedAt() == null) {
            increment(exclusions, EXCLUSION_MISSING_PROVENANCE);
            return null;
        }
        if (Boolean.TRUE.equals(decision.getSynthetic()) || Boolean.TRUE.equals(snapshot.getSynthetic())) {
            increment(exclusions, EXCLUSION_SYNTHETIC);
            return null;
        }
        if (!Objects.equals(decision.getProjectId(), scope.projectId())
                || !Objects.equals(decision.getDecidedByUserId(), scope.managerId())
                || !Objects.equals(snapshot.getProjectId(), scope.projectId())
                || snapshot.getHeuristicMode() == null
                || !scope.mode().equalsIgnoreCase(snapshot.getHeuristicMode().trim())) {
            increment(exclusions, EXCLUSION_SCOPE_MISMATCH);
            return null;
        }

        if (!NormalizedScores.PROJECT_RANKING_VERSION.equalsIgnoreCase(row.scoringModelVersion())
                || !NormalizedScores.PROJECT_RANKING_VERSION.equalsIgnoreCase(snapshot.getScoringModelVersion())
                || !AdaptiveDatasetService.EXPECTED_PRESENTATION_CONTRACT_VERSION.equalsIgnoreCase(row.presentationContractVersion())
                || !AdaptiveDatasetService.EXPECTED_PRESENTATION_CONTRACT_VERSION.equalsIgnoreCase(snapshot.getPresentationContractVersion())
                || !RecommendationSnapshotEntity.DEFAULT_NORMALIZATION_CONTRACT.equalsIgnoreCase(snapshot.getNormalizationContract())) {
            increment(exclusions, EXCLUSION_INCOMPATIBLE_VERSION);
            return null;
        }

        if (!HeuristicConfigParser.BASELINE_WEIGHT_VERSION.equals(snapshot.getWeightVersion())
                || !HeuristicConfigParser.BASELINE_WEIGHT_VERSION.equals(row.weightVersion())) {
            increment(exclusions, EXCLUSION_NON_BASELINE_WEIGHT_VERSION);
            return null;
        }

        String snapshotBaselineFp = resolveSnapshotFingerprint(snapshot);
        if (snapshotBaselineFp == null) {
            increment(exclusions, EXCLUSION_MISSING_BASELINE_FINGERPRINT);
            return null;
        }
        if (!expectedBaselineFingerprint.equals(snapshotBaselineFp)) {
            increment(exclusions, EXCLUSION_BASELINE_FINGERPRINT_MISMATCH);
            return null;
        }

        List<CandidateFeatureDto> candidates = row.candidates();
        if (candidates == null || candidates.size() < 2) {
            increment(exclusions, EXCLUSION_INVALID_CANDIDATE_POOL);
            return null;
        }

        Set<Long> candidateIds = new HashSet<>();
        int selectedMatches = 0;
        boolean hasDefaultPerformance = false;
        for (CandidateFeatureDto c : candidates) {
            if (c == null || c.candidateId() == null || !candidateIds.add(c.candidateId())) {
                increment(exclusions, EXCLUSION_INVALID_CANDIDATE_POOL);
                return null;
            }
            if (!"MEASURED".equals(c.performanceStatus()) && !"DEFAULT".equals(c.performanceStatus())) {
                increment(exclusions, EXCLUSION_INVALID_CANDIDATE_POOL);
                return null;
            }
            if ("DEFAULT".equals(c.performanceStatus())) {
                hasDefaultPerformance = true;
            }
            try {
                ProjectCandidateScorer.validateFeatures(c.fit(), c.load(), c.performanceInput());
            } catch (IllegalArgumentException ex) {
                increment(exclusions, EXCLUSION_INVALID_CANDIDATE_POOL);
                return null;
            }
            if (Objects.equals(c.candidateId(), row.selectedCandidateId())) {
                selectedMatches++;
            }
        }
        if (candidateIds.size() < 2 || selectedMatches != 1) {
            increment(exclusions, EXCLUSION_INVALID_CANDIDATE_POOL);
            return null;
        }

        List<CandidateFeatureDto> sortedCandidates = candidates.stream()
                .sorted(Comparator.comparing(CandidateFeatureDto::candidateId))
                .toList();

        return new AdaptiveTrainingSample(
                row.rowId(),
                row.snapshotId(),
                row.decisionId(),
                row.taskId(),
                diag.evaluationId(),
                diag.evaluationVersion(),
                scope.projectId(),
                scope.managerId(),
                scope.mode(),
                decision.getCreatedAt(),
                diag.reviewedAt(),
                row.selectedCandidateId(),
                row.recommendedCandidateId(),
                row.decisionType(),
                snapshot.getWeightVersion(),
                snapshotBaselineFp,
                snapshot.getScoringModelVersion(),
                snapshot.getNormalizationContract(),
                snapshot.getPresentationContractVersion(),
                sortedCandidates,
                hasDefaultPerformance,
                diag.qualityRating(),
                diag.onTime());
    }

    /**
     * Extension hook: in Package A resolves from snapshot's own fields;
     * in Package B1 reads persisted baseline_fingerprint column first when present.
     */
    protected String resolveSnapshotFingerprint(RecommendationSnapshotEntity snapshot) {
        return BaselineHeuristicSnapshotReader.resolveSnapshotBaselineFingerprint(snapshot);
    }

    private AdaptiveTrainingDataset buildEmptyDataset(
            AdaptiveScope scope,
            Instant cutoffAt,
            Instant evaluationAsOf,
            String baselineFingerprint,
            Map<String, Long> exclusions,
            boolean truncated,
            EligibilityStatus status) {
        String trainDigest = computePartitionDigest(scope, baselineFingerprint, cutoffAt, null, "TRAIN", List.of());
        String combinedDigest = computeCombinedDigest(scope, baselineFingerprint, cutoffAt, evaluationAsOf,
                List.of(), List.of());
        return new AdaptiveTrainingDataset(
                AdaptiveTrainingDataset.MANIFEST_VERSION,
                scope,
                cutoffAt,
                evaluationAsOf,
                baselineFingerprint,
                ProjectCandidateScorer.SCORER_VERSION,
                ProjectCandidateScorer.NORMALIZATION_VERSION,
                List.of(),
                List.of(),
                0,
                0,
                0,
                exclusions,
                trainDigest,
                null,
                combinedDigest,
                truncated,
                status);
    }

    private AdaptiveTrainingDataset buildFinalDataset(
            AdaptiveScope scope,
            Instant cutoffAt,
            Instant evaluationAsOf,
            String baselineFingerprint,
            List<AdaptiveTrainingSample> trainSamples,
            List<AdaptiveTrainingSample> validationSamples,
            int totalAvailableValidation,
            Map<String, Long> exclusions,
            boolean truncated) {
        EligibilityStatus status;
        if (trainSamples.size() < AdaptiveTrainingDataset.MIN_TRAIN_SAMPLES) {
            status = EligibilityStatus.INSUFFICIENT_TRAIN_DATA;
        } else if (evaluationAsOf == null || validationSamples.size() < AdaptiveTrainingDataset.MIN_VALIDATION_SAMPLES) {
            status = EligibilityStatus.WAITING_VALIDATION;
        } else {
            status = EligibilityStatus.READY_FOR_EVALUATION;
        }

        int defaultPerfTrain = (int) trainSamples.stream().filter(AdaptiveTrainingSample::hasDefaultPerformance).count();
        int defaultPerfVal = (int) validationSamples.stream().filter(AdaptiveTrainingSample::hasDefaultPerformance).count();

        String trainDigest = computePartitionDigest(scope, baselineFingerprint, cutoffAt, null, "TRAIN", trainSamples);
        String valDigest = (evaluationAsOf != null && validationSamples.size() >= AdaptiveTrainingDataset.MIN_VALIDATION_SAMPLES)
                ? computePartitionDigest(scope, baselineFingerprint, cutoffAt, evaluationAsOf, "VALIDATION", validationSamples)
                : null;
        String combinedDigest = computeCombinedDigest(scope, baselineFingerprint, cutoffAt, evaluationAsOf,
                trainSamples, validationSamples);

        return new AdaptiveTrainingDataset(
                AdaptiveTrainingDataset.MANIFEST_VERSION,
                scope,
                cutoffAt,
                evaluationAsOf,
                baselineFingerprint,
                ProjectCandidateScorer.SCORER_VERSION,
                ProjectCandidateScorer.NORMALIZATION_VERSION,
                trainSamples,
                validationSamples,
                totalAvailableValidation,
                defaultPerfTrain,
                defaultPerfVal,
                exclusions,
                trainDigest,
                valDigest,
                combinedDigest,
                truncated,
                status);
    }

    /**
     * Canonical, timestamp-independent identity of a single holdout sample.
     * Deliberately excludes cutoffAt and evaluationAsOf so reusing the exact same
     * validation samples under a different evaluation timestamp or cutoff is detected.
     */
    public record HoldoutSampleIdentity(
            String decisionId,
            String snapshotId,
            Long taskId,
            Long evaluationId,
            Integer evaluationVersion) {
    }

    public static String computeHoldoutSampleSetDigestFromSamples(List<AdaptiveTrainingSample> samples) {
        if (samples == null || samples.isEmpty()) {
            return computeHoldoutSampleSetDigest(List.of());
        }
        List<HoldoutSampleIdentity> ids = samples.stream()
                .map(s -> new HoldoutSampleIdentity(
                        s.decisionId(), s.snapshotId(), s.taskId(), s.evaluationId(), s.evaluationVersion()))
                .toList();
        return computeHoldoutSampleSetDigest(ids);
    }

    public static String computeHoldoutSampleSetDigest(List<HoldoutSampleIdentity> sampleIdentities) {
        List<HoldoutSampleIdentity> sorted = (sampleIdentities == null ? List.<HoldoutSampleIdentity>of() : sampleIdentities)
                .stream()
                .sorted(Comparator
                        .comparing(HoldoutSampleIdentity::decisionId, Comparator.nullsLast(String::compareTo))
                        .thenComparing(HoldoutSampleIdentity::snapshotId, Comparator.nullsLast(String::compareTo))
                        .thenComparing(HoldoutSampleIdentity::taskId, Comparator.nullsLast(Long::compareTo))
                        .thenComparing(HoldoutSampleIdentity::evaluationId, Comparator.nullsLast(Long::compareTo))
                        .thenComparing(HoldoutSampleIdentity::evaluationVersion, Comparator.nullsLast(Integer::compareTo)))
                .toList();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("identityVersion", "holdout-sample-set-v1");
        payload.put("samples", sorted);
        return canonicalSha256(payload);
    }

    public static String computePartitionDigest(
            AdaptiveScope scope,
            String baselineFingerprint,
            Instant cutoffAt,
            Instant evaluationAsOf,
            String partition,
            List<AdaptiveTrainingSample> samples) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("manifestVersion", AdaptiveTrainingDataset.MANIFEST_VERSION);
        payload.put("partition", partition);
        payload.put("projectId", scope.projectId());
        payload.put("managerId", scope.managerId());
        payload.put("mode", scope.mode());
        payload.put("baselineFingerprint", baselineFingerprint);
        payload.put("scorerVersion", ProjectCandidateScorer.SCORER_VERSION);
        payload.put("normalizationVersion", ProjectCandidateScorer.NORMALIZATION_VERSION);
        payload.put("cutoffAt", cutoffAt.toString());
        payload.put("evaluationAsOf", evaluationAsOf != null ? evaluationAsOf.toString() : null);
        payload.put("samples", samples);
        return canonicalSha256(payload);
    }

    public static String computeCombinedDigest(
            AdaptiveScope scope,
            String baselineFingerprint,
            Instant cutoffAt,
            Instant evaluationAsOf,
            List<AdaptiveTrainingSample> trainSamples,
            List<AdaptiveTrainingSample> validationSamples) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("manifestVersion", AdaptiveTrainingDataset.MANIFEST_VERSION);
        payload.put("projectId", scope.projectId());
        payload.put("managerId", scope.managerId());
        payload.put("mode", scope.mode());
        payload.put("baselineFingerprint", baselineFingerprint);
        payload.put("scorerVersion", ProjectCandidateScorer.SCORER_VERSION);
        payload.put("normalizationVersion", ProjectCandidateScorer.NORMALIZATION_VERSION);
        payload.put("cutoffAt", cutoffAt.toString());
        payload.put("evaluationAsOf", evaluationAsOf != null ? evaluationAsOf.toString() : null);
        payload.put("trainSamples", trainSamples);
        payload.put("validationSamples", validationSamples);
        return canonicalSha256(payload);
    }

    private static String canonicalSha256(Object payload) {
        try {
            byte[] json = CANONICAL_MAPPER.writeValueAsBytes(payload);
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(json);
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize canonical training manifest", e);
        }
    }

    private static void increment(Map<String, Long> map, String key) {
        map.merge(key, 1L, Long::sum);
    }
}
