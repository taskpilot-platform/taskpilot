package com.taskpilot.projects.analytics.dto;

import java.util.List;

public record VelocityResponse(
        Long projectId,
        String unit,
        String zone,
        CoverageDto coverage,
        List<VelocitySprintDto> sprints
) {
}
