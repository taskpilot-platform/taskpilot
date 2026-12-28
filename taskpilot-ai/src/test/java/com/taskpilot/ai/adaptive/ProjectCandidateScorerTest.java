package com.taskpilot.ai.adaptive;

import com.taskpilot.ai.adaptive.scoring.AdaptiveScope;
import com.taskpilot.ai.adaptive.scoring.ProjectCandidateScorer;
import com.taskpilot.ai.adaptive.scoring.ResolvedHeuristicContext;
import com.taskpilot.ai.assignment.port.out.AiAuditPort;
import com.taskpilot.ai.dto.AutoAssignmentResponse;
import com.taskpilot.ai.dto.CandidateFeatureDto;
import com.taskpilot.ai.dto.CandidateScore;
import com.taskpilot.ai.entity.RecommendationSnapshotEntity;
import com.taskpilot.ai.heuristic.BalancedHeuristicStrategy;
import com.taskpilot.ai.heuristic.BaselineHeuristicSnapshot;
import com.taskpilot.ai.heuristic.BaselineHeuristicSnapshotReader;
import com.taskpilot.ai.heuristic.HeuristicConfig;
import com.taskpilot.ai.heuristic.HeuristicConfigProvider;
import com.taskpilot.ai.heuristic.HeuristicNormalization;
import com.taskpilot.ai.heuristic.HeuristicNormalizationConfig;
import com.taskpilot.ai.heuristic.HeuristicStrategy;
import com.taskpilot.ai.heuristic.HeuristicStrategyFactory;
import com.taskpilot.ai.heuristic.HeuristicWeights;
import com.taskpilot.ai.heuristic.NormalizedScores;
import com.taskpilot.ai.heuristic.TrainingHeuristicStrategy;
import com.taskpilot.ai.heuristic.UrgentHeuristicStrategy;
import com.taskpilot.ai.service.AutoAssignmentService;
import com.taskpilot.contracts.assignment.dto.ProjectHeuristicConfigDto;
import com.taskpilot.contracts.assignment.dto.ProjectMemberDto;
import com.taskpilot.contracts.assignment.dto.TaskAssignmentMetrics;
import com.taskpilot.contracts.assignment.dto.TaskAssignmentMetrics.DataStatus;
import com.taskpilot.contracts.assignment.dto.TaskAssignmentMetrics.Performance;
import com.taskpilot.contracts.assignment.dto.TaskAssignmentMetrics.Workload;
import com.taskpilot.contracts.assignment.dto.UserProfileDto;
import com.taskpilot.contracts.assignment.dto.UserSkillDto;
import com.taskpilot.contracts.assignment.port.out.ProjectMemberPort;
import com.taskpilot.contracts.assignment.port.out.ProjectPort;
import com.taskpilot.contracts.assignment.port.out.SystemSettingPort;
import com.taskpilot.contracts.assignment.port.out.TaskPerformanceReadPort;
import com.taskpilot.contracts.assignment.port.out.UserPort;
import com.taskpilot.contracts.assignment.port.out.UserSkillPort;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.lang.reflect.Method;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ProjectCandidateScorerTest {

    private final ProjectCandidateScorer scorer = new ProjectCandidateScorer();

    @Test
    void formulaExactLoadSignAndHalfSaturationAtZeroAndFive() {
        HeuristicWeights weights = new HeuristicWeights(0.45, 0.35, 0.20);

        CandidateFeatureDto load0 = candidate(1L, 0.80, 0L, 0.50);
        CandidateFeatureDto load5 = candidate(2L, 0.80, 5L, 0.50);
        CandidateFeatureDto load10 = candidate(3L, 0.80, 10L, 0.50);

        double s0 = scorer.score(load0, weights);
        double s5 = scorer.score(load5, weights);
        double s10 = scorer.score(load10, weights);

        assertThat(s0).isCloseTo(0.45 * 0.80 - 0.35 * 0.0 + 0.20 * 0.50, within(1e-15));
        assertThat(s5).isCloseTo(0.45 * 0.80 - 0.35 * 0.5 + 0.20 * 0.50, within(1e-15));
        assertThat(s10).isCloseTo(0.45 * 0.80 - 0.35 * (10.0 / 15.0) + 0.20 * 0.50, within(1e-15));
        // Higher load strictly penalizes score (negative sign on load)
        assertThat(s0).isGreaterThan(s5).isGreaterThan(s10);
    }

    @Test
    void equalScoreBreaksTieByAscendingCandidateIdAndPreservesHighPrecision() {
        HeuristicWeights weights = new HeuristicWeights(0.50, 0.30, 0.20);

        CandidateFeatureDto tiedHigh = candidate(200L, 0.75, 2L, 0.60);
        CandidateFeatureDto tiedLow = candidate(100L, 0.75, 2L, 0.60);
        assertThat(scorer.rank(List.of(tiedHigh, tiedLow), weights))
                .containsExactly(100L, 200L);

        // High precision difference below 1e-6 must NOT be rounded away before ranking
        CandidateFeatureDto slightlyHigher = candidate(200L, 0.75, 2L, 0.6000001);
        CandidateFeatureDto slightlyLower = candidate(100L, 0.75, 2L, 0.6000000);
        assertThat(scorer.rank(List.of(slightlyLower, slightlyHigher), weights))
                .containsExactly(200L, 100L);
    }

    @Test
    void rejectsNaNInfinityOutOfBoundsNegativeLoadAndInvalidWeights() {
        HeuristicWeights valid = new HeuristicWeights(0.50, 0.30, 0.20);

        assertThatThrownBy(() -> scorer.score(candidate(1L, Double.NaN, 0L, 0.5), valid))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> scorer.score(candidate(1L, Double.POSITIVE_INFINITY, 0L, 0.5), valid))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> scorer.score(candidate(1L, -0.01, 0L, 0.5), valid))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> scorer.score(candidate(1L, 1.01, 0L, 0.5), valid))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> scorer.score(candidate(1L, 0.5, -1L, 0.5), valid))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> scorer.score(candidate(1L, 0.5, 0L, Double.NEGATIVE_INFINITY), valid))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> scorer.score(candidate(1L, 0.5, 0L, 0.5), new HeuristicWeights(-0.1, 0.6, 0.5)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> scorer.score(candidate(1L, 0.5, 0L, 0.5), new HeuristicWeights(0.5, 0.5, 0.5)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> scorer.score(candidate(1L, 0.5, 0L, 0.5), new HeuristicWeights(Double.NaN, 0.5, 0.5)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> scorer.rank(List.of(candidate(1L, 0.5, 0L, 0.5), candidate(1L, 0.6, 1L, 0.5)), valid))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void parityWithAutoAssignmentServiceAcrossBalancedUrgentAndTrainingModes() {
        Map<String, HeuristicWeights> modeWeights = Map.of(
                "BALANCED", new HeuristicWeights(0.45, 0.35, 0.20),
                "URGENT", new HeuristicWeights(0.25, 0.60, 0.15),
                "TRAINING", new HeuristicWeights(0.70, 0.15, 0.15));

        for (Map.Entry<String, HeuristicWeights> entry : modeWeights.entrySet()) {
            String mode = entry.getKey();
            HeuristicWeights weights = entry.getValue();
            HeuristicConfig config = new HeuristicConfig(weights, new HeuristicNormalizationConfig(
                    HeuristicNormalization.BENCHMARK_BENEFIT,
                    HeuristicNormalization.BENCHMARK_BENEFIT,
                    HeuristicNormalization.BENCHMARK_BENEFIT));
            HeuristicStrategy strategy = switch (mode) {
                case "URGENT" -> new UrgentHeuristicStrategy(config);
                case "TRAINING" -> new TrainingHeuristicStrategy(config);
                default -> new BalancedHeuristicStrategy(config);
            };

            ProjectMemberPort memberPort = mock(ProjectMemberPort.class);
            TaskPerformanceReadPort perfPort = mock(TaskPerformanceReadPort.class);
            UserSkillPort skillPort = mock(UserSkillPort.class);
            AiAuditPort auditPort = mock(AiAuditPort.class);
            UserPort userPort = mock(UserPort.class);
            ProjectPort projectPort = mock(ProjectPort.class);
            HeuristicStrategyFactory strategyFactory = mock(HeuristicStrategyFactory.class);

            long projectId = 42L;
            long requesterId = 9L;
            when(memberPort.isProjectManager(projectId, requesterId)).thenReturn(true);
            when(projectPort.findById(projectId)).thenReturn(Optional.of(new ProjectHeuristicConfigDto(projectId, mode)));
            when(strategyFactory.resolve(mode)).thenReturn(strategy);
            when(memberPort.findProjectMembers(projectId)).thenReturn(List.of(
                    new ProjectMemberDto(101L, "MEMBER", 0.8),
                    new ProjectMemberDto(102L, "MEMBER", 0.5),
                    new ProjectMemberDto(103L, "MEMBER", 0.9)));

            when(userPort.findById(101L)).thenReturn(Optional.of(new UserProfileDto(101L, "Alice", "a@t.io", "AVAILABLE", 5)));
            when(userPort.findById(102L)).thenReturn(Optional.of(new UserProfileDto(102L, "Bob", "b@t.io", "AVAILABLE", 0)));
            when(userPort.findById(103L)).thenReturn(Optional.of(new UserProfileDto(103L, "Cara", "c@t.io", "AVAILABLE", 2)));

            // Required skills: Java, SQL (2 skills)
            // Alice: Java=5, SQL=5 -> fit = 1.0*0.6 + 1.0*0.4 = 1.0
            when(skillPort.findByUserIdWithSkill(101L)).thenReturn(List.of(
                    new UserSkillDto("Java", 5), new UserSkillDto("SQL", 5)));
            // Bob: Java=3 -> match=0.5, avgLevel=0.6 -> fit = 0.5*0.6 + 0.6*0.4 = 0.54
            when(skillPort.findByUserIdWithSkill(102L)).thenReturn(List.of(
                    new UserSkillDto("Java", 3)));
            // Cara: Java=5, SQL=3 -> match=1.0, avgLevel=0.8 -> fit = 1.0*0.6 + 0.8*0.4 = 0.92
            when(skillPort.findByUserIdWithSkill(103L)).thenReturn(List.of(
                    new UserSkillDto("Java", 5), new UserSkillDto("SQL", 3)));

            when(perfPort.readProjectMetrics(eq(projectId), anySet())).thenReturn(Map.of(
                    101L, metrics(projectId, 101L, 6L, 0.82),
                    102L, metrics(projectId, 102L, 0L, 0.50),
                    103L, metrics(projectId, 103L, 2L, 0.74)));

            AutoAssignmentService autoService = new AutoAssignmentService(
                    memberPort, perfPort, skillPort, auditPort, userPort, projectPort, strategyFactory, null);
            AutoAssignmentResponse response = autoService.recommendCandidates(
                    projectId, List.of("Java", "SQL"), 5, requesterId);

            List<CandidateFeatureDto> features = List.of(
                    candidate(101L, 1.00, 6L, 0.82),
                    candidate(102L, 0.54, 0L, 0.50),
                    candidate(103L, 0.92, 2L, 0.74));

            List<Long> serviceRankedIds = response.candidates().stream().map(CandidateScore::getUserId).toList();
            List<Long> scorerRankedIds = scorer.rank(features, weights);
            assertThat(scorerRankedIds).as("mode=%s ranking parity", mode).isEqualTo(serviceRankedIds);

            for (CandidateScore cs : response.candidates()) {
                CandidateFeatureDto dto = features.stream()
                        .filter(f -> f.candidateId().equals(cs.getUserId()))
                        .findFirst().orElseThrow();
                assertThat(scorer.score(dto, weights))
                        .as("mode=%s score parity for candidate=%d", mode, cs.getUserId())
                        .isCloseTo(cs.getTotalScore(), within(1e-12));
            }
        }
    }

    @Test
    void baselineSnapshotReaderReflectsSettingChangesImmediatelyWithoutWaitingForCacheTtl() throws Exception {
        Method readMethod = BaselineHeuristicSnapshotReader.class.getMethod("read", String.class);
        Transactional tx = readMethod.getAnnotation(Transactional.class);
        assertThat(tx).isNotNull();
        assertThat(tx.readOnly()).isTrue();
        assertThat(tx.propagation()).isEqualTo(Propagation.REQUIRES_NEW);
        assertThat(tx.isolation()).isEqualTo(Isolation.REPEATABLE_READ);

        AtomicReference<Map<String, Object>> weightsSetting = new AtomicReference<>(Map.of(
                "BALANCED", Map.of("fit", 0.45, "load", 0.35, "perf", 0.20)));
        SystemSettingPort settingPort = key -> switch (key) {
            case "heuristic.weights" -> Optional.of(weightsSetting.get());
            case "heuristic.normalization" -> Optional.of(Map.of(
                    "BALANCED", Map.of("fit", "BENCHMARK_BENEFIT", "load", "BENCHMARK_BENEFIT", "perf", "BENCHMARK_BENEFIT")));
            default -> Optional.empty();
        };

        HeuristicConfigProvider cachedProvider = new HeuristicConfigProvider(settingPort);
        ReflectionTestUtils.setField(cachedProvider, "cacheTtlSeconds", 60);
        BaselineHeuristicSnapshotReader reader = new BaselineHeuristicSnapshotReader(settingPort);

        // Prime cache and take initial uncached snapshot
        HeuristicConfig cachedBefore = cachedProvider.getConfig("BALANCED");
        BaselineHeuristicSnapshot snap1 = reader.read("BALANCED");
        assertThat(snap1.weights()).isEqualTo(cachedBefore.weights());
        assertThat(snap1.weightVersion()).isEqualTo("baseline-v1");
        assertThat(snap1.baselineFingerprint()).hasSize(64);

        // Mutate setting immediately (as if committed on another connection)
        weightsSetting.set(Map.of(
                "BALANCED", Map.of("fit", 0.25, "load", 0.55, "perf", 0.20)));

        // Cached provider still serves stale value within 60s TTL, while reader sees new config + new fingerprint immediately
        assertThat(cachedProvider.getConfig("BALANCED").weights().fitWeight()).isCloseTo(0.45, within(1e-12));

        BaselineHeuristicSnapshot snap2 = reader.read("BALANCED");
        assertThat(snap2.weights().fitWeight()).isCloseTo(0.25, within(1e-12));
        assertThat(snap2.weights().loadWeight()).isCloseTo(0.55, within(1e-12));
        assertThat(snap2.baselineFingerprint()).isNotEqualTo(snap1.baselineFingerprint());
        assertThat(snap2.baselineFingerprint())
                .isEqualTo(BaselineHeuristicSnapshotReader.computeFingerprint("BALANCED", snap2.config()));
    }

    @Test
    void legacySnapshotFingerprintReconstructsOnlyFromOwnStoredFieldsAndNeverBorrowsCurrentSetting() {
        HeuristicConfig currentConfig = new HeuristicConfig(
                new HeuristicWeights(0.45, 0.35, 0.20),
                new HeuristicNormalizationConfig(
                        HeuristicNormalization.BENCHMARK_BENEFIT,
                        HeuristicNormalization.BENCHMARK_BENEFIT,
                        HeuristicNormalization.BENCHMARK_BENEFIT));
        String expectedFp = BaselineHeuristicSnapshotReader.computeFingerprint("BALANCED", currentConfig);

        RecommendationSnapshotEntity completeLegacy = RecommendationSnapshotEntity.builder()
                .heuristicMode("BALANCED")
                .weightVersion("baseline-v1")
                .scoringModelVersion(NormalizedScores.PROJECT_RANKING_VERSION)
                .normalizationContract(RecommendationSnapshotEntity.DEFAULT_NORMALIZATION_CONTRACT)
                .fitWeight(0.45)
                .loadWeight(0.35)
                .performanceWeight(0.20)
                .build();
        assertThat(BaselineHeuristicSnapshotReader.resolveSnapshotBaselineFingerprint(completeLegacy))
                .isEqualTo(expectedFp);

        RecommendationSnapshotEntity incompleteLegacy = RecommendationSnapshotEntity.builder()
                .heuristicMode("BALANCED")
                .weightVersion("baseline-v1")
                .scoringModelVersion("legacy-v1")
                .normalizationContract(RecommendationSnapshotEntity.DEFAULT_NORMALIZATION_CONTRACT)
                .fitWeight(0.45)
                .loadWeight(0.35)
                .performanceWeight(0.20)
                .build();
        assertThat(BaselineHeuristicSnapshotReader.resolveSnapshotBaselineFingerprint(incompleteLegacy))
                .isNull();

        ResolvedHeuristicContext ctx = ResolvedHeuristicContext.baseline(
                AdaptiveScope.balanced(10L, 5L),
                new BalancedHeuristicStrategy(currentConfig),
                "baseline-v1",
                expectedFp,
                0L,
                ResolvedHeuristicContext.FallbackReason.FEATURE_DISABLED);
        assertThat(ctx.isAdaptive()).isFalse();
        assertThat(ctx.baselineFingerprint()).isEqualTo(expectedFp);
    }

    private static CandidateFeatureDto candidate(long id, double fit, long load, double perf) {
        return new CandidateFeatureDto(id, fit, load, perf, "MEASURED", false, false);
    }

    private static TaskAssignmentMetrics metrics(long projectId, long userId, long activeTasks, double perf) {
        return new TaskAssignmentMetrics(
                projectId,
                userId,
                Instant.EPOCH,
                new Performance("performance-v1", "quality-v1", DataStatus.MEASURED, perf,
                        perf, 5, 20, 0.5, 5, 1.0, 0, "rev"),
                new Workload(activeTasks, "ACTIVE_TASK_COUNT", "PROJECT", "wl-rev"));
    }
}

