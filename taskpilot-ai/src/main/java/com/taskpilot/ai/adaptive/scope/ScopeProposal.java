package com.taskpilot.ai.adaptive.scope;

import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalStatus;

public record ScopeProposal(Long projectId, Long managerId, String proposalId, AdaptiveBatchProposalStatus status) {
}
