package com.taskpilot.ai.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.taskpilot.ai.prompt.AiPromptConstants;
import com.taskpilot.ai.prompt.SystemPromptBuilder;
import com.taskpilot.ai.tools.TaskPilotAiTools;
import com.taskpilot.ai.tools.ToolExecutionContext;
import com.taskpilot.ai.tools.domain.SystemAiTools;
import com.taskpilot.contracts.aiquery.dto.MemberWorkloadDto;
import com.taskpilot.contracts.aiquery.dto.ProjectMemberDto;
import com.taskpilot.contracts.aiquery.dto.ProjectOverviewDto;
import com.taskpilot.contracts.aiquery.dto.SprintSummaryDto;
import com.taskpilot.contracts.aiquery.dto.TaskCommentSummaryDto;
import com.taskpilot.contracts.aiquery.dto.TaskDetailDto;
import com.taskpilot.contracts.aiquery.dto.TaskSummaryDto;
import com.taskpilot.contracts.aiquery.port.out.MemberAnalyticsPort;
import com.taskpilot.contracts.aiquery.port.out.ProjectInsightsPort;
import com.taskpilot.contracts.aiquery.port.out.SprintQueryPort;
import com.taskpilot.contracts.aiquery.port.out.TaskCommandPort;
import com.taskpilot.contracts.aiquery.port.out.TaskCommentQueryPort;
import com.taskpilot.contracts.skill.port.out.SkillPort;
import com.taskpilot.contracts.user.port.out.UserNotificationQueryPort;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * smartQuery must never answer from another scope than the one asked for. The user takes part in two open
 * projects; the only overdue task (21) is in the second one, and project 3 is archived.
 */
class SmartQueryScopeTest {

    private static final long USER = 7L;
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    private final ProjectInsightsPort projects = mock(ProjectInsightsPort.class);
    private final TaskCommandPort tasks = mock(TaskCommandPort.class);
    private final MemberAnalyticsPort workloads = mock(MemberAnalyticsPort.class);
    private final SprintQueryPort sprints = mock(SprintQueryPort.class);
    private final TaskCommentQueryPort comments = mock(TaskCommentQueryPort.class);
    private final SystemAiTools tool = new SystemAiTools(null, new SmartQueryService(projects, tasks, workloads,
            sprints, comments, mock(SkillPort.class), mock(UserNotificationQueryPort.class),
            Clock.fixed(Instant.parse("2026-12-30T03:00:00Z"), ZoneOffset.UTC)));

    private static ProjectOverviewDto project(long id, String name, String status, String joinedAt) {
        return new ProjectOverviewDto(id, name, "", status, "MEMBER", null, null, joinedAt, "Asia/Ho_Chi_Minh");
    }

    private static TaskSummaryDto task(long id, long projectId, Long sprintId, String status, Long assigneeId, String due) {
        return new TaskSummaryDto(id, projectId, null, sprintId, "Task " + id, "", status, "URGENT", 5, assigneeId,
                null, null, due, null, null, 1L, "Asia/Ho_Chi_Minh");
    }

    @BeforeEach
    void setUp() {
        ToolExecutionContext.set(new ToolExecutionContext.Context(USER, 1L, "question"));
        when(projects.getMyProjects(USER)).thenReturn(List.of(
                project(1, "Website", "ACTIVE", "2026-01-01T00:00:00Z"),
                project(2, "Mobile app", "ACTIVE", "2026-12-01T00:00:00Z"),
                project(3, "Old site", "ARCHIVED", "2025-01-01T00:00:00Z")));
        when(tasks.getTasksByProject(1L, USER)).thenReturn(List.of(task(11, 1, null, "TODO", USER, "2099-01-01")));
        when(tasks.getTasksByProject(2L, USER)).thenReturn(List.of(
                task(21, 2, 5L, "IN_PROGRESS", USER, "2026-12-01"),
                task(22, 2, null, "TODO", 8L, null),
                task(23, 2, null, "DONE", 8L, "2026-11-01")));
        when(tasks.getTaskDetails(21L, USER)).thenReturn(new TaskDetailDto(21L, 2L, "Task 21", "", "IN_PROGRESS",
                "URGENT", 5, null, null, null, USER));
        when(projects.getProjectMembers(anyLong(), any())).thenReturn(
                List.of(new ProjectMemberDto(8L, "Minh", "MEMBER", 0.5, "Java")));
        when(workloads.getMemberWorkloadForProject(anyLong(), any())).thenReturn(
                List.of(new MemberWorkloadDto(8L, "Minh", 2, 0, 9)));
        when(sprints.getSprintsByProject(2L, USER)).thenReturn(
                List.of(new SprintSummaryDto(5L, 2L, "Sprint 1", "", "ACTIVE", null, null, "BALANCED")));
    }

