package com.taskpilot.projects.analytics.dto;

import java.time.Instant;
import java.util.List;

public record CoverageDto(
        String status,
        Instant availableSince,
        String source,
        List<String> gaps
) {
}
