package com.taskpilot.ai.routing;

import com.taskpilot.ai.config.AiModelConfig;
import com.taskpilot.contracts.ai.model.AiModelCatalogDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CopilotModelCatalogServiceTest {

    private AiModelConfig aiModelConfig;
    private CopilotRoutingProperties props;
    private CopilotModelCatalogService service;

    @BeforeEach
    void setUp() {
        aiModelConfig = mock(AiModelConfig.class);
        when(aiModelConfig.hasConfiguredKeys("GROQ")).thenReturn(Optional.of(true));
        when(aiModelConfig.hasConfiguredKeys("GEMINI")).thenReturn(Optional.of(true));
        when(aiModelConfig.hasConfiguredKeys("OPENROUTER")).thenReturn(Optional.of(false));

        props = new CopilotRoutingProperties();
        props.setVerifiedModels(List.of(
                new CopilotRoutingProperties.VerifiedModel("GROQ", "openai/gpt-oss-120b", true, "copilot-model-probe"),
                new CopilotRoutingProperties.VerifiedModel("GEMINI", "gemini-3.5-flash", true, "copilot-model-probe"),
                new CopilotRoutingProperties.VerifiedModel("GEMINI", "gemini-3.5-flash-lite", true, "copilot-model-probe"),
                new CopilotRoutingProperties.VerifiedModel("OPENROUTER", "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning:free", true, "copilot-model-probe")
        ));
        props.setBlockedModels(List.of(
                new CopilotRoutingProperties.BlockedModel("OPENROUTER", "openai/gpt-oss-120b:free", "uat-404-not-in-catalog")
        ));

        service = new CopilotModelCatalogService(aiModelConfig, props);
        ReflectionTestUtils.setField(service, "geminiModelName", "gemini-3.5-flash");
        ReflectionTestUtils.setField(service, "geminiFallback5ModelName", "gemini-3.5-flash-lite");
        ReflectionTestUtils.setField(service, "openRouterReasoningModelName", "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning:free");
    }

    @Test
    void getCatalogReflectsAvailabilityAndDefaultChainFromPolicy() {
        AiModelCatalogDto catalog = service.getCatalog();

        assertThat(catalog.supportedProviders()).containsExactly("GEMINI", "GROQ", "OPENROUTER");
        assertThat(catalog.verifiedModels()).hasSize(4);
        assertThat(catalog.blockedModels()).hasSize(1);
        assertThat(catalog.retiredPatterns()).contains("llama-3.3", "gpt-4o", "gemini-2.0-flash");
        // OPENROUTER has no keys -> unavailable in defaultChain
        assertThat(catalog.defaultChain()).containsExactly(
                "GROQ:openai/gpt-oss-120b",
                "GEMINI:gemini-3.5-flash",
                "GEMINI:gemini-3.5-flash-lite"
        );
        assertThat(catalog.verifiedModels())
                .filteredOn(e -> "OPENROUTER".equals(e.provider()))
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.providerAvailable()).isFalse();
                    assertThat(e.eligibleForTools()).isFalse();
                    assertThat(e.eligibleForText()).isFalse();
                });
    }

    @Test
    void validateModelPriorityAcceptsEmptyAndValidVerifiedModelsEvenWhenProviderKeyTemporarilyMissing() {
        assertThat(service.validateModelPriority(Map.of("models", List.of()))).isEmpty();
        assertThat(service.validateModelPriority(Map.of("models", List.of(
                Map.of("provider", "GROQ", "model", "openai/gpt-oss-120b"),
                Map.of("provider", "GEMINI", "model", "gemini-3.5-flash"),
                Map.of("provider", "OPENROUTER", "model", "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning:free")
        )))).isEmpty();
    }

    @Test
    void validateModelPriorityRejectsMalformedRetiredBlockedPaidUnverifiedUnsupportedAndDuplicate() {
        assertThat(service.validateModelPriority(List.of())).isNotEmpty();
        assertThat(service.validateModelPriority(Map.of())).isNotEmpty();

        List<String> errors = service.validateModelPriority(Map.of("models", List.of(
                Map.of("provider", "GITHUB", "model", "gpt-4o"),
                Map.of("provider", "GROQ", "model", "llama-3.3-70b-versatile"),
                Map.of("provider", "OPENROUTER", "model", "openai/gpt-oss-120b:free"),
                Map.of("provider", "OPENROUTER", "model", "openai/gpt-4.1-mini"),
                Map.of("provider", "GROQ", "model", "openai/gpt-oss-20b"),
                Map.of("provider", "GEMINI", "model", "gemini-3.5-flash"),
                Map.of("provider", "gemini", "model", "GEMINI-3.5-FLASH")
        )));

        assertThat(errors).anyMatch(e -> e.contains("Unsupported provider"));
        assertThat(errors).anyMatch(e -> e.contains("Retired model"));
        assertThat(errors).anyMatch(e -> e.contains("Blocked model"));
        assertThat(errors).anyMatch(e -> e.contains("Paid OpenRouter model"));
        assertThat(errors).anyMatch(e -> e.contains("Unverified model"));
        assertThat(errors).anyMatch(e -> e.contains("Duplicate entry"));
    }
}
