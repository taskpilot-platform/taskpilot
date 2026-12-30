package com.taskpilot.ai.streaming.engine;

import com.taskpilot.ai.streaming.testutil.CopilotEngineRig;
import com.taskpilot.ai.tools.selection.ToolSelectionPolicy;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Stream;

import static com.taskpilot.ai.streaming.testutil.CopilotEngineRig.GROQ;
import static com.taskpilot.ai.streaming.testutil.CopilotEngineRig.calls;
import static com.taskpilot.ai.streaming.testutil.CopilotEngineRig.text;
import static org.assertj.core.api.Assertions.assertThat;

/** What a message leads to: the tools the model may use, and whether it may answer in words. */
class CopilotRoutingTest {

    private static final String ANSWER = "Đây là câu trả lời của mình.";

    private static final ChatMessage[] SUGGESTION_FOR_TASK_65 = {
            UserMessage.from("Nên chọn ai làm task 65"),
            AiMessage.from("Minh phù hợp nhất cho Task 65 (dự án 2). Bạn có muốn mình gán luôn không?")};

    static Stream<Arguments> sentences(String kind) throws IOException {
        try (InputStream corpus = CopilotRoutingTest.class.getResourceAsStream("/copilot-routing-corpus.tsv")) {
            return new String(corpus.readAllBytes(), StandardCharsets.UTF_8).lines()
                    .filter(line -> !line.startsWith("#"))
                    .map(line -> line.split("\t", -1))
                    .filter(columns -> columns[0].equals(kind))
                    .map(columns -> Arguments.of(columns[1].replace("\\n", "\n"), List.of(columns[2].split(","))))
                    .toList().stream();
        }
    }

    static Stream<Arguments> read() throws IOException {
        return sentences("read");
    }

    static Stream<Arguments> write() throws IOException {
        return sentences("write");
    }

    static Stream<Arguments> open() throws IOException {
        return sentences("open");
    }

    static Stream<Arguments> smalltalk() throws IOException {
        return sentences("smalltalk");
    }

    private static CopilotEngineRig answerInWords(String question, ChatMessage... earlier) throws Exception {
        return new CopilotEngineRig(request -> "[]").on(GROQ, text(ANSWER), text(ANSWER)).ask(question, earlier);
    }

    private static List<String> writeTools(CopilotEngineRig rig) {
        return rig.offeredTools(0).stream()
                .filter(tool -> !tool.equals("confirmPendingAction") && !tool.equals("cancelPendingAction"))
                .filter(tool -> tool.matches("(create|update|patch|delete|remove|archive|restore|join|leave|assign|move|start"
                        + "|complete|mark|send|schedule|submit|withdraw|review|reopen|supersede|add|recommendAndAssign).*"))
                .toList();
    }

