package com.taskpilot.ai.heuristic;

import com.taskpilot.contracts.assignment.port.out.SystemSettingPort;
import com.taskpilot.infrastructure.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class HeuristicConfigProvider {

    private static final String WEIGHTS_KEY = HeuristicConfigParser.WEIGHTS_KEY;
    private static final String NORMALIZATION_KEY = HeuristicConfigParser.NORMALIZATION_KEY;
    private static final String CURRENT_MODE_KEY = "heuristic.current_mode";
    private static final String DEFAULT_MODE = "BALANCED";

    private final SystemSettingPort systemSettingPort;

    @Value("${ai.heuristic.cache-ttl-seconds:60}")
    private int cacheTtlSeconds;

    private volatile Instant cacheLoadedAt = Instant.EPOCH;
    private volatile Map<String, HeuristicConfig> cache = Map.of();

    public HeuristicConfig getConfig(String mode) {
        refreshCacheIfNeeded();

        HeuristicConfig config = cache.get(mode.toUpperCase(Locale.ROOT));
        if (config == null) {
            throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR.value(),
                    "Missing heuristic config for mode: " + mode);
        }
        return config;
    }

    public String getWeightVersion(String mode) {
        return "baseline-v1";
    }

    public String getCurrentMode() {
        Map<String, Object> raw = systemSettingPort.findJsonObjectByKey(CURRENT_MODE_KEY)
                .orElse(Map.of());

        if (raw.isEmpty()) {
            return DEFAULT_MODE;
        }

        Object value = raw.getOrDefault("mode", raw.get("current_mode"));
        if (value == null) {
            value = raw.get("value");
        }

        if (value == null) {
            return DEFAULT_MODE;
        }

        String normalized = String.valueOf(value).trim().toUpperCase(Locale.ROOT);
        return switch (normalized) {
            case "URGENT", "TRAINING", "BALANCED" -> normalized;
            default -> DEFAULT_MODE;
        };
    }

    private synchronized void refreshCacheIfNeeded() {
        Duration age = Duration.between(cacheLoadedAt, Instant.now());
        if (!cache.isEmpty() && age.toSeconds() < cacheTtlSeconds) {
            return;
        }

        Map<String, Object> weightsRaw = systemSettingPort.findJsonObjectByKey(WEIGHTS_KEY)
                .orElseThrow(() -> new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR.value(),
                        "Missing system setting: " + WEIGHTS_KEY));

        Map<String, Object> normalizationRaw = systemSettingPort.findJsonObjectByKey(NORMALIZATION_KEY)
                .orElse(null);

        if (normalizationRaw == null || normalizationRaw.isEmpty()) {
            log.warn("[Heuristic] Missing {} config. Falling back to BENCHMARK_BENEFIT for all modes.",
                    NORMALIZATION_KEY);
        }

        cache = HeuristicConfigParser.parseAll(weightsRaw, normalizationRaw);
        cacheLoadedAt = Instant.now();
    }
}
