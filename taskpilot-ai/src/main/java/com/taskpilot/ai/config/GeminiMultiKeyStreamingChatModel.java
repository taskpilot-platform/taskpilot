package com.taskpilot.ai.config;

import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

@Slf4j
class GeminiMultiKeyStreamingChatModel implements StreamingChatModel {

    private static final long COOLDOWN_MS = 10L * 60L * 1000L;
    private static final Map<String, Long> TRANSIENT_EXHAUSTED_UNTIL = new ConcurrentHashMap<>();

    private final String modelName;
    private final List<KeyedModel> keyedModels;
    private final AtomicInteger nextStartIndex = new AtomicInteger();

    GeminiMultiKeyStreamingChatModel(String modelName, List<KeyedModel> keyedModels) {
        if (keyedModels == null || keyedModels.isEmpty()) {
            throw new IllegalArgumentException("Gemini model " + modelName + " requires at least one API key");
        }
        this.modelName = modelName;
        this.keyedModels = List.copyOf(keyedModels);
    }

    @Override
    public void chat(ChatRequest chatRequest, StreamingChatResponseHandler handler) {
        int startIndex = Math.floorMod(nextStartIndex.getAndIncrement(), keyedModels.size());
        chatWithAvailableKey(chatRequest, handler, startIndex, 0, null);
    }

    int keyCount() {
        return keyedModels.size();
    }

    private void chatWithAvailableKey(
            ChatRequest chatRequest,
            StreamingChatResponseHandler handler,
            int searchStartIndex,
            int attemptedKeys,
            Throwable lastError) {
        int keyIndex = nextAvailableKeyIndex(searchStartIndex, attemptedKeys);
        if (keyIndex < 0) {
            handler.onError(lastError != null ? lastError
                    : new IllegalStateException("All Gemini keys are temporarily exhausted for " + modelName));
            return;
        }
        KeyedModel keyedModel = keyedModels.get(keyIndex);
        log.info("[Gemini] Calling streaming model {} with key {} ({}/{})",
                modelName, keyedModel.keyLabel(), attemptedKeys + 1, keyedModels.size());
        AtomicBoolean emittedPartial = new AtomicBoolean(false);
        try {
            keyedModel.model().chat(chatRequest, new StreamingChatResponseHandler() {
                @Override
                public void onPartialResponse(String partialResponse) {
                    emittedPartial.set(true);
                    handler.onPartialResponse(partialResponse);
                }

                @Override
                public void onCompleteResponse(ChatResponse completeResponse) {
                    handler.onCompleteResponse(completeResponse);
                }

                @Override
                public void onError(Throwable error) {
                    if (!emittedPartial.get() && isRetryable429(error)) {
                        TRANSIENT_EXHAUSTED_UNTIL.put(cooldownKey(keyedModel.keyLabel()), System.currentTimeMillis() + COOLDOWN_MS);
                        chatWithAvailableKey(chatRequest, handler, keyIndex + 1, attemptedKeys + 1, error);
                        return;
                    }
                    handler.onError(error);
                }
            });
        } catch (Throwable error) {
            if (!emittedPartial.get() && isRetryable429(error)) {
                TRANSIENT_EXHAUSTED_UNTIL.put(cooldownKey(keyedModel.keyLabel()), System.currentTimeMillis() + COOLDOWN_MS);
                chatWithAvailableKey(chatRequest, handler, keyIndex + 1, attemptedKeys + 1, error);
                return;
            }
            throw error;
        }
    }

    private int nextAvailableKeyIndex(int searchStartIndex, int attemptedKeys) {
        if (attemptedKeys >= keyedModels.size()) {
            return -1;
        }
        long now = System.currentTimeMillis();
        for (int offset = 0; offset < keyedModels.size(); offset++) {
            int index = Math.floorMod(searchStartIndex + offset, keyedModels.size());
            Long until = TRANSIENT_EXHAUSTED_UNTIL.get(cooldownKey(keyedModels.get(index).keyLabel()));
            if (until == null || until <= now) {
                return index;
            }
        }
        return -1;
    }

    private String cooldownKey(String keyLabel) {
        return modelName + "|" + keyLabel;
    }

    private static boolean isRetryable429(Throwable error) {
        if (error == null) return false;
        String msg = error.getMessage();
        if (msg == null) return false;
        String lower = msg.toLowerCase(Locale.ROOT);
        return lower.contains("429") || lower.contains("quota") || lower.contains("rate limit") || lower.contains("resource_exhausted");
    }

    record KeyedModel(String keyLabel, StreamingChatModel model) {
    }
}
