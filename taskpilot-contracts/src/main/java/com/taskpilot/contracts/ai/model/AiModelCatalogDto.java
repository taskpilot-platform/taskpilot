package com.taskpilot.contracts.ai.model;

import java.util.List;

/**
 * Canonical backend-owned Copilot AI model catalog exposed to admin UI and settings validation.
 */
public record AiModelCatalogDto(
        List<AiModelCatalogEntry> verifiedModels,
        List<AiModelCatalogEntry> blockedModels,
        List<String> retiredPatterns,
        List<String> supportedProviders,
        List<String> defaultChain
) {
    public record AiModelCatalogEntry(
            String provider,
            String model,
            boolean tools,
            boolean eligibleForTools,
            boolean eligibleForText,
            String status,
            String reason,
            boolean providerAvailable,
            String verifiedBy
    ) {
    }
}
