package com.taskpilot.ai.config;

import com.taskpilot.ai.routing.CopilotModelPolicy;
import com.taskpilot.ai.routing.CopilotRoutingProperties;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.googleai.GeminiMode;
import dev.langchain4j.model.googleai.GoogleAiGeminiStreamingChatModel;
import dev.langchain4j.model.openaiofficial.OpenAiOfficialChatModel;
import dev.langchain4j.model.openaiofficial.OpenAiOfficialStreamingChatModel;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

@Slf4j
@Configuration
@EnableConfigurationProperties(CopilotRoutingProperties.class)
public class AiModelConfig {

        @Value("${ai.gemini.api-key}")
        private String geminiApiKey;

        @Value("${ai.gemini.api-keys:}")
        private String geminiApiKeys;

        @Value("${ai.gemini.model-name:gemini-3.5-flash}")
        private String geminiModelName;

        // Fallbacks are ordered for responsiveness after the quality-first primary model.
        @Value("${ai.gemini.fallback1-model:gemini-2.5-flash}")
        private String geminiFallback1ModelName;

        @Value("${ai.gemini.fallback2-model:gemini-3.1-flash-lite}")
        private String geminiFallback2ModelName;

        @Value("${ai.gemini.fallback3-model:gemini-2.5-flash-lite}")
        private String geminiFallback3ModelName;

        @Value("${ai.gemini.fallback4-model:gemini-2.5-pro}")
        private String geminiFallback4ModelName;

        @Value("${ai.gemini.fallback5-model:gemini-3.5-flash-lite}")
        private String geminiFallback5ModelName;

        @Value("${ai.gemini.fallback6-model:gemini-3.8-flash}")
        private String geminiFallback6ModelName;

        @Value("${ai.gemini.fallback7-model:gemini-3.1-pro-preview}")
        private String geminiFallback7ModelName;

        @Value("${ai.groq.api-key:}")
        private String groqApiKey;

        @Value("${ai.groq.api-keys:}")
        private String groqApiKeys;

        @Value("${ai.groq.base-url:https://api.groq.com/openai/v1}")
        private String groqBaseUrl;

        @Value("${ai.groq.reasoning-model:openai/gpt-oss-120b}")
        private String groqReasoningModelName;

        @Value("${ai.groq.reasoning-fallback1-model:openai/gpt-oss-20b}")
        private String groqReasoningFallback1ModelName;

        @Value("${ai.groq.gatekeeper-model:openai/gpt-oss-20b}")
        private String groqGatekeeperModelName;

        @Value("${ai.openrouter.api-key:}")
        private String openRouterApiKey;

        @Value("${ai.openrouter.api-keys:}")
        private String openRouterApiKeys;

        @Value("${ai.openrouter.base-url:https://openrouter.ai/api/v1}")
        private String openRouterBaseUrl;

        @Value("${ai.openrouter.reasoning-model:}")
        private String openRouterReasoningModelName;

        @Value("${ai.openrouter.reasoning-fallback1-model:}")
        private String openRouterReasoningFallback1ModelName;

        @Value("${ai.openrouter.reasoning-fallback2-model:}")
        private String openRouterReasoningFallback2ModelName;

        @Value("${ai.openrouter.reasoning-fallback3-model:}")
        private String openRouterReasoningFallback3ModelName;

        @Value("${ai.openrouter.reasoning-fallback4-model:}")
        private String openRouterReasoningFallback4ModelName;

        @Value("${ai.openrouter.reasoning-fallback5-model:}")
        private String openRouterReasoningFallback5ModelName;

        @Value("${ai.openrouter.reasoning-fallback6-model:}")
        private String openRouterReasoningFallback6ModelName;

        @Value("${ai.openrouter.reasoning-fallback7-model:}")
        private String openRouterReasoningFallback7ModelName;

        @Value("${ai.openrouter.reasoning-fallback8-model:}")
        private String openRouterReasoningFallback8ModelName;

        @Value("${ai.openrouter.reasoning-fallback9-model:}")
        private String openRouterReasoningFallback9ModelName;

        @Value("${ai.openrouter.reasoning-fallback10-model:}")
        private String openRouterReasoningFallback10ModelName;

        @Value("${ai.model.timeout-seconds:60}")
        private int timeoutSeconds;

