package com.taskpilot.users.profile.dto;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

public record UpdateUserPreferencesRequest(
        @NotNull Boolean inAppEnabled,
        @NotNull Boolean pushEnabled,
        @NotNull Boolean notifyChatMentions,
        @NotNull Boolean notifyChatReplies,
        @NotNull Boolean notifyMeetingStarted,
        @NotNull Boolean notifyTaskAssigned,
        @NotNull Boolean notifyTaskComments,
        @NotNull Boolean notifyDeadlines,
        @NotNull Boolean muteAllNotifications,
        @NotBlank @Pattern(regexp = "WEEK|WORK_WEEK|DAY|MONTH|AGENDA") String calendarDefaultView,
        @NotNull Integer calendarTimeScale,
        @NotNull Boolean chatEnterToSend,
        @NotNull Boolean soundEffectsEnabled) {

    @AssertTrue(message = "calendarTimeScale must be 30 or 60")
    public boolean isValidCalendarTimeScale() {
        return calendarTimeScale != null && (calendarTimeScale == 30 || calendarTimeScale == 60);
    }
}
