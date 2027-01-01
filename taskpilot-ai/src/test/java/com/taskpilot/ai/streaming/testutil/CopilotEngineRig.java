package com.taskpilot.ai.streaming.testutil;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.taskpilot.contracts.workspace.meeting.ProjectMeetingPort;
import com.taskpilot.contracts.aiquery.port.out.TaskCommandPort;
import com.taskpilot.contracts.aiquery.port.out.SprintQueryPort;
import com.taskpilot.ai.tools.support.ToolReferences;
import com.taskpilot.ai.service.AiToolResultCache;
import com.taskpilot.ai.config.AiModelConfig;
import com.taskpilot.ai.context.ChatHistoryCompactor;
import com.taskpilot.ai.context.ChatMessageSanitizer;
import com.taskpilot.ai.entity.ChatMessageEntity;
import com.taskpilot.ai.entity.ChatSessionEntity;
import com.taskpilot.ai.heuristic.HeuristicConfigProvider;
import com.taskpilot.ai.memory.TaskPilotTokenCountEstimator;
import com.taskpilot.ai.prompt.SystemPromptBuilder;
import com.taskpilot.ai.repository.ChatMessageRepository;
import com.taskpilot.ai.repository.ChatSessionRepository;
import com.taskpilot.ai.routing.CopilotRoutingProperties;
import com.taskpilot.ai.service.AiLogService;
import com.taskpilot.ai.service.ChatStreamStatusService;
import com.taskpilot.ai.service.SessionChatMemoryService;
import com.taskpilot.ai.service.SmartRoutingService;
import com.taskpilot.ai.service.ThinkingNarratorService;
import com.taskpilot.ai.service.ToolCallingRegistryService;
import com.taskpilot.ai.streaming.engine.DirectOpenAiModelClient;
import com.taskpilot.ai.streaming.engine.IntermediateResponseStreamer;
import com.taskpilot.ai.streaming.engine.StreamingChatEngine;
import com.taskpilot.ai.streaming.engine.TimeoutFallbackHandler;
import com.taskpilot.ai.streaming.postprocess.SessionPostProcessor;
import com.taskpilot.ai.streaming.sse.AiSseTransport;
import com.taskpilot.ai.streaming.tool.ConfirmationBlockParser;
import com.taskpilot.ai.streaming.tool.StreamingToolCoordinator;
import com.taskpilot.ai.tools.TaskPilotAiTools;
import com.taskpilot.ai.tools.ToolExecutionContext;
import com.taskpilot.ai.tools.domain.AhpAssignmentAiTools;
import com.taskpilot.ai.tools.domain.ChatAiTools;
import com.taskpilot.ai.tools.domain.CommentAiTools;
import com.taskpilot.ai.tools.domain.FileAiTools;
import com.taskpilot.ai.tools.domain.KnowledgeAiTools;
import com.taskpilot.ai.tools.domain.MeetingAiTools;
import com.taskpilot.ai.tools.domain.NotificationAiTools;
import com.taskpilot.ai.tools.domain.ProjectAiTools;
import com.taskpilot.ai.tools.domain.SkillAiTools;
import com.taskpilot.ai.tools.domain.SprintAiTools;
import com.taskpilot.ai.tools.domain.SystemAiTools;
import com.taskpilot.ai.tools.domain.TaskAiTools;
import com.taskpilot.ai.tools.selection.ToolSelectionPolicy;
import com.taskpilot.ai.util.TokenEstimationUtil;
import com.taskpilot.contracts.assignment.port.out.SystemSettingPort;
import com.taskpilot.contracts.aiquery.port.out.ProjectInsightsPort;
import com.taskpilot.contracts.user.port.out.UserProfilePort;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Runs one Copilot turn through the real routing, prompts, tool selection and engine. Only the edges are
 * replaced: models follow a script, tools answer from a function, and SSE events are collected.
 */
public final class CopilotEngineRig {

    public static final String GROQ = "GROQ:openai/gpt-oss-120b";
    public static final String GEMINI = "GEMINI:gemini-3.5-flash";

