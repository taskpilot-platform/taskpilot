package com.taskpilot.projects.assignment.adapter.out;

import com.taskpilot.contracts.assignment.dto.OpenTaskDto;
import com.taskpilot.contracts.assignment.port.out.OpenTaskPort;
import com.taskpilot.contracts.skill.dto.SkillDto;
import com.taskpilot.contracts.skill.port.out.SkillPort;
import com.taskpilot.projects.common.entity.TaskEntity;
import com.taskpilot.projects.common.entity.TaskRequiredSkillEntity;
import com.taskpilot.projects.common.enums.TaskStatus;
import com.taskpilot.projects.common.repository.TaskRepository;
import com.taskpilot.projects.common.repository.TaskRequiredSkillRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Component
@RequiredArgsConstructor
public class OpenTaskAdapter implements OpenTaskPort {

    private final TaskRepository taskRepository;
    private final TaskRequiredSkillRepository taskRequiredSkillRepository;
    private final SkillPort skillPort;

    @Override
    @Transactional(readOnly = true)
    public List<OpenTaskDto> findUnassignedOpenTasks(Long projectId, int limit) {
        List<TaskEntity> tasks = taskRepository.findUnassignedOpenWithRequiredSkills(
                projectId, TaskStatus.DONE, PageRequest.of(0, limit));
        if (tasks.isEmpty()) {
            return List.of();
        }
        List<TaskRequiredSkillEntity> required = taskRequiredSkillRepository.findByTaskIdIn(
                tasks.stream().map(TaskEntity::getId).toList());
        Map<Long, String> names = skillPort.findByIds(
                        required.stream().map(TaskRequiredSkillEntity::getSkillId).collect(Collectors.toSet())).stream()
                .collect(Collectors.toMap(SkillDto::id, SkillDto::name));
        Map<Long, List<String>> namesByTask = required.stream()
                .filter(r -> names.containsKey(r.getSkillId()))
                .collect(Collectors.groupingBy(TaskRequiredSkillEntity::getTaskId, Collectors.collectingAndThen(
                        Collectors.toList(), rows -> rows.stream().map(r -> names.get(r.getSkillId())).sorted().toList())));
        return tasks.stream()
                .filter(task -> namesByTask.containsKey(task.getId()))
                .map(task -> new OpenTaskDto(task.getId(), task.getTitle(), namesByTask.get(task.getId())))
                .toList();
    }
}
