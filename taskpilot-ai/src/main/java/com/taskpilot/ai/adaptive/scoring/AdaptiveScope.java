package com.taskpilot.ai.adaptive.scoring;

import java.util.Locale;
import java.util.Objects;

/**
 * Immutable scope identifier for Adaptive Batch Learning: (projectId, managerId, mode).
 * Pilot learning scope is strictly BALANCED; URGENT and TRAINING remain baseline-only.
 */
public record AdaptiveScope(
        long projectId,
        long managerId,
        String mode
) {
    public static final String PILOT_MODE = "BALANCED";

    public AdaptiveScope {
        if (projectId <= 0) {
            throw new IllegalArgumentException("projectId must be positive");
        }
        if (managerId <= 0) {
            throw new IllegalArgumentException("managerId must be positive");
        }
        Objects.requireNonNull(mode, "mode must not be null");
        String normalized = mode.trim().toUpperCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("mode must not be blank");
        }
        mode = normalized;
    }

    public boolean isPilotMode() {
        return PILOT_MODE.equals(mode);
    }

    public static AdaptiveScope balanced(long projectId, long managerId) {
        return new AdaptiveScope(projectId, managerId, PILOT_MODE);
    }
}