    @AfterEach
    void tearDown() {
        ToolExecutionContext.clear();
    }

    /** Runs the arguments a model sends and returns the JSON the model gets back. */
    private JsonNode query(String chains) throws Exception {
        Object result = tool.smartQuery(JSON.readValue(chains, new TypeReference<List<Map>>() {
        }));
        return JSON.readTree(JSON.writeValueAsString(result));
    }

    private JsonNode queryTasks(String filters) throws Exception {
        return query("[{'steps':[{'key':'t','entity':'tasks','filters':%s}]}]".formatted(filters).replace('\'', '"'));
    }

    private static List<Long> ids(JsonNode response, String key) {
        return Stream.of(response.path("results").path(key)).flatMap(rows -> rows.findValues("id").stream())
                .map(JsonNode::asLong).toList();
    }

    private static String error(JsonNode response, String key) {
        assertThat(response.path("results").has(key)).as("rejected step %s must not have rows: %s", key, response).isFalse();
        return response.path("errors").path(key).asText();
    }

    // ---- which project is read

    @Test
    void aRefToSeveralProjectsIsRejectedInsteadOfReadingTheFirst() throws Exception {
        // Arguments produced by a real model for "Tôi có gì trễ hạn không?"
        JsonNode response = query("""
                [{"steps":[{"aggregate":"","entity":"projects","filters":{},"key":"p","limit":10,"ref":{},"sort":""},
                {"aggregate":"","entity":"tasks","filters":{"assigneeId":"me","isOverdue":true},"key":"t","limit":20,
                "ref":{"projectId":"p"},"sort":""}]}]""");

        assertThat(error(response, "t")).contains("exactly one").contains("'p'").contains("\"all\"");
        assertThat(response.path("results").path("p")).hasSize(3);
        verify(tasks, never()).getTasksByProject(any(), any());
    }

    @Test
    void aRefToAnotherChainIsRejected() throws Exception {
        // Arguments produced by a real model for "Còn việc nào chưa xong?"
        JsonNode response = query("""
                [{"steps":[{"aggregate":"$latest","entity":"projects","filters":{},"key":"p","limit":1,"ref":{},"sort":""}]},
                {"steps":[{"aggregate":"","entity":"tasks","filters":{"status":"TODO"},"key":"t","limit":50,
                "ref":{"projectId":"p"},"sort":""}]}]""");

        assertThat(error(response, "t")).contains("same chain");
        verify(tasks, never()).getTasksByProject(any(), any());
    }

    @Test
    void aRefToNothingIsAnErrorAndNotAnEmptyList() throws Exception {
        JsonNode response = query("""
                [{"steps":[{"key":"p","entity":"projects","filters":{"searchTerm":"khong ton tai"}},
                {"key":"t","entity":"tasks","ref":{"projectId":"p"}}]}]""");

        assertThat(error(response, "t")).contains("no rows");
    }

    @Test
    void aLimitDoesNotTurnSeveralProjectsIntoOne() throws Exception {
        JsonNode cutOff = query("""
                [{"steps":[{"key":"p","entity":"projects","limit":1},{"key":"t","entity":"tasks","ref":{"projectId":"p"}}]}]""");
        JsonNode chosenBySort = query("""
                [{"steps":[{"key":"p","entity":"projects","sort":"joinedAt DESC","limit":1},
                {"key":"t","entity":"tasks","ref":{"projectId":"p"}}]}]""");

        assertThat(error(cutOff, "t")).contains("exactly one");
        assertThat(ids(chosenBySort, "t")).containsExactly(21L, 22L, 23L);
    }

