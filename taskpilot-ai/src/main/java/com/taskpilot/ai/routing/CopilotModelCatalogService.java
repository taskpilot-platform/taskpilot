package com.taskpilot.ai.routing;

import com.taskpilot.ai.config.AiModelConfig;
import com.taskpilot.contracts.ai.model.AiModelCatalogDto;
import com.taskpilot.contracts.ai.model.AiModelCatalogDto.AiModelCatalogEntry;
import com.taskpilot.contracts.ai.model.AiModelCatalogPort;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Exposes the backend-owned Copilot AI model catalog and validates {@code ai.model_priority} writes.
 */
@Service
public class CopilotModelCatalogService implements AiModelCatalogPort {

    private final AiModelConfig aiModelConfig;
    private final CopilotRoutingProperties properties;

    @Value("${ai.groq.enabled:true}")
    private boolean groqEnabled = true;

    @Value("${ai.groq.reasoning-model:openai/gpt-oss-120b}")
    private String groqReasoningModel = "openai/gpt-oss-120b";

    @Value("${ai.gemini.use-for-tools:true}")
    private boolean useGeminiForTools = true;

    @Value("${ai.gemini.model-name:gemini-3.5-flash}")
    private String geminiModelName = "";

    @Value("${ai.gemini.fallback1-model:}")
    private String geminiFallback1ModelName = "";

    @Value("${ai.gemini.fallback2-model:}")
    private String geminiFallback2ModelName = "";

    @Value("${ai.gemini.fallback3-model:}")
    private String geminiFallback3ModelName = "";

    @Value("${ai.gemini.fallback4-model:}")
    private String geminiFallback4ModelName = "";

    @Value("${ai.gemini.fallback5-model:}")
    private String geminiFallback5ModelName = "";

    @Value("${ai.gemini.fallback6-model:}")
    private String geminiFallback6ModelName = "";

    @Value("${ai.gemini.fallback7-model:}")
    private String geminiFallback7ModelName = "";

    @Value("${ai.openrouter.enabled:true}")
    private boolean openRouterEnabled = true;

    @Value("${ai.openrouter.allow-paid-models:false}")
    private boolean openRouterAllowPaidModels = false;

    @Value("${ai.openrouter.reasoning-model:}")
    private String openRouterReasoningModelName = "";

    @Value("${ai.openrouter.reasoning-fallback1-model:}")
    private String openRouterFallback1ModelName = "";

    @Value("${ai.openrouter.reasoning-fallback2-model:}")
    private String openRouterFallback2ModelName = "";

    @Value("${ai.openrouter.reasoning-fallback3-model:}")
    private String openRouterFallback3ModelName = "";

    @Value("${ai.openrouter.reasoning-fallback4-model:}")
    private String openRouterFallback4ModelName = "";

    @Value("${ai.openrouter.reasoning-fallback5-model:}")
    private String openRouterFallback5ModelName = "";

    @Value("${ai.openrouter.reasoning-fallback6-model:}")
    private String openRouterFallback6ModelName = "";

    @Value("${ai.openrouter.reasoning-fallback7-model:}")
    private String openRouterFallback7ModelName = "";

    @Value("${ai.openrouter.reasoning-fallback8-model:}")
    private String openRouterFallback8ModelName = "";

    @Value("${ai.openrouter.reasoning-fallback9-model:}")
    private String openRouterFallback9ModelName = "";

    @Value("${ai.openrouter.reasoning-fallback10-model:}")
    private String openRouterFallback10ModelName = "";

    public CopilotModelCatalogService(AiModelConfig aiModelConfig, CopilotRoutingProperties properties) {
        this.aiModelConfig = aiModelConfig;
        this.properties = properties != null ? properties : new CopilotRoutingProperties();
    }

    @Override
    public AiModelCatalogDto getCatalog() {
        List<AiModelCatalogEntry> verifiedEntries = new ArrayList<>();
        if (properties.getVerifiedModels() != null) {
            for (CopilotRoutingProperties.VerifiedModel vm : properties.getVerifiedModels()) {
                if (vm == null) continue;
                String provider = CopilotModelPolicy.normalizeProvider(vm.getProvider());
                String model = CopilotModelPolicy.normalizeModel(vm.getModel());
                boolean available = isProviderAvailable(provider);
                boolean retired = CopilotModelPolicy.isRetiredModel(model);
                boolean blocked = properties.isBlocked(provider, model);
                boolean paidDisallowed = CopilotModelPolicy.isPaidOpenRouterModel(provider, model) && !openRouterAllowPaidModels;
                boolean supported = CopilotModelPolicy.isSupportedProvider(provider);
                boolean policyValid = supported && !retired && !blocked && !paidDisallowed;
                verifiedEntries.add(new AiModelCatalogEntry(
                        provider,
                        model,
                        vm.isTools(),
                        policyValid && available && vm.isTools(),
                        policyValid && available,
                        policyValid ? "VERIFIED" : (retired ? "RETIRED" : blocked ? "BLOCKED" : paidDisallowed ? "PAID_NOT_ENABLED" : "UNSUPPORTED_PROVIDER"),
                        null,
                        available,
                        vm.getVerifiedBy()
                ));
            }
        }

        List<AiModelCatalogEntry> blockedEntries = new ArrayList<>();
        if (properties.getBlockedModels() != null) {
            for (CopilotRoutingProperties.BlockedModel bm : properties.getBlockedModels()) {
                if (bm == null) continue;
                String provider = CopilotModelPolicy.normalizeProvider(bm.getProvider());
                String model = CopilotModelPolicy.normalizeModel(bm.getModel());
                blockedEntries.add(new AiModelCatalogEntry(
                        provider,
                        model,
                        false,
                        false,
                        false,
                        "BLOCKED",
                        bm.getReason(),
                        isProviderAvailable(provider),
                        null
                ));
            }
        }

        CandidateChainBuilder defaultBuilder = new CandidateChainBuilder(null, aiModelConfig, properties);
        List<String> defaultChain = defaultBuilder.build(true, buildProviderSlots()).stream()
                .map(ModelCandidate::label)
                .toList();

        return new AiModelCatalogDto(
                List.copyOf(verifiedEntries),
                List.copyOf(blockedEntries),
                CopilotModelPolicy.RETIRED_MODEL_PATTERNS,
                CopilotModelPolicy.SUPPORTED_PROVIDERS,
                defaultChain
        );
    }

