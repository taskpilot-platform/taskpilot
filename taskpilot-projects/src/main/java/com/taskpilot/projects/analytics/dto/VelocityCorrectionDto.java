package com.taskpilot.projects.analytics.dto;

import java.time.Instant;

public record VelocityCorrectionDto(
        Long id,
        Long taskId,
        String correctionType,
        String reason,
        Instant occurredAt,
        Long actorUserId
) {
}