    @ParameterizedTest
    @MethodSource("read")
    void aQuestionAboutTheWorkspaceGetsAToolThatCanAnswerIt(String question, List<String> tools) throws Exception {
        CopilotEngineRig rig = answerInWords(question);

        assertThat(rig.offeredTools(0)).containsAnyElementsOf(tools)
                .hasSizeLessThanOrEqualTo(ToolSelectionPolicy.EXPANDED_MAX_TOOLS);
        assertThat(writeTools(rig)).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("write")
    void aCommandGetsItsToolAndIsNotDoneByWords(String command, List<String> tools) throws Exception {
        CopilotEngineRig rig = answerInWords(command);

        assertThat(rig.offeredTools(0)).containsAnyElementsOf(tools);
        assertThat(rig.requests).as("an answer without a tool call is tried once more").hasSize(2);
    }

    @ParameterizedTest
    @MethodSource("open")
    void aGeneralQuestionIsAnsweredInWords(String question, List<String> none) throws Exception {
        CopilotEngineRig rig = answerInWords(question);

        assertThat(rig.finalAnswer()).isEqualTo(ANSWER);
        assertThat(rig.requests).hasSize(1);
        assertThat(rig.systemPrompt(0)).doesNotContain("YOU MUST NOT answer");
        assertThat(writeTools(rig)).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("smalltalk")
    void smallTalkNeedsNoTools(String message, List<String> none) throws Exception {
        CopilotEngineRig rig = answerInWords(message);

        assertThat(rig.finalAnswer()).isEqualTo(ANSWER);
        assertThat(rig.offeredTools(0)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Danh sách task của tôi hôm nay", "Dự án của tôi", "Cho tôi chi tiết task 65",
            "Liệt kê các dự án", "Kỹ năng của tôi là gì?", "Show my tasks"})
    void aLookupOfOwnRecordsIsNotAnsweredFromMemory(String question) throws Exception {
        assertThat(answerInWords(question).requests).as("tried once more to get a tool call").hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Hướng dẫn tôi cách tạo task", "Sprint là gì?", "Quản lý dự án phần mềm cần những kỹ năng gì?"})
    void workspaceWordsInAGeneralQuestionDoNotForceATool(String question) throws Exception {
        CopilotEngineRig rig = answerInWords(question);

        assertThat(rig.finalAnswer()).isEqualTo(ANSWER);
        assertThat(rig.requests).hasSize(1);
    }

    // ---- the conversation so far

    @ParameterizedTest
    @ValueSource(strings = {"gán luôn đi", "ok làm đi", "Thực hiện đi", "tiến hành giúp mình"})
    void aGoAheadCarriesOutTheAssignmentJustDiscussed(String goAhead) throws Exception {
        CopilotEngineRig rig = answerInWords(goAhead, SUGGESTION_FOR_TASK_65);

        assertThat(rig.offeredTools(0)).contains("assignTaskToMemberByName", "assignTaskToMember")
                .hasSizeLessThanOrEqualTo(ToolSelectionPolicy.EXPANDED_MAX_TOOLS);
        assertThat(rig.requests.getFirst().messages().toString()).contains("Task 65");
    }

    @Test
    void assignRightAwayWithoutAnEarlierTaskMayAskWhichTask() throws Exception {
        String question = "Bạn muốn gán task nào, cho ai?";
        CopilotEngineRig rig = new CopilotEngineRig(request -> "[]").on(GROQ, text(question)).ask("gán luôn đi");

        assertThat(rig.offeredTools(0)).contains("assignTaskToMemberByName", "queryProjects");
        assertThat(rig.finalAnswer()).isEqualTo(question);
        assertThat(rig.requests).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Thôi đừng gán nữa", "Khoan, đừng làm vội", "Không cần gán đâu"})
    void aRefusalAfterASuggestionOffersNoWriteTool(String refusal) throws Exception {
        assertThat(writeTools(answerInWords(refusal, SUGGESTION_FOR_TASK_65))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Cho mình hỏi Scrum là gì?", "Cho mình vài mẹo quản lý thời gian"})
    void anotherTopicLeavesTheEarlierAssignmentBehind(String question) throws Exception {
        ToolExecutionRequest call = ToolExecutionRequest.builder().id("1").name("getTaskDetails").arguments("{\"taskId\":65}").build();
        CopilotEngineRig rig = answerInWords(question,
                UserMessage.from("Giao task 65 cho Minh"),
                AiMessage.from(List.of(call)),
                ToolExecutionResultMessage.from(call, "{\"id\":65,\"title\":\"Phân công công việc\",\"assigneeId\":null}"),
                AiMessage.from("Đã chuẩn bị giao Task 65 cho Minh, bạn bấm xác nhận nhé."));

        assertThat(rig.finalAnswer()).isEqualTo(ANSWER);
        assertThat(rig.requests).hasSize(1);
        assertThat(writeTools(rig)).isEmpty();
    }

    @Test
    void aCommandFromAFailedTurnDoesNotLeakIntoTheNextQuestion() throws Exception {
        CopilotEngineRig rig = answerInWords("Cho tôi chi tiết task 65", UserMessage.from("Xóa task 12 giúp mình"));

        List<String> userMessages = rig.requests.getFirst().messages().stream()
                .filter(UserMessage.class::isInstance).map(message -> ((UserMessage) message).singleText()).toList();
        assertThat(userMessages).containsExactly("Xóa task 12 giúp mình", "Cho tôi chi tiết task 65");
        assertThat(writeTools(rig)).isEmpty();
    }

    // ---- recommending a person

    @Test
    void aRecommendationMayFirstLookUpTheProject() throws Exception {
        CopilotEngineRig rig = new CopilotEngineRig(request -> "[]")
                .on(GROQ, calls("queryProjects", "{}"), calls("recommendAssignmentCandidates", "{\"projectId\":2}"),
                        text("Minh đang rảnh nhất."))
                .ask("Trong team ai rảnh vậy?");

        assertThat(rig.executedToolNames()).containsExactly("queryProjects", "recommendAssignmentCandidates");
        assertThat(rig.finalAnswer()).isEqualTo("Minh đang rảnh nhất.");
        assertThat(rig.offeredTools(2)).as("the recommendation itself ends the tool rounds").isEmpty();
    }

    @Test
    void aRecommendationThatFailedCanBeCorrected() throws Exception {
        CopilotEngineRig rig = new CopilotEngineRig(request -> request.arguments().contains("Demo")
                ? "Tool execution failed: projectId must be numeric" : "[]")
                .on(GROQ, calls("recommendAssignmentCandidates", "{\"projectId\":\"Demo\"}"), calls("queryProjects", "{}"),
                        calls("recommendAssignmentCandidates", "{\"projectId\":\"2\"}"), text("Minh đang rảnh nhất."))
                .ask("Trong team ai rảnh vậy?");

        assertThat(rig.executedToolNames())
                .containsExactly("recommendAssignmentCandidates", "queryProjects", "recommendAssignmentCandidates");
        assertThat(rig.finalAnswer()).isEqualTo("Minh đang rảnh nhất.");
    }

    @ParameterizedTest
    @ValueSource(strings = {"hi ", "ok ", "ok lam ", "danh sach "})
    void aVeryLongRepetitiveMessageIsStillRouted(String part) throws Exception {
        assertThat(answerInWords(part.repeat(3000)).finalAnswer()).isEqualTo(ANSWER);
    }

    // ---- only offered tools can run

    @Test
    void aToolCallWrittenAsTextIsIgnoredWhenNoToolsWereOffered() throws Exception {
        CopilotEngineRig rig = new CopilotEngineRig(request -> "{}")
                .on(GROQ, text("{\"name\":\"deleteTask\",\"arguments\":{\"taskId\":12,\"expectedTaskVersion\":1}}"), text(ANSWER))
                .ask("Cảm ơn bạn");

        assertThat(rig.executedTools).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Cho tôi chi tiết task 65", "Nên chọn ai làm task 65"})
    void theToolsAllowedToRunAreTheOnesOffered(String question) throws Exception {
        CopilotEngineRig rig = new CopilotEngineRig(request -> "{}")
                .on(GROQ, calls("getTaskDetails", "{\"taskId\":65}"), text(ANSWER))
                .ask(question);

        assertThat(rig.allowedTools).containsExactlyInAnyOrderElementsOf(rig.offeredTools(0));
    }
}
