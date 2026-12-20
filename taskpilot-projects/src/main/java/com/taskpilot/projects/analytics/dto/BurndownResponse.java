package com.taskpilot.projects.analytics.dto;

import java.time.LocalDate;
import java.util.List;

public record BurndownResponse(
        Long projectId,
        Long sprintId,
        String unit,
        String zone,
        LocalDate from,
        LocalDate to,
        CoverageDto coverage,
        List<BurndownDayDto> days
) {
}
