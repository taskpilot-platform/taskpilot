package com.taskpilot.ai.tools;

import com.taskpilot.ai.service.AiToolAccessPolicy;
import com.taskpilot.ai.service.SmartRoutingService;
import com.taskpilot.ai.service.ToolCallingRegistryService;
import com.taskpilot.ai.service.ToolMeta;
import com.taskpilot.ai.service.ToolScope;
import com.taskpilot.ai.tools.domain.*;
import com.taskpilot.ai.tools.selection.ToolSelectionPolicy;
import dev.langchain4j.agent.tool.ToolSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class ToolRegistryParityTest {

    private static final Set<String> MUTATION_TOOLS = Set.of(
            "createProject", "updateProject", "patchProject", "archiveProject", "restoreProject", "deleteProject",
            "joinProject", "leaveProject", "createProjectLabel", "deleteProjectLabel",
            "createTask", "createSuccessorTask", "submitTaskWork", "withdrawTaskSubmission",
            "reviewTaskSubmission", "reopenTask", "supersedeTaskEvaluation",
            "updateTask", "patchTask", "updateTaskStatus", "deleteTask", "moveTaskKanban",
            "createSprint", "updateSprint", "patchSprint", "deleteSprint", "startSprint", "completeSprint", "assignTaskToSprint",
            "createTaskComment", "updateTaskComment", "patchTaskComment", "deleteTaskComment",
            "markNotificationRead", "markAllNotificationsRead",
            "updateMemberRole", "removeMember",
            "createSystemSkill", "patchSystemSkill", "deleteSystemSkill",
            "addMySkill", "patchMySkill", "deleteMySkill",
            "updateTaskRequiredSkills", "assignTaskToMember", "assignTaskToMemberByName", "recommendAndAssignTask",
            "confirmPendingAction", "cancelPendingAction",
            "sendChannelAnnouncement",
            "scheduleMeeting", "createTasksFromMeetingActionItems"
    );

    private static final Set<String> READ_ONLY_TOOLS = Set.of(
            "queryProjects", "getProjectStatus", "getProjectLabels", "getUpcomingProjects", "findProjectsDue",
            "searchProjectKnowledge",
            "getTaskDetails", "queryTasks", "getSubtasks",
            "getSprintsByProject", "getSprintBacklog", "getSprintBoard",
            "getMyTaskComments", "getTaskComments",
            "getMyNotifications", "getUnreadNotificationCount",
            "queryProjectMembers", "getMemberWorkload", "getMemberWorkloadByMemberId",
            "searchSystemSkills", "getMySkills",
            "recommendAssignmentCandidates", "recommendTaskAssignmentCandidates",
            "smartQuery",
            "listProjectFiles", "getProjectFileDetails", "searchProjectFiles", "getProjectFileLink",
            "getChannelMessages", "searchChatMessages",
            "listProjectMeetings", "getMeetingDetails", "summarizeMeeting"
    );

    private ToolCallingRegistryService createRegistryWithRealRouting() {
        TaskPilotAiTools tools = new TaskPilotAiTools(
                mock(ProjectAiTools.class),
                mock(TaskAiTools.class),
                mock(SprintAiTools.class),
                mock(CommentAiTools.class),
                mock(NotificationAiTools.class),
                mock(SkillAiTools.class),
                mock(AhpAssignmentAiTools.class),
                mock(SystemAiTools.class),
                mock(KnowledgeAiTools.class),
                mock(FileAiTools.class),
                mock(ChatAiTools.class),
                mock(MeetingAiTools.class)
        );
        SmartRoutingService realRouting = new SmartRoutingService(
                null, null, null, null, null, null, null, null,
                null, null,
                null, null, null, null, null, null, null, null, null, null, null,
                null, null, null,
                null, null, null, null
        );
        ToolCallingRegistryService registry = new ToolCallingRegistryService(
                tools, realRouting, new ToolSelectionPolicy());
        registry.init();
        return registry;
    }

    @SuppressWarnings("unchecked")
    @Test
    void everyDeclaredToolHasExactReadWriteClassificationAndWorkflowMutationsRequireWriteIntent() {
        ToolCallingRegistryService registry = createRegistryWithRealRouting();

        List<String> declared = registry.toolSpecifications().stream()
                .map(ToolSpecification::name)
                .toList();
        Map<String, ToolMeta> metadata = (Map<String, ToolMeta>) ReflectionTestUtils.getField(registry, "toolMetadataRegistry");

        assertThat(metadata).isNotNull();
        assertThat(metadata.keySet()).containsAll(declared);
        // Partition covers every declared tool without gaps or overlaps.
        assertThat(MUTATION_TOOLS).doesNotContainAnyElementsOf(READ_ONLY_TOOLS);
        assertThat(metadata.keySet()).containsExactlyInAnyOrderElementsOf(
                new java.util.HashSet<>(java.util.stream.Stream.concat(MUTATION_TOOLS.stream(), READ_ONLY_TOOLS.stream()).toList()));

        AiToolAccessPolicy policyProbe = new AiToolAccessPolicy(null, null, null, null);
        for (String name : MUTATION_TOOLS) {
            ToolMeta meta = metadata.get(name);
            assertThat(meta.readOnly()).as("Mutation tool %s must not be readOnly", name).isFalse();
            assertThat(meta.cacheable()).as("Mutation tool %s must not be cacheable", name).isFalse();
            assertThat(policyProbe.cacheable(name)).as("Runtime cache allowlist must exclude mutation %s", name).isFalse();
        }
        for (String name : READ_ONLY_TOOLS) {
            ToolMeta meta = metadata.get(name);
            assertThat(meta.readOnly()).as("Read-only tool %s must stay readOnly", name).isTrue();
        }

        List<String> workflowTools = List.of(
                "submitTaskWork",
                "withdrawTaskSubmission",
                "reviewTaskSubmission",
                "reopenTask",
                "supersedeTaskEvaluation"
        );
        for (String name : workflowTools) {
            assertThat(metadata.get(name).essential()).as("%s must not be essential", name).isFalse();
        }

        List<String> readSelection = new ToolSelectionPolicy().selectTools(
                "xem danh sach task trong du an",
                metadata,
                Set.of(ToolScope.TASK, ToolScope.PROJECT),
                false,
                false,
                1L
        );
        assertThat(readSelection).doesNotContainAnyElementsOf(workflowTools);
    }

    @Test
    void naturalVietnameseAndWorkflowPhrasesSelectExpectedToolsThroughRealRouting() {
        ToolCallingRegistryService registry = createRegistryWithRealRouting();
        SmartRoutingService routing = (SmartRoutingService) ReflectionTestUtils.getField(registry, "smartRoutingService");

        Map<String, String> positiveCases = Map.ofEntries(
                Map.entry("Self attest task 42", "reviewTaskSubmission"),
                Map.entry("duyệt bài task 42", "reviewTaskSubmission"),
                Map.entry("chấm điểm task 42", "reviewTaskSubmission"),
                Map.entry("gửi duyệt bài này", "submitTaskWork"),
                Map.entry("nộp bài giúp tôi", "submitTaskWork"),
                Map.entry("rút bài nộp task 42", "withdrawTaskSubmission"),
                Map.entry("hủy nộp task 42", "withdrawTaskSubmission"),
                Map.entry("mở lại task 42", "reopenTask"),
                Map.entry("sửa đánh giá task 42", "supersedeTaskEvaluation"),
                Map.entry("lập giùm tôi 1 cái project", "createProject"),
                Map.entry("xóa cái dự án này đi", "deleteProject"),
                Map.entry("Tạo task viết hướng dẫn cài đặt", "createTask"),
                Map.entry("Tạo dự án Cách Mạng", "createProject"),
                Map.entry("Tạo task tên 'Hướng dẫn tạo tài khoản' trong dự án 1", "createTask")
        );

        positiveCases.forEach((phrase, expectedTool) -> {
            assertThat(routing.isWriteIntent(phrase))
                    .as("isWriteIntent(raw) should be true for: %s", phrase)
                    .isTrue();
            for (boolean expanded : List.of(false, true)) {
                List<String> selected = registry.selectToolNames(phrase, expanded ? 40 : 30, expanded);
                assertThat(selected)
                        .as("selectToolNames(%s, expanded=%s) should include %s", phrase, expanded, expectedTool)
                        .contains(expectedTool);
                assertThat(selected.size()).isLessThanOrEqualTo(
                        expanded ? ToolSelectionPolicy.EXPANDED_MAX_TOOLS : ToolSelectionPolicy.DEFAULT_MAX_TOOLS);
                // Confirmation/cancel controls must always remain available for HITL safety.
                assertThat(selected).contains("confirmPendingAction", "cancelPendingAction");
            }
        });
    }

    @ParameterizedTest(name = "[{index}] {0} -> {1}")
    @CsvSource(delimiter = '|', value = {
            "Tạo task tên 'JWT là gì' trong dự án 1 | createTask",
            "Tạo task tên \"JWT là gì\" trong dự án 1 | createTask",
            "Tạo task tên 'Không xóa dữ liệu khách hàng' trong dự án 1 | createTask",
            "Tạo task tên 'Hướng dẫn tạo tài khoản' trong dự án 1 | createTask",
            "Tạo task tên 'Tạo task như thế nào?' trong dự án 1 | createTask",
            "Tạo task tên 'Don't delete customer data' trong dự án 1 | createTask",
            "Tạo dự án tên 'Có nên xóa dự án không?' | createProject",
            "Đổi tên task 5 thành 'JWT là gì' | patchTask",
            "Đổi tên task 5 thành 'Không xóa dữ liệu khách hàng' | patchTask",
            "Đổi tên dự án 1 thành 'Hướng dẫn tạo tài khoản' | patchProject"
    })
    void guardWordsInsideQuotedCommandTitleDoNotVetoCreateOrRenameIntent(String phrase, String expectedTool) {
        ToolCallingRegistryService registry = createRegistryWithRealRouting();
        SmartRoutingService routing = (SmartRoutingService) ReflectionTestUtils.getField(registry, "smartRoutingService");

        assertThat(routing.isWriteIntent(phrase))
                .as("isWriteIntent(raw) should be true for quoted title command: %s", phrase)
                .isTrue();

        for (boolean expanded : List.of(false, true)) {
            List<String> selected = registry.selectToolNames(phrase, expanded ? 40 : 30, expanded);
            assertThat(selected)
                    .as("selectToolNames(%s, expanded=%s) should include %s", phrase, expanded, expectedTool)
                    .contains(expectedTool)
                    .contains("confirmPendingAction", "cancelPendingAction");
            assertThat(selected.size()).isLessThanOrEqualTo(
                    expanded ? ToolSelectionPolicy.EXPANDED_MAX_TOOLS : ToolSelectionPolicy.DEFAULT_MAX_TOOLS);
        }
    }

    @Test
    void quotedTitleKeywordsDoNotPolluteScopeDetectionOrPushWrongMutationTools() {
        ToolCallingRegistryService registry = createRegistryWithRealRouting();
        SmartRoutingService routing = (SmartRoutingService) ReflectionTestUtils.getField(registry, "smartRoutingService");

        String phrase = "Tạo task tên 'Không xóa file họp sprint và tài liệu' trong dự án 1";
        assertThat(routing.detectScopes(phrase))
                .containsExactlyInAnyOrder(ToolScope.TASK, ToolScope.PROJECT);
        assertThat(routing.isWriteIntent(phrase)).isTrue();

        for (boolean expanded : List.of(false, true)) {
            List<String> selected = registry.selectToolNames(phrase, expanded ? 40 : 30, expanded);
            assertThat(selected)
                    .contains("createTask", "confirmPendingAction", "cancelPendingAction")
                    .doesNotContain("scheduleMeeting", "searchProjectKnowledge", "deleteTask", "deleteProject");
        }
    }

    @Test
    void unquotedOrLossyNormalizedAmbiguousGuardWordsFailClosed() {
        ToolCallingRegistryService registry = createRegistryWithRealRouting();
        SmartRoutingService routing = (SmartRoutingService) ReflectionTestUtils.getField(registry, "smartRoutingService");

        // Unquoted or pre-normalized inputs that lost quote boundaries cannot safely distinguish
        // a literal title from an outer question/negation, so they must fail closed (read-only / ask to clarify).
        List<String> ambiguousCases = List.of(
                "Tạo task tên JWT là gì trong dự án 1",
                "Tạo task tên Không xóa dữ liệu khách hàng trong dự án 1",
                routing.normalize("Tạo task tên 'demo' như thế nào?"),
                routing.normalize("Tạo task tên 'demo' nhưng đừng xóa dự án"),
                routing.normalize("Tạo task tên 'JWT là gì' trong dự án 1")
        );

        Set<String> disallowedMutations = MUTATION_TOOLS.stream()
                .filter(name -> !name.equals("confirmPendingAction") && !name.equals("cancelPendingAction"))
                .collect(java.util.stream.Collectors.toSet());

        for (String phrase : ambiguousCases) {
            assertThat(routing.isWriteIntent(phrase))
                    .as("Ambiguous/lossy input must fail closed: %s", phrase)
                    .isFalse();
            for (boolean expanded : List.of(false, true)) {
                List<String> selected = registry.selectToolNames(phrase, expanded ? 40 : 30, expanded);
                assertThat(selected)
                        .as("Ambiguous/lossy input '%s' (expanded=%s) must not offer mutation tools", phrase, expanded)
                        .doesNotContainAnyElementsOf(disallowedMutations);
            }
        }
    }

    @Test
    void falsePositivesNegationsExamplesAndMixedQueriesStayReadOnly() {
        ToolCallingRegistryService registry = createRegistryWithRealRouting();
        SmartRoutingService routing = (SmartRoutingService) ReflectionTestUtils.getField(registry, "smartRoutingService");

        List<String> nonWriteCases = List.of(
                "tìm người phù hợp cho task 42",
                "xem tin nhắn gần đây trong dự án 3",
                "danh sách nhân viên của dự án 3",
                "xem danh sách task chưa được giao",
                "đừng xóa dự án này",
                "không tạo project mới",
                "chưa cần sửa task 42",
                "cho ví dụ tạo project",
                "hướng dẫn xóa dự án",
                "cách tạo dự án là gì",
                "có nên xóa dự án không",
                "quy trình duyệt task là gì",
                "đừng tạo project, chỉ liệt kê danh sách dự án thôi",
                "liệt kê task và giải thích cách xóa dự án",
                "Hướng dẫn tôi cách tạo task",
                "Hướng dẫn cách tạo task",
                "Hướng dẫn tôi cách tạo tài khoản",
                "Cho ví dụ tạo dự án",
                "Cho ví dụ tạo task",
                "Tạo task như thế nào?",
                "JWT là gì?",
                "Có nên xóa dự án không?",
                "Đừng tạo task",
                "Don't delete project 1",
                "Tạo task tên demo như thế nào?",
                "Tạo task tên demo nhưng đừng xóa dự án",
                "Tạo task tên 'demo' như thế nào?",
                "Tạo task tên 'demo' nhưng đừng xóa dự án",
                "Tạo task tên 'JWT là gì' như thế nào?",
                "Đừng tạo task tên 'JWT là gì'",
                "Tạo task tên 'JWT là gì' nhưng đừng xóa dự án",
                "tôi muốn hỏi cách tạo task",
                "bạn nói rõ hướng dẫn xóa dự án"
        );

        Set<String> disallowedMutations = MUTATION_TOOLS.stream()
                .filter(name -> !name.equals("confirmPendingAction") && !name.equals("cancelPendingAction"))
                .collect(java.util.stream.Collectors.toSet());

        for (String phrase : nonWriteCases) {
            assertThat(routing.isWriteIntent(phrase))
                    .as("isWriteIntent(raw) must stay false for: %s", phrase)
                    .isFalse();
            for (boolean expanded : List.of(false, true)) {
                List<String> selected = registry.selectToolNames(phrase, expanded ? 40 : 30, expanded);
                assertThat(selected)
                        .as("non-write phrase '%s' (expanded=%s) must not offer any mutation tool", phrase, expanded)
                        .doesNotContainAnyElementsOf(disallowedMutations)
                        .contains("confirmPendingAction", "cancelPendingAction");
                assertThat(selected.size()).isLessThanOrEqualTo(
                        expanded ? ToolSelectionPolicy.EXPANDED_MAX_TOOLS : ToolSelectionPolicy.DEFAULT_MAX_TOOLS);
            }
        }
    }

    @Test
    void selectToolNamesHonorsSmallerExplicitMaxAndCapsLargeRequestsAtPolicyLimit() {
        ToolCallingRegistryService registry = createRegistryWithRealRouting();
        String query = "xem danh sách task và file trong dự án 3";

        assertThat(registry.selectToolNames(query, 5, false).size()).isLessThanOrEqualTo(5);
        assertThat(registry.selectToolNames(query, 30, false).size()).isLessThanOrEqualTo(ToolSelectionPolicy.DEFAULT_MAX_TOOLS);
        assertThat(registry.selectToolNames(query, 40, true).size()).isLessThanOrEqualTo(ToolSelectionPolicy.EXPANDED_MAX_TOOLS);
    }
}