    /** One scripted model reply. */
    public interface Reply {
        void answer(ChatRequest request, StreamingChatResponseHandler handler);
    }

    public record Sent(String event, Object data) {
    }

    private final Map<String, Deque<Reply>> script = new HashMap<>();
    private final Map<String, ScriptedModel> models = new HashMap<>();
    private final CountDownLatch finished = new CountDownLatch(1);
    /** Newest first, like the repository. */
    private final List<ChatMessageEntity> storedAnswers = new ArrayList<>();

    public final List<String> calledModels = Collections.synchronizedList(new ArrayList<>());
    public final List<ChatRequest> requests = Collections.synchronizedList(new ArrayList<>());
    public final List<ToolExecutionRequest> executedTools = Collections.synchronizedList(new ArrayList<>());
    /** Tools the registry would accept while the last tool ran. */
    public volatile Collection<String> allowedTools = List.of();
    public final List<Sent> sent = Collections.synchronizedList(new ArrayList<>());
    public final SmartRoutingService routing;
    public final ToolCallingRegistryService registry;
    private final SystemPromptBuilder prompts;
    private final StreamingChatEngine engine;

    private final class ScriptedModel implements StreamingChatModel {
        private final String id;

        private ScriptedModel(String id) {
            this.id = id;
        }

        @Override
        public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
            calledModels.add(id);
            requests.add(request);
            Reply reply = script.getOrDefault(id, new ArrayDeque<>()).poll();
            if (reply == null) {
                handler.onError(new IllegalStateException("No scripted reply left for " + id));
            } else {
                reply.answer(request, handler);
            }
        }
    }

    public static Reply text(String text) {
        return (request, handler) -> {
            handler.onPartialResponse(text);
            handler.onCompleteResponse(ChatResponse.builder().aiMessage(AiMessage.from(text)).build());
        };
    }

    /** @param namesAndArguments tool name, JSON arguments, tool name, JSON arguments, ... */
    public static Reply calls(String... namesAndArguments) {
        List<ToolExecutionRequest> requests = new ArrayList<>();
        for (int i = 0; i < namesAndArguments.length; i += 2) {
            requests.add(ToolExecutionRequest.builder()
                    .id("call-" + i).name(namesAndArguments[i]).arguments(namesAndArguments[i + 1]).build());
        }
        return (request, handler) -> handler.onCompleteResponse(
                ChatResponse.builder().aiMessage(AiMessage.from(requests)).build());
    }

    public static Reply fails(String message) {
        return (request, handler) -> handler.onError(new IllegalStateException(message));
    }

    public CopilotEngineRig(Function<ToolExecutionRequest, String> toolOutput) {
        AiModelConfig modelConfig = mock(AiModelConfig.class);
        when(modelConfig.hasConfiguredKeys(anyString()))
                .thenAnswer(call -> Optional.of(!"OPENROUTER".equals(call.getArgument(0))));
        when(modelConfig.getOrCreateDynamicModel(any(), any(), any())).thenAnswer(call ->
                models.computeIfAbsent(call.getArgument(0) + ":" + call.getArgument(1), ScriptedModel::new));
        when(modelConfig.getModelProvider(any())).thenAnswer(call -> idPart(call.getArgument(0), 0));
        when(modelConfig.getModelName(any())).thenAnswer(call -> idPart(call.getArgument(0), 1));

        routing = CopilotRoutingFixture.routing(modelConfig);
        TaskPilotTokenCountEstimator tokens = new TaskPilotTokenCountEstimator(new TokenEstimationUtil());
        ChatMessageSanitizer sanitizer = new ChatMessageSanitizer();
        ReflectionTestUtils.setField(sanitizer, "maxToolResultMemoryChars", 30_000);
        ChatHistoryCompactor compactor = new ChatHistoryCompactor(tokens, sanitizer);
        ReflectionTestUtils.setField(compactor, "maxContextTokens", 15_000);
        ReflectionTestUtils.setField(compactor, "contextTailMessages", 10);

        UserProfilePort users = mock(UserProfilePort.class);
        when(users.findLiteById(any())).thenReturn(Optional.empty());
        HeuristicConfigProvider heuristics = mock(HeuristicConfigProvider.class);
        when(heuristics.getCurrentMode()).thenReturn("BALANCED");
        prompts = new SystemPromptBuilder(users, heuristics, routing, mock(ProjectInsightsPort.class));

        registry = new ToolCallingRegistryService(facadeWithoutData(), routing, new ToolSelectionPolicy(), null, new AiToolResultCache(),
                new ToolReferences(mock(ProjectInsightsPort.class), mock(TaskCommandPort.class), mock(ProjectMeetingPort.class), mock(SprintQueryPort.class))) {
            @Override
            public String execute(ToolExecutionRequest request) {
                executedTools.add(request);
                allowedTools = ToolExecutionContext.get().allowedTools();
                return toolOutput.apply(request);
            }
        };
        registry.init();

        AiSseTransport sse = mock(AiSseTransport.class);
        when(sse.safeSend(any(), any(), any(), any())).thenAnswer(call -> {
            sent.add(new Sent(call.getArgument(1), call.getArgument(2)));
            return true;
        });
        doAnswer(call -> {
            call.getArgument(1, AtomicBoolean.class).set(true);
            finished.countDown();
            return null;
        }).when(sse).safeComplete(any(), any());

        ObjectMapper json = new ObjectMapper().findAndRegisterModules();
        ConfirmationBlockParser confirmations = new ConfirmationBlockParser(json);
        ChatStreamStatusService status = mock(ChatStreamStatusService.class);
        SessionPostProcessor postProcessor = mock(SessionPostProcessor.class);
        ChatMessageRepository messages = mock(ChatMessageRepository.class);
        when(messages.findLastNBySessionId(anyLong(), any())).thenAnswer(call -> storedAnswers);
        ThinkingNarratorService narrator = mock(ThinkingNarratorService.class);
        when(narrator.expandAsync(any())).thenReturn(CompletableFuture.completedFuture(""));

        engine = new StreamingChatEngine(mock(ChatSessionRepository.class), messages, routing, mock(AiLogService.class),
                status, mock(SessionChatMemoryService.class), registry, narrator, tokens, json, sse, sanitizer, compactor,
                prompts, new StreamingToolCoordinator(registry, sse, confirmations, json), confirmations,
                new DirectOpenAiModelClient(json, routing, prompts), postProcessor,
                new TimeoutFallbackHandler(sse, status, routing, sanitizer, compactor, confirmations, postProcessor),
                mock(IntermediateResponseStreamer.class));
        ReflectionTestUtils.setField(engine, "streamFirstResponseTimeoutSeconds", 20);
        ReflectionTestUtils.setField(engine, "maxOutputTokens", 2500);
    }

    /**
     * An earlier answer as the database keeps it, with its cards and forms. Call it in the order of the chat. Without
     * any, the answers given to {@link #ask} are stored as they are.
     */
    public CopilotEngineRig storedAnswer(String content) {
        storedAnswers.addFirst(ChatMessageEntity.builder().sender(ChatMessageEntity.SenderType.ASSISTANT).content(content).build());
        return this;
    }

    public CopilotEngineRig on(String model, Reply... replies) {
        script.computeIfAbsent(model, key -> new ArrayDeque<>()).addAll(Arrays.asList(replies));
        return this;
    }

    public CopilotEngineRig ask(String question, ChatMessage... earlierMessages) throws InterruptedException {
        String systemPrompt = prompts.buildSystemPrompt(2L);
        List<ChatMessage> history = new ArrayList<>(List.of(SystemMessage.from(systemPrompt)));
        history.addAll(Arrays.asList(earlierMessages));
        if (storedAnswers.isEmpty()) {
            Stream.of(earlierMessages).filter(AiMessage.class::isInstance).map(message -> ((AiMessage) message).text())
                    .filter(Objects::nonNull).forEach(this::storedAnswer);
        }
        history.add(UserMessage.from(question));

        SmartRoutingService.RoutingDecision decision = routing.route(question, history);
        engine.doStream(new SseEmitter(60_000L), new AtomicBoolean(false),
                ChatSessionEntity.builder().id(1L).userId(2L).title("test").build(), 1L, 2L, question, history,
                systemPrompt, decision.model(), decision.modelName(), System.currentTimeMillis(), false,
                UUID.randomUUID().toString(), decision.requiresAHP(), decision.requiresTools(), 0);
        if (!finished.await(20, TimeUnit.SECONDS)) {
            throw new AssertionError("The turn never completed the SSE stream");
        }
        return this;
    }

    /** Text the user ends up with. */
    public String finalAnswer() {
        return lastData("done");
    }

    public String error() {
        return lastData("error");
    }

    public List<String> offeredTools(int requestIndex) {
        List<ToolSpecification> specifications = requests.get(requestIndex).toolSpecifications();
        return specifications == null ? List.of() : specifications.stream().map(ToolSpecification::name).toList();
    }

    public String systemPrompt(int requestIndex) {
        return ((SystemMessage) requests.get(requestIndex).messages().getFirst()).text();
    }

    public List<String> executedToolNames() {
        return executedTools.stream().map(ToolExecutionRequest::name).toList();
    }

    /** Collects SSE payloads of one event type. */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> events(String event) {
        return sent.stream().filter(entry -> event.equals(entry.event()) && entry.data() instanceof Map<?, ?>)
                .map(entry -> (Map<String, Object>) entry.data()).toList();
    }

    private String lastData(String event) {
        return sent.stream().filter(entry -> event.equals(entry.event()))
                .reduce((first, second) -> second).map(entry -> String.valueOf(entry.data())).orElse("");
    }

    private static String idPart(Object model, int part) {
        return model instanceof ScriptedModel scripted ? scripted.id.split(":", 2)[part] : "UNKNOWN";
    }

    public static TaskPilotAiTools facadeWithoutData() {
        return new TaskPilotAiTools(mock(ProjectAiTools.class), mock(TaskAiTools.class), mock(SprintAiTools.class),
                mock(CommentAiTools.class), mock(NotificationAiTools.class), mock(SkillAiTools.class),
                mock(AhpAssignmentAiTools.class), mock(SystemAiTools.class), mock(KnowledgeAiTools.class),
                mock(FileAiTools.class), mock(ChatAiTools.class), mock(MeetingAiTools.class));
    }

    /** Routing with the configuration shipped in application.yml. */
    public static final class CopilotRoutingFixture {

        private CopilotRoutingFixture() {
        }

        public static SmartRoutingService routing(AiModelConfig modelConfig) {
            SystemSettingPort settings = mock(SystemSettingPort.class);
            when(settings.findJsonObjectByKey(anyString())).thenReturn(Optional.empty());
            CopilotRoutingProperties properties = new CopilotRoutingProperties();
            properties.getTurn().setDeadlineSeconds(60);
            properties.setVerifiedModels(List.of(
                    new CopilotRoutingProperties.VerifiedModel("GROQ", "openai/gpt-oss-120b", true, "probe"),
                    new CopilotRoutingProperties.VerifiedModel("GEMINI", "gemini-3.5-flash", true, "probe")));
            SmartRoutingService routing = new SmartRoutingService(
                    null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null,
                    new TokenEstimationUtil(), null, settings, modelConfig, properties);
            ReflectionTestUtils.setField(routing, "groqEnabled", true);
            ReflectionTestUtils.setField(routing, "groqReasoningModelName", "openai/gpt-oss-120b");
            ReflectionTestUtils.setField(routing, "useGeminiForTools", true);
            ReflectionTestUtils.setField(routing, "geminiModelName", "gemini-3.5-flash");
            ReflectionTestUtils.setField(routing, "tokenThreshold", 15_000);
            ReflectionTestUtils.setField(routing, "toolKeywordsRaw", ApplicationYaml.value("ai.routing.tool-keywords"));
            ReflectionTestUtils.setField(routing, "ahpFallbackKeywordsRaw",
                    ApplicationYaml.value("ai.routing.ahp-fallback-keywords"));
            return routing;
        }
    }

}
