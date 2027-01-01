package com.taskpilot.ai.tools.domain;

import com.taskpilot.ai.dto.ConfirmationRequiredDto;
import com.taskpilot.ai.service.AiToolAccessPolicy;
import com.taskpilot.ai.service.AutoAssignmentService;
import com.taskpilot.ai.service.PendingAiActionService;
import com.taskpilot.ai.tools.ToolExecutionContext;
import com.taskpilot.contracts.aiquery.dto.ProjectMemberDto;
import com.taskpilot.contracts.aiquery.dto.TaskDetailDto;
import com.taskpilot.contracts.aiquery.port.out.MemberAnalyticsPort;
import com.taskpilot.contracts.aiquery.port.out.ProjectInsightsPort;
import com.taskpilot.contracts.aiquery.port.out.TaskCommandPort;
import com.taskpilot.contracts.assignment.port.out.ProjectMemberPort;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The card is all a person sees before agreeing: it has to say which task goes to whom. */
class AssignmentCardTextTest {

    private static final long TASK = 20211L;
    private static final long PROJECT = 2027L;

    private final TaskCommandPort tasks = mock(TaskCommandPort.class);
    private final ProjectInsightsPort projects = mock(ProjectInsightsPort.class);
    private final AhpAssignmentAiTools tools = new AhpAssignmentAiTools(mock(AutoAssignmentService.class), mock(ProjectMemberPort.class),
            projects, mock(MemberAnalyticsPort.class), tasks, new PendingAiActionService(mock(AiToolAccessPolicy.class)), null);

    @BeforeEach
    void signedInManagerWithOneTask() {
        ToolExecutionContext.set(new ToolExecutionContext.Context(100L, 200L, "test"));
        when(tasks.getTaskDetails(TASK, 100L)).thenReturn(new TaskDetailDto(TASK, PROJECT, "Thêm API xuất báo cáo tuần", null, "TODO",
                "MEDIUM", 5, "Java", null, null, null, null, 0L, "Asia/Ho_Chi_Minh"));
        when(projects.getProjectMembers(PROJECT, 100L)).thenReturn(List.of(
                new ProjectMemberDto(20005L, "Khoa Nguyễn", "MEMBER", null, "Java"), new ProjectMemberDto(20009L, "Thảo Mai", "MEMBER", null, "Java")));
    }

    @AfterEach
    void signOut() {
        ToolExecutionContext.clear();
    }

    private static String summary(Object card) {
        return ((ConfirmationRequiredDto) card).summary();
    }

    @Test
    void namesTheTaskAndThePersonWhetherTheModelSentANameOrAnId() {
        String expected = "Giao việc \"Thêm API xuất báo cáo tuần\" (#20211) cho Khoa Nguyễn";

        assertThat(summary(tools.assignTaskToMemberByName("20211", "Khoa", null, 0L))).isEqualTo(expected);
        assertThat(summary(tools.assignTaskToMember("20211", "20005", null, 0L))).isEqualTo(expected);
    }

    @Test
    void fallsBackToTheNumberForSomebodyOutsideTheProject() {
        assertThat(summary(tools.assignTaskToMember("20211", "7", null, 0L))).endsWith("cho thành viên #7");
    }
}
