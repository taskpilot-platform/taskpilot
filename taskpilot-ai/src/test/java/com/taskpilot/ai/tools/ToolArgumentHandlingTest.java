package com.taskpilot.ai.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.taskpilot.ai.service.AiToolAccessPolicy;
import com.taskpilot.ai.service.AutoAssignmentService;
import com.taskpilot.ai.service.PendingAiActionService;
import com.taskpilot.ai.service.SmartQueryService;
import com.taskpilot.ai.service.ToolCallingRegistryService;
import com.taskpilot.ai.streaming.tool.ConfirmationBlockParser;
import com.taskpilot.contracts.aiquery.dto.TaskDetailDto;
import com.taskpilot.contracts.aiquery.port.out.MemberAnalyticsPort;
import com.taskpilot.contracts.aiquery.port.out.ProjectInsightsPort;
import com.taskpilot.contracts.aiquery.port.out.SprintQueryPort;
import com.taskpilot.contracts.aiquery.port.out.TaskCommandPort;
import com.taskpilot.contracts.aiquery.port.out.TaskCommentQueryPort;
import com.taskpilot.contracts.assignment.port.out.ProjectMemberPort;
import com.taskpilot.contracts.skill.port.out.SkillPort;
import com.taskpilot.contracts.user.port.out.UserNotificationQueryPort;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Runs JSON arguments exactly as a model sends them through the registry into the real tools:
 * left out, null and blank must mean the same thing, and nothing may be proposed for an unknown project.
 */
class ToolArgumentHandlingTest {

    private static final long USER_ID = 7L;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final TaskCommandPort taskCommandPort = mock(TaskCommandPort.class);
    private ToolCallingRegistryService registry;

    @BeforeEach
    void setUp() {
        TaskPilotAiTools tools = new TaskPilotAiTools(
                mock(AutoAssignmentService.class), mock(ProjectMemberPort.class), mock(ProjectInsightsPort.class),
                mock(MemberAnalyticsPort.class), taskCommandPort, mock(TaskCommentQueryPort.class),
                mock(SprintQueryPort.class), mock(SkillPort.class), mock(UserNotificationQueryPort.class),
                new PendingAiActionService(mock(AiToolAccessPolicy.class)), mock(SmartQueryService.class));
        registry = new ToolCallingRegistryService(tools, null);
        registry.init();
        ToolExecutionContext.set(new ToolExecutionContext.Context(USER_ID, 11L, "test"));
    }

    @AfterEach
    void tearDown() {
        ToolExecutionContext.clear();
    }

    @Test
    void onlyToolsOfferedToTheModelCanRun() {
        ToolExecutionRequest request = ToolExecutionRequest.builder().id("1").name("deleteTask")
                .arguments("{\"taskId\":12,\"expectedTaskVersion\":1}").build();

        for (List<String> offered : List.of(List.<String>of(), List.of("getTaskDetails"))) {
            ToolExecutionContext.set(new ToolExecutionContext.Context(USER_ID, 11L, "test", offered));
            assertThat(registry.execute(request)).as("offered: %s", offered).contains("not available in the current context");
        }
        ToolExecutionContext.set(new ToolExecutionContext.Context(USER_ID, 11L, "test", List.of("deleteTask")));
        assertThat(registry.execute(request)).contains("confirmationRequired");
        ToolExecutionContext.set(new ToolExecutionContext.Context(USER_ID, 11L, "called by the application itself"));
        assertThat(registry.execute(request)).contains("confirmationRequired");
    }