        @Value("${ai.gemini.timeout-seconds:90}")
        private int geminiTimeoutSeconds;

        private final java.util.Map<String, StreamingChatModel> dynamicModelCache = new java.util.concurrent.ConcurrentHashMap<>();
        private final java.util.Map<StreamingChatModel, String> modelNames = new java.util.concurrent.ConcurrentHashMap<>();
        private final java.util.Map<StreamingChatModel, String> modelProviders = new java.util.concurrent.ConcurrentHashMap<>();
        private final java.util.Map<StreamingChatModel, String> modelTypes = new java.util.concurrent.ConcurrentHashMap<>();

        private StreamingChatModel register(StreamingChatModel model, String provider, String name, String type) {
                if (model != null) {
                        if (name != null) {
                                modelNames.put(model, name);
                        }
                        if (provider != null && !provider.isBlank()) {
                                modelProviders.put(model, provider.trim().toUpperCase(java.util.Locale.ROOT));
                        }
                        if (type != null && !type.isBlank()) {
                                modelTypes.put(model, type.trim().toLowerCase(java.util.Locale.ROOT));
                        }
                }
                return model;
        }

        private StreamingChatModel register(StreamingChatModel model, String provider, String name) {
                return register(model, provider, name, "reasoning");
        }

        private StreamingChatModel register(StreamingChatModel model, String name) {
                return register(model, null, name, "reasoning");
        }

        public String getModelName(StreamingChatModel model) {
                if (model == null) return "Unknown";
                return modelNames.getOrDefault(model, model.getClass().getSimpleName());
        }

        public String getModelProvider(StreamingChatModel model) {
                if (model == null) return "UNKNOWN";
                return modelProviders.getOrDefault(model, "UNKNOWN");
        }

        public String getModelType(StreamingChatModel model) {
                if (model == null) return "reasoning";
                return modelTypes.getOrDefault(model, "reasoning");
        }

        public static boolean isRetiredModel(String modelName) {
                return CopilotModelPolicy.isRetiredModel(modelName);
        }

        @jakarta.annotation.PostConstruct
        public void sanitizeConfiguredModels() {
                if (isRetiredModel(groqReasoningModelName)) {
                        log.warn("[AI Config] Configured groqReasoningModelName '{}' is retired. Overriding with 'openai/gpt-oss-120b'", groqReasoningModelName);
                        groqReasoningModelName = "openai/gpt-oss-120b";
                }
                if (isRetiredModel(groqReasoningFallback1ModelName)) {
                        log.warn("[AI Config] Configured groqReasoningFallback1ModelName '{}' is retired. Overriding with 'openai/gpt-oss-20b'", groqReasoningFallback1ModelName);
                        groqReasoningFallback1ModelName = "openai/gpt-oss-20b";
                }
                if (isRetiredModel(groqGatekeeperModelName)) {
                        log.warn("[AI Config] Configured groqGatekeeperModelName '{}' is retired. Overriding with 'openai/gpt-oss-20b'", groqGatekeeperModelName);
                        groqGatekeeperModelName = "openai/gpt-oss-20b";
                }
        }

        public StreamingChatModel getOrCreateDynamicModel(String provider, String modelName, String type) {
                if (provider == null || provider.isBlank() || modelName == null || modelName.isBlank() || isRetiredModel(modelName)) {
                        if (isRetiredModel(modelName)) {
                                log.warn("[AI Config] Refusing to instantiate dynamic model for retired model: provider={}, model={}", provider, modelName);
                        }
                        return null;
                }
                String normalizedProvider = CopilotModelPolicy.normalizeProvider(provider);
                String normalizedModel = CopilotModelPolicy.normalizeModel(modelName);
                if (!CopilotModelPolicy.isSupportedProvider(normalizedProvider)) {
                        log.warn("[AI Config] Unsupported dynamic model provider={} model={}", normalizedProvider, normalizedModel);
                        return null;
                }
                String normalizedType = (type == null || type.isBlank()) ? "reasoning" : type.trim().toLowerCase(java.util.Locale.ROOT);
                String cacheKey = normalizedProvider + ":" + normalizedModel + ":" + normalizedType;

                StreamingChatModel cached = dynamicModelCache.get(cacheKey);
                if (cached != null) {
                        return cached;
                }

                // Never cache dummy fallback models when key pools are empty so recovery works without JVM restart.
                StreamingChatModel created = buildDynamicModelIfConfigured(normalizedProvider, normalizedModel, normalizedType);
                if (created == null) {
                        return null;
                }
                StreamingChatModel existing = dynamicModelCache.putIfAbsent(cacheKey, created);
                return existing != null ? existing : created;
        }

