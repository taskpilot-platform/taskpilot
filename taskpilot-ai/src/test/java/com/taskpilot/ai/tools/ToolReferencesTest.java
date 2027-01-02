package com.taskpilot.ai.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.taskpilot.ai.dto.AutoAssignmentResponse;
import com.taskpilot.ai.dto.CandidateScore;
import com.taskpilot.ai.service.AiToolAccessPolicy;
import com.taskpilot.ai.service.AiToolResultCache;
import com.taskpilot.ai.service.AutoAssignmentService;
import com.taskpilot.ai.service.PendingAiActionService;
import com.taskpilot.ai.service.SmartQueryService;
import com.taskpilot.ai.service.ToolCallingRegistryService;
import com.taskpilot.ai.tools.selection.ToolSelectionPolicy;
import com.taskpilot.ai.tools.support.ToolReferences;
import com.taskpilot.contracts.aiquery.dto.ProjectMemberDto;
import com.taskpilot.contracts.aiquery.dto.ProjectOverviewDto;
import com.taskpilot.contracts.aiquery.dto.SprintSummaryDto;
import com.taskpilot.contracts.aiquery.dto.TaskDetailDto;
import com.taskpilot.contracts.aiquery.dto.TaskSummaryDto;
import com.taskpilot.contracts.aiquery.port.out.MemberAnalyticsPort;
import com.taskpilot.contracts.aiquery.port.out.ProjectInsightsPort;
import com.taskpilot.contracts.aiquery.port.out.SprintQueryPort;
import com.taskpilot.contracts.aiquery.port.out.TaskCommandPort;
import com.taskpilot.contracts.aiquery.port.out.TaskCommentQueryPort;
import com.taskpilot.contracts.user.port.out.UserNotificationQueryPort;
import com.taskpilot.contracts.assignment.port.out.ProjectMemberPort;
import com.taskpilot.contracts.workspace.meeting.MeetingListItemDto;
import com.taskpilot.contracts.workspace.meeting.ProjectMeetingPort;
import com.taskpilot.infrastructure.exception.BusinessException;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Runs what a model may send, names included, through the registry into the real tools. */
class ToolReferencesTest {

    private static final long ME = 7L;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final ProjectInsightsPort projects = mock(ProjectInsightsPort.class);
    private final TaskCommandPort tasks = mock(TaskCommandPort.class);
    private final SprintQueryPort sprints = mock(SprintQueryPort.class);
    private final ProjectMeetingPort meetings = mock(ProjectMeetingPort.class);
    private final AutoAssignmentService ranking = mock(AutoAssignmentService.class);
    private ToolCallingRegistryService registry;

    @BeforeEach
    void oneProjectWithItsRecords() {
        TaskPilotAiTools tools = new TaskPilotAiTools(ranking, mock(ProjectMemberPort.class), projects, mock(MemberAnalyticsPort.class),
                tasks, mock(TaskCommentQueryPort.class), sprints, null, mock(UserNotificationQueryPort.class),
                new PendingAiActionService(mock(AiToolAccessPolicy.class)), mock(SmartQueryService.class));
        registry = new ToolCallingRegistryService(tools, null, new ToolSelectionPolicy(), null, new AiToolResultCache(),
                new ToolReferences(projects, tasks, meetings, sprints));
        registry.init();
        ToolExecutionContext.set(new ToolExecutionContext.Context(ME, 11L, "test"));

        when(projects.getMyProjects(ME)).thenReturn(List.of(project(2, "Ứng dụng di động", "ACTIVE"), project(1, "Dự án cũ", "ARCHIVED")));
        List<TaskSummaryDto> own = List.of(task(65, "Viết báo cáo tuần", "TODO", 3), task(66, "Thiết kế màn hình", "TODO", 0),
                task(67, "Thiết kế biểu đồ", "IN_PROGRESS", 0), task(60, "Dọn nhật ký", "DONE", 5), task(68, "Dọn nhật ký", "TODO", 1));
        when(tasks.getTasksByProject(2L, ME)).thenReturn(own);
        own.forEach(each -> when(tasks.getTaskDetails(each.id(), ME)).thenReturn(new TaskDetailDto(each.id(), 2L, each.title(), null,
                each.status(), "MEDIUM", 5, "Java", null, null, null, null, each.version(), "Asia/Ho_Chi_Minh")));
        when(projects.getProjectMembers(2L, ME)).thenReturn(List.of(new ProjectMemberDto(20L, "Khoa Nguyễn", "MEMBER", null, "Java"),
                new ProjectMemberDto(21L, "Thảo Mai", "MEMBER", null, "QA")));
        when(sprints.getSprintsByProject(2L, ME)).thenReturn(List.of(sprint(5, "Sprint 1", "COMPLETED"), sprint(6, "Sprint 2", "ACTIVE")));
        when(meetings.listMeetings(eq(2L), any(), anyInt(), eq(ME))).thenReturn(List.of(new MeetingListItemDto(
                9L, "Họp kế hoạch Sprint 2", "ENDED", null, null, null, null, ME, "Tôi", false, false, true, false)));
    }

