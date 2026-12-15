package com.taskpilot.ai.heuristic;

import java.util.Objects;

/**
 * Atomic snapshot of the baseline heuristic configuration and its SHA-256 fingerprint,
 * captured in a single read-only REPEATABLE_READ transaction.
 */
public record BaselineHeuristicSnapshot(
        String mode,
        HeuristicConfig config,
        String weightVersion,
        String baselineFingerprint
) {
    public BaselineHeuristicSnapshot {
        Objects.requireNonNull(mode, "mode must not be null");
        Objects.requireNonNull(config, "config must not be null");
        Objects.requireNonNull(weightVersion, "weightVersion must not be null");
        Objects.requireNonNull(baselineFingerprint, "baselineFingerprint must not be null");
    }

    public HeuristicWeights weights() {
        return config.weights();
    }

    public HeuristicNormalizationConfig normalization() {
        return config.normalization();
    }
}

