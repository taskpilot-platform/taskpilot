package com.taskpilot.ai.heuristic;

import com.taskpilot.ai.entity.RecommendationSnapshotEntity;
import com.taskpilot.contracts.assignment.port.out.SystemSettingPort;
import com.taskpilot.infrastructure.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;

/**
 * Uncached Spring bean reading baseline heuristic settings (weights + normalization)
 * atomically in a read-only REQUIRES_NEW + REPEATABLE_READ transaction and computing
 * the canonical SHA-256 baseline fingerprint from the exact same DB snapshot.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BaselineHeuristicSnapshotReader {

    public static final String FINGERPRINT_SCHEMA_VERSION = "baseline-fp-v1";
    private static final double WEIGHT_SUM_TOLERANCE = 1e-6;

    private final SystemSettingPort systemSettingPort;

    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW, isolation = Isolation.REPEATABLE_READ)
    public BaselineHeuristicSnapshot read(String mode) {
        String normalizedMode = HeuristicConfigParser.normalizeMode(mode);

        Map<String, Object> weightsRaw = systemSettingPort.findJsonObjectByKey(HeuristicConfigParser.WEIGHTS_KEY)
                .orElseThrow(() -> new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR.value(),
                        "Missing system setting: " + HeuristicConfigParser.WEIGHTS_KEY));

        Map<String, Object> normalizationRaw = systemSettingPort
                .findJsonObjectByKey(HeuristicConfigParser.NORMALIZATION_KEY)
                .orElse(null);

        if (normalizationRaw == null || normalizationRaw.isEmpty()) {
            log.debug("[Heuristic] Missing {} config during snapshot read; using default BENCHMARK_BENEFIT.",
                    HeuristicConfigParser.NORMALIZATION_KEY);
        }

        HeuristicConfig config = HeuristicConfigParser.parseModeConfig(normalizedMode, weightsRaw, normalizationRaw);
        String fingerprint = computeFingerprint(normalizedMode, config);
        return new BaselineHeuristicSnapshot(
                normalizedMode,
                config,
                HeuristicConfigParser.BASELINE_WEIGHT_VERSION,
                fingerprint);
    }

    public static String computeFingerprint(String mode, HeuristicConfig config) {
        if (mode == null || mode.isBlank() || config == null
                || config.weights() == null || config.normalization() == null) {
            throw new IllegalArgumentException("mode, weights, and normalization are required for baseline fingerprint");
        }
        String normalizedMode = mode.trim().toUpperCase(Locale.ROOT);
        HeuristicWeights w = config.weights();
        HeuristicNormalizationConfig n = config.normalization();
        String canonical = FINGERPRINT_SCHEMA_VERSION
                + "|mode=" + normalizedMode
                + "|w=" + formatCanonicalDouble(w.fitWeight())
                + "," + formatCanonicalDouble(w.loadWeight())
                + "," + formatCanonicalDouble(w.performanceWeight())
                + "|norm=" + n.fit().name()
                + "," + n.load().name()
                + "," + n.performance().name()
                + "|model=" + NormalizedScores.PROJECT_RANKING_VERSION;
        return sha256Hex(canonical);
    }

    /**
     * Resolves a historical snapshot's baseline fingerprint.
     * Uses the explicitly stored fingerprint when present.
     * For legacy snapshots where {@code baselineFingerprint} is null/blank, reconstructs
     * the fingerprint ONLY from the snapshot's own persisted fields when complete and valid;
     * never borrows the current system setting's fingerprint.
     */
    public static String resolveSnapshotBaselineFingerprint(RecommendationSnapshotEntity snapshot) {
        return resolveSnapshotBaselineFingerprint(snapshot,
                snapshot != null ? snapshot.getBaselineFingerprint() : null);
    }

    public static String resolveSnapshotBaselineFingerprint(
            RecommendationSnapshotEntity snapshot,
            String explicitBaselineFingerprint) {
        if (snapshot == null) {
            return null;
        }
        if (explicitBaselineFingerprint != null && !explicitBaselineFingerprint.isBlank()) {
            return explicitBaselineFingerprint.trim();
        }
        if (!HeuristicConfigParser.BASELINE_WEIGHT_VERSION.equals(snapshot.getWeightVersion())) {
            return null;
        }
        if (snapshot.getHeuristicMode() == null || snapshot.getHeuristicMode().isBlank()) {
            return null;
        }
        if (!NormalizedScores.PROJECT_RANKING_VERSION.equalsIgnoreCase(snapshot.getScoringModelVersion())) {
            return null;
        }
        if (!RecommendationSnapshotEntity.DEFAULT_NORMALIZATION_CONTRACT
                .equalsIgnoreCase(snapshot.getNormalizationContract())) {
            return null;
        }
        Double wFit = snapshot.getFitWeight();
        Double wLoad = snapshot.getLoadWeight();
        Double wPerf = snapshot.getPerformanceWeight();
        if (wFit == null || wLoad == null || wPerf == null
                || !Double.isFinite(wFit) || !Double.isFinite(wLoad) || !Double.isFinite(wPerf)
                || wFit < 0.0 || wLoad < 0.0 || wPerf < 0.0) {
            return null;
        }
        double sum = wFit + wLoad + wPerf;
        if (Math.abs(sum - 1.0) > WEIGHT_SUM_TOLERANCE) {
            return null;
        }
        HeuristicConfig reconstructed = new HeuristicConfig(
                new HeuristicWeights(wFit, wLoad, wPerf),
                new HeuristicNormalizationConfig(
                        HeuristicNormalization.BENCHMARK_BENEFIT,
                        HeuristicNormalization.BENCHMARK_BENEFIT,
                        HeuristicNormalization.BENCHMARK_BENEFIT));
        return computeFingerprint(snapshot.getHeuristicMode(), reconstructed);
    }

    private static String formatCanonicalDouble(double value) {
        if (!Double.isFinite(value)) {
            throw new IllegalArgumentException("Non-finite weight value: " + value);
        }
        double normalized = (value == 0.0) ? 0.0 : value;
        return String.format(Locale.ROOT, "%.12f", normalized);
    }

    private static String sha256Hex(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }
}