    @Override
    public List<String> validateModelPriority(Object valueJson) {
        if (!(valueJson instanceof Map<?, ?> map)) {
            return List.of("ai.model_priority must be a JSON object with a 'models' array");
        }
        Object modelsObj = map.get("models");
        if (!(modelsObj instanceof List<?> list)) {
            return List.of("ai.model_priority must contain a 'models' array (use [] to reset to default chain)");
        }
        if (list.isEmpty()) {
            return List.of();
        }

        List<String> errors = new ArrayList<>();
        Set<String> seen = new HashSet<>();

        for (int i = 0; i < list.size(); i++) {
            Object item = list.get(i);
            int rank = i + 1;
            if (!(item instanceof Map<?, ?> entry)) {
                errors.add("Entry #" + rank + " must be an object with 'provider' and 'model'");
                continue;
            }
            String provider = CopilotModelPolicy.normalizeProvider(entry.get("provider") != null ? String.valueOf(entry.get("provider")) : null);
            String model = CopilotModelPolicy.normalizeModel(entry.get("model") != null ? String.valueOf(entry.get("model")) : null);
            if (provider.isEmpty() || model.isEmpty()) {
                errors.add("Entry #" + rank + " requires non-blank 'provider' and 'model'");
                continue;
            }
            String identity = provider + ":" + model.toLowerCase(Locale.ROOT);
            if (!seen.add(identity)) {
                errors.add("Duplicate entry #" + rank + ": " + provider + ":" + model);
                continue;
            }
            if (!CopilotModelPolicy.isSupportedProvider(provider)) {
                errors.add("Unsupported provider at #" + rank + ": " + provider + ":" + model);
                continue;
            }
            if (CopilotModelPolicy.isRetiredModel(model)) {
                errors.add("Retired model at #" + rank + ": " + provider + ":" + model);
                continue;
            }
            if (properties.isBlocked(provider, model)) {
                errors.add("Blocked model at #" + rank + ": " + provider + ":" + model);
                continue;
            }
            if (CopilotModelPolicy.isPaidOpenRouterModel(provider, model) && !openRouterAllowPaidModels) {
                errors.add("Paid OpenRouter model not enabled at #" + rank + ": " + provider + ":" + model);
                continue;
            }
            if (properties.hasVerifiedRegistry() && properties.findVerified(provider, model).isEmpty()) {
                errors.add("Unverified model at #" + rank + ": " + provider + ":" + model);
            }
        }
        return errors;
    }

    private boolean isProviderAvailable(String provider) {
        if (!CopilotModelPolicy.isSupportedProvider(provider)) {
            return false;
        }
        if ("GROQ".equals(provider) && !groqEnabled) {
            return false;
        }
        if ("OPENROUTER".equals(provider) && !openRouterEnabled) {
            return false;
        }
        return aiModelConfig.hasConfiguredKeys(provider).orElse(false);
    }

    private CandidateChainBuilder.ProviderSlots buildProviderSlots() {
        List<String> geminiModels = new ArrayList<>();
        addIfPresent(geminiModels, geminiModelName);
        addIfPresent(geminiModels, geminiFallback1ModelName);
        addIfPresent(geminiModels, geminiFallback2ModelName);
        addIfPresent(geminiModels, geminiFallback3ModelName);
        addIfPresent(geminiModels, geminiFallback4ModelName);
        addIfPresent(geminiModels, geminiFallback5ModelName);
        addIfPresent(geminiModels, geminiFallback6ModelName);
        addIfPresent(geminiModels, geminiFallback7ModelName);

        List<String> openRouterModels = new ArrayList<>();
        addIfPresent(openRouterModels, openRouterReasoningModelName);
        addIfPresent(openRouterModels, openRouterFallback1ModelName);
        addIfPresent(openRouterModels, openRouterFallback2ModelName);
        addIfPresent(openRouterModels, openRouterFallback3ModelName);
        addIfPresent(openRouterModels, openRouterFallback4ModelName);
        addIfPresent(openRouterModels, openRouterFallback5ModelName);
        addIfPresent(openRouterModels, openRouterFallback6ModelName);
        addIfPresent(openRouterModels, openRouterFallback7ModelName);
        addIfPresent(openRouterModels, openRouterFallback8ModelName);
        addIfPresent(openRouterModels, openRouterFallback9ModelName);
        addIfPresent(openRouterModels, openRouterFallback10ModelName);

        return new CandidateChainBuilder.ProviderSlots(
                groqEnabled,
                groqReasoningModel,
                useGeminiForTools,
                geminiModels,
                openRouterEnabled,
                openRouterAllowPaidModels,
                openRouterModels
        );
    }

    private static void addIfPresent(List<String> list, String value) {
        if (value != null && !value.isBlank()) {
            list.add(value.trim());
        }
    }
}
