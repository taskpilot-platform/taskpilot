package com.taskpilot.ai.heuristic;

import com.taskpilot.infrastructure.exception.BusinessException;
import org.springframework.http.HttpStatus;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Pure parser for heuristic weights and normalization settings shared by
 * {@link HeuristicConfigProvider} and {@link BaselineHeuristicSnapshotReader}.
 */
public final class HeuristicConfigParser {

    public static final String WEIGHTS_KEY = "heuristic.weights";
    public static final String NORMALIZATION_KEY = "heuristic.normalization";
    public static final String BASELINE_WEIGHT_VERSION = "baseline-v1";
    private static final String[] SUPPORTED_MODES = { "BALANCED", "URGENT", "TRAINING" };

    private HeuristicConfigParser() {
    }

    public static String normalizeMode(String mode) {
        if (mode == null || mode.isBlank()) {
            return "BALANCED";
        }
        return mode.trim().toUpperCase(Locale.ROOT);
    }

    public static Map<String, HeuristicConfig> parseAll(
            Map<String, Object> weightsRaw,
            Map<String, Object> normalizationRaw) {
        if (weightsRaw == null || weightsRaw.isEmpty()) {
            throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR.value(),
                    "Missing system setting: " + WEIGHTS_KEY);
        }

        Map<String, HeuristicWeights> weightsByMode = parseWeights(weightsRaw);
        Map<String, HeuristicNormalizationConfig> normalizationByMode = (normalizationRaw == null
                || normalizationRaw.isEmpty())
                        ? defaultNormalizationByMode()
                        : parseNormalization(normalizationRaw);

        Map<String, HeuristicConfig> configs = new HashMap<>();
        for (Map.Entry<String, HeuristicWeights> entry : weightsByMode.entrySet()) {
            String mode = entry.getKey();
            HeuristicNormalizationConfig normalization = normalizationByMode.get(mode);
            if (normalization == null) {
                throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR.value(),
                        "Missing heuristic normalization for mode: " + mode);
            }
            configs.put(mode, new HeuristicConfig(entry.getValue(), normalization));
        }
        return Map.copyOf(configs);
    }

    public static HeuristicConfig parseModeConfig(
            String mode,
            Map<String, Object> weightsRaw,
            Map<String, Object> normalizationRaw) {
        String normalizedMode = normalizeMode(mode);
        Map<String, HeuristicConfig> all = parseAll(weightsRaw, normalizationRaw);
        HeuristicConfig config = all.get(normalizedMode);
        if (config == null) {
            throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR.value(),
                    "Missing heuristic config for mode: " + mode);
        }
        return config;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, HeuristicWeights> parseWeights(Map<String, Object> raw) {
        Map<String, HeuristicWeights> byMode = new HashMap<>();

        if (raw.containsKey("BALANCED") || raw.containsKey("URGENT") || raw.containsKey("TRAINING")) {
            for (String mode : SUPPORTED_MODES) {
                Object modeNode = raw.get(mode);
                if (modeNode instanceof Map<?, ?> modeMapRaw) {
                    Map<String, Object> modeMap = (Map<String, Object>) modeMapRaw;
                    byMode.put(mode, parseWeightsMap(modeMap, mode));
                }
            }
        } else {
            HeuristicWeights weights = parseWeightsMap(raw, "root");
            for (String mode : SUPPORTED_MODES) {
                byMode.put(mode, weights);
            }
        }

        if (byMode.isEmpty()) {
            throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR.value(),
                    "No heuristic weights configured");
        }

        return byMode;
    }

    public static Map<String, HeuristicNormalizationConfig> defaultNormalizationByMode() {
        Map<String, HeuristicNormalizationConfig> defaults = new HashMap<>();
        HeuristicNormalizationConfig config = new HeuristicNormalizationConfig(
                HeuristicNormalization.BENCHMARK_BENEFIT,
                HeuristicNormalization.BENCHMARK_BENEFIT,
                HeuristicNormalization.BENCHMARK_BENEFIT);
        for (String mode : SUPPORTED_MODES) {
            defaults.put(mode, config);
        }
        return defaults;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, HeuristicNormalizationConfig> parseNormalization(Map<String, Object> raw) {
        Map<String, HeuristicNormalizationConfig> byMode = new HashMap<>();

        for (String mode : SUPPORTED_MODES) {
            Object modeNode = raw.get(mode);
            if (!(modeNode instanceof Map<?, ?> modeMapRaw)) {
                continue;
            }

            Map<String, Object> modeMap = (Map<String, Object>) modeMapRaw;
            HeuristicNormalization fit = HeuristicNormalization.fromString(valueAsString(modeMap.get("fit")),
                    mode + ".fit");
            HeuristicNormalization load = HeuristicNormalization.fromString(
                    valueAsString(modeMap.getOrDefault("load", "BENCHMARK_BENEFIT")),
                    mode + ".load");
            HeuristicNormalization perf = HeuristicNormalization.fromString(
                    valueAsString(modeMap.getOrDefault("perf", "BENCHMARK_BENEFIT")),
                    mode + ".perf");

            byMode.put(mode, new HeuristicNormalizationConfig(fit, load, perf));
        }

        return byMode;
    }

    private static HeuristicWeights parseWeightsMap(Map<String, Object> map, String contextName) {
        double fit = requiredDouble(firstPresent(map, "fit", "skill", "w_fit"),
                contextName + ".fit|skill|w_fit");
        double load = requiredDouble(firstPresent(map, "load", "workload", "w_load"),
                contextName + ".load|workload|w_load");
        double perf = requiredDouble(firstPresent(map, "perf", "performance", "availability", "w_perf"),
                contextName + ".perf|performance|availability|w_perf");

        return normalizeWeights(fit, load, perf, contextName);
    }

    private static HeuristicWeights normalizeWeights(double fit, double load, double perf, String contextName) {
        if (!Double.isFinite(fit) || !Double.isFinite(load) || !Double.isFinite(perf)
                || fit < 0 || load < 0 || perf < 0) {
            throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR.value(),
                    "Invalid negative heuristic weights in " + contextName);
        }

        double total = fit + load + perf;
        if (!Double.isFinite(total) || total <= 0) {
            throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR.value(),
                    "Invalid heuristic weight sum in " + contextName + ": " + total);
        }

        return new HeuristicWeights(fit / total, load / total, perf / total);
    }

    private static Object firstPresent(Map<String, Object> map, String... keys) {
        for (String key : keys) {
            if (map.containsKey(key)) {
                return map.get(key);
            }
        }
        return null;
    }

    private static double requiredDouble(Object value, String field) {
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR.value(),
                "Missing/invalid numeric heuristic field: " + field);
    }

    private static String valueAsString(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}