        private StreamingChatModel buildDynamicModelIfConfigured(String normalizedProvider, String normalizedModel, String normalizedType) {
                boolean isText = "text".equalsIgnoreCase(normalizedType) || normalizedType.endsWith("text");
                if ("GEMINI".equals(normalizedProvider)) {
                        List<String> apiKeys = geminiApiKeyPool();
                        if (apiKeys.isEmpty()) {
                                log.warn("[AI Config] Gemini API key pool is empty; not caching dummy model for {}", normalizedModel);
                                return null;
                        }
                        return register(buildGeminiStreamingModelFromPool(normalizedModel, apiKeys), normalizedProvider, normalizedModel, normalizedType);
                }
                if ("GROQ".equals(normalizedProvider)) {
                        List<String> apiKeys = groqApiKeyPool();
                        if (apiKeys.isEmpty()) {
                                log.warn("[AI Config] Groq API key pool is empty; not caching dummy model for {}", normalizedModel);
                                return null;
                        }
                        List<GroqMultiKeyStreamingChatModel.KeyedModel> keyedModels = apiKeys.stream()
                                        .map(apiKey -> new GroqMultiKeyStreamingChatModel.KeyedModel(
                                                        maskGroqKey(apiKey),
                                                        singleGroqStreamingModel(apiKey, normalizedModel)))
                                        .toList();
                        return register(new GroqMultiKeyStreamingChatModel(normalizedModel, keyedModels), normalizedProvider, normalizedModel, normalizedType);
                }
                if ("OPENROUTER".equals(normalizedProvider)) {
                        List<String> apiKeys = openRouterApiKeyPool();
                        if (apiKeys.isEmpty()) {
                                log.warn("[AI Config] OpenRouter API key pool is empty; not caching dummy model for {}", normalizedModel);
                                return null;
                        }
                        boolean parallelToolCalls = !isText;
                        List<OpenRouterMultiKeyStreamingChatModel.KeyedModel> keyedModels = apiKeys.stream()
                                        .map(apiKey -> new OpenRouterMultiKeyStreamingChatModel.KeyedModel(
                                                        maskOpenRouterKey(apiKey),
                                                        singleOpenRouterModel(apiKey, normalizedModel, parallelToolCalls)))
                                        .toList();
                        return register(new OpenRouterMultiKeyStreamingChatModel(normalizedModel, keyedModels), normalizedProvider, normalizedModel, normalizedType);
                }
                return null;
        }

        @Primary
        @Bean("geminiFlashModel")
        public StreamingChatModel geminiFlashModel() {
                log.info("[AI Config] Initializing PRIMARY Gemini model: {} (GoogleAiGemini)", geminiModelName);
                return geminiStreamingModel(geminiModelName);
        }

        @Bean("geminiFlashChatModel")
        public ChatModel geminiFlashChatModel() {
                log.info("[AI Config] Using OpenAI-compatible non-streaming endpoint for Gemini model: {}", geminiModelName);
                return OpenAiOfficialChatModel.builder()
                                .apiKey(geminiApiKey)
                                .baseUrl("https://generativelanguage.googleapis.com/v1beta/openai/v1")
                                .modelName(geminiModelName)
                                .temperature(0.3)
                                .timeout(Duration.ofSeconds(geminiTimeoutSeconds))
                                .build();
        }

        @Bean("geminiFallback1Model")
        public StreamingChatModel geminiFallback1Model() {
                log.info("[AI Config] Initializing Gemini fallback-1: {}", geminiFallback1ModelName);
                return geminiStreamingModel(geminiFallback1ModelName);
        }

        @Bean("geminiFallback2Model")
        public StreamingChatModel geminiFallback2Model() {
                log.info("[AI Config] Initializing Gemini fallback-2: {}", geminiFallback2ModelName);
                return geminiStreamingModel(geminiFallback2ModelName);
        }

