package com.taskpilot.ai.adaptive;

import com.taskpilot.ai.adaptive.scoring.AdaptiveScope;
import com.taskpilot.ai.adaptive.training.AdaptiveTrainingDataset;
import com.taskpilot.ai.adaptive.training.AdaptiveTrainingDataset.EligibilityStatus;
import com.taskpilot.ai.adaptive.training.AdaptiveTrainingDatasetBuilder;
import com.taskpilot.ai.adaptive.training.AdaptiveTrainingSample;
import com.taskpilot.ai.assignment.port.out.RecommendationDecisionEventPort;
import com.taskpilot.ai.assignment.port.out.RecommendationSnapshotPort;
import com.taskpilot.ai.dto.AdaptiveDatasetQualityReportDto;
import com.taskpilot.ai.dto.AdaptiveDatasetRowDto;
import com.taskpilot.ai.dto.CandidateFeatureDto;
import com.taskpilot.ai.dto.ChosenTaskOutcomeDiagnosticsDto;
import com.taskpilot.ai.dto.MetricDataStatus;
import com.taskpilot.ai.dto.RecommendationDecisionSource;
import com.taskpilot.ai.dto.RecommendationDecisionType;
import com.taskpilot.ai.entity.AdaptiveReviewedOutcomeEntity;
import com.taskpilot.ai.entity.RecommendationDecisionEventEntity;
import com.taskpilot.ai.entity.RecommendationSnapshotCandidateEntity;
import com.taskpilot.ai.entity.RecommendationSnapshotEntity;
import com.taskpilot.ai.heuristic.BaselineHeuristicSnapshot;
import com.taskpilot.ai.heuristic.BaselineHeuristicSnapshotReader;
import com.taskpilot.ai.heuristic.HeuristicConfig;
import com.taskpilot.ai.heuristic.HeuristicNormalization;
import com.taskpilot.ai.heuristic.HeuristicNormalizationConfig;
import com.taskpilot.ai.heuristic.HeuristicWeights;
import com.taskpilot.ai.heuristic.NormalizedScores;
import com.taskpilot.ai.repository.AdaptiveReviewedOutcomeRepository;
import com.taskpilot.ai.repository.RecommendationTaskOutcomeRepository;
import com.taskpilot.ai.service.AdaptiveDatasetService;
import com.taskpilot.contracts.task.TaskEvaluationJournalStatePort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AdaptiveTrainingDatasetBuilderTest {

    private static final long PROJECT_ID = 10L;
    private static final long MANAGER_ID = 3L;
    private static final AdaptiveScope SCOPE = AdaptiveScope.balanced(PROJECT_ID, MANAGER_ID);
    private static final Instant CUTOFF = Instant.parse("2026-12-10T00:00:00Z");
    private static final Instant EVAL_AS_OF = Instant.parse("2026-12-15T00:00:00Z");

    private static final HeuristicConfig BASELINE_CONFIG = new HeuristicConfig(
            new HeuristicWeights(0.45, 0.35, 0.20),
            new HeuristicNormalizationConfig(
                    HeuristicNormalization.BENCHMARK_BENEFIT,
                    HeuristicNormalization.BENCHMARK_BENEFIT,
                    HeuristicNormalization.BENCHMARK_BENEFIT));
    private static final BaselineHeuristicSnapshot BASELINE = new BaselineHeuristicSnapshot(
            "BALANCED",
            BASELINE_CONFIG,
            "baseline-v1",
            BaselineHeuristicSnapshotReader.computeFingerprint("BALANCED", BASELINE_CONFIG));

    private AdaptiveReviewedOutcomeRepository outcomeRepo;
    private RecommendationTaskOutcomeRepository legacyRepo;
    private RecommendationDecisionEventPort decisionPort;
    private RecommendationSnapshotPort snapshotPort;
    private TaskEvaluationJournalStatePort journalPort;
    private BaselineHeuristicSnapshotReader baselineReader;
    private AdaptiveDatasetService datasetService;
    private AdaptiveTrainingDatasetBuilder builder;

    @BeforeEach
    void setUp() {
        outcomeRepo = mock(AdaptiveReviewedOutcomeRepository.class);
        legacyRepo = mock(RecommendationTaskOutcomeRepository.class);
        decisionPort = mock(RecommendationDecisionEventPort.class);
        snapshotPort = mock(RecommendationSnapshotPort.class);
        journalPort = mock(TaskEvaluationJournalStatePort.class);
        baselineReader = mock(BaselineHeuristicSnapshotReader.class);

        when(baselineReader.read("BALANCED")).thenReturn(BASELINE);
        when(journalPort.summarize(any())).thenReturn(new TaskEvaluationJournalStatePort.JournalHealthSummary(0, 0, 0));
        when(journalPort.findInvalidationReasons(anyCollection())).thenReturn(Map.of());
        when(outcomeRepo.findUnlinkedOutcomes(any(), any(Pageable.class))).thenReturn(List.of());
        when(decisionPort.findScopedByDecisionType(any(), any(), any(), any(), any(Pageable.class))).thenReturn(List.of());
        when(legacyRepo.findScopedLegacyOutcomes(any(), any(Pageable.class))).thenReturn(List.of());

        datasetService = new AdaptiveDatasetService(
                outcomeRepo, legacyRepo, decisionPort, snapshotPort, journalPort,
                Clock.fixed(Instant.parse("2026-12-15T12:00:00Z"), ZoneOffset.UTC));
        builder = new AdaptiveTrainingDatasetBuilder(datasetService, decisionPort, snapshotPort, baselineReader);
    }

    @Test
    void temporalSplitPreventsDelayedReviewLeakageHandlesEqualityAtCutoffAndRespectsPaginationLimitOne() {
        List<AdaptiveReviewedOutcomeEntity> outcomes = new ArrayList<>();
        List<RecommendationDecisionEventEntity> decisions = new ArrayList<>();
        List<RecommendationSnapshotEntity> snapshots = new ArrayList<>();

        // 19 strictly before cutoff + 1 exactly AT cutoff (decisionAt == CUTOFF, reviewedAt == CUTOFF) -> 20 TRAIN
        for (int i = 1; i <= 19; i++) {
            Instant decAt = CUTOFF.minusSeconds(3600L * (25 - i));
            Instant revAt = decAt.plusSeconds(1800L);
            addFixture(outcomes, decisions, snapshots, i, decAt, revAt, false, "baseline-v1", 0.45, 0.35, 0.20, 2);
        }
        // Equality at T -> MUST enter TRAIN, never VALIDATION
        addFixture(outcomes, decisions, snapshots, 20, CUTOFF, CUTOFF, false, "baseline-v1", 0.45, 0.35, 0.20, 2);

        // Delayed review: decisionAt < CUTOFF, reviewedAt > CUTOFF -> MUST BE EXCLUDED (neither TRAIN nor VALIDATION)
        addFixture(outcomes, decisions, snapshots, 21, CUTOFF.minusSeconds(600), CUTOFF.plusSeconds(600),
                false, "baseline-v1", 0.45, 0.35, 0.20, 2);

        // 22 validation candidates strictly after CUTOFF and reviewed <= EVAL_AS_OF -> frozen cap = first 20 chronologically
        for (int i = 1; i <= 22; i++) {
            Instant decAt = CUTOFF.plusSeconds(3600L * i);
            Instant revAt = decAt.plusSeconds(600L);
            addFixture(outcomes, decisions, snapshots, 100 + i, decAt, revAt, false, "baseline-v1", 0.45, 0.35, 0.20, 2);
        }

        // Reviewed after evaluationAsOf -> excluded
        addFixture(outcomes, decisions, snapshots, 200, CUTOFF.plusSeconds(100), EVAL_AS_OF.plusSeconds(1),
                false, "baseline-v1", 0.45, 0.35, 0.20, 2);

        // Synthetic, manual, self-attested, rejected -> all excluded
        addFixture(outcomes, decisions, snapshots, 201, CUTOFF.minusSeconds(500), CUTOFF.minusSeconds(100),
                true, "baseline-v1", 0.45, 0.35, 0.20, 2);
        outcomes.add(AdaptiveReviewedOutcomeEntity.builder()
                .outcomeId("manual-1").projectId(PROJECT_ID).taskId(202L).evaluationId(202L).evaluationVersion(1)
                .assignmentVersion(1L).decisionId(null).snapshotId(null)
                .assigneeId(1001L).reviewerId(MANAGER_ID).evidenceStatus("INDEPENDENT_ACCEPTED")
                .qualityRating(5).rubricVersion("quality-v1").onTime(true).timelinessStatus("ON_TIME")
                .acceptedSubmittedAt(CUTOFF.minusSeconds(200)).reviewedAt(CUTOFF.minusSeconds(100))
                .invalidated(false).synthetic(false).build());
        addFixture(outcomes, decisions, snapshots, 203, CUTOFF.minusSeconds(500), CUTOFF.minusSeconds(100),
                false, "baseline-v1", 0.45, 0.35, 0.20, 2);
        outcomes.get(outcomes.size() - 1).setEvidenceStatus("SELF_ATTESTED");

        // Incompatible baseline fingerprint (different baseline weights) -> excluded
        addFixture(outcomes, decisions, snapshots, 204, CUTOFF.minusSeconds(500), CUTOFF.minusSeconds(100),
                false, "baseline-v1", 0.70, 0.10, 0.20, 2);

        // Adaptive weight version (non-baseline) -> excluded in v1
        addFixture(outcomes, decisions, snapshots, 205, CUTOFF.minusSeconds(500), CUTOFF.minusSeconds(100),
                false, "adaptive:11111111-1111-1111-1111-111111111111", 0.45, 0.35, 0.20, 2);

        // Single-candidate pool -> excluded
        addFixture(outcomes, decisions, snapshots, 206, CUTOFF.minusSeconds(500), CUTOFF.minusSeconds(100),
                false, "baseline-v1", 0.45, 0.35, 0.20, 1);

        when(outcomeRepo.findScopedOutcomes(eq(PROJECT_ID), eq(MANAGER_ID), eq("BALANCED"), any(Pageable.class)))
                .thenReturn(outcomes);
        when(decisionPort.findAllByIds(anyCollection())).thenReturn(decisions);
        when(snapshotPort.findAllByIds(anyCollection())).thenReturn(snapshots);

        // First call with deterministic clock T1, second call at T2 -> digest MUST NOT depend on generatedAt
        AdaptiveTrainingDataset ds1 = builder.build(SCOPE, CUTOFF, EVAL_AS_OF);
        AdaptiveDatasetService laterDatasetService = new AdaptiveDatasetService(
                outcomeRepo, legacyRepo, decisionPort, snapshotPort, journalPort,
                Clock.fixed(Instant.parse("2026-12-16T23:59:59Z"), ZoneOffset.UTC));
        AdaptiveTrainingDatasetBuilder laterBuilder = new AdaptiveTrainingDatasetBuilder(
                laterDatasetService, decisionPort, snapshotPort, baselineReader);
        AdaptiveTrainingDataset ds2 = laterBuilder.build(SCOPE, CUTOFF, EVAL_AS_OF);

        assertThat(ds1.manifestVersion()).isEqualTo("adaptive-training-v1");
        assertThat(ds1.eligibilityStatus()).isEqualTo(EligibilityStatus.READY_FOR_EVALUATION);
        assertThat(ds1.canGenerateProposal()).isTrue();
        assertThat(ds1.canEvaluateValidation()).isTrue();
        assertThat(ds1.trainSamples()).hasSize(20);
        assertThat(ds1.trainSamples().stream().map(AdaptiveTrainingSample::taskId)).contains(20L).doesNotContain(21L);
        assertThat(ds1.totalAvailableValidationCount()).isEqualTo(22);
        assertThat(ds1.validationSamples()).hasSize(20);
        assertThat(ds1.validationSamples().stream().map(AdaptiveTrainingSample::taskId))
                .containsExactly(101L, 102L, 103L, 104L, 105L, 106L, 107L, 108L, 109L, 110L,
                        111L, 112L, 113L, 114L, 115L, 116L, 117L, 118L, 119L, 120L);

        assertThat(ds1.exclusionCounts()).containsEntry(AdaptiveTrainingDatasetBuilder.EXCLUSION_DELAYED_REVIEW, 1L);
        assertThat(ds1.exclusionCounts()).containsEntry(AdaptiveTrainingDatasetBuilder.EXCLUSION_AFTER_EVALUATION_AS_OF, 1L);
        assertThat(ds1.exclusionCounts()).containsEntry(AdaptiveTrainingDatasetBuilder.EXCLUSION_BASELINE_FINGERPRINT_MISMATCH, 1L);
        assertThat(ds1.exclusionCounts()).containsEntry(AdaptiveTrainingDatasetBuilder.EXCLUSION_NON_BASELINE_WEIGHT_VERSION, 1L);

        // Digest reproducibility independent of generatedAt
        assertThat(ds1.trainManifestSha256()).isEqualTo(ds2.trainManifestSha256()).hasSize(64);
        assertThat(ds1.validationManifestSha256()).isEqualTo(ds2.validationManifestSha256()).hasSize(64);
        assertThat(ds1.manifestSha256()).isEqualTo(ds2.manifestSha256()).hasSize(64);

        // Batch loading check: 2 builds * (1 call in AdaptiveDatasetService + 1 call in builder) = 4 total (never N+1 per row)
        verify(decisionPort, times(4)).findAllByIds(anyCollection());
        verify(snapshotPort, times(4)).findAllByIds(anyCollection());
    }

    @Test
    void duplicateTaskAcrossPartitionsAndMissingSelectedOrEmptyPoolAreExcluded() {
        AdaptiveDatasetService mockDs = mock(AdaptiveDatasetService.class);
        AdaptiveTrainingDatasetBuilder unitBuilder = new AdaptiveTrainingDatasetBuilder(
                mockDs, decisionPort, snapshotPort, baselineReader);

        List<CandidateFeatureDto> validPool = List.of(
                new CandidateFeatureDto(1001L, 0.9, 1L, 0.7, "MEASURED", true, true),
                new CandidateFeatureDto(1002L, 0.6, 3L, 0.5, "DEFAULT", false, false));
        List<CandidateFeatureDto> missingSelectedPool = List.of(
                new CandidateFeatureDto(1002L, 0.6, 3L, 0.5, "MEASURED", true, false),
                new CandidateFeatureDto(1003L, 0.5, 2L, 0.5, "MEASURED", false, false));

        // Same taskId=50 appears once before cutoff and once after cutoff -> must never enter both sets
        AdaptiveDatasetRowDto trainRow = row("out-1", "snap-1", "dec-1", 50L, 1L, 1, CUTOFF.minusSeconds(10), validPool);
        AdaptiveDatasetRowDto dupTaskValRow = row("out-2", "snap-2", "dec-2", 50L, 2L, 2, CUTOFF.plusSeconds(100), validPool);
        AdaptiveDatasetRowDto missingSelRow = row("out-3", "snap-3", "dec-3", 51L, 3L, 1, CUTOFF.minusSeconds(10), missingSelectedPool);
        AdaptiveDatasetRowDto emptyPoolRow = row("out-4", "snap-4", "dec-4", 52L, 4L, 1, CUTOFF.minusSeconds(10), List.of());

        when(mockDs.buildDataset(PROJECT_ID, MANAGER_ID, "BALANCED", 0, 1))
                .thenReturn(new AdaptiveDatasetService.DatasetResult(
                        List.of(trainRow, dupTaskValRow, missingSelRow, emptyPoolRow),
                        readyReport(4)));
        when(decisionPort.findAllByIds(anyCollection())).thenReturn(List.of(
                decision("dec-1", "snap-1", 50L, CUTOFF.minusSeconds(20)),
                decision("dec-2", "snap-2", 50L, CUTOFF.plusSeconds(50)),
                decision("dec-3", "snap-3", 51L, CUTOFF.minusSeconds(20)),
                decision("dec-4", "snap-4", 52L, CUTOFF.minusSeconds(20))));
        when(snapshotPort.findAllByIds(anyCollection())).thenReturn(List.of(
                snapshot("snap-1", 50L, "baseline-v1", 0.45, 0.35, 0.20),
                snapshot("snap-2", 50L, "baseline-v1", 0.45, 0.35, 0.20),
                snapshot("snap-3", 51L, "baseline-v1", 0.45, 0.35, 0.20),
                snapshot("snap-4", 52L, "baseline-v1", 0.45, 0.35, 0.20)));

        AdaptiveTrainingDataset ds = unitBuilder.build(SCOPE, CUTOFF, EVAL_AS_OF, BASELINE);
        assertThat(ds.trainSamples()).hasSize(1);
        assertThat(ds.trainSamples().get(0).taskId()).isEqualTo(50L);
        assertThat(ds.trainSamples().get(0).hasDefaultPerformance()).isTrue();
        assertThat(ds.defaultPerformanceTrainCount()).isEqualTo(1);
        assertThat(ds.validationSamples()).isEmpty();
        assertThat(ds.exclusionCounts()).containsEntry(AdaptiveTrainingDatasetBuilder.EXCLUSION_DUPLICATE_TASK, 1L);
        assertThat(ds.exclusionCounts()).containsEntry(AdaptiveTrainingDatasetBuilder.EXCLUSION_INVALID_CANDIDATE_POOL, 2L);
        assertThat(ds.eligibilityStatus()).isEqualTo(EligibilityStatus.INSUFFICIENT_TRAIN_DATA);
        assertThat(ds.canGenerateProposal()).isFalse();
    }

    @Test
    void twentyTrainWithFewerThanFiveValidationReturnsWaitingValidationAndCanGenerateProposal() {
        List<AdaptiveReviewedOutcomeEntity> outcomes = new ArrayList<>();
        List<RecommendationDecisionEventEntity> decisions = new ArrayList<>();
        List<RecommendationSnapshotEntity> snapshots = new ArrayList<>();

        for (int i = 1; i <= 20; i++) {
            Instant decAt = CUTOFF.minusSeconds(3600L * (25 - i));
            addFixture(outcomes, decisions, snapshots, i, decAt, decAt.plusSeconds(300),
                    false, "baseline-v1", 0.45, 0.35, 0.20, 2);
        }
        // Only 4 validation samples (<5)
        for (int i = 1; i <= 4; i++) {
            Instant decAt = CUTOFF.plusSeconds(3600L * i);
            addFixture(outcomes, decisions, snapshots, 100 + i, decAt, decAt.plusSeconds(300),
                    false, "baseline-v1", 0.45, 0.35, 0.20, 2);
        }

        when(outcomeRepo.findScopedOutcomes(eq(PROJECT_ID), eq(MANAGER_ID), eq("BALANCED"), any(Pageable.class)))
                .thenReturn(outcomes);
        when(decisionPort.findAllByIds(anyCollection())).thenReturn(decisions);
        when(snapshotPort.findAllByIds(anyCollection())).thenReturn(snapshots);

        AdaptiveTrainingDataset ds = builder.build(SCOPE, CUTOFF, EVAL_AS_OF);
        assertThat(ds.eligibilityStatus()).isEqualTo(EligibilityStatus.WAITING_VALIDATION);
        assertThat(ds.canGenerateProposal()).isTrue();
        assertThat(ds.canEvaluateValidation()).isFalse();
        assertThat(ds.trainSamples()).hasSize(20);
        assertThat(ds.validationSamples()).hasSize(4);
        assertThat(ds.validationManifestSha256()).isNull();
    }

    @Test
    void truncatedDatasetOverFiveHundredOutcomesStopsExplicitly() {
        List<AdaptiveReviewedOutcomeEntity> outcomes = new ArrayList<>();
        List<RecommendationDecisionEventEntity> decisions = new ArrayList<>();
        List<RecommendationSnapshotEntity> snapshots = new ArrayList<>();
        addFixture(outcomes, decisions, snapshots, 1, CUTOFF.minusSeconds(600), CUTOFF.minusSeconds(300),
                false, "baseline-v1", 0.45, 0.35, 0.20, 2);

        when(outcomeRepo.findScopedOutcomes(eq(PROJECT_ID), eq(MANAGER_ID), eq("BALANCED"), any(Pageable.class)))
                .thenReturn(Collections.nCopies(501, outcomes.get(0)));
        when(decisionPort.findAllByIds(anyCollection())).thenReturn(decisions);
        when(snapshotPort.findAllByIds(anyCollection())).thenReturn(snapshots);

        AdaptiveTrainingDataset ds = builder.build(SCOPE, CUTOFF, EVAL_AS_OF);
        assertThat(ds.truncated()).isTrue();
        assertThat(ds.eligibilityStatus()).isEqualTo(EligibilityStatus.DATASET_LIMIT_REACHED);
        assertThat(ds.canGenerateProposal()).isFalse();
        assertThat(ds.trainSamples()).isEmpty();
        assertThat(ds.validationSamples()).isEmpty();
    }

    @Test
    void nonPilotModeStopsAsUnsupportedMode() {
        AdaptiveTrainingDataset ds = builder.build(
                new AdaptiveScope(PROJECT_ID, MANAGER_ID, "URGENT"), CUTOFF, EVAL_AS_OF, BASELINE);
        assertThat(ds.eligibilityStatus()).isEqualTo(EligibilityStatus.UNSUPPORTED_MODE);
        assertThat(ds.canGenerateProposal()).isFalse();
        assertThat(ds.trainSamples()).isEmpty();
    }

    @Test
    void holdoutSampleSetDigestIsIndependentOfEvaluationTimestampsAndSampleOrdering() {
        var id1 = new AdaptiveTrainingDatasetBuilder.HoldoutSampleIdentity("dec-21", "snap-21", 21L, 21L, 1);
        var id2 = new AdaptiveTrainingDatasetBuilder.HoldoutSampleIdentity("dec-22", "snap-22", 22L, 22L, 1);
        var id3 = new AdaptiveTrainingDatasetBuilder.HoldoutSampleIdentity("dec-23", "snap-23", 23L, 23L, 1);

        String digestOrdered = AdaptiveTrainingDatasetBuilder.computeHoldoutSampleSetDigest(List.of(id1, id2));
        String digestReversed = AdaptiveTrainingDatasetBuilder.computeHoldoutSampleSetDigest(List.of(id2, id1));
        String digestDifferent = AdaptiveTrainingDatasetBuilder.computeHoldoutSampleSetDigest(List.of(id1, id3));

        assertThat(digestOrdered).hasSize(64).isEqualTo(digestReversed).isNotEqualTo(digestDifferent);
    }

    private void addFixture(
            List<AdaptiveReviewedOutcomeEntity> outcomes,
            List<RecommendationDecisionEventEntity> decisions,
            List<RecommendationSnapshotEntity> snapshots,
            int id,
            Instant decisionAt,
            Instant reviewedAt,
            boolean synthetic,
            String weightVersion,
            double wFit,
            double wLoad,
            double wPerf,
            int candidateCount) {
        String snapId = "snap-" + id;
        String decId = "dec-" + id;
        String outId = "out-" + id;

        List<RecommendationSnapshotCandidateEntity> cands = new ArrayList<>();
        for (int c = 1; c <= candidateCount; c++) {
            cands.add(RecommendationSnapshotCandidateEntity.builder()
                    .candidateId(1000L + c)
                    .rank(c)
                    .rankingRawFit(c == 1 ? 0.90 : 0.65)
                    .presentationFitValue(c == 1 ? 0.90 : 0.65)
                    .fitStatus(MetricDataStatus.MEASURED)
                    .storedWorkloadValue(c)
                    .workloadStatus(MetricDataStatus.MEASURED)
                    .workloadUnit("ACTIVE_TASK_COUNT")
                    .workloadScope("PROJECT")
                    .workloadMeasuredAt(decisionAt)
                    .derivedPerformanceInput(0.60)
                    .performanceStatus(MetricDataStatus.MEASURED)
                    .selectedAsRecommendation(c == 1)
                    .build());
        }

        snapshots.add(RecommendationSnapshotEntity.builder()
                .snapshotId(snapId)
                .projectId(PROJECT_ID)
                .taskId((long) id)
                .requestedByUserId(MANAGER_ID)
                .createdAt(decisionAt.minusSeconds(10))
                .heuristicMode("BALANCED")
                .presentationContractVersion("allowlisted-view-v3")
                .scoringModelVersion(NormalizedScores.PROJECT_RANKING_VERSION)
                .normalizationContract(RecommendationSnapshotEntity.DEFAULT_NORMALIZATION_CONTRACT)
                .differentiationStatus("DIFFERENTIATED")
                .fitWeight(wFit)
                .loadWeight(wLoad)
                .performanceWeight(wPerf)
                .weightVersion(weightVersion)
                .synthetic(synthetic)
                .candidates(cands)
                .build());

        decisions.add(RecommendationDecisionEventEntity.builder()
                .decisionId(decId)
                .snapshotId(snapId)
                .projectId(PROJECT_ID)
                .taskId((long) id)
                .decidedByUserId(MANAGER_ID)
                .decisionSource(RecommendationDecisionSource.USER)
                .decisionType(RecommendationDecisionType.ACCEPTED)
                .recommendedCandidateId(1001L)
                .selectedCandidateId(1001L)
                .assignmentVersion(1L)
                .createdAt(decisionAt)
                .synthetic(synthetic)
                .build());

        outcomes.add(AdaptiveReviewedOutcomeEntity.builder()
                .outcomeId(outId)
                .projectId(PROJECT_ID)
                .taskId((long) id)
                .evaluationId((long) id)
                .evaluationVersion(1)
                .assignmentVersion(1L)
                .decisionId(decId)
                .snapshotId(snapId)
                .assigneeId(1001L)
                .reviewerId(MANAGER_ID)
                .evidenceStatus("INDEPENDENT_ACCEPTED")
                .qualityRating(5)
                .rubricVersion("quality-v1")
                .onTime(true)
                .timelinessStatus("ON_TIME")
                .acceptedSubmittedAt(reviewedAt.minusSeconds(60))
                .reviewedAt(reviewedAt)
                .invalidated(false)
                .synthetic(synthetic)
                .build());
    }

    private static AdaptiveDatasetRowDto row(
            String rowId, String snapId, String decId, long taskId, long evalId, int evalVer,
            Instant reviewedAt, List<CandidateFeatureDto> candidates) {
        return new AdaptiveDatasetRowDto(
                rowId, snapId, decId, taskId, PROJECT_ID, MANAGER_ID, "BALANCED",
                NormalizedScores.PROJECT_RANKING_VERSION, "allowlisted-view-v3", "baseline-v1",
                1001L, 1001L, RecommendationDecisionType.ACCEPTED,
                0.9, 1L, 0.7, "MEASURED", candidates,
                new ChosenTaskOutcomeDiagnosticsDto(
                        rowId, evalId, evalVer, "INDEPENDENT_ACCEPTED", 5, "quality-v1",
                        true, "ON_TIME", reviewedAt.minusSeconds(60), reviewedAt, null));
    }

    private static RecommendationDecisionEventEntity decision(String decId, String snapId, long taskId, Instant at) {
        return RecommendationDecisionEventEntity.builder()
                .decisionId(decId).snapshotId(snapId).projectId(PROJECT_ID).taskId(taskId)
                .decidedByUserId(MANAGER_ID).decisionSource(RecommendationDecisionSource.USER)
                .decisionType(RecommendationDecisionType.ACCEPTED)
                .recommendedCandidateId(1001L).selectedCandidateId(1001L).createdAt(at).synthetic(false).build();
    }

    private static RecommendationSnapshotEntity snapshot(
            String snapId, long taskId, String weightVer, double wf, double wl, double wp) {
        return RecommendationSnapshotEntity.builder()
                .snapshotId(snapId).projectId(PROJECT_ID).taskId(taskId).requestedByUserId(MANAGER_ID)
                .heuristicMode("BALANCED").presentationContractVersion("allowlisted-view-v3")
                .scoringModelVersion(NormalizedScores.PROJECT_RANKING_VERSION)
                .normalizationContract(RecommendationSnapshotEntity.DEFAULT_NORMALIZATION_CONTRACT)
                .weightVersion(weightVer).fitWeight(wf).loadWeight(wl).performanceWeight(wp).synthetic(false).build();
    }

    private static AdaptiveDatasetQualityReportDto readyReport(long count) {
        return new AdaptiveDatasetQualityReportDto(
                AdaptiveDatasetQualityReportDto.DATASET_VERSION,
                new AdaptiveDatasetQualityReportDto.AdaptiveReportScope(PROJECT_ID, MANAGER_ID, "BALANCED", 0, 1),
                count, count, 0, 0, 0, 0, 0, 0, 0, 0, 0, Map.of(), "sha", false, 20,
                "INSUFFICIENT_DATA", "msg", Instant.EPOCH, List.of());
    }
}