    @AfterEach
    void signOut() {
        ToolExecutionContext.clear();
    }

    private String run(String tool, String arguments) {
        return registry.execute(ToolExecutionRequest.builder().id("1").name(tool).arguments(arguments).build());
    }

    private JsonNode json(String tool, String arguments) throws Exception {
        return JSON.readTree(run(tool, arguments));
    }

    @ParameterizedTest
    @ValueSource(strings = {"65", "#65", "TP-65", "task 65", "Viết báo cáo tuần", "viet bao cao tuan", "việc Viết báo cáo tuần", "báo cáo"})
    void aTaskMayBeNamedInAnyWayPeopleNameIt(String said) throws Exception {
        JsonNode card = json("assignTaskToMember", "{\"taskId\":\"" + said + "\",\"memberId\":\"Khoa\"}");

        assertThat(card.path("confirmationRequired").asBoolean()).isTrue();
        assertThat(card.path("arguments").path("taskId").asLong()).isEqualTo(65);
        assertThat(card.path("arguments").path("memberId").asLong()).isEqualTo(20);
        assertThat(card.path("arguments").path("expectedTaskVersion").asLong()).as("the version is not the model's business").isEqualTo(3);
        assertThat(card.path("summary").asText()).contains("Viết báo cáo tuần").contains("Khoa Nguyễn");
    }

    @Test
    void aModelCannotPickAnUnmentionedRecipientForARankedAssignment() throws Exception {
        ToolExecutionContext.set(new ToolExecutionContext.Context(ME, 11L, "Assign the ticket to the highest ranked person",
                List.of("assignTaskToMember", "assignTaskToMemberByName", "recommendAndAssignTask")));
        for (JsonNode result : List.of(
                json("assignTaskToMemberByName", "{\"taskId\":\"66\",\"memberName\":\"Thảo Mai\"}"),
                json("assignTaskToMember", "{\"taskId\":\"66\",\"memberId\":\"21\"}"))) {
            assertThat(result.path("notRun").asBoolean()).isTrue();
            assertThat(result.path("reason").asText()).contains("recommendAndAssignTask");
            assertThat(result.has("confirmationRequired")).isFalse();
        }

        CandidateScore winner = CandidateScore.builder().userId(20L).fullName("Khoa Nguyễn").rank(1).build();
        when(ranking.recommendCandidates(eq(2L), any(), anyInt(), eq(ME)))
                .thenReturn(AutoAssignmentResponse.builder().projectId(2L).candidates(List.of(winner)).build());
        JsonNode retry = json("recommendAndAssignTask", "{\"taskId\":\"66\"}");
        assertThat(retry.path("confirmationRequired").asBoolean()).isTrue();
        assertThat(retry.path("arguments").path("memberId").asLong()).isEqualTo(20);
        assertThat(retry.path("summary").asText()).contains("Khoa Nguyễn", "Thiết kế màn hình");
    }

    @Test
    void explicitlyNamedMemberStillGetsAConfirmation() throws Exception {
        ToolExecutionContext.set(new ToolExecutionContext.Context(ME, 11L, "Giao thiết kế màn hình cho Thao",
                List.of("assignTaskToMemberByName", "recommendAndAssignTask")));
        JsonNode result = json("assignTaskToMemberByName", "{\"taskId\":\"66\",\"memberName\":\"Thảo\"}");
        assertThat(result.path("confirmationRequired").asBoolean()).isTrue();
        assertThat(result.path("arguments").path("memberId").asLong()).isEqualTo(21);
    }

    @Test
    void aSingleSharedWordCannotJustifyAPersonTheModelInvented() throws Exception {
        ToolExecutionContext.set(new ToolExecutionContext.Context(ME, 11L, "Mai giao việc này cho ứng viên tốt nhất",
                List.of("assignTaskToMemberByName", "recommendAndAssignTask")));
        JsonNode result = json("assignTaskToMemberByName", "{\"taskId\":\"66\",\"memberName\":\"Thảo Mai\"}");
        assertThat(result.path("notRun").asBoolean()).isTrue();
    }

    @Test
    void aReadToolTakesNamesToo() {
        run("recommendTaskAssignmentCandidates", "{\"taskId\":\"Viết báo cáo tuần\"}");

        verify(ranking).recommendCandidates(eq(2L), any(), anyInt(), eq(ME), any(), any());
    }

    @Test
    void severalRecordsThatFitAreOfferedInsteadOfGuessed() throws Exception {
        JsonNode answer = json("deleteTask", "{\"taskId\":\"thiết kế\"}");

        assertThat(answer.path("notRun").asBoolean()).isTrue();
        assertThat(StreamSupport.stream(answer.path("options").spliterator(), false).map(option -> option.path("name").asText()))
                .containsExactly("Thiết kế màn hình", "Thiết kế biểu đồ");
        assertThat(answer.toString()).doesNotContain("confirmationRequired");
    }