        @Bean("geminiFallback3Model")
        public StreamingChatModel geminiFallback3Model() {
                log.info("[AI Config] Initializing Gemini fallback-3: {}", geminiFallback3ModelName);
                return geminiStreamingModel(geminiFallback3ModelName);
        }

        @Bean("geminiFallback4Model")
        public StreamingChatModel geminiFallback4Model() {
                log.info("[AI Config] Initializing Gemini fallback-4: {}", geminiFallback4ModelName);
                return geminiStreamingModel(geminiFallback4ModelName);
        }

        @Bean("geminiFallback5Model")
        public StreamingChatModel geminiFallback5Model() {
                log.info("[AI Config] Initializing Gemini fallback-5: {}", geminiFallback5ModelName);
                return geminiStreamingModel(geminiFallback5ModelName);
        }

        @Bean("geminiFallback6Model")
        public StreamingChatModel geminiFallback6Model() {
                log.info("[AI Config] Initializing Gemini fallback-6: {}", geminiFallback6ModelName);
                return geminiStreamingModel(geminiFallback6ModelName);
        }

        @Bean("geminiFallback7Model")
        public StreamingChatModel geminiFallback7Model() {
                log.info("[AI Config] Initializing Gemini fallback-7: {}", geminiFallback7ModelName);
                return geminiStreamingModel(geminiFallback7ModelName);
        }

        private StreamingChatModel geminiStreamingModel(String modelName) {
                List<String> apiKeys = geminiApiKeyPool();
                if (apiKeys.isEmpty()) {
                        log.warn("[AI Config] Gemini API key pool is empty; using dummy startup model for {}", modelName);
                        return register(getDummyStreamingModel("Gemini"), "GEMINI", modelName);
                }
                return register(buildGeminiStreamingModelFromPool(modelName, apiKeys), "GEMINI", modelName);
        }

        private StreamingChatModel buildGeminiStreamingModelFromPool(String modelName, List<String> apiKeys) {
                if (apiKeys.size() == 1) {
                        log.info("[AI Config] Using OpenAI-compatible streaming endpoint for Gemini model: {}", modelName);
                        return singleGeminiStreamingModel(apiKeys.get(0), modelName);
                }
                log.info("[AI Config] Initializing Gemini streaming model: {} with {} API key(s)", modelName, apiKeys.size());
                List<GeminiMultiKeyStreamingChatModel.KeyedModel> keyedModels = apiKeys.stream()
                                .map(apiKey -> new GeminiMultiKeyStreamingChatModel.KeyedModel(
                                                maskKey(apiKey),
                                                singleGeminiStreamingModel(apiKey, modelName)))
                                .toList();
                return new GeminiMultiKeyStreamingChatModel(modelName, keyedModels);
        }

        private StreamingChatModel singleGeminiStreamingModel(String apiKey, String modelName) {
                return OpenAiOfficialStreamingChatModel.builder()
                                .apiKey(apiKey)
                                .baseUrl("https://generativelanguage.googleapis.com/v1beta/openai/v1")
                                .modelName(modelName)
                                .temperature(0.3)
                                .timeout(Duration.ofSeconds(geminiTimeoutSeconds))
                                .maxRetries(0)
                                .parallelToolCalls(true)
                                .build();
        }

        @Bean("groqOssReasoningModel")
        @ConditionalOnProperty(value = "ai.groq.enabled", havingValue = "true")
        public StreamingChatModel groqOssReasoningModel() {
                List<String> apiKeys = groqApiKeyPool();
                String effectiveModel = isRetiredModel(groqReasoningModelName) ? "openai/gpt-oss-120b" : groqReasoningModelName;
                if (apiKeys.isEmpty()) {
                        log.warn("[AI Config] Groq is enabled but no API keys are configured. Using dummy fallback model.");
                        return register(getDummyStreamingModel("Groq"), "GROQ", effectiveModel, "reasoning");
                }
                log.info("[AI Config] Initializing OSS REASONING model: {} with {} API key(s) (Groq OpenAI-compatible API)",
                                effectiveModel, apiKeys.size());
                List<GroqMultiKeyStreamingChatModel.KeyedModel> keyedModels = apiKeys.stream()
                                .map(apiKey -> new GroqMultiKeyStreamingChatModel.KeyedModel(
                                                maskGroqKey(apiKey),
                                                singleGroqStreamingModel(apiKey, effectiveModel)))
                                .toList();
                return register(new GroqMultiKeyStreamingChatModel(effectiveModel, keyedModels), "GROQ", effectiveModel, "reasoning");
        }

