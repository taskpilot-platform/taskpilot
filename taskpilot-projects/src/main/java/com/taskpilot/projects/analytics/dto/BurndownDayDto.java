package com.taskpilot.projects.analytics.dto;

import java.time.LocalDate;

public record BurndownDayDto(
        LocalDate date,
        Integer scopeTasks,
        Integer remainingTasks,
        Integer acceptedDoneTasks,
        Integer legacyDoneTasks,
        Integer selfAttestedDoneTasks
) {
}
