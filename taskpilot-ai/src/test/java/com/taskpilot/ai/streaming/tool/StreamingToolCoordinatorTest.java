package com.taskpilot.ai.streaming.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.taskpilot.ai.service.ToolCallingRegistryService;
import com.taskpilot.ai.streaming.sse.AiSseTransport;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StreamingToolCoordinatorTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final ToolCallingRegistryService registry = mock(ToolCallingRegistryService.class);
    private final AiSseTransport sse = mock(AiSseTransport.class);
    private final StreamingToolCoordinator coordinator =
            new StreamingToolCoordinator(registry, sse, new ConfirmationBlockParser(JSON), JSON);
    private final List<Map<String, Object>> summaries = new ArrayList<>();

    /** Result of a tool as the chat window receives it. */
    private String shownResult(String tool, String output) {
        when(registry.execute(any())).thenReturn(output);
        when(sse.safeSend(any(), any(), any(), any())).thenReturn(true);
        ToolExecutionRequest request = ToolExecutionRequest.builder().id("1").name(tool).arguments("{}").build();
        coordinator.executeTools(List.of(request), new SseEmitter(), summaries, new LinkedHashSet<>(), 7L, 1L, "question",
                List.of(tool));
        return String.valueOf(summaries.getFirst().get("result"));
    }

    private static String fiveCandidates() {
        return "{\"candidates\":[" + IntStream.rangeClosed(1, 5)
                .mapToObj(i -> "{\"memberId\":" + i + ",\"fullName\":\"Member " + i + "\",\"explanation\":\"" + "x".repeat(500) + "\"}")
                .collect(Collectors.joining(",")) + "]}";
    }

    @ParameterizedTest
    @ValueSource(strings = {"recommendTaskAssignmentCandidates", "recommendAssignmentCandidates"})
    void theRecommendationCardGetsEveryCandidate(String tool) throws Exception {
        String output = fiveCandidates();

        assertThat(JSON.readTree(shownResult(tool, output)).path("candidates")).hasSize(5);
    }

    @Test
    void otherLongResultsStayShortInTheChatWindow() {
        assertThat(shownResult("queryTasks", fiveCandidates())).hasSizeLessThanOrEqualTo(1503).endsWith("...");
    }
}