        @Bean("groqOssReasoningTextModel")
        @ConditionalOnProperty(value = "ai.groq.enabled", havingValue = "true")
        public StreamingChatModel groqOssReasoningTextModel() {
                List<String> apiKeys = groqApiKeyPool();
                String effectiveModel = isRetiredModel(groqReasoningModelName) ? "openai/gpt-oss-120b" : groqReasoningModelName;
                if (apiKeys.isEmpty()) {
                        log.warn("[AI Config] Groq is enabled but no API keys are configured. Using dummy fallback model.");
                        return register(getDummyStreamingModel("Groq"), "GROQ", effectiveModel, "text");
                }
                log.info("[AI Config] Initializing OSS REASONING TEXT model: {} with {} API key(s) (Groq OpenAI-compatible API)",
                                effectiveModel, apiKeys.size());
                List<GroqMultiKeyStreamingChatModel.KeyedModel> keyedModels = apiKeys.stream()
                                .map(apiKey -> new GroqMultiKeyStreamingChatModel.KeyedModel(
                                                maskGroqKey(apiKey),
                                                singleGroqStreamingModel(apiKey, effectiveModel)))
                                .toList();
                return register(new GroqMultiKeyStreamingChatModel(effectiveModel, keyedModels), "GROQ", effectiveModel, "text");
        }

        private StreamingChatModel singleGroqStreamingModel(String apiKey, String modelName) {
                return OpenAiOfficialStreamingChatModel.builder()
                                .apiKey(apiKey)
                                .baseUrl(groqBaseUrl)
                                .modelName(modelName)
                                .temperature(0.4)
                                .timeout(Duration.ofSeconds(timeoutSeconds * 2))
                                .maxRetries(0)
                                .parallelToolCalls(true)
                                .build();
        }

        @Bean("groqGatekeeperModel")
        @ConditionalOnProperty(value = "ai.groq.enabled", havingValue = "true")
        public ChatModel groqGatekeeperModel() {
                List<String> apiKeys = groqApiKeyPool();
                if (apiKeys.isEmpty()) {
                        log.warn("[AI Config] Groq is enabled but no API keys are configured. Using dummy fallback model.");
                        return getDummyChatModel("Groq");
                }
                String effectiveModel = isRetiredModel(groqGatekeeperModelName) ? "openai/gpt-oss-20b" : groqGatekeeperModelName;
                log.info("[AI Config] Initializing GATEKEEPER model: {} with {} API key(s) (Groq OpenAI-compatible API)",
                                effectiveModel, apiKeys.size());
                List<GroqMultiKeyChatModel.KeyedModel> keyedModels = apiKeys.stream()
                                .map(apiKey -> new GroqMultiKeyChatModel.KeyedModel(
                                                maskGroqKey(apiKey),
                                                singleGroqChatModel(apiKey, effectiveModel)))
                                .toList();
                return new GroqMultiKeyChatModel(effectiveModel, keyedModels);
        }

        private ChatModel singleGroqChatModel(String apiKey, String modelName) {
                return OpenAiOfficialChatModel.builder()
                                .apiKey(apiKey)
                                .baseUrl(groqBaseUrl)
                                .modelName(modelName)
                                .temperature(0.0)
                                .timeout(Duration.ofSeconds(timeoutSeconds))
                                .build();
        }