    @Test
    void aRefNeverBorrowsTheIdOfAnotherEntity() throws Exception {
        JsonNode response = query("""
                [{"steps":[{"key":"t","entity":"tasks","filters":{"projectId":"1"}},
                {"key":"s","entity":"tasks","filters":{"projectId":"2"},"ref":{"sprintId":"t"}}]}]""");

        assertThat(error(response, "s")).contains("has no sprintId");
    }

    @Test
    void aRefToOneSprintKeepsWorking() throws Exception {
        JsonNode response = query("""
                [{"steps":[{"key":"p","entity":"projects","aggregate":"$latest"},
                {"key":"s","entity":"sprints","filters":{"status":"ACTIVE"},"ref":{"projectId":"p"}},
                {"key":"t","entity":"tasks","ref":{"projectId":"p","sprintId":"s"}}]}]""");

        assertThat(response.path("errors")).isEmpty();
        assertThat(ids(response, "t")).containsExactly(21L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"tasks", "members", "sprints", "workload"})
    void aMissingProjectIsAskedForWhenTheUserHasSeveral(String entity) throws Exception {
        JsonNode response = query("[{\"steps\":[{\"key\":\"x\",\"entity\":\"%s\"}]}]".formatted(entity));

        assertThat(error(response, "x")).contains("1 = Website").contains("2 = Mobile app").contains("\"all\"")
                .doesNotContain("Old site");
        verify(tasks, never()).getTasksByProject(any(), any());
        verify(projects, never()).getProjectMembers(any(), any());
    }

    @Test
    void aMissingProjectIsClearWhenOnlyOneIsOpen() throws Exception {
        when(projects.getMyProjects(USER)).thenReturn(List.of(
                project(3, "Old site", "ARCHIVED", null), project(2, "Mobile app", "ACTIVE", null)));

        JsonNode response = queryTasks("{}");

        assertThat(ids(response, "t")).containsExactly(21L, 22L, 23L);
        assertThat(response.at("/coverage/t/projectIds")).extracting(JsonNode::asLong).containsExactly(2L);
    }

    @Test
    void oneProjectGivenTwiceWithDifferentValuesIsRejected() throws Exception {
        JsonNode response = query("""
                [{"steps":[{"key":"p","entity":"projects","aggregate":"$latest"},
                {"key":"t","entity":"tasks","filters":{"projectId":"1"},"ref":{"projectId":"p"}}]}]""");

        assertThat(error(response, "t")).contains("projectId").contains("1").contains("2");
    }

    // ---- all projects on purpose

    @Test
    void allReadsEveryOpenProjectAndNamesTheProjectOfEachRow() throws Exception {
        JsonNode response = queryTasks("{'projectId':'all','assigneeId':'me','isOverdue':'true'}");

        assertThat(ids(response, "t")).containsExactly(21L);
        assertThat(response.at("/results/t/0/projectId").asLong()).isEqualTo(2L);
        assertThat(response.at("/results/t/0/projectName").asText()).isEqualTo("Mobile app");
        assertThat(response.at("/coverage/t/projectIds")).extracting(JsonNode::asLong).containsExactly(1L, 2L);
        assertThat(response.at("/coverage/t/notes").toString()).contains("Old site").contains("archived");
        verify(tasks, never()).getTasksByProject(3L, USER);
    }

    @Test
    void allNamesTheProjectOfRowsThatDoNotCarryIt() throws Exception {
        JsonNode response = query("""
                [{"steps":[{"key":"w","entity":"workload","filters":{"projectId":"all"},"sort":"activeWorkloadScore DESC"}]}]""");

        assertThat(response.at("/results/w")).extracting(row -> row.path("projectName").asText() + ":" + row.path("fullName").asText())
                .containsExactly("Website:Minh", "Mobile app:Minh");
    }