    @Test
    void aForgottenSprintIsNotTakenForTheBacklog() {
        String forgotten = execute("assignTaskToSprint", "{\"taskId\":5,\"expectedTaskVersion\":1}");
        String backlog = execute("assignTaskToSprint", "{\"taskId\":5,\"sprintId\":null,\"expectedTaskVersion\":1}");

        assertThat(forgotten).contains("sprintId").doesNotContain("confirmationRequired");
        assertThat(backlog).contains("confirmationRequired");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"expectedTaskVersion\":1}", "{\"taskId\":null,\"expectedTaskVersion\":1}", "not json"})
    void aMissingRequiredArgumentIsNamedInsteadOfProposed(String arguments) {
        assertThat(execute("deleteTask", arguments)).contains("Missing required argument").contains("taskId")
                .doesNotContain("confirmationRequired");
    }

    @ParameterizedTest
    @ValueSource(strings = {"DONE", "review"})
    void aStatusOnlyReviewCanSetIsNotProposedAsAPlainChange(String status) {
        String arguments = "{\"taskId\":65,\"status\":\"%s\",\"expectedTaskVersion\":1}";

        assertThat(execute("updateTaskStatus", arguments.formatted(status)))
                .contains("submitTaskWork").contains("reviewTaskSubmission").doesNotContain("confirmationRequired");
        assertThat(execute("updateTaskStatus", arguments.formatted("IN_PROGRESS"))).contains("confirmationRequired");
    }

    /** With the arguments the real tool puts into a proposal, among them a request ID of its own. */
    @Test
    void realProposalsForDifferentTasksKeepTheirOwnCards() {
        ConfirmationBlockParser parser = new ConfirmationBlockParser(new ObjectMapper().findAndRegisterModules());
        List<Map<String, Object>> events = Stream.of("Viết báo cáo", "Làm slide", "Làm slide")
                .map(title -> execute("createTask", "{\"projectId\":2,\"title\":\"" + title + "\"}"))
                .map(output -> Map.<String, Object>of("confirmation", parser.parseConfirmationPayload(output).orElseThrow()))
                .toList();

        assertThat(parser.appendTaskPilotBlocks("", events).split("```taskpilot-confirm")).hasSize(3);
    }

    private String execute(String tool, String arguments) {
        return registry.execute(ToolExecutionRequest.builder().id("1").name(tool).arguments(arguments).build());
    }

    private JsonNode call(String tool, String arguments) throws Exception {
        String output = registry.execute(ToolExecutionRequest.builder().id("1").name(tool).arguments(arguments).build());
        return JSON.readTree(output);
    }

    private static JsonNode field(JsonNode form, String name) {
        return StreamSupport.stream(form.path("form").path("fields").spliterator(), false)
                .filter(node -> name.equals(node.path("name").asText()))
                .findFirst()
                .orElse(null);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"projectId\":2}",
            "{\"projectId\":2,\"title\":null,\"labelIds\":null,\"dueDate\":null}",
            "{\"projectId\":2,\"title\":\"\"}"})
    void createTaskWithoutTitleReturnsAFormAndNoProposal(String arguments) throws Exception {
        JsonNode result = call("createTask", arguments);

        assertThat(result.path("status").asText()).isEqualTo("FORM_REQUIRED");
        assertThat(result.has("confirmationRequired")).isFalse();
        assertThat(field(result, "projectId")).as("the project is already known").isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"projectName\":null,\"startDate\":null}", "{\"projectName\":\" \"}"})
    void createProjectWithoutNameReturnsAFormAndNoProposal(String arguments) throws Exception {
        JsonNode result = call("createProject", arguments);

        assertThat(result.path("status").asText()).isEqualTo("FORM_REQUIRED");
        assertThat(result.has("confirmationRequired")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"projectId\":2}", "{\"projectId\":2,\"name\":null}", "{\"name\":\"Sprint 8\"}"})
    void createSprintWithMissingDetailsReturnsAFormAndNoProposal(String arguments) throws Exception {
        JsonNode result = call("createSprint", arguments);

        assertThat(result.path("status").asText()).isEqualTo("FORM_REQUIRED");
        assertThat(result.has("confirmationRequired")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"projectId\":2,\"title\":\"Viết báo cáo\",\"labelIds\":[4,5]}",
            "{\"projectId\":\"2\",\"title\":\"Viết báo cáo\",\"labelIds\":[\"4\",\"5\"]}"})
    void createTaskAcceptsIdentifiersSentAsNumbersOrText(String arguments) throws Exception {
        JsonNode result = call("createTask", arguments);

        assertThat(result.path("confirmationRequired").asBoolean()).isTrue();
        assertThat(result.path("arguments").path("projectId").asLong()).isEqualTo(2L);
        assertThat(result.path("arguments").path("labelIds").toString()).isEqualTo("[4,5]");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"title\":\"Viết báo cáo\",\"priority\":\"HIGH\"}",
            "{\"title\":\"Viết báo cáo\",\"priority\":\"HIGH\",\"projectId\":null}"})
    void createTaskWithUnknownProjectAsksForItInsteadOfProposing(String arguments) throws Exception {
        JsonNode result = call("createTask", arguments);

        assertThat(result.has("confirmationRequired")).isFalse();
        assertThat(result.path("status").asText()).isEqualTo("FORM_REQUIRED");
        assertThat(field(result, "projectId").path("required").asBoolean()).isTrue();
        assertThat(field(result, "title").path("defaultValue").asText()).isEqualTo("Viết báo cáo");
        assertThat(field(result, "priority").path("defaultValue").asText()).isEqualTo("HIGH");
    }

    @Test
    void createTaskTakesTheProjectFromTheParentTask() throws Exception {
        when(taskCommandPort.getTaskDetails(65L, USER_ID)).thenReturn(new TaskDetailDto(
                65L, 2L, "Cha", "", "TODO", "HIGH", 5, "", null, null, null));

        JsonNode result = call("createTask", "{\"title\":\"Việc con\",\"parentId\":65}");

        assertThat(result.path("confirmationRequired").asBoolean()).isTrue();
        assertThat(result.path("arguments").path("projectId").asLong()).isEqualTo(2L);
    }

    @Test
    void createTaskAsksForTheProjectWhenTheParentCannotBeRead() throws Exception {
        when(taskCommandPort.getTaskDetails(any(), any())).thenThrow(new IllegalStateException("not visible"));

        JsonNode result = call("createTask", "{\"title\":\"Việc con\",\"parentId\":65}");

        assertThat(result.has("confirmationRequired")).isFalse();
        assertThat(field(result, "projectId")).isNotNull();
    }
}