        @Bean("groqOssReasoningFallback1Model")
        @ConditionalOnProperty(value = "ai.groq.enabled", havingValue = "true")
        @ConditionalOnExpression("'${ai.groq.reasoning-fallback1-model:}'.trim().length() > 0")
        public StreamingChatModel groqOssReasoningFallback1Model() {
                List<String> apiKeys = groqApiKeyPool();
                String effectiveModel = isRetiredModel(groqReasoningFallback1ModelName) ? "openai/gpt-oss-20b" : groqReasoningFallback1ModelName;
                if (apiKeys.isEmpty()) {
                        log.warn("[AI Config] Groq is enabled but no API keys are configured. Using dummy fallback model.");
                        return register(getDummyStreamingModel("Groq"), "GROQ", effectiveModel, "reasoning");
                }
                log.info("[AI Config] Initializing OSS REASONING fallback-1 model: {} with {} API key(s) (Groq OpenAI-compatible API)",
                                effectiveModel, apiKeys.size());
                List<GroqMultiKeyStreamingChatModel.KeyedModel> keyedModels = apiKeys.stream()
                                .map(apiKey -> new GroqMultiKeyStreamingChatModel.KeyedModel(
                                                maskGroqKey(apiKey),
                                                singleGroqStreamingModel(apiKey, effectiveModel)))
                                .toList();
                return register(new GroqMultiKeyStreamingChatModel(effectiveModel, keyedModels), "GROQ", effectiveModel, "reasoning");
        }

        @Bean("groqOssReasoningFallback1TextModel")
        @ConditionalOnProperty(value = "ai.groq.enabled", havingValue = "true")
        @ConditionalOnExpression("'${ai.groq.reasoning-fallback1-model:}'.trim().length() > 0")
        public StreamingChatModel groqOssReasoningFallback1TextModel() {
                List<String> apiKeys = groqApiKeyPool();
                String effectiveModel = isRetiredModel(groqReasoningFallback1ModelName) ? "openai/gpt-oss-20b" : groqReasoningFallback1ModelName;
                if (apiKeys.isEmpty()) {
                        log.warn("[AI Config] Groq is enabled but no API keys are configured. Using dummy fallback model.");
                        return register(getDummyStreamingModel("Groq"), "GROQ", effectiveModel, "text");
                }
                log.info("[AI Config] Initializing OSS REASONING fallback-1 text model: {} with {} API key(s) (Groq OpenAI-compatible API)",
                                effectiveModel, apiKeys.size());
                List<GroqMultiKeyStreamingChatModel.KeyedModel> keyedModels = apiKeys.stream()
                                .map(apiKey -> new GroqMultiKeyStreamingChatModel.KeyedModel(
                                                maskGroqKey(apiKey),
                                                singleGroqStreamingModel(apiKey, effectiveModel)))
                                .toList();
                return register(new GroqMultiKeyStreamingChatModel(effectiveModel, keyedModels), "GROQ", effectiveModel, "text");
        }

        @Bean("openRouterReasoningModel")
        @ConditionalOnProperty(value = "ai.openrouter.enabled", havingValue = "true")
        @ConditionalOnExpression("'${ai.openrouter.reasoning-model:}'.trim().length() > 0")
        public StreamingChatModel openRouterReasoningModel() {
                return openRouterReasoningModel(openRouterReasoningModelName, true);
        }

        @Bean("openRouterReasoningFallback1Model")
        @ConditionalOnProperty(value = "ai.openrouter.enabled", havingValue = "true")
        @ConditionalOnExpression("'${ai.openrouter.reasoning-fallback1-model:}'.trim().length() > 0")
        public StreamingChatModel openRouterReasoningFallback1Model() {
                return openRouterReasoningModel(openRouterReasoningFallback1ModelName, true);
        }

        @Bean("openRouterReasoningFallback2Model")
        @ConditionalOnProperty(value = "ai.openrouter.enabled", havingValue = "true")
        @ConditionalOnExpression("'${ai.openrouter.reasoning-fallback2-model:}'.trim().length() > 0")
        public StreamingChatModel openRouterReasoningFallback2Model() {
                return openRouterReasoningModel(openRouterReasoningFallback2ModelName, true);
        }

        @Bean("openRouterReasoningFallback3Model")
        @ConditionalOnProperty(value = "ai.openrouter.enabled", havingValue = "true")
        @ConditionalOnExpression("'${ai.openrouter.reasoning-fallback3-model:}'.trim().length() > 0")
        public StreamingChatModel openRouterReasoningFallback3Model() {
                return openRouterReasoningModel(openRouterReasoningFallback3ModelName, true);
        }

        @Bean("openRouterReasoningFallback4Model")
        @ConditionalOnProperty(value = "ai.openrouter.enabled", havingValue = "true")
        @ConditionalOnExpression("'${ai.openrouter.reasoning-fallback4-model:}'.trim().length() > 0")
        public StreamingChatModel openRouterReasoningFallback4Model() {
                return openRouterReasoningModel(openRouterReasoningFallback4ModelName, true);
        }

