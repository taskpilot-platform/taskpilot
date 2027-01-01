package com.taskpilot.ai.adaptive.scope;

/** How many distinct tasks of one manager in one project the trainer would accept. */
public record ScopeSamples(Long projectId, Long managerId, Long samples) {
}
