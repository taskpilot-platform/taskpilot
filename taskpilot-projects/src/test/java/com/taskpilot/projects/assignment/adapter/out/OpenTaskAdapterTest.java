package com.taskpilot.projects.assignment.adapter.out;

import com.taskpilot.contracts.assignment.dto.OpenTaskDto;
import com.taskpilot.contracts.skill.dto.SkillDto;
import com.taskpilot.contracts.skill.port.out.SkillPort;
import com.taskpilot.projects.common.entity.TaskEntity;
import com.taskpilot.projects.common.entity.TaskRequiredSkillEntity;
import com.taskpilot.projects.common.enums.TaskStatus;
import com.taskpilot.projects.common.repository.TaskRepository;
import com.taskpilot.projects.common.repository.TaskRequiredSkillRepository;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class OpenTaskAdapterTest {

    private final TaskRepository tasks = mock(TaskRepository.class);
    private final TaskRequiredSkillRepository requiredSkills = mock(TaskRequiredSkillRepository.class);
    private final SkillPort skills = mock(SkillPort.class);
    private final OpenTaskAdapter adapter = new OpenTaskAdapter(tasks, requiredSkills, skills);

    @Test
    void namesTheRequiredSkillsAndKeepsTheOrderOfTheQuery() {
        when(tasks.findUnassignedOpenWithRequiredSkills(7L, TaskStatus.DONE, PageRequest.of(0, 2)))
                .thenReturn(List.of(task(12L, "Export report"), task(11L, "Nightly backup")));
        when(requiredSkills.findByTaskIdIn(List.of(12L, 11L)))
                .thenReturn(List.of(requires(11L, 9L), requires(12L, 1L), requires(11L, 5L)));
        when(skills.findByIds(Set.of(1L, 5L, 9L))).thenReturn(List.of(
                new SkillDto(1L, "Java", null), new SkillDto(5L, "PostgreSQL", null), new SkillDto(9L, "Docker", null)));

        assertThat(adapter.findUnassignedOpenTasks(7L, 2)).containsExactly(
                new OpenTaskDto(12L, "Export report", List.of("Java")),
                new OpenTaskDto(11L, "Nightly backup", List.of("Docker", "PostgreSQL")));
    }

    @Test
    void leavesOutATaskWhoseSkillsNoLongerExist() {
        when(tasks.findUnassignedOpenWithRequiredSkills(any(), any(), any())).thenReturn(List.of(task(12L, "Export report")));
        when(requiredSkills.findByTaskIdIn(any())).thenReturn(List.of(requires(12L, 99L)));
        when(skills.findByIds(any())).thenReturn(List.of());

        assertThat(adapter.findUnassignedOpenTasks(7L, 20)).isEmpty();
    }

    @Test
    void asksNothingElseWhenThereIsNoOpenTask() {
        when(tasks.findUnassignedOpenWithRequiredSkills(any(), any(), any())).thenReturn(List.of());

        assertThat(adapter.findUnassignedOpenTasks(7L, 20)).isEmpty();
        verifyNoInteractions(requiredSkills, skills);
    }

    private static TaskEntity task(long id, String title) {
        return TaskEntity.builder().id(id).projectId(7L).title(title).build();
    }

    private static TaskRequiredSkillEntity requires(long taskId, long skillId) {
        return TaskRequiredSkillEntity.builder().taskId(taskId).skillId(skillId).build();
    }
}