        @Bean("openRouterReasoningFallback5Model")
        @ConditionalOnProperty(value = "ai.openrouter.enabled", havingValue = "true")
        @ConditionalOnExpression("'${ai.openrouter.reasoning-fallback5-model:}'.trim().length() > 0")
        public StreamingChatModel openRouterReasoningFallback5Model() {
                return openRouterReasoningModel(openRouterReasoningFallback5ModelName, true);
        }

        @Bean("openRouterReasoningFallback6Model")
        @ConditionalOnProperty(value = "ai.openrouter.enabled", havingValue = "true")
        @ConditionalOnExpression("'${ai.openrouter.reasoning-fallback6-model:}'.trim().length() > 0")
        public StreamingChatModel openRouterReasoningFallback6Model() {
                return openRouterReasoningModel(openRouterReasoningFallback6ModelName, true);
        }

        @Bean("openRouterReasoningFallback7Model")
        @ConditionalOnProperty(value = "ai.openrouter.enabled", havingValue = "true")
        @ConditionalOnExpression("'${ai.openrouter.reasoning-fallback7-model:}'.trim().length() > 0")
        public StreamingChatModel openRouterReasoningFallback7Model() {
                return openRouterReasoningModel(openRouterReasoningFallback7ModelName, true);
        }

        @Bean("openRouterReasoningFallback8Model")
        @ConditionalOnProperty(value = "ai.openrouter.enabled", havingValue = "true")
        @ConditionalOnExpression("'${ai.openrouter.reasoning-fallback8-model:}'.trim().length() > 0")
        public StreamingChatModel openRouterReasoningFallback8Model() {
                return openRouterReasoningModel(openRouterReasoningFallback8ModelName, true);
        }

        @Bean("openRouterReasoningFallback9Model")
        @ConditionalOnProperty(value = "ai.openrouter.enabled", havingValue = "true")
        @ConditionalOnExpression("'${ai.openrouter.reasoning-fallback9-model:}'.trim().length() > 0")
        public StreamingChatModel openRouterReasoningFallback9Model() {
                return openRouterReasoningModel(openRouterReasoningFallback9ModelName, true);
        }

        @Bean("openRouterReasoningFallback10Model")
        @ConditionalOnProperty(value = "ai.openrouter.enabled", havingValue = "true")
        @ConditionalOnExpression("'${ai.openrouter.reasoning-fallback10-model:}'.trim().length() > 0")
        public StreamingChatModel openRouterReasoningFallback10Model() {
                return openRouterReasoningModel(openRouterReasoningFallback10ModelName, true);
        }

        @Bean("openRouterReasoningTextModel")
        @ConditionalOnProperty(value = "ai.openrouter.enabled", havingValue = "true")
        @ConditionalOnExpression("'${ai.openrouter.reasoning-model:}'.trim().length() > 0")
        public StreamingChatModel openRouterReasoningTextModel() {
                return openRouterReasoningModel(openRouterReasoningModelName, false);
        }

        private StreamingChatModel openRouterReasoningModel(String modelName, boolean parallelToolCalls) {
                List<String> apiKeys = openRouterApiKeyPool();
                if (apiKeys.isEmpty()) {
                        log.warn("[AI Config] OpenRouter is enabled but no API keys are configured. Using dummy fallback model.");
                        return register(getDummyStreamingModel("OpenRouter"), "OPENROUTER", modelName, parallelToolCalls ? "reasoning" : "text");
                }

                log.info("[AI Config] Initializing OpenRouter model: {} with {} API key(s)", modelName, apiKeys.size());
                List<OpenRouterMultiKeyStreamingChatModel.KeyedModel> keyedModels = apiKeys.stream()
                                .map(apiKey -> new OpenRouterMultiKeyStreamingChatModel.KeyedModel(
                                                maskOpenRouterKey(apiKey),
                                                singleOpenRouterModel(apiKey, modelName, parallelToolCalls)))
                                .toList();
                StreamingChatModel model = new OpenRouterMultiKeyStreamingChatModel(modelName, keyedModels);
                return register(model, "OPENROUTER", modelName, parallelToolCalls ? "reasoning" : "text");
        }