    @Test
    void allSaysWhichProjectCouldNotBeRead() throws Exception {
        when(tasks.getTasksByProject(1L, USER)).thenThrow(new IllegalStateException("Database timeout"));

        JsonNode response = queryTasks("{'projectId':'all'}");

        assertThat(ids(response, "t")).containsExactly(21L, 22L, 23L);
        assertThat(response.at("/coverage/t/projectIds")).extracting(JsonNode::asLong).containsExactly(2L);
        assertThat(response.at("/coverage/t/notes").toString()).contains("Website").contains("could not be read");
    }

    @Test
    void allFailsWhenNoProjectCouldBeRead() throws Exception {
        when(tasks.getTasksByProject(anyLong(), any())).thenThrow(new IllegalStateException("Database timeout"));

        assertThat(error(queryTasks("{'projectId':'all'}"), "t")).contains("Database timeout");
    }

    @Test
    void allStopsAtTwentyProjectsAndSaysSo() throws Exception {
        when(projects.getMyProjects(USER)).thenReturn(LongStream.rangeClosed(1, 23)
                .mapToObj(id -> project(id, "P" + id, "ACTIVE", null)).toList());

        JsonNode response = queryTasks("{'projectId':'all'}");

        assertThat(response.at("/coverage/t/projectIds")).hasSize(20);
        assertThat(response.at("/coverage/t/notes").toString()).contains("21", "22", "23").contains("not read");
        verify(tasks, never()).getTasksByProject(21L, USER);
    }

    // ---- rows left out

    @Test
    void rowsBeyondTheLimitAreAnnouncedAndCanBeReadNext() throws Exception {
        when(tasks.getTasksByProject(2L, USER)).thenReturn(LongStream.rangeClosed(1, 15)
                .mapToObj(id -> task(id, 2, null, "TODO", null, null)).toList());

        JsonNode first = query("[{\"steps\":[{\"key\":\"t\",\"entity\":\"tasks\",\"filters\":{\"projectId\":\"2\"}}]}]");
        JsonNode second = query("[{\"steps\":[{\"key\":\"t\",\"entity\":\"tasks\",\"filters\":{\"projectId\":\"2\"},\"offset\":10}]}]");

        assertThat(first.at("/coverage/t/totalMatched").asInt()).isEqualTo(15);
        assertThat(first.at("/coverage/t/returned").asInt()).isEqualTo(10);
        assertThat(first.at("/coverage/t/nextOffset").asInt()).isEqualTo(10);
        assertThat(ids(second, "t")).containsExactly(11L, 12L, 13L, 14L, 15L);
        assertThat(second.at("/coverage/t").has("nextOffset")).isFalse();
    }

    @Test
    void rowsWithoutTheSortedValueComeLast() throws Exception {
        for (String direction : List.of("ASC", "DESC")) {
            JsonNode response = query("""
                    [{"steps":[{"key":"t","entity":"tasks","filters":{"projectId":"2"},"sort":"dueDate %s"}]}]""".formatted(direction));

            assertThat(ids(response, "t")).as(direction).endsWith(22L);
        }
    }

    @Test
    void theDirectionOfTheFirstSortKeyIsKeptWhenMoreFollow() throws Exception {
        JsonNode response = query("""
                [{"steps":[{"key":"t","entity":"tasks","filters":{"projectId":"2"},"sort":"dueDate DESC, id ASC"}]}]""");

        assertThat(ids(response, "t")).containsExactly(21L, 23L, 22L);
    }

    // ---- filters

