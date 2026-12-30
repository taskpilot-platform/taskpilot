package com.taskpilot.ai.streaming.engine;

import com.taskpilot.ai.streaming.testutil.CopilotEngineRig;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.ChatMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static com.taskpilot.ai.streaming.testutil.CopilotEngineRig.GEMINI;
import static com.taskpilot.ai.streaming.testutil.CopilotEngineRig.GROQ;
import static com.taskpilot.ai.streaming.testutil.CopilotEngineRig.calls;
import static com.taskpilot.ai.streaming.testutil.CopilotEngineRig.fails;
import static com.taskpilot.ai.streaming.testutil.CopilotEngineRig.text;
import static org.assertj.core.api.Assertions.assertThat;

/** Several actions of the same kind asked for in one message. */
class CopilotBulkActionsTest {

    /** Answers like the write tools do: every call gets its own pending action. */
    private static String propose(ToolExecutionRequest request) {
        String arguments = request.arguments().replaceFirst("\\{", "{\"requestId\":\"" + UUID.randomUUID() + "\",");
        return "{\"confirmationRequired\":true,\"actionId\":\"" + UUID.randomUUID() + "\",\"toolName\":\"" + request.name()
                + "\",\"summary\":\"...\",\"arguments\":" + arguments + "}";
    }

    private static String[] createTasks(int from, int to) {
        return IntStream.rangeClosed(from, to).boxed()
                .flatMap(i -> Stream.of("createTask", "{\"projectId\":2,\"title\":\"Task " + i + "\"}")).toArray(String[]::new);
    }

    /** Titles on the confirmation cards of the final message. */
    private static List<String> cards(CopilotEngineRig rig) {
        Matcher block = Pattern.compile("```taskpilot-confirm\\n(.*?)\\n```").matcher(rig.finalAnswer());
        return block.results().map(result -> result.group(1).replaceAll(".*\"title\":\"([^\"]*)\".*", "$1")).toList();
    }

    @ParameterizedTest
    @ValueSource(ints = {3, 5, 10})
    void everyTaskOfAListGetsItsOwnCard(int count) throws Exception {
        CopilotEngineRig rig = new CopilotEngineRig(CopilotBulkActionsTest::propose)
                .on(GROQ, calls(createTasks(1, count)), text("Đã chuẩn bị xong."))
                .ask("Tạo " + count + " task trong dự án 2");

        assertThat(rig.executedTools).hasSize(count);
        assertThat(cards(rig)).containsExactlyElementsOf(
                IntStream.rangeClosed(1, count).mapToObj(i -> "Task " + i).toList());
    }

    /** With the prompt for commands Groq confirmed its own proposal and then answered "MISSING_TOOL". */
    @Test
    void onceSomethingIsProposedTheModelMayTellTheUserAboutIt() throws Exception {
        CopilotEngineRig rig = new CopilotEngineRig(CopilotBulkActionsTest::propose)
                .on(GROQ, calls(createTasks(1, 1)), text("Đã chuẩn bị, bạn bấm Xác nhận nhé."))
                .ask("Tạo task trong dự án 2");

        assertThat(rig.systemPrompt(0)).as("a command starts with a tool call").contains("YOU MUST NOT answer");
        assertThat(rig.systemPrompt(1)).as("its result is explained in words").doesNotContain("YOU MUST NOT answer")
                .contains("When no tool is needed, answer in text").contains("confirmationRequired");
        assertThat(rig.offeredTools(1)).as("further steps stay possible").contains("createTask");
    }

    @Test
    void callsBeyondTheLimitOfOneStepAreReportedAndCanFollow() throws Exception {
        CopilotEngineRig rig = new CopilotEngineRig(CopilotBulkActionsTest::propose)
                .on(GROQ, calls(createTasks(1, 12)), calls(createTasks(11, 12)), text("Đã chuẩn bị xong 12 task."))
                .ask("Tạo 12 task trong dự án 2");

        List<ChatMessage> secondStep = rig.requests.get(1).messages();
        assertThat(secondStep.toString()).contains("Not run").contains("Task 11").contains("Task 12");
        assertThat(rig.executedTools).hasSize(12);
        assertThat(cards(rig)).hasSize(12);
    }

    @Test
    void tasksCreatedOneStepAtATimeAreNotTakenForALoop() throws Exception {
        CopilotEngineRig rig = new CopilotEngineRig(CopilotBulkActionsTest::propose)
                .on(GROQ, calls(createTasks(1, 1)), calls(createTasks(2, 2)), calls(createTasks(3, 3)),
                        calls(createTasks(4, 4)), text("Đã chuẩn bị xong."))
                .ask("Tạo 4 task trong dự án 2");

        assertThat(cards(rig)).containsExactly("Task 1", "Task 2", "Task 3", "Task 4");
        assertThat(rig.offeredTools(4)).as("the last step only writes the answer").isEmpty();
        assertThat(rig.systemPrompt(4)).contains("DO NOT call any tools").doesNotContain("YOU MUST NOT answer");
    }

    @Test
    void theModelSeesTheResultOfEveryCallItMade() throws Exception {
        CopilotEngineRig rig = new CopilotEngineRig(CopilotBulkActionsTest::propose)
                .on(GROQ, calls(createTasks(1, 10)), text("Đã chuẩn bị xong."))
                .ask("Tạo 10 task trong dự án 2");

        String nextStep = rig.requests.get(1).messages().toString();
        for (int i = 1; i <= 10; i++) {
            assertThat(nextStep).contains("\"title\":\"Task " + i + "\"");
        }
    }

    @Test
    void aModelThatTookOverCanCreateSeveralTasksOneByOne() throws Exception {
        CopilotEngineRig rig = new CopilotEngineRig(request ->
                request.name().equals("queryProjects") ? "[]" : propose(request))
                .on(GROQ, calls("queryProjects", "{}"), fails("RateLimitException: 429"))
                .on(GEMINI, calls(createTasks(1, 1)), calls(createTasks(2, 2)), text("Đã chuẩn bị xong."))
                .ask("Tạo 2 task trong dự án 2");

        assertThat(cards(rig)).containsExactly("Task 1", "Task 2");
    }

    @Test
    void repeatingTheSameCallIsStoppedAndShowsOneCard() throws Exception {
        CopilotEngineRig rig = new CopilotEngineRig(CopilotBulkActionsTest::propose)
                .on(GROQ, calls(createTasks(1, 1)), calls(createTasks(1, 1)), calls(createTasks(1, 1)),
                        calls(createTasks(1, 1)), text("Đã chuẩn bị xong."))
                .ask("Tạo task trong dự án 2");

        assertThat(rig.executedTools).hasSizeLessThanOrEqualTo(3);
        assertThat(cards(rig)).containsExactly("Task 1");
    }
}
