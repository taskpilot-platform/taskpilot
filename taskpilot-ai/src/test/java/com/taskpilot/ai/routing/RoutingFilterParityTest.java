package com.taskpilot.ai.routing;

import com.taskpilot.ai.config.AiModelConfig;
import com.taskpilot.ai.service.SmartRoutingService;
import com.taskpilot.contracts.assignment.port.out.SystemSettingPort;
import dev.langchain4j.model.chat.StreamingChatModel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class RoutingFilterParityTest {

    @Mock private SystemSettingPort systemSettingPort;
    @Mock private AiModelConfig aiModelConfig;
    @Mock private StreamingChatModel geminiPrimaryModel;
    @Mock private StreamingChatModel groqReasoningModel;
    @Mock private StreamingChatModel groqReasoningTextModel;
    @Mock private StreamingChatModel groqFallback1Model;
    @Mock private StreamingChatModel groqFallback1TextModel;
    @Mock private StreamingChatModel openRouterModel;
    @Mock private StreamingChatModel openRouterTextModel;

    private SmartRoutingService routingService;

    @BeforeEach
    void setUp() {
        CopilotRoutingProperties props = new CopilotRoutingProperties();
        props.setVerifiedModels(List.of(
                new CopilotRoutingProperties.VerifiedModel("GROQ", "openai/gpt-oss-120b", true, "probe"),
                new CopilotRoutingProperties.VerifiedModel("GEMINI", "gemini-3.5-flash", true, "probe"),
                new CopilotRoutingProperties.VerifiedModel("GEMINI", "gemini-2.5-flash", true, "probe"),
                new CopilotRoutingProperties.VerifiedModel("GEMINI", "gemini-3.1-flash-lite", true, "probe"),
                new CopilotRoutingProperties.VerifiedModel("GEMINI", "gemini-3.5-flash-lite", true, "probe"),
                new CopilotRoutingProperties.VerifiedModel("OPENROUTER", "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning:free", true, "probe")
        ));
        props.setBlockedModels(List.of(
                new CopilotRoutingProperties.BlockedModel("OPENROUTER", "openai/gpt-oss-120b:free", "uat-404-not-in-catalog")
        ));

        when(aiModelConfig.hasConfiguredKeys("GROQ")).thenReturn(Optional.of(true));
        when(aiModelConfig.hasConfiguredKeys("GEMINI")).thenReturn(Optional.of(true));
        when(aiModelConfig.hasConfiguredKeys("OPENROUTER")).thenReturn(Optional.of(true));
        when(aiModelConfig.getModelName(geminiPrimaryModel)).thenReturn("gemini-3.5-flash");
        when(aiModelConfig.getModelName(groqReasoningModel)).thenReturn("openai/gpt-oss-120b");
        when(aiModelConfig.getModelName(groqReasoningTextModel)).thenReturn("openai/gpt-oss-120b");
        when(aiModelConfig.getModelName(groqFallback1Model)).thenReturn("openai/gpt-oss-20b");
        when(aiModelConfig.getModelName(groqFallback1TextModel)).thenReturn("openai/gpt-oss-20b");
        when(aiModelConfig.getModelName(openRouterModel)).thenReturn("nvidia/nemotron-3-nano-omni-30b-a3b-reasoning:free");
        when(aiModelConfig.getModelName(openRouterTextModel)).thenReturn("nvidia/nemotron-3-nano-omni-30b-a3b-reasoning:free");

        routingService = new SmartRoutingService(
                geminiPrimaryModel,
                null, null, null, null, null, null, null,
                groqReasoningModel,
                groqFallback1Model,
                openRouterModel,
                null, null, null, null, null, null, null, null, null, null,
                groqReasoningTextModel,
                groqFallback1TextModel,
                openRouterTextModel,
                null,
                null,
                systemSettingPort,
                aiModelConfig,
                props
        );
        ReflectionTestUtils.setField(routingService, "groqEnabled", true);
        ReflectionTestUtils.setField(routingService, "openRouterEnabled", true);
        ReflectionTestUtils.setField(routingService, "openRouterAllowPaidModels", false);
        ReflectionTestUtils.setField(routingService, "groqReasoningModelName", "openai/gpt-oss-120b");
        ReflectionTestUtils.setField(routingService, "groqReasoningFallback1ModelName", "openai/gpt-oss-20b");
        ReflectionTestUtils.setField(routingService, "geminiModelName", "gemini-3.5-flash");
        ReflectionTestUtils.setField(routingService, "openRouterReasoningModelName", "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning:free");
    }

    @Test
    void legacyPriorityGettersMatchCandidateChainWhenDbContainsBlockedAndUnverifiedGemini() {
        Map<String, Object> dbPriority = Map.of("models", List.of(
                Map.of("provider", "OPENROUTER", "model", "openai/gpt-oss-120b:free"),
                Map.of("provider", "GEMINI", "model", "gemma-4-26b-a4b-it"),
                Map.of("provider", "GROQ", "model", "openai/gpt-oss-120b")
        ));
        when(systemSettingPort.findJsonObjectByKey("ai.model_priority")).thenReturn(Optional.of(dbPriority));

        List<ModelCandidate> textChain = routingService.candidateChain(false);
        List<ModelCandidate> toolChain = routingService.candidateChain(true);

        assertThat(textChain.get(0).model()).isEqualTo("openai/gpt-oss-120b");
        assertThat(toolChain.get(0).model()).isEqualTo("openai/gpt-oss-120b");

        assertThat(routingService.getModelName(routingService.getReasoningTextModel()))
                .isEqualTo(textChain.get(0).model())
                .isEqualTo("openai/gpt-oss-120b");
        assertThat(routingService.getModelName(routingService.getFallbackTextModel()))
                .isEqualTo(textChain.get(0).model())
                .isEqualTo("openai/gpt-oss-120b");
        assertThat(routingService.getModelName(routingService.getPrimaryModel()))
                .isEqualTo(toolChain.get(0).model())
                .isEqualTo("openai/gpt-oss-120b");
        assertThat(routingService.getModelName(routingService.getReasoningModel()))
                .isEqualTo(toolChain.get(0).model())
                .isEqualTo("openai/gpt-oss-120b");
        assertThat(routingService.getModelName(routingService.getFallbackModel()))
                .isEqualTo(toolChain.get(0).model())
                .isEqualTo("openai/gpt-oss-120b");
    }

    @Test
    void toolCapableGettersSkipUnverifiedGroqModelAtRankOne() {
        Map<String, Object> dbPriority = Map.of("models", List.of(
                Map.of("provider", "GROQ", "model", "openai/gpt-oss-20b"),
                Map.of("provider", "GROQ", "model", "openai/gpt-oss-120b")
        ));
        when(systemSettingPort.findJsonObjectByKey("ai.model_priority")).thenReturn(Optional.of(dbPriority));

        List<ModelCandidate> toolChain = routingService.candidateChain(true);
        assertThat(toolChain.get(0).model()).isEqualTo("openai/gpt-oss-120b");

        assertThat(routingService.getModelName(routingService.getPrimaryModel())).isEqualTo("openai/gpt-oss-120b");
        assertThat(routingService.getModelName(routingService.getReasoningModel())).isEqualTo("openai/gpt-oss-120b");
        assertThat(routingService.getModelName(routingService.getFallbackModel())).isEqualTo("openai/gpt-oss-120b");
    }

    @Test
    void getModelByProviderAndNameReturnsNullForUnknownModelInsteadOfSilentPrimaryFallback() {
        assertThat(routingService.getModelByProviderAndName("GEMINI", "non-existent-model", "reasoning"))
                .isNull();
        assertThat(routingService.getModelByProviderAndName("GROQ", "non-existent-model", "reasoning"))
                .isNull();
        assertThat(routingService.getModelByProviderAndName("OPENROUTER", "non-existent-model", "reasoning"))
                .isNull();
        assertThat(routingService.getModelByProviderAndName("GITHUB", "some-model", "reasoning"))
                .isNull();
    }

    @Test
    void allGettersFailClosedReturningNullWhenDbPriorityContainsOnlyBlockedModels() {
        Map<String, Object> blockedOnly = Map.of("models", List.of(
                Map.of("provider", "OPENROUTER", "model", "openai/gpt-oss-120b:free")
        ));
        when(systemSettingPort.findJsonObjectByKey("ai.model_priority")).thenReturn(Optional.of(blockedOnly));

        assertThat(routingService.candidateChain(false)).isEmpty();
        assertThat(routingService.candidateChain(true)).isEmpty();

        assertThat(routingService.getPrimaryModel()).isNull();
        assertThat(routingService.getReasoningModel()).isNull();
        assertThat(routingService.getFallbackModel()).isNull();
        assertThat(routingService.getReasoningTextModel()).isNull();
        assertThat(routingService.getFallbackTextModel()).isNull();
        assertThat(routingService.getTextModel("openai/gpt-oss-120b")).isNull();
    }

    @Test
    void allGettersFailClosedWhenNoProviderKeysAreAvailable() {
        when(aiModelConfig.hasConfiguredKeys("GROQ")).thenReturn(Optional.of(false));
        when(aiModelConfig.hasConfiguredKeys("GEMINI")).thenReturn(Optional.of(false));
        when(aiModelConfig.hasConfiguredKeys("OPENROUTER")).thenReturn(Optional.of(false));
        when(systemSettingPort.findJsonObjectByKey("ai.model_priority")).thenReturn(Optional.empty());

        assertThat(routingService.candidateChain(false)).isEmpty();
        assertThat(routingService.candidateChain(true)).isEmpty();

        assertThat(routingService.getPrimaryModel()).isNull();
        assertThat(routingService.getReasoningModel()).isNull();
        assertThat(routingService.getFallbackModel()).isNull();
        assertThat(routingService.getReasoningTextModel()).isNull();
        assertThat(routingService.getFallbackTextModel()).isNull();
    }

    @Test
    void allGettersFailClosedWhenAllProvidersAreDisabled() {
        ReflectionTestUtils.setField(routingService, "groqEnabled", false);
        ReflectionTestUtils.setField(routingService, "openRouterEnabled", false);
        ReflectionTestUtils.setField(routingService, "geminiModelName", "");
        ReflectionTestUtils.setField(routingService, "useGeminiForTools", false);
        when(systemSettingPort.findJsonObjectByKey("ai.model_priority")).thenReturn(Optional.empty());

        assertThat(routingService.candidateChain(false)).isEmpty();
        assertThat(routingService.candidateChain(true)).isEmpty();

        assertThat(routingService.getPrimaryModel()).isNull();
        assertThat(routingService.getReasoningModel()).isNull();
        assertThat(routingService.getFallbackModel()).isNull();
        assertThat(routingService.getReasoningTextModel()).isNull();
        assertThat(routingService.getFallbackTextModel()).isNull();
    }
}
