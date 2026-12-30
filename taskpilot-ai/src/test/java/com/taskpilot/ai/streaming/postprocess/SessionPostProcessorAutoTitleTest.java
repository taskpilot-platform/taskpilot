package com.taskpilot.ai.streaming.postprocess;

import com.taskpilot.ai.entity.ChatMessageEntity;
import com.taskpilot.ai.entity.ChatSessionEntity;
import com.taskpilot.ai.repository.ChatMessageRepository;
import com.taskpilot.ai.repository.ChatSessionRepository;
import com.taskpilot.ai.routing.ModelCandidate;
import com.taskpilot.ai.service.AiLogService;
import com.taskpilot.ai.service.ChatStreamStatusService;
import com.taskpilot.ai.service.SessionChatMemoryService;
import com.taskpilot.ai.service.SmartRoutingService;
import com.taskpilot.ai.streaming.engine.DirectOpenAiModelClient;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * AutoTitle must use the same verified/admin-ordered text chain as Copilot answers. It previously
 * called one hardcoded Gemini-endpoint model directly, so Groq-only installs never got a generated title
 * and the admin's model order was ignored.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SessionPostProcessorAutoTitleTest {

    private static final long SESSION_ID = 42L;
    private static final String USER_INPUT = "Cho tôi xem tiến độ sprint hiện tại";
    private static final String ANSWER = "Sprint đang đúng tiến độ.";
    private static final String DIRECT_CLIENT_BLANK_PLACEHOLDER = "Không có phản hồi từ mô hình.";
    private static final ModelCandidate GROQ =
            new ModelCandidate("GROQ", "openai/gpt-oss-120b", true, ModelCandidate.Source.DEFAULT_CHAIN);
    private static final ModelCandidate GEMINI =
            new ModelCandidate("GEMINI", "gemini-3.5-flash", true, ModelCandidate.Source.DEFAULT_CHAIN);

    @Mock private ChatSessionRepository sessionRepository;
    @Mock private ChatMessageRepository messageRepository;
    @Mock private AiLogService aiLogService;
    @Mock private SessionChatMemoryService sessionChatMemoryService;
    @Mock private ChatStreamStatusService chatStreamStatusService;
    @Mock private DirectOpenAiModelClient directModelClient;
    @Mock private SmartRoutingService routingService;

    @InjectMocks private SessionPostProcessor postProcessor;

    private ChatSessionEntity session;
    private CountDownLatch titleSaved;

    @BeforeEach
    void setUp() {
        session = ChatSessionEntity.builder().id(SESSION_ID).userId(7L).build();
        titleSaved = new CountDownLatch(1);
        when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(session));
        when(sessionRepository.save(any(ChatSessionEntity.class))).thenAnswer(invocation -> {
            titleSaved.countDown();
            return invocation.getArgument(0);
        });
        when(messageRepository.save(any(ChatMessageEntity.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(directModelClient.callGemmaDirectly(any(), anyString(), anyInt(), anyBoolean()))
                .thenReturn(answer(DIRECT_CLIENT_BLANK_PLACEHOLDER));
    }

    @AfterEach
    void tearDown() {
        postProcessor.shutdown();
    }

    @Test
    void generatesTheTitleWithTheFirstModelOfTheVerifiedTextChain() throws Exception {
        givenChain(GROQ);
        givenModel(GROQ, handler -> handler.onCompleteResponse(answer("Tiến độ sprint")));

        finishFirstTurn();

        assertThat(savedTitle()).isEqualTo("Tiến độ sprint");
        verify(directModelClient, never()).callGemmaDirectly(any(), anyString(), anyInt(), anyBoolean());
    }

    @Test
    void triesTheNextChainModelWhenTheFirstOneFails() throws Exception {
        givenChain(GROQ, GEMINI);
        givenModel(GROQ, handler -> handler.onError(new IllegalStateException("429 rate limited")));
        givenModel(GEMINI, handler -> handler.onCompleteResponse(answer("Báo cáo sprint")));

        finishFirstTurn();

        assertThat(savedTitle()).isEqualTo("Báo cáo sprint");
    }

    @Test
    void fallsBackToTheUserQuestionWhenNoModelIsConfigured() throws Exception {
        givenChain();

        finishFirstTurn();

        assertThat(savedTitle()).isEqualTo(USER_INPUT);
    }

    @Test
    void neverStoresAnEmptyAnswerPlaceholderAsTheTitle() throws Exception {
        givenChain(GROQ);
        givenModel(GROQ, handler -> handler.onCompleteResponse(answer("")));

        finishFirstTurn();

        assertThat(savedTitle()).isEqualTo(USER_INPUT);
    }

    @Test
    void asksForTheTitleOnceWhenBothTheEngineAndTheSaveStepRequestIt() throws Exception {
        givenChain(GROQ);
        CountDownLatch secondCall = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        givenModel(GROQ, handler -> {
            secondCall.countDown();
            awaitQuietly(release);
            handler.onCompleteResponse(answer("Tiến độ sprint"));
        });

        postProcessor.generateSessionTitleAsync(session, USER_INPUT, ANSWER);
        finishFirstTurn();

        assertThat(secondCall.await(1, TimeUnit.SECONDS)).as("a second model call for the same title").isFalse();
        release.countDown();
        assertThat(savedTitle()).isEqualTo("Tiến độ sprint");
    }

    @Test
    void sendsOnlyAShortExcerptOfALongAnswer() throws Exception {
        givenChain(GROQ);
        AtomicReference<ChatRequest> sent = new AtomicReference<>();
        StreamingChatModel model = new StreamingChatModel() {
            @Override
            public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
                sent.set(request);
                handler.onCompleteResponse(answer("Tiến độ sprint"));
            }
        };
        when(routingService.resolveCandidateModel(eq(GROQ), eq("text"))).thenReturn(model);

        postProcessor.generateSessionTitleAsync(session, USER_INPUT, "x".repeat(50_000));

        assertThat(savedTitle()).isEqualTo("Tiến độ sprint");
        String prompt = ((UserMessage) sent.get().messages().getFirst()).singleText();
        assertThat(prompt).contains(USER_INPUT).hasSizeLessThan(3_000);
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void finishFirstTurn() {
        postProcessor.saveSessionMessagesAndLogsAsync(
                session, SESSION_ID, 7L, USER_INPUT, "system", ANSWER,
                null, List.of(), null, "openai/gpt-oss-120b", 10, 5L, "client-1");
    }

    private String savedTitle() throws InterruptedException {
        assertThat(titleSaved.await(5, TimeUnit.SECONDS)).as("title must be persisted").isTrue();
        return session.getTitle();
    }

    private void givenChain(ModelCandidate... candidates) {
        when(routingService.candidateChain(false)).thenReturn(List.of(candidates));
        when(routingService.maxModelAttempts(any())).thenReturn(candidates.length);
    }

    private void givenModel(ModelCandidate candidate, Consumer<StreamingChatResponseHandler> behaviour) {
        StreamingChatModel model = new StreamingChatModel() {
            @Override
            public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
                behaviour.accept(handler);
            }
        };
        when(routingService.resolveCandidateModel(eq(candidate), eq("text"))).thenReturn(model);
    }

    private static ChatResponse answer(String text) {
        return ChatResponse.builder().aiMessage(AiMessage.from(text)).build();
    }
}