    @Test
    void ofTwoRecordsWithOneNameTheOpenOneIsMeant() throws Exception {
        assertThat(json("deleteTask", "{\"taskId\":\"Dọn nhật ký\"}").path("arguments").path("taskId").asLong()).isEqualTo(68);
    }

    @Test
    void anUnknownNameIsSaidAndNothingRuns() throws Exception {
        JsonNode answer = json("deleteTask", "{\"taskId\":\"Mua cà phê\"}");

        assertThat(answer.path("notRun").asBoolean()).isTrue();
        assertThat(answer.path("options").isMissingNode()).isTrue();
    }

    /** People agree to what the card says. A number alone would hide that the wrong record was found. */
    @Test
    void everyProposalNamesTheRecordsItTouches() throws Exception {
        assertThat(json("deleteTask", "{\"taskId\":65}").path("summary").asText()).contains("Viết báo cáo tuần");
        assertThat(json("removeMember", "{\"targetUserId\":\"Thảo\"}").path("summary").asText()).contains("Thảo Mai").contains("Ứng dụng di động");
        assertThat(json("assignTaskToSprint", "{\"taskId\":\"báo cáo\",\"sprintId\":\"Sprint 2\"}").path("summary").asText())
                .contains("Viết báo cáo tuần").contains("Sprint 2");
    }

    @Test
    void theOnlyActiveProjectNeedNotBeNamed() throws Exception {
        assertThat(json("createTask", "{\"title\":\"Mua cà phê\"}").path("arguments").path("projectId").asLong()).isEqualTo(2);
        run("getProjectStatus", "{}");
        verify(projects).getProjectStatus(2L, ME);
    }

    @Test
    void withSeveralProjectsTheUserIsAskedByName() throws Exception {
        when(projects.getMyProjects(ME)).thenReturn(List.of(project(2, "Ứng dụng di động", "ACTIVE"), project(3, "Trang bán hàng", "ACTIVE")));

        JsonNode answer = json("getProjectStatus", "{}");
        assertThat(answer.path("options").toString()).contains("Ứng dụng di động").contains("Trang bán hàng");
        assertThat(answer.path("reason").asText()).as("\"Do I have anything overdue?\" means all of them").contains("\"all\"");
        run("getProjectStatus", "{\"projectId\":\"bán hàng\"}");
        verify(projects).getProjectStatus(3L, ME);
    }

    @Test
    void aVersionTheModelReadItselfIsKept() throws Exception {
        assertThat(json("deleteTask", "{\"taskId\":65,\"expectedTaskVersion\":1}").path("arguments").path("expectedTaskVersion").asLong()).isEqualTo(1);
    }

    @Test
    void aRecordOfSomebodyElseIsRefusedBeforeACardAppears() {
        when(tasks.getTaskDetails(99L, ME)).thenThrow(new BusinessException(403, "Not your task"));

        assertThat(run("deleteTask", "{\"taskId\":99}")).contains("Not your task").doesNotContain("confirmationRequired");
    }

    @Test
    void theToolFinderListsAndOpensTools() {
        assertThat(run("findTools", "{}")).contains("createTasksFromMeetingActionItems", "archiveProject");
        assertThat(run("findTools", "{\"names\":\"archiveProject, noSuchTool\"}")).contains("archiveProject").doesNotContain("noSuchTool");
    }

    /** One rule for every tool, also for those that will be added later. */
    @Test
    void noToolAsksTheModelForAnIdOrAVersionOnly() {
        for (ToolSpecification tool : registry.toolSpecifications()) {
            if (tool.parameters() == null || tool.parameters().properties() == null) {
                continue;
            }
            assertThat(tool.parameters().properties()).as(tool.name()).doesNotContainKey("expectedTaskVersion");
            assertThat(tool.parameters().required()).as(tool.name()).doesNotContain("expectedTaskVersion", "projectId");
            List.of("projectId", "taskId", "meetingId", "sprintId", "memberId", "assigneeId").stream()
                    .filter(tool.parameters().properties()::containsKey)
                    .forEach(name -> assertThat(tool.parameters().properties().get(name)).as(tool.name() + "." + name).isInstanceOf(JsonStringSchema.class));
            assertThat(String.valueOf(tool.description())).as(tool.name()).doesNotContain("expectedTaskVersion");
        }
    }

    private static ProjectOverviewDto project(long id, String name, String status) {
        return new ProjectOverviewDto(id, name, null, status, "MANAGER", null, null, null, "Asia/Ho_Chi_Minh");
    }

    private static TaskSummaryDto task(long id, String title, String status, long version) {
        return new TaskSummaryDto(id, 2L, null, null, title, null, status, "MEDIUM", 5, null, null, null, null, null, null, version, "Asia/Ho_Chi_Minh");
    }

    private static SprintSummaryDto sprint(long id, String name, String status) {
        return new SprintSummaryDto(id, 2L, name, null, status, null, null, "BALANCED", 0L);
    }
}
