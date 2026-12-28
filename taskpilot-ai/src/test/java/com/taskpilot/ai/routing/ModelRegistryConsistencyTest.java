package com.taskpilot.ai.routing;

import com.taskpilot.ai.config.AiModelConfig;
import com.taskpilot.ai.service.SmartRoutingService;
import dev.langchain4j.model.chat.StreamingChatModel;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class ModelRegistryConsistencyTest {

    private static final Set<String> SUPPORTED_PROVIDERS = Set.of("GEMINI", "GROQ", "OPENROUTER");

    private static Path resolveAppYml() {
        List<Path> candidates = List.of(
                Path.of("taskpilot-app/src/main/resources/application.yml"),
                Path.of("../taskpilot-app/src/main/resources/application.yml")
        );
        for (Path p : candidates) {
            if (Files.exists(p)) {
                return p;
            }
        }
        throw new IllegalStateException("Cannot locate taskpilot-app/src/main/resources/application.yml");
    }

    private static StandardEnvironment loadAppEnvironment() throws IOException {
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        List<PropertySource<?>> sources = loader.load("application", new FileSystemResource(resolveAppYml()));
        StandardEnvironment env = new StandardEnvironment();
        MutablePropertySources target = env.getPropertySources();
        for (PropertySource<?> ps : sources) {
            target.addFirst(ps);
        }
        return env;
    }

    private static CopilotRoutingProperties bindCopilotProperties(StandardEnvironment env) {
        return Binder.get(env)
                .bind("ai.copilot", CopilotRoutingProperties.class)
                .orElseThrow(() -> new IllegalStateException("ai.copilot properties missing"));
    }

    @Test
    void verifiedModelsAreNeverRetiredBlockedOrUnsupportedProvider() throws IOException {
        StandardEnvironment env = loadAppEnvironment();
        CopilotRoutingProperties props = bindCopilotProperties(env);

        assertThat(props.getVerifiedModels()).isNotEmpty();
        for (CopilotRoutingProperties.VerifiedModel vm : props.getVerifiedModels()) {
            assertThat(vm.getProvider())
                    .as("Provider for %s", vm.getModel())
                    .isNotBlank()
                    .satisfies(p -> assertThat(SUPPORTED_PROVIDERS).contains(p.trim().toUpperCase()));
            assertThat(SmartRoutingService.isRetiredModel(vm.getModel()))
                    .as("Verified model %s:%s must not be retired", vm.getProvider(), vm.getModel())
                    .isFalse();
            assertThat(props.isBlocked(vm.getProvider(), vm.getModel()))
                    .as("Verified model %s:%s must not be blocked", vm.getProvider(), vm.getModel())
                    .isFalse();
        }
    }

    @Test
    void configuredDefaultModelsAreNotRetired() throws IOException {
        StandardEnvironment env = loadAppEnvironment();
        List<String> keys = List.of(
                "ai.gemini.model-name",
                "ai.gemini.fallback1-model",
                "ai.gemini.fallback2-model",
                "ai.gemini.fallback3-model",
                "ai.gemini.fallback4-model",
                "ai.gemini.fallback5-model",
                "ai.gemini.fallback6-model",
                "ai.gemini.fallback7-model",
                "ai.gemini.embedding-model",
                "ai.groq.reasoning-model",
                "ai.groq.reasoning-fallback1-model",
                "ai.groq.gatekeeper-model",
                "ai.openrouter.reasoning-model",
                "ai.openrouter.reasoning-fallback1-model",
                "ai.openrouter.reasoning-fallback2-model",
                "ai.openrouter.reasoning-fallback3-model"
        );
        for (String key : keys) {
            String raw = env.getProperty(key, "");
            // Extract YAML placeholder default when env var is unset: ${ENV_VAR:default}
            String value = raw.matches("^\\$\\{[^:]+:([^}]*)}$")
                    ? raw.replaceAll("^\\$\\{[^:]+:([^}]*)}$", "$1")
                    : raw;
            if (!value.isBlank()) {
                assertThat(SmartRoutingService.isRetiredModel(value))
                        .as("Configured default %s=%s must not be retired", key, value)
                        .isFalse();
            }
        }
    }

    @Test
    void retiredListHasSingleSource() {
        List<String> samples = List.of(
                "llama-3.3-70b-versatile",
                "meta-llama/llama-4-scout-17b-16e-instruct",
                "llama-3.1-8b-instant",
                "gpt-4o",
                "DeepSeek-R1",
                "gemini-2.0-flash",
                "gemini-2.0-flash-lite",
                "openai/gpt-oss-120b",
                "openai/gpt-oss-20b",
                "gemini-3.5-flash",
                "gemini-3.5-flash-lite"
        );
        for (String model : samples) {
            assertThat(AiModelConfig.isRetiredModel(model))
                    .as("AiModelConfig vs SmartRoutingService retired decision for %s", model)
                    .isEqualTo(SmartRoutingService.isRetiredModel(model));
        }
    }

    @Test
    void dynamicModelCacheDoesNotCacheDummyWhenKeysAreMissingAndRecoversWhenKeysAdded() {
        AiModelConfig config = new AiModelConfig();
        ReflectionTestUtils.setField(config, "geminiApiKey", "");
        ReflectionTestUtils.setField(config, "geminiApiKeys", "");
        ReflectionTestUtils.setField(config, "groqApiKey", "");
        ReflectionTestUtils.setField(config, "groqApiKeys", "");
        ReflectionTestUtils.setField(config, "openRouterApiKey", "");
        ReflectionTestUtils.setField(config, "openRouterApiKeys", "");
        ReflectionTestUtils.setField(config, "timeoutSeconds", 30);
        ReflectionTestUtils.setField(config, "geminiTimeoutSeconds", 30);

        assertThat(config.getOrCreateDynamicModel("GROQ", "openai/gpt-oss-120b", "reasoning"))
                .as("Missing GROQ key pool must not return or cache a dummy model")
                .isNull();
        assertThat(config.getOrCreateDynamicModel("OPENROUTER", "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning:free", "reasoning"))
                .as("Missing OPENROUTER key pool must not return or cache a dummy model")
                .isNull();
        assertThat(config.getOrCreateDynamicModel("GEMINI", "gemini-3.5-flash", "reasoning"))
                .as("Missing GEMINI key pool must not return or cache a dummy model")
                .isNull();

        // Recovery once keys become available: cache must not be poisoned by earlier null/dummy
        ReflectionTestUtils.setField(config, "groqApiKey", "test-groq-key-12345678");
        ReflectionTestUtils.setField(config, "openRouterApiKey", "test-or-key-12345678");
        ReflectionTestUtils.setField(config, "geminiApiKey", "test-gemini-key-12345678");

        StreamingChatModel groqRecovered = config.getOrCreateDynamicModel("GROQ", "openai/gpt-oss-120b", "reasoning");
        StreamingChatModel orRecovered = config.getOrCreateDynamicModel("OPENROUTER", "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning:free", "reasoning");
        StreamingChatModel geminiRecovered = config.getOrCreateDynamicModel("GEMINI", "gemini-3.5-flash", "reasoning");

        assertThat(groqRecovered).isNotNull();
        assertThat(groqRecovered.getClass().getSimpleName()).isEqualTo("GroqMultiKeyStreamingChatModel");
        assertThat(orRecovered).isNotNull();
        assertThat(orRecovered.getClass().getSimpleName()).isEqualTo("OpenRouterMultiKeyStreamingChatModel");
        assertThat(geminiRecovered).isNotNull();
    }

    @Test
    void hasConfiguredKeysSupportsGeminiApiKeysPool() {
        AiModelConfig config = new AiModelConfig();
        ReflectionTestUtils.setField(config, "geminiApiKey", "");
        ReflectionTestUtils.setField(config, "geminiApiKeys", "test-gem-key-1,test-gem-key-2");

        Optional<Boolean> hasGemini = config.hasConfiguredKeys("GEMINI");
        assertThat(hasGemini).contains(true);
    }
}
