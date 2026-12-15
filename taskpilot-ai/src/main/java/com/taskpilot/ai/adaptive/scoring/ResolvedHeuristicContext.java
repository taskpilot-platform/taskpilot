package com.taskpilot.ai.adaptive.scoring;

import com.taskpilot.ai.heuristic.HeuristicStrategy;
import com.taskpilot.ai.heuristic.HeuristicWeights;

import java.util.Objects;

/**
 * Immutable context resolved once per recommendation request and shared across
 * scoring, response metadata, and recommendation snapshot persistence.
 */
public record ResolvedHeuristicContext(
        AdaptiveScope scope,
        HeuristicStrategy strategy,
        String weightVersion,
        String baselineFingerprint,
        Long scopeRevision,
        WeightSource source,
        FallbackReason fallbackReason
) {
    public enum WeightSource {
        BASELINE,
        ADAPTIVE
    }

    public enum FallbackReason {
        NONE,
        FEATURE_DISABLED,
        UNSUPPORTED_MODE,
        NO_ACTIVE_PROPOSAL,
        REQUESTER_NOT_SCOPE_MANAGER,
        MANAGER_INELIGIBLE,
        PROJECT_ARCHIVED,
        BASELINE_FINGERPRINT_MISMATCH,
        SCORER_VERSION_MISMATCH,
        EVIDENCE_INVALIDATED,
        DEPENDENCY_CHECK_FAILED
    }

    public ResolvedHeuristicContext {
        Objects.requireNonNull(strategy, "strategy must not be null");
        Objects.requireNonNull(weightVersion, "weightVersion must not be null");
        Objects.requireNonNull(source, "source must not be null");
        Objects.requireNonNull(fallbackReason, "fallbackReason must not be null");
    }

    public HeuristicWeights weights() {
        return strategy.weights();
    }

    public boolean isAdaptive() {
        return source == WeightSource.ADAPTIVE;
    }

    public static ResolvedHeuristicContext baseline(
            AdaptiveScope scope,
            HeuristicStrategy strategy,
            String weightVersion,
            String baselineFingerprint,
            Long scopeRevision,
            FallbackReason fallbackReason) {
        return new ResolvedHeuristicContext(
                scope,
                strategy,
                weightVersion,
                baselineFingerprint,
                scopeRevision,
                WeightSource.BASELINE,
                fallbackReason == null ? FallbackReason.NONE : fallbackReason);
    }

    public static ResolvedHeuristicContext adaptive(
            AdaptiveScope scope,
            HeuristicStrategy strategy,
            String weightVersion,
            String baselineFingerprint,
            long scopeRevision) {
        Objects.requireNonNull(scope, "adaptive context requires a scope");
        return new ResolvedHeuristicContext(
                scope,
                strategy,
                weightVersion,
                baselineFingerprint,
                scopeRevision,
                WeightSource.ADAPTIVE,
                FallbackReason.NONE);
    }
}

