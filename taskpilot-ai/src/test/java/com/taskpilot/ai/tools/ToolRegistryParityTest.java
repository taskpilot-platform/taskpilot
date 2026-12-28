package com.taskpilot.ai.tools;

import com.taskpilot.ai.service.SmartRoutingService;
import com.taskpilot.ai.service.ToolCallingRegistryService;
import com.taskpilot.ai.service.ToolMeta;
import com.taskpilot.ai.service.ToolScope;
import com.taskpilot.ai.tools.domain.*;
import com.taskpilot.ai.tools.selection.ToolSelectionPolicy;
import dev.langchain4j.agent.tool.ToolSpecification;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class ToolRegistryParityTest {

    @SuppressWarnings("unchecked")
    @Test
    void everyDeclaredToolHasRegistryMetadataAndWorkflowMutationsRequireWriteIntent() {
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
        ToolCallingRegistryService registry = new ToolCallingRegistryService(
                tools, mock(SmartRoutingService.class), new ToolSelectionPolicy());
        registry.init();

        List<String> declared = registry.toolSpecifications().stream()
                .map(ToolSpecification::name)
                .toList();
        Map<String, ToolMeta> metadata = (Map<String, ToolMeta>) ReflectionTestUtils.getField(registry, "toolMetadataRegistry");

        assertThat(metadata).isNotNull();
        assertThat(metadata.keySet()).containsAll(declared);

        // Workflow mutation tools must stay non-essential and non-readOnly so read queries never offer them.
        ToolSelectionPolicy policy = new ToolSelectionPolicy();
        List<String> workflowTools = List.of(
                "submitTaskWork",
                "withdrawTaskSubmission",
                "reviewTaskSubmission",
                "reopenTask",
                "supersedeTaskEvaluation"
        );
        for (String name : workflowTools) {
            ToolMeta meta = metadata.get(name);
            assertThat(meta).as("Metadata for %s", name).isNotNull();
            assertThat(meta.essential()).as("%s must not be essential", name).isFalse();
            assertThat(meta.readOnly()).as("%s must not be readOnly", name).isFalse();
        }

        List<String> readSelection = policy.selectTools(
                "xem danh sach task trong du an",
                metadata,
                Set.of(ToolScope.TASK, ToolScope.PROJECT),
                false,
                false,
                1L
        );
        assertThat(readSelection).doesNotContainAnyElementsOf(workflowTools);
    }
}
