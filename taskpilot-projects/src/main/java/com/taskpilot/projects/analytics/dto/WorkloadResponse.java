package com.taskpilot.projects.analytics.dto;

import com.taskpilot.contracts.aiquery.dto.MemberWorkloadDto;
import java.time.Instant;
import java.util.List;

public record WorkloadResponse(
        Long projectId,
        Instant asOf,
        String source,
        String note,
        int unassignedOpenTasks,
        int unassignedOverdueTasks,
        List<MemberWorkloadDto> members
) {
}
