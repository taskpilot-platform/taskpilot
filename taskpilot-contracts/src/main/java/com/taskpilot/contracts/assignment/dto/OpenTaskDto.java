package com.taskpilot.contracts.assignment.dto;

import java.util.List;

/** An unassigned task that still needs somebody, with the names of its required skills. */
public record OpenTaskDto(Long taskId, String title, List<String> requiredSkills) {
}