    @Test
    void aNameIsNotAcceptedAsAssigneeId() throws Exception {
        assertThat(error(queryTasks("{'projectId':'2','assigneeId':'Minh'}"), "t"))
                .contains("assigneeId").contains("Minh").contains("\"me\"").contains("members");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{'taskId':'21'}", "{'id':21}", "{'projectId':'2','taskId':'21'}"})
    void aTaskIdReturnsThatTaskOnly(String filters) throws Exception {
        assertThat(ids(queryTasks(filters), "t")).containsExactly(21L);
    }

    @Test
    void aTaskThatCannotBeReadIsAnError() throws Exception {
        when(tasks.getTaskDetails(99L, USER)).thenThrow(new IllegalStateException("Task not found"));

        assertThat(error(queryTasks("{'taskId':'99'}"), "t")).isEqualTo("Task not found");
        assertThat(error(queryTasks("{'taskId':'98'}"), "t")).contains("98");
    }

    @Test
    void anUnknownFilterIsRejectedWithTheSupportedOnes() throws Exception {
        assertThat(error(queryTasks("{'projectId':'2','priority':'URGENT'}"), "t"))
                .contains("'priority'").contains("status").contains("isOverdue");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "tasks | status | OVERDUE | IN_PROGRESS",
            "projects | status | OPEN | ARCHIVED",
            "sprints | status | DONE | COMPLETED",
            "members | role | LEADER | MANAGER",
            "tasks | dueToday | yes | true",
            "tasks | sprintId | Sprint 1 | numeric",
            "tasks | projectId | Mobile app | numeric"})
    void anInvalidValueIsRejectedWithTheValidOnes(String entity, String key, String value, String hint) throws Exception {
        String project = "projectId".equals(key) || "projects".equals(entity) ? "" : "\"projectId\":\"2\",";
        JsonNode response = query("[{\"steps\":[{\"key\":\"x\",\"entity\":\"%s\",\"filters\":{%s\"%s\":\"%s\"}}]}]"
                .formatted(entity, project, key, value));

        assertThat(error(response, "x")).contains(key).contains(value).contains(hint);
    }

    @Test
    void severalStatusesCanBeAskedForTogether() throws Exception {
        assertThat(ids(queryTasks("{'projectId':'2','status':'TODO, in_progress'}"), "t")).containsExactly(21L, 22L);
    }

    @Test
    void emptyFiltersMeanNoFilter() throws Exception {
        JsonNode response = query("""
                [{"steps":[{"key":"t","entity":"tasks","filters":{"projectId":"2","status":"","assigneeId":null,
                "sprintId":"null"},"ref":{"taskId":""}}]}]""");

        assertThat(ids(response, "t")).containsExactly(21L, 22L, 23L);
    }

    @Test
    void anUnsupportedRefIsRejected() throws Exception {
        JsonNode response = query("""
                [{"steps":[{"key":"m","entity":"members","filters":{"projectId":"2"}},
                {"key":"t","entity":"tasks","filters":{"projectId":"2"},"ref":{"assigneeId":"m"}}]}]""");

        assertThat(error(response, "t")).contains("assigneeId").contains("projectId, sprintId, taskId");
    }

    @Test
    void projectFiltersAlsoApplyToAnAggregate() throws Exception {
        JsonNode response = query("""
                [{"steps":[{"key":"p","entity":"projects","filters":{"status":"ARCHIVED"},"aggregate":"$latest"}]},
                {"steps":[{"key":"one","entity":"projects","filters":{"projectId":"1"}}]}]""");

        assertThat(response.at("/results/p")).extracting(row -> row.path("projectId").asLong()).containsExactly(3L);
        assertThat(response.at("/results/one")).extracting(row -> row.path("projectId").asLong()).containsExactly(1L);
    }

