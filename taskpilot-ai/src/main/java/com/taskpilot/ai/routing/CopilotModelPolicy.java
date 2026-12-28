package com.taskpilot.ai.routing;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Single source of truth for retired model patterns and supported Copilot providers.
 */
public final class CopilotModelPolicy {

    public static final List<String> SUPPORTED_PROVIDERS = List.of("GEMINI", "GROQ", "OPENROUTER");
    private static final Set<String> SUPPORTED_PROVIDER_SET = Set.copyOf(SUPPORTED_PROVIDERS);

    public static final List<String> RETIRED_MODEL_PATTERNS = List.of(
            "llama-3.3",
            "llama-3.1-8b",
            "llama-4-scout",
            "gemini-2.0-flash",
            "gpt-4o",
            "deepseek-r1"
    );

    private CopilotModelPolicy() {
    }

    public static String normalizeProvider(String provider) {
        return provider == null ? "" : provider.trim().toUpperCase(Locale.ROOT);
    }

    public static String normalizeModel(String model) {
        return model == null ? "" : model.trim();
    }

    public static boolean isSupportedProvider(String provider) {
        return SUPPORTED_PROVIDER_SET.contains(normalizeProvider(provider));
    }

    public static boolean isRetiredModel(String modelName) {
        if (modelName == null || modelName.isBlank()) {
            return false;
        }
        String lower = modelName.trim().toLowerCase(Locale.ROOT);
        for (String pattern : RETIRED_MODEL_PATTERNS) {
            if (lower.contains(pattern)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isPaidOpenRouterModel(String provider, String modelName) {
        return "OPENROUTER".equals(normalizeProvider(provider))
                && !normalizeModel(modelName).toLowerCase(Locale.ROOT).endsWith(":free");
    }
}
