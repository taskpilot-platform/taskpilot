package com.taskpilot.ai.adaptive.scope;

import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalEntity;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalRepository;
import com.taskpilot.ai.adaptive.proposal.AdaptiveApiException;
import com.taskpilot.ai.adaptive.scope.AdaptiveScopeDtos.PreviewCandidateDto;
import com.taskpilot.ai.adaptive.scope.AdaptiveScopeDtos.RankingPreviewDto;
import com.taskpilot.ai.heuristic.HeuristicWeights;
import com.taskpilot.ai.service.AutoAssignmentService;
import com.taskpilot.contracts.assignment.dto.OpenTaskDto;
import com.taskpilot.contracts.assignment.port.out.OpenTaskPort;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Shows what a proposal would change on a real open task before anybody activates it. Nothing is stored, no AI model
 * is called and nobody is assigned.
 */
@Service
@RequiredArgsConstructor
public class AdaptivePreviewService {

    static final int MAX_TASKS = 20;

    private final AdaptiveBatchProposalRepository proposalRepository;
    private final OpenTaskPort openTaskPort;
    private final AutoAssignmentService autoAssignmentService;

    @Transactional(readOnly = true)
    public RankingPreviewDto preview(String proposalId, Long taskId) {
        AdaptiveBatchProposalEntity proposal = proposalRepository.findById(proposalId)
                .orElseThrow(() -> new AdaptiveApiException(HttpStatus.NOT_FOUND.value(), "PROPOSAL_NOT_FOUND",
                        "Adaptive proposal not found: " + proposalId));
        List<OpenTaskDto> tasks = openTaskPort.findUnassignedOpenTasks(proposal.getProjectId(), MAX_TASKS);
        if (tasks.isEmpty()) {
            return new RankingPreviewDto(List.of(), null, List.of(), List.of());
        }
        OpenTaskDto task = taskId == null ? tasks.getFirst() : tasks.stream()
                .filter(open -> open.taskId().equals(taskId)).findFirst()
                .orElseThrow(() -> new AdaptiveApiException(HttpStatus.BAD_REQUEST.value(), "INVALID_REQUEST",
                        "Task " + taskId + " is not an unassigned open task of this project"));
        return new RankingPreviewDto(tasks, task,
                rank(proposal, task, new HeuristicWeights(proposal.getBaselineFitWeight(),
                        proposal.getBaselineLoadWeight(), proposal.getBaselinePerformanceWeight())),
                rank(proposal, task, new HeuristicWeights(proposal.getCandidateFitWeight(),
                        proposal.getCandidateLoadWeight(), proposal.getCandidatePerformanceWeight())));
    }

    private List<PreviewCandidateDto> rank(AdaptiveBatchProposalEntity proposal, OpenTaskDto task,
            HeuristicWeights weights) {
        return autoAssignmentService.previewRanking(proposal.getProjectId(), task.requiredSkills(), weights).stream()
                .map(c -> new PreviewCandidateDto(c.getUserId(), c.getFullName(), c.getRank(),
                        c.getPresentationFitValue(), c.getStoredWorkloadValue()))
                .toList();
    }
}
