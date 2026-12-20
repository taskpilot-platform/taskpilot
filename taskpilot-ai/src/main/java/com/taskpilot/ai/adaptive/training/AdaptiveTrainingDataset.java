package com.taskpilot.ai.adaptive.training;

import com.taskpilot.ai.adaptive.scoring.AdaptiveScope;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Immutable frozen dataset manifest (adaptive-training-v1) produced by
 * {@link AdaptiveTrainingDatasetBuilder} for temporal batch learning and holdout evaluation.
 */
public record AdaptiveTrainingDataset(
        String manifestVersion,
        AdaptiveScope scope,
        Instant cutoffAt,
        Instant evaluationAsOf,
        String baselineFingerprint,
        String scorerVersion,
        String normalizationVersion,
        List<AdaptiveTrainingSample> trainSamples,
        List<AdaptiveTrainingSample> validationSamples,
        int totalAvailableValidationCount,
        int defaultPerformanceTrainCount,
        int defaultPerformanceValidationCount,
        Map<String, Long> exclusionCounts,
        String trainManifestSha256,
        String validationManifestSha256,
        String manifestSha256,
        boolean truncated,
        EligibilityStatus eligibilityStatus
) {
    public static final String MANIFEST_VERSION = "adaptive-training-v1";
    public static final int MIN_TRAIN_SAMPLES = 20;
    public static final int MIN_VALIDATION_SAMPLES = 5;
    public static final int MAX_VALIDATION_SAMPLES = 20;

    public enum EligibilityStatus {
        UNSUPPORTED_MODE,
        DATASET_LIMIT_REACHED,
        INSUFFICIENT_TRAIN_DATA,
        WAITING_VALIDATION,
        READY_FOR_EVALUATION
    }

    public AdaptiveTrainingDataset {
        trainSamples = trainSamples == null ? List.of() : List.copyOf(trainSamples);
        validationSamples = validationSamples == null ? List.of() : List.copyOf(validationSamples);
        exclusionCounts = exclusionCounts == null
                ? Map.of()
                : Collections.unmodifiableMap(new TreeMap<>(exclusionCounts));
    }

    public boolean canGenerateProposal() {
        return !truncated
                && scope != null
                && scope.isPilotMode()
                && trainSamples.size() >= MIN_TRAIN_SAMPLES
                && (eligibilityStatus == EligibilityStatus.WAITING_VALIDATION
                        || eligibilityStatus == EligibilityStatus.READY_FOR_EVALUATION);
    }

    public boolean canEvaluateValidation() {
        return canGenerateProposal()
                && evaluationAsOf != null
                && validationSamples.size() >= MIN_VALIDATION_SAMPLES
                && eligibilityStatus == EligibilityStatus.READY_FOR_EVALUATION;
    }
}

