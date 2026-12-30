package com.taskpilot.ai.tools.domain;

import com.taskpilot.ai.service.SmartQueryService;
import com.taskpilot.ai.tools.ToolExecutionContext;
import com.taskpilot.contracts.aiquery.dto.ProjectOverviewDto;
import com.taskpilot.contracts.aiquery.dto.SmartQueryResponseDto;
import com.taskpilot.contracts.aiquery.dto.TaskSummaryDto;
import com.taskpilot.contracts.aiquery.port.out.ProjectInsightsPort;
import com.taskpilot.contracts.aiquery.port.out.TaskCommandPort;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** User 7 takes part in two projects. The only overdue task, 21, is their own and belongs to project 2. */
class TaskAiToolsQueryFilterTest {

    private static final long USER = 7L;

    private final ProjectInsightsPort projects = mock(ProjectInsightsPort.class);
    private final TaskCommandPort tasks = mock(TaskCommandPort.class);
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-30T03:00:00Z"), ZoneOffset.UTC);
    private final TaskAiTools tool = new TaskAiTools(tasks, projects, null, clock);

    private static ProjectOverviewDto project(long id, String name) {
        return new ProjectOverviewDto(id, name, "", "ACTIVE", "MEMBER", null, null, null, "Asia/Ho_Chi_Minh");
    }

    private static TaskSummaryDto task(long id, long projectId, long assigneeId, String due) {
        return new TaskSummaryDto(id, projectId, null, null, "Task " + id, "", "IN_PROGRESS", "HIGH", 5, assigneeId,
                null, null, due, null, null, 1L, "Asia/Ho_Chi_Minh");
    }

    @BeforeEach
    void setUp() {
        ToolExecutionContext.set(new ToolExecutionContext.Context(USER, 1L, "question"));
        when(projects.getMyProjects(USER)).thenReturn(List.of(project(1, "Website"), project(2, "Mobile app")));
        when(tasks.getTasksByProject(1L, USER)).thenReturn(List.of(task(11, 1, USER, "2099-01-01")));
        when(tasks.getTasksByProject(2L, USER)).thenReturn(List.of(task(21, 2, USER, "2026-12-01"), task(22, 2, 8, "2099-01-01")));
    }

    @AfterEach
    void tearDown() {
        ToolExecutionContext.clear();
    }

    private Object query(String projectId, String assigneeId, Boolean overdue) {
        return tool.queryTasks(projectId, assigneeId, null, overdue, null, null, null, null, null, null);
    }

    private static List<Long> ids(Object rows) {
        return ((List<?>) rows).stream().map(row -> ((TaskAiTools.AiQueryTaskDto) row).id()).toList();
    }

    @ParameterizedTest
    @ValueSource(strings = {"me", "ME", "7", " 7 "})
    void ownTasksAreFoundByMeAsWellAsById(String assignee) {
        assertThat(ids(query("2", assignee, true))).containsExactly(21L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null"})
    void noAssigneeMeansEveryone(String assignee) {
        assertThat(ids(query("2", assignee, null))).containsExactly(21L, 22L);
    }

    @Test
    void aNameIsReportedInsteadOfFindingNothing() {
        assertThatThrownBy(() -> query("2", "Minh", null))
                .hasMessageContaining("assigneeId").hasMessageContaining("Minh").hasMessageContaining("queryProjectMembers");
    }

    @ParameterizedTest
    @ValueSource(strings = {"all", "Mobile app"})
    void onlyOneProjectCanBeAskedForByItsId(String projectId) {
        assertThatThrownBy(() -> query(projectId, "me", true))
                .hasMessageContaining("projectId").hasMessageContaining("smartQuery").hasMessageContaining("queryProjects");
        verify(tasks, never()).getTasksByProject(any(), any());
    }

    @Test
    void bothToolsFindTheSameOverdueTask() {
        SystemAiTools smart = new SystemAiTools(null, new SmartQueryService(projects, tasks, null, null, null, null, null, clock));
        Map<String, Object> step = new HashMap<>(Map.of("key", "t", "entity", "tasks",
                "filters", new HashMap<>(Map.of("projectId", "all", "assigneeId", "me", "isOverdue", true))));

        var response = (SmartQueryResponseDto) smart.smartQuery(List.of(new HashMap<>(Map.of("steps", List.of(step)))));

        assertThat((List<?>) response.results().get("t")).singleElement()
                .satisfies(row -> assertThat(((Map<?, ?>) row).get("id")).isEqualTo(21L));
        assertThat(ids(query("2", "me", true))).containsExactly(21L);
    }
}