        private StreamingChatModel singleOpenRouterModel(String apiKey, String modelName, boolean parallelToolCalls) {
                if (parallelToolCalls) {
                        return OpenAiOfficialStreamingChatModel.builder()
                                        .apiKey(apiKey)
                                        .baseUrl(openRouterBaseUrl)
                                        .modelName(modelName)
                                        .temperature(0.4)
                                        .parallelToolCalls(true)
                                        .maxRetries(0)
                                        .timeout(Duration.ofSeconds(25))
                                        .build();
                }
                return OpenAiOfficialStreamingChatModel.builder()
                                .apiKey(apiKey)
                                .baseUrl(openRouterBaseUrl)
                                .modelName(modelName)
                                .temperature(0.4)
                                .maxRetries(0)
                                .timeout(Duration.ofSeconds(25))
                                .build();
        }

        public Optional<Boolean> hasConfiguredKeys(String provider) {
                if (provider == null || provider.isBlank()) {
                        return Optional.of(false);
                }
                String normalized = provider.trim().toUpperCase(java.util.Locale.ROOT);
                if ("GROQ".equals(normalized)) {
                        return Optional.of(!groqApiKeyPool().isEmpty());
                }
                if ("OPENROUTER".equals(normalized)) {
                        return Optional.of(!openRouterApiKeyPool().isEmpty());
                }
                if ("GEMINI".equals(normalized)) {
                        return Optional.of(!geminiApiKeyPool().isEmpty());
                }
                return Optional.of(false);
        }

        private List<String> geminiApiKeyPool() {
                String raw = String.join(",",
                                geminiApiKey == null ? "" : geminiApiKey,
                                geminiApiKeys == null ? "" : geminiApiKeys);
                return Arrays.stream(raw.split(","))
                                .map(String::trim)
                                .filter(s -> !s.isBlank())
                                .distinct()
                                .toList();
        }

        private String maskKey(String apiKey) {
                if (apiKey == null || apiKey.length() < 12) {
                        return "<redacted>";
                }
                return apiKey.substring(0, 8) + "..." + apiKey.substring(apiKey.length() - 4);
        }

        private List<String> openRouterApiKeyPool() {
                String raw = String.join(",",
                                openRouterApiKey == null ? "" : openRouterApiKey,
                                openRouterApiKeys == null ? "" : openRouterApiKeys);
                return Arrays.stream(raw.split(","))
                                .map(String::trim)
                                .filter(s -> !s.isBlank())
                                .distinct()
                                .toList();
        }

        private String maskOpenRouterKey(String apiKey) {
                if (apiKey == null || apiKey.length() < 12) {
                        return "<redacted>";
                }
                return apiKey.substring(0, 8) + "..." + apiKey.substring(apiKey.length() - 4);
        }

        private List<String> groqApiKeyPool() {
                String raw = String.join(",",
                                groqApiKey == null ? "" : groqApiKey,
                                groqApiKeys == null ? "" : groqApiKeys);
                return Arrays.stream(raw.split(","))
                                .map(String::trim)
                                .filter(s -> !s.isBlank())
                                .distinct()
                                .toList();
        }

        private String maskGroqKey(String apiKey) {
                if (apiKey == null || apiKey.length() < 12) {
                        return "<redacted>";
                }
                return apiKey.substring(0, 8) + "..." + apiKey.substring(apiKey.length() - 4);
        }

        private StreamingChatModel getDummyStreamingModel(String provider) {
                return new StreamingChatModel() {
                        @Override
                        public void chat(dev.langchain4j.model.chat.request.ChatRequest request, dev.langchain4j.model.chat.response.StreamingChatResponseHandler handler) {
                                handler.onError(new IllegalStateException("Provider " + provider + " is enabled but no API keys are configured in .env"));
                        }
                };
        }

        private ChatModel getDummyChatModel(String provider) {
                return new ChatModel() {
                        @Override
                        public dev.langchain4j.model.chat.response.ChatResponse chat(dev.langchain4j.model.chat.request.ChatRequest request) {
                                throw new IllegalStateException("Provider " + provider + " is enabled but no API keys are configured in .env");
                        }
                };
        }
}
