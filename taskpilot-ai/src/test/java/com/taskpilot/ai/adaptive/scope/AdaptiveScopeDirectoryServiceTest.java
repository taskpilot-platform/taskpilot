package com.taskpilot.ai.adaptive.scope;

import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalRepository;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalStatus;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchScopeEntity;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchScopeRepository;
import com.taskpilot.ai.adaptive.proposal.AdaptiveApiException;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalService;
import com.taskpilot.ai.adaptive.scope.AdaptiveScopeDtos.ScopePageDto;
import com.taskpilot.ai.adaptive.scope.AdaptiveScopeDtos.ScopeRowDto;
import com.taskpilot.ai.adaptive.scope.AdaptiveScopeDtos.ScopeStatus;
import com.taskpilot.ai.adaptive.scope.AdaptiveScopeDtos.SplitDto;
import com.taskpilot.ai.adaptive.scoring.AdaptiveScope;
import com.taskpilot.ai.adaptive.training.AdaptiveTrainingDataset;
import com.taskpilot.ai.adaptive.training.AdaptiveTrainingDatasetBuilder;
import com.taskpilot.ai.adaptive.training.AdaptiveTrainingSample;
import com.taskpilot.ai.heuristic.BaselineHeuristicSnapshot;
import com.taskpilot.ai.heuristic.BaselineHeuristicSnapshotReader;
import com.taskpilot.ai.heuristic.HeuristicConfig;
import com.taskpilot.ai.heuristic.HeuristicNormalization;
import com.taskpilot.ai.heuristic.HeuristicNormalizationConfig;
import com.taskpilot.ai.heuristic.HeuristicWeights;
import com.taskpilot.ai.repository.AdaptiveReviewedOutcomeRepository;
import com.taskpilot.ai.repository.RecommendationDecisionEventRepository;
import com.taskpilot.contracts.assignment.dto.ProjectManagerDto;
import com.taskpilot.contracts.assignment.dto.UserProfileDto;
import com.taskpilot.contracts.assignment.port.out.ProjectMemberPort;
import com.taskpilot.contracts.assignment.port.out.UserPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.IntFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AdaptiveScopeDirectoryServiceTest {

    private static final Instant NOW = Instant.parse("2027-01-02T03:00:00Z");
    private static final Instant FIRST_DECISION = Instant.parse("2026-10-05T02:00:00Z");

    private final ProjectMemberPort projects = mock(ProjectMemberPort.class);
    private final UserPort users = mock(UserPort.class);
    private final AdaptiveReviewedOutcomeRepository outcomes = mock(AdaptiveReviewedOutcomeRepository.class);
    private final RecommendationDecisionEventRepository decisions = mock(RecommendationDecisionEventRepository.class);
    private final AdaptiveBatchProposalRepository proposals = mock(AdaptiveBatchProposalRepository.class);
    private final AdaptiveBatchScopeRepository scopes = mock(AdaptiveBatchScopeRepository.class);
    private final AdaptiveTrainingDatasetBuilder builder = mock(AdaptiveTrainingDatasetBuilder.class);
    private final BaselineHeuristicSnapshotReader baseline = mock(BaselineHeuristicSnapshotReader.class);
    private final AdaptiveProposalService proposalService = mock(AdaptiveProposalService.class);

    private final AdaptiveScopeDirectoryService service = new AdaptiveScopeDirectoryService(projects, users, outcomes,
            decisions, proposals, scopes, builder, baseline, proposalService,
            Optional.of(Clock.fixed(NOW, ZoneOffset.UTC)));

    private final List<ProjectManagerDto> managers = new ArrayList<>();
    private final List<UserProfileDto> profiles = new ArrayList<>();
    private final List<ScopeSamples> samples = new ArrayList<>();
    private final List<ScopeLastDecision> lastDecisions = new ArrayList<>();
    private final List<ScopeProposal> states = new ArrayList<>();
    private final List<AdaptiveBatchScopeEntity> pointers = new ArrayList<>();

    @BeforeEach
    void setUp() {
        when(projects.findManagersOfUnarchivedProjects()).thenReturn(managers);
        when(users.findAllByIds(any())).thenReturn(profiles);
        when(outcomes.countUsableSamples(any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(samples);
        when(decisions.findLastDecisions()).thenReturn(lastDecisions);
        when(proposals.findStatesNewestFirst("BALANCED")).thenReturn(states);
        when(scopes.findAll()).thenReturn(pointers);
        when(baseline.read("BALANCED")).thenReturn(new BaselineHeuristicSnapshot("BALANCED",
                new HeuristicConfig(new HeuristicWeights(0.23, 0.65, 0.12), new HeuristicNormalizationConfig(
                        HeuristicNormalization.BENCHMARK_BENEFIT, HeuristicNormalization.BENCHMARK_BENEFIT,
                        HeuristicNormalization.BENCHMARK_BENEFIT)), "baseline-v1", "fingerprint"));
    }

    @Test
    void statusComesFromPendingWorkThenTheActivePointerThenTheSamples() {
        manager(1, "Website", 11, "Ready Person", 20);
        manager(1, "Website", 12, "Short Person", 19);
        manager(1, "Website", 13, "Active Person", 90);
        manager(1, "Website", 14, "Relearning Person", 90);
        manager(1, "Website", 15, "Unchanged Person", 50);
        manager(1, "Website", 16, "Undone Person", 90);
        manager(1, "Website", 17, "Invalidated Person", 3);
        proposal(13, "p13", AdaptiveBatchProposalStatus.ACTIVE);
        active(13, "p13");
        proposal(14, "p14-new", AdaptiveBatchProposalStatus.REVIEWABLE);
        proposal(14, "p14-old", AdaptiveBatchProposalStatus.ACTIVE);
        active(14, "p14-old");
        proposal(15, "p15", AdaptiveBatchProposalStatus.NO_IMPROVEMENT);
        proposal(16, "p16", AdaptiveBatchProposalStatus.SUPERSEDED);
        proposal(16, "p16-older", AdaptiveBatchProposalStatus.REVIEWABLE);
        proposal(17, "p17", AdaptiveBatchProposalStatus.INVALIDATED);

        assertThat(all("", null).items()).extracting(ScopeRowDto::managerId, ScopeRowDto::status, ScopeRowDto::proposalId)
                .containsExactlyInAnyOrder(
                        row(11, ScopeStatus.READY, null), row(12, ScopeStatus.INSUFFICIENT, null),
                        row(13, ScopeStatus.ACTIVE, "p13"), row(14, ScopeStatus.IN_REVIEW, "p14-new"),
                        row(15, ScopeStatus.NO_CHANGE, "p15"), row(16, ScopeStatus.READY, null),
                        row(17, ScopeStatus.INSUFFICIENT, null));
    }

    @Test
    void searchIgnoresAccentsCaseAndWordOrderAndCoversProjectNameAndEmail() {
        manager(1, "Cổng thanh toán", 11, "Trần Ngọc", 0);
        manager(2, "Quản lý kho", 12, "Đức Dũng", 0);
        manager(3, "Quản lý kho 2", 13, "Trần Ngọc", 0);

        assertThat(all("NGOC  tran", null).items()).extracting(ScopeRowDto::projectId).containsExactlyInAnyOrder(1L, 3L);
        assertThat(all("duc dung", null).items()).extracting(ScopeRowDto::managerId).containsExactly(12L);
        assertThat(all("kho", null).items()).extracting(ScopeRowDto::managerId).containsExactlyInAnyOrder(12L, 13L);
        assertThat(all("user13@", null).items()).extracting(ScopeRowDto::managerId).containsExactly(13L);
        assertThat(all("nobody", null).items()).isEmpty();
    }

    @Test
    void countsFollowTheSearchAndTheProjectButNotTheChosenStatus() {
        manager(1, "Website", 11, "A", 30);
        manager(1, "Website", 12, "B", 2);
        manager(2, "Mobile", 13, "C", 30);

        ScopePageDto page = service.list(ScopeStatus.READY, null, 1L, 0, 10);

        assertThat(page.items()).extracting(ScopeRowDto::managerId).containsExactly(11L);
        assertThat(page.counts()).containsEntry("READY", 1L).containsEntry("INSUFFICIENT", 1L)
                .containsEntry("ACTIVE", 0L).containsEntry("ALL", 2L);
        assertThat(page.totalElements()).isEqualTo(1);
    }

    @Test
    void newestDecisionComesFirstAndManagersWithoutOneStillAppearLast() {
        manager(1, "Website", 11, "Old", 0);
        manager(2, "Mobile", 12, "Never", 0);
        manager(3, "Portal", 13, "New", 0);
        lastDecisions.add(new ScopeLastDecision(1L, 11L, NOW.minus(Duration.ofDays(9))));
        lastDecisions.add(new ScopeLastDecision(3L, 13L, NOW.minus(Duration.ofDays(1))));

        assertThat(all("", null).items()).extracting(ScopeRowDto::managerId).containsExactly(13L, 11L, 12L);
        ScopePageDto second = service.list(null, "", null, 1, 2);
        assertThat(second.items()).extracting(ScopeRowDto::managerId).containsExactly(12L);
        assertThat(second.totalPages()).isEqualTo(2);
        assertThat(service.list(null, null, null, 0, 5000).size()).isEqualTo(50);
        assertThat(service.list(null, null, null, 99, 10).items()).isEmpty();
    }

    @Test
    void leavesOutManagersWhoseAccountIsNotActive() {
        manager(1, "Website", 11, "Gone", 30);
        profiles.set(0, new UserProfileDto(11L, "Gone", "user11@example.com", "AVAILABLE", 0, false));

        assertThat(all("", null).items()).isEmpty();
    }

    @Test
    void projectOptionsAreDistinctSortedAndSearchable() {
        manager(2, "Quản lý kho", 11, "A", 0);
        manager(2, "Quản lý kho", 12, "B", 0);
        manager(1, "Cổng thanh toán", 13, "C", 0);

        assertThat(service.projects(null)).extracting("name").containsExactly("Cổng thanh toán", "Quản lý kho");
        assertThat(service.projects("quan ly")).extracting("projectId").containsExactly(2L);
    }

    @Test
    void keepsTheTwentyNewestDecisionsForTheCheck() {
        SplitDto split = splitFor(120, i -> Duration.ofHours(2));

        assertThat(split.trainCount()).isEqualTo(100);
        assertThat(split.holdoutCount()).isEqualTo(20);
        assertThat(split.cutoffAt()).isBefore(decisionAt(100)).isAfter(decisionAt(99));
    }

    @Test
    void shrinksTheCheckBeforeItShrinksTheTrainingBelowTwenty() {
        SplitDto split = splitFor(27, i -> Duration.ofHours(2));

        assertThat(split.trainCount()).isEqualTo(20);
        assertThat(split.holdoutCount()).isEqualTo(7);
    }

    @Test
    void waitsForNewDecisionsWhenTooFewAreLeftForACheck() {
        SplitDto split = splitFor(22, i -> Duration.ofHours(2));

        assertThat(split).isEqualTo(new SplitDto(NOW, 22, 0));
    }

    @Test
    void doesNotCountATrainingDecisionReviewedAfterTheCutoff() {
        SplitDto split = splitFor(120, i -> i == 99 ? Duration.ofDays(3) : Duration.ofHours(2));

        assertThat(split.trainCount()).isEqualTo(99);
        assertThat(split.holdoutCount()).isEqualTo(20);
    }

    @Test
    void unknownPairIsNotFound() {
        manager(1, "Website", 11, "A", 0);

        assertThatThrownBy(() -> service.detail(1, 99)).isInstanceOf(AdaptiveApiException.class)
                .extracting("status", "errorCode").containsExactly(404, "SCOPE_NOT_FOUND");
    }

    private SplitDto splitFor(int count, IntFunction<Duration> untilReview) {
        manager(1, "Website", 11, "A", count);
        List<AdaptiveTrainingSample> rows = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            rows.add(new AdaptiveTrainingSample("r" + i, "s" + i, "d" + i, i + 1, i + 1, 1, 1, 11, "BALANCED",
                    decisionAt(i), decisionAt(i).plus(untilReview.apply(i)), 5L, 5L, null, null, null, null, null, null,
                    List.of(), false, 4, true));
        }
        AdaptiveTrainingDataset dataset = mock(AdaptiveTrainingDataset.class);
        when(dataset.trainSamples()).thenReturn(rows);
        when(builder.build(eq(AdaptiveScope.balanced(1, 11)), eq(NOW), isNull())).thenReturn(dataset);
        return service.detail(1, 11).split();
    }

    private static Instant decisionAt(int index) {
        return FIRST_DECISION.plus(Duration.ofHours(12L * index));
    }

    private ScopePageDto all(String q, Long projectId) {
        return service.list(null, q, projectId, 0, 50);
    }

    private void manager(long projectId, String project, long managerId, String name, int usable) {
        managers.add(new ProjectManagerDto(projectId, project, managerId));
        profiles.add(new UserProfileDto(managerId, name, "user" + managerId + "@example.com", "AVAILABLE", 0, true));
        if (usable > 0) {
            samples.add(new ScopeSamples(projectId, managerId, (long) usable));
        }
    }

    private void proposal(long managerId, String id, AdaptiveBatchProposalStatus status) {
        states.add(new ScopeProposal(1L, managerId, id, status));
    }

    private void active(long managerId, String proposalId) {
        pointers.add(AdaptiveBatchScopeEntity.builder().scopeId("scope" + managerId).projectId(1L).managerId(managerId)
                .heuristicMode("BALANCED").activeProposalId(proposalId).scopeRevision(1L).build());
    }

    private static org.assertj.core.groups.Tuple row(long managerId, ScopeStatus status, String proposalId) {
        return org.assertj.core.groups.Tuple.tuple(managerId, status, proposalId);
    }
}
