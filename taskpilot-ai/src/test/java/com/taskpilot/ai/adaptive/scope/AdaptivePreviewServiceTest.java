package com.taskpilot.ai.adaptive.scope;

import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalEntity;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalRepository;
import com.taskpilot.ai.adaptive.proposal.AdaptiveApiException;
import com.taskpilot.ai.adaptive.scope.AdaptiveScopeDtos.PreviewCandidateDto;
import com.taskpilot.ai.adaptive.scope.AdaptiveScopeDtos.RankingPreviewDto;
import com.taskpilot.ai.dto.CandidateScore;
import com.taskpilot.ai.heuristic.HeuristicWeights;
import com.taskpilot.ai.service.AutoAssignmentService;
import com.taskpilot.contracts.assignment.dto.OpenTaskDto;
import com.taskpilot.contracts.assignment.port.out.OpenTaskPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AdaptivePreviewServiceTest {

    private static final HeuristicWeights BASELINE = new HeuristicWeights(0.23, 0.65, 0.12);
    private static final HeuristicWeights LEARNED = new HeuristicWeights(0.572, 0.308, 0.12);
    private static final OpenTaskDto NEWEST = new OpenTaskDto(31L, "Export report", List.of("Java"));
    private static final OpenTaskDto OLDER = new OpenTaskDto(30L, "Dashboard chart", List.of("ReactJS", "UI/UX"));

    private final AdaptiveBatchProposalRepository proposals = mock(AdaptiveBatchProposalRepository.class);
    private final OpenTaskPort openTasks = mock(OpenTaskPort.class);
    private final AutoAssignmentService assignment = mock(AutoAssignmentService.class);
    private final AdaptivePreviewService service = new AdaptivePreviewService(proposals, openTasks, assignment);

    @BeforeEach
    void setUp() {
        when(proposals.findById("p1")).thenReturn(Optional.of(AdaptiveBatchProposalEntity.builder()
                .proposalId("p1").projectId(7L).managerId(3L)
                .baselineFitWeight(0.23).baselineLoadWeight(0.65).baselinePerformanceWeight(0.12)
                .candidateFitWeight(0.572).candidateLoadWeight(0.308).candidatePerformanceWeight(0.12).build()));
        when(openTasks.findUnassignedOpenTasks(7L, 20)).thenReturn(List.of(NEWEST, OLDER));
    }

    @Test
    void ranksTheNewestOpenTaskUnderBothWeightSets() {
        when(assignment.previewRanking(7L, List.of("Java"), BASELINE)).thenReturn(List.of(
                candidate(9, "Thao", 1, 0.76, 0), candidate(5, "Khoa", 2, 1.0, 2)));
        when(assignment.previewRanking(7L, List.of("Java"), LEARNED)).thenReturn(List.of(
                candidate(5, "Khoa", 1, 1.0, 2), candidate(9, "Thao", 2, 0.76, 0)));

        RankingPreviewDto preview = service.preview("p1", null);

        assertThat(preview.tasks()).containsExactly(NEWEST, OLDER);
        assertThat(preview.task()).isEqualTo(NEWEST);
        assertThat(preview.baseline()).containsExactly(
                new PreviewCandidateDto(9, "Thao", 1, 0.76, 0), new PreviewCandidateDto(5, "Khoa", 2, 1.0, 2));
        assertThat(preview.learned()).extracting(PreviewCandidateDto::name).containsExactly("Khoa", "Thao");
    }

    @Test
    void usesTheChosenTaskAndRefusesOneThatIsNotOpenInThisProject() {
        when(assignment.previewRanking(7L, List.of("ReactJS", "UI/UX"), BASELINE)).thenReturn(List.of());

        assertThat(service.preview("p1", 30L).task()).isEqualTo(OLDER);
        assertThatThrownBy(() -> service.preview("p1", 999L)).isInstanceOf(AdaptiveApiException.class)
                .extracting("status", "errorCode").containsExactly(400, "INVALID_REQUEST");
    }

    @Test
    void saysSoWhenNoOpenTaskIsLeft() {
        when(openTasks.findUnassignedOpenTasks(7L, 20)).thenReturn(List.of());

        assertThat(service.preview("p1", null))
                .isEqualTo(new RankingPreviewDto(List.of(), null, List.of(), List.of()));
        verifyNoInteractions(assignment);
    }

    @Test
    void unknownProposalIsNotFound() {
        assertThatThrownBy(() -> service.preview("missing", null)).isInstanceOf(AdaptiveApiException.class)
                .extracting("status", "errorCode").containsExactly(404, "PROPOSAL_NOT_FOUND");
    }

    private static CandidateScore candidate(long id, String name, int rank, double fit, long activeTasks) {
        return CandidateScore.builder().userId(id).fullName(name).rank(rank).presentationFitValue(fit)
                .storedWorkloadValue(activeTasks).build();
    }
}
