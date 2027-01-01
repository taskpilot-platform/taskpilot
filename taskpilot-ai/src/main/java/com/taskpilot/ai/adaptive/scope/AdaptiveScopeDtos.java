package com.taskpilot.ai.adaptive.scope;

import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalStatus;
import com.taskpilot.contracts.assignment.dto.OpenTaskDto;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Read-only contracts of the admin pages that list and inspect adaptive scopes. */
public final class AdaptiveScopeDtos {

    private AdaptiveScopeDtos() {
    }

    public enum ScopeStatus {
        /** Enough usable decisions and nothing pending. */
        READY,
        /** The newest proposal waits for a check, an approval or an activation. */
        IN_REVIEW,
        /** Learned weights are in use. */
        ACTIVE,
        /** The newest proposal was checked and was not better. */
        NO_CHANGE,
        INSUFFICIENT
    }

    /** One manager of one project. {@code proposalId} is the proposal behind the status, if any. */
    public record ScopeRowDto(
            long projectId,
            String projectName,
            long managerId,
            String managerName,
            String managerEmail,
            int sampleCount,
            ScopeStatus status,
            String proposalId,
            AdaptiveBatchProposalStatus proposalStatus,
            Instant lastDecisionAt
    ) {
    }

    /** {@code counts} holds every status plus ALL. It follows the search and the project, not the chosen status. */
    public record ScopePageDto(
            boolean learningEnabled,
            int minimumSamples,
            Map<String, Long> counts,
            List<ScopeRowDto> items,
            int page,
            int size,
            long totalElements,
            int totalPages
    ) {
    }

    public record ProjectOptionDto(long projectId, String name) {
    }

    /** Suggested boundary: learn from decisions up to {@code cutoffAt}, check on the ones after it. */
    public record SplitDto(Instant cutoffAt, int trainCount, int holdoutCount) {
    }

    public record ScopeDetailDto(
            ScopeRowDto scope,
            boolean learningEnabled,
            int minimumSamples,
            int minimumHoldout,
            SplitDto split
    ) {
    }

    public record PreviewCandidateDto(long userId, String name, int rank, double fit, long activeTasks) {
    }

    /** The same open task ranked twice. {@code task} is null when the project has no unassigned task to try. */
    public record RankingPreviewDto(
            List<OpenTaskDto> tasks,
            OpenTaskDto task,
            List<PreviewCandidateDto> baseline,
            List<PreviewCandidateDto> learned
    ) {
    }
}
