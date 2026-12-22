package com.taskpilot.projects.analytics.dto;

import java.time.Instant;
import java.util.List;

public record VelocitySprintDto(
        Long sprintId,
        String sprintName,
        Instant closedAt,
        Integer acceptedDoneTasks,
        Integer legacyDoneTasks,
        Integer selfAttestedDoneTasks,
        Integer totalTasksAtClose,
        Integer carriedOverTotal,
        String coverageStatus,
        List<VelocityCorrectionDto> corrections
) {
}