    @Test
    void aProjectWithoutJoinDateIsNotTheLatest() throws Exception {
        when(projects.getMyProjects(USER)).thenReturn(List.of(
                project(1, "Website", "ACTIVE", null), project(2, "Mobile app", "ACTIVE", "2026-12-01T00:00:00Z")));

        JsonNode response = query("[{\"steps\":[{\"key\":\"p\",\"entity\":\"projects\",\"aggregate\":\"$latest\"}]}]");

        assertThat(response.at("/results/p/0/projectId").asLong()).isEqualTo(2L);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "[{'steps':[{'key':'x','entity':'notifications','filters':{'limit':'5'}}]}]",
            "[{'steps':[{'key':'x','entity':'tasks','filters':{'projectId':'2'},'aggregate':'$count'}]}]",
            "[{'steps':[{'key':'x','entity':'tasks','filters':{'projectId':'2'},'sort':'deadline ASC'}]}]",
            "[{'steps':[{'key':'x','entity':'project_members','filters':{'projectId':'2'}}]}]"})
    void whatCannotBeDoneIsNotIgnored(String chains) throws Exception {
        assertThat(error(query(chains.replace('\'', '"')), "x")).isNotBlank();
    }

    @Test
    void aProjectThatCannotBeCountedIsNotTreatedAsEmpty() throws Exception {
        when(tasks.getTasksByProject(2L, USER)).thenThrow(new IllegalStateException("Database timeout"));

        JsonNode response = query("[{\"steps\":[{\"key\":\"p\",\"entity\":\"projects\",\"aggregate\":\"$mostTasks\"}]}]");

        assertThat(error(response, "p")).contains("Database timeout");
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "[{}]", "[{'steps':[]},{'steps':[{'key':'p','entity':'projects'}]}]"})
    void aChainWithoutStepsIsReported(String chains) throws Exception {
        assertThat(query(chains.replace('\'', '"')).path("errors")).isNotEmpty();
    }

    @Test
    void commentsRespectTheProjectAndMentionFilters() throws Exception {
        query("[{\"steps\":[{\"key\":\"c\",\"entity\":\"comments\",\"filters\":{\"projectId\":\"2\",\"mentionedMe\":\"true\"}}]}]");
        query("[{\"steps\":[{\"key\":\"c\",\"entity\":\"comments\"}]}]");

        verify(comments).getMyTaskComments(2L, null, true, 50, USER);
        verify(comments).getMyTaskComments(null, null, false, 50, USER);
        verify(comments, never()).getTaskComments(any(), any());
        verify(comments, never()).getMyTaskComments(any(), any(), anyBoolean(), anyInt(), org.mockito.ArgumentMatchers.isNull());
    }

    @Test
    void commentsOfATaskInAnotherProjectAreNotShownForThisOne() throws Exception {
        when(comments.getTaskComments(21L, USER)).thenReturn(List.of(
                new TaskCommentSummaryDto(1L, 21L, null, 8L, "Minh", "xong", List.of(), false, null, null)));
        String step = "[{\"steps\":[{\"key\":\"c\",\"entity\":\"comments\",\"filters\":{%s\"taskId\":\"21\"}}]}]";

        assertThat(error(query(step.formatted("\"projectId\":\"1\",")), "c")).contains("21").contains("project 2");
        assertThat(ids(query(step.formatted("\"projectId\":\"2\",")), "c")).containsExactly(1L);
        assertThat(ids(query(step.formatted("")), "c")).containsExactly(1L);
    }

    // ---- what the model is told

    private static Method smartQueryTool() {
        return Arrays.stream(TaskPilotAiTools.class.getDeclaredMethods())
                .filter(method -> method.getName().equals("smartQuery")).findFirst().orElseThrow();
    }

    @Test
    void theToolDescriptionListsExactlyTheSupportedFilters() {
        String description = String.join(" ", smartQueryTool().getAnnotation(Tool.class).value());

        assertThat(SmartQueryService.FILTERS).isNotEmpty();
        SmartQueryService.FILTERS.forEach((entity, filters) ->
                assertThat(description).contains(entity + "(" + String.join(", ", filters) + ")"));
    }

    @Test
    void everyExampleGivenToTheModelIsAValidCall() throws Exception {
        String compactPrompt = new SystemPromptBuilder(null, null, null, null).buildCompactSystemPrompt("");
        String toolDescription = ((P) smartQueryTool().getParameterAnnotations()[0][0]).value();

        for (String source : List.of(compactPrompt, AiPromptConstants.MASTER_PROMPT_TEMPLATE, toolDescription)) {
            List<String> examples = Stream.of(source.split("(?=\\[\\s*\\{\\s*\"steps\")")).skip(1).toList();
            assertThat(examples).isNotEmpty();
            for (String example : examples) {
                JsonNode response = query(example);
                assertThat(response.path("results")).as(example).isNotEmpty();
                assertThat(response.path("errors")).as(example).isEmpty();
            }
        }
    }
}
