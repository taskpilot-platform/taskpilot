package com.taskpilot.ai.adaptive.scope;

import java.time.Instant;

public record ScopeLastDecision(Long projectId, Long managerId, Instant lastAt) {
}
