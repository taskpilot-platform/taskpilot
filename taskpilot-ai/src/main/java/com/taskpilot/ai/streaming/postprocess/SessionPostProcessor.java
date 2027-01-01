package com.taskpilot.ai.streaming.postprocess;

import com.taskpilot.ai.entity.AiChatRequestEntity.Phase;
import com.taskpilot.ai.entity.ChatMessageEntity;
import com.taskpilot.ai.entity.ChatMessageEntity.SenderType;
import com.taskpilot.ai.entity.ChatSessionEntity;
import com.taskpilot.ai.repository.ChatMessageRepository;
import com.taskpilot.ai.repository.ChatSessionRepository;
import com.taskpilot.ai.routing.ModelCandidate;
import com.taskpilot.ai.service.AiLogService;
import com.taskpilot.ai.service.ChatStreamStatusService;
import com.taskpilot.ai.service.SessionChatMemoryService;
import com.taskpilot.ai.service.SmartRoutingService;
import com.taskpilot.infrastructure.observability.TaskPilotMetrics;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Handles background post-processing tasks: AI session titling and asynchronous database auditing.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SessionPostProcessor {

    private static final int TITLE_MAX_MODEL_ATTEMPTS = 3;
    private static final long TITLE_ATTEMPT_TIMEOUT_SECONDS = 20;
    private static final int TITLE_MAX_OUTPUT_TOKENS = 1000;
    private static final int TITLE_ANSWER_EXCERPT_CHARS = 2000;

    private final ChatSessionRepository sessionRepository;
    private final ChatMessageRepository messageRepository;
    private final AiLogService aiLogService;
    private final SessionChatMemoryService sessionChatMemoryService;
    private final ChatStreamStatusService chatStreamStatusService;
    private final SmartRoutingService routingService;
    private TaskPilotMetrics metrics = TaskPilotMetrics.noop();

    private final Set<Long> titlesInProgress = ConcurrentHashMap.newKeySet();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    @Autowired(required = false)
    public void setMetrics(TaskPilotMetrics metrics) {
        this.metrics = metrics != null ? metrics : TaskPilotMetrics.noop();
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdown();
    }

    public void generateSessionTitleAsync(ChatSessionEntity session, String userInput, String toolResults) {
        if (session == null || userInput == null || userInput.isBlank()) {
            return;
        }
        executor.submit(() -> {
            // The engine and the save step both ask for a title at the end of the first turn.
            if (!titlesInProgress.add(session.getId())) {
                return;
            }
            try {
                ChatSessionEntity currentSession = sessionRepository.findById(session.getId()).orElse(session);
                if (currentSession.getTitle() != null && !currentSession.getTitle().isBlank()) {
                    return;
                }

                String titlePrompt = "Hãy đặt một tiêu đề ngắn gọn, tự nhiên cho đoạn hội thoại này bằng tiếng Việt dựa trên câu hỏi của người dùng và kết quả thực thi này. Chỉ trả về duy nhất chuỗi tên hội thoại, không giải thích hay dẫn dắt gì thêm.\n"
                        + "User prompt: " + userInput + "\n"
                        + "System Context: " + excerpt(toolResults);

                ChatRequest request = ChatRequest.builder()
                        .messages(List.of(UserMessage.from(titlePrompt)))
                        .maxOutputTokens(TITLE_MAX_OUTPUT_TOKENS)
                        .build();

                String sanitizedTitle = sanitizeGeneratedTitle(askVerifiedTextChain(request, session.getId()), userInput);

                currentSession.setTitle(sanitizedTitle);
                sessionRepository.save(currentSession);
                session.setTitle(sanitizedTitle);
                log.info("[AutoTitle] Successfully set session {} title to: '{}'", session.getId(), sanitizedTitle);
            } catch (Exception e) {
                log.warn("[AutoTitle] Failed to generate session title: {}", e.getMessage());
                try {
                    ChatSessionEntity currentSession = sessionRepository.findById(session.getId()).orElse(session);
                    if (currentSession.getTitle() == null || currentSession.getTitle().isBlank()) {
                        String fallback = generateFallbackTitle(userInput);
                        currentSession.setTitle(fallback);
                        sessionRepository.save(currentSession);
                        session.setTitle(fallback);
                        log.info("[AutoTitle] Fallback set session {} title to: '{}'", session.getId(), fallback);
                    }
                } catch (Exception ignored) {}
            } finally {
                titlesInProgress.remove(session.getId());
            }
        });
    }

    private static String excerpt(String answer) {
        return answer == null || answer.length() <= TITLE_ANSWER_EXCERPT_CHARS
                ? answer
                : answer.substring(0, TITLE_ANSWER_EXCERPT_CHARS);
    }

    /** Same verified, admin-ordered text models as Copilot answers; null lets the caller use the question itself. */
    private String askVerifiedTextChain(ChatRequest request, Long sessionId) throws InterruptedException {
        List<ModelCandidate> chain = routingService.candidateChain(false);
        int attempts = Math.min(TITLE_MAX_MODEL_ATTEMPTS, routingService.maxModelAttempts(chain));
        for (ModelCandidate candidate : chain.subList(0, attempts)) {
            StreamingChatModel model = routingService.resolveCandidateModel(candidate, "text");
            if (model == null) {
                continue;
            }
            try {
                log.info("[AutoTitle] Generating title for session {} with {}", sessionId, candidate.label());
                String text = awaitAnswer(model, request);
                if (text != null && !text.isBlank()) {
                    return text;
                }
                log.warn("[AutoTitle] {} returned an empty title for session {}", candidate.label(), sessionId);
            } catch (ExecutionException | TimeoutException e) {
                log.warn("[AutoTitle] {} failed for session {}: {}", candidate.label(), sessionId, e.toString());
            }
        }
        return null;
    }

    private static String awaitAnswer(StreamingChatModel model, ChatRequest request)
            throws InterruptedException, ExecutionException, TimeoutException {
        CompletableFuture<String> answer = new CompletableFuture<>();
        try {
            model.chat(request, new StreamingChatResponseHandler() {
                @Override
                public void onPartialResponse(String partialResponse) {
                    // The complete response already carries the whole title.
                }

                @Override
                public void onCompleteResponse(ChatResponse response) {
                    answer.complete(response == null || response.aiMessage() == null ? null : response.aiMessage().text());
                }

                @Override
                public void onError(Throwable error) {
                    answer.completeExceptionally(error);
                }
            });
        } catch (RuntimeException e) {
            answer.completeExceptionally(e);
        }
        return answer.get(TITLE_ATTEMPT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    private String sanitizeGeneratedTitle(String rawTitle, String userInput) {
        if (rawTitle == null || rawTitle.isBlank()) {
            return generateFallbackTitle(userInput);
        }
        String clean = rawTitle.replaceAll("(?s)<think>.*?</think>", "")
                .replaceAll("(?s)<thought>.*?</thought>", "")
                .replaceAll("(?s)```.*?```", "")
                .replace("<think>", "")
                .replace("</think>", "")
                .replace("<thought>", "")
                .replace("</thought>", "")
                .replace("\"", "")
                .replace("'", "")
                .trim();

        if (clean.contains("\n")) {
            clean = clean.substring(clean.lastIndexOf("\n") + 1).trim();
        }

        // Purge leaked system logs, tool calls, or JSON objects
        if (clean.startsWith("[System:") || clean.startsWith("{") || clean.startsWith("{\"tool\"")
                || clean.toLowerCase().contains("ai utilized internal")
                || clean.toLowerCase().contains("thought-process")
                || clean.toLowerCase().contains("getsysteminfo")) {
            return generateFallbackTitle(userInput);
        }

        if (clean.length() > 60) {
            clean = clean.substring(0, 57) + "...";
        }
        return clean.isBlank() ? generateFallbackTitle(userInput) : clean;
    }

    private String generateFallbackTitle(String userInput) {
        if (userInput == null || userInput.isBlank()) {
            return "Cuộc trò chuyện mới";
        }
        String cleanInput = userInput.replaceAll("(?s)<think>.*?</think>", "")
                .replaceAll("(?s)```.*?```", "")
                .replaceAll("\\s+", " ")
                .trim();
        if (cleanInput.length() > 40) {
            return cleanInput.substring(0, 37) + "...";
        }
        return cleanInput.isEmpty() ? "Cuộc trò chuyện mới" : cleanInput;
    }

    public void saveSessionMessagesAndLogsAsync(
            ChatSessionEntity session,
            Long sessionId,
            Long userId,
            String userInput,
            String systemPrompt,
            String responseText,
            String extractedReasoning,
            Collection<String> toolNames,
            Object toolOutput,
            String modelName,
            int estimatedTokens,
            long durationMs,
            String clientMessageId) {
        saveSessionMessagesAndLogsAsync(session, sessionId, userId, userInput, systemPrompt, responseText,
                extractedReasoning, toolNames, toolOutput, modelName, estimatedTokens, durationMs, clientMessageId, null);
    }

    public void saveSessionMessagesAndLogsAsync(
            ChatSessionEntity session,
            Long sessionId,
            Long userId,
            String userInput,
            String systemPrompt,
            String responseText,
            String extractedReasoning,
            Collection<String> toolNames,
            Object toolOutput,
            String modelName,
            int estimatedTokens,
            long durationMs,
            String clientMessageId,
            String diagnosticErrorMessage) {
        executor.submit(metrics.wrapWithCurrentContext(() -> {
            try {
                ChatMessageEntity assistantMsg = messageRepository.save(ChatMessageEntity.builder()
                        .sessionId(sessionId)
                        .sender(SenderType.ASSISTANT)
                        .content(responseText)
                        .build());

                session.setUpdatedAt(Instant.now());
                if (session.getTitle() == null || session.getTitle().isBlank()) {
                    generateSessionTitleAsync(session, userInput, responseText);
                } else {
                    sessionRepository.save(session);
                }

                String actionTaken = toolNames == null || toolNames.isEmpty() ? null : String.join(",", toolNames);

                aiLogService.saveLog(userId, null, sessionId, assistantMsg.getId(), userInput,
                        responseText, extractedReasoning, actionTaken, toolOutput, modelName,
                        estimatedTokens, (int) durationMs);

                String cleanResponse = sessionChatMemoryService.sanitizeAssistantMessage(responseText);
                sessionChatMemoryService.appendAssistantMessage(sessionId, cleanResponse, systemPrompt, toolOutput);

                chatStreamStatusService.updatePhase(sessionId, clientMessageId,
                        Phase.FINALIZED, modelName, assistantMsg.getId(), diagnosticErrorMessage);

                log.info("[SSE] Async DB save and finalization complete for session {} in {}ms (diagnosticError={})",
                        sessionId, durationMs, diagnosticErrorMessage);
            } catch (Exception e) {
                log.error("[SSE] Exception in async finalize for session {}: {}", sessionId, e.getMessage(), e);
            }
        }));
    }
}
