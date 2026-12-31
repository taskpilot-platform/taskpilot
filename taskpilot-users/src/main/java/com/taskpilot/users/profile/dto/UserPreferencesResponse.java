package com.taskpilot.users.profile.dto;

import com.taskpilot.users.common.entity.UserPreferencesEntity;

import java.time.Instant;

public record UserPreferencesResponse(
        boolean inAppEnabled,
        boolean pushEnabled,
        boolean notifyChatMentions,
        boolean notifyChatReplies,
        boolean notifyMeetingStarted,
        boolean notifyTaskAssigned,
        boolean notifyTaskComments,
        boolean notifyDeadlines,
        boolean muteAllNotifications,
        String calendarDefaultView,
        int calendarTimeScale,
        boolean chatEnterToSend,
        boolean soundEffectsEnabled,
        Instant updatedAt) {

    public static UserPreferencesResponse defaults() {
        return new UserPreferencesResponse(
                true, true, true, true, true, true, true, true, false,
                "AGENDA", 60, true, true, null);
    }

    public static UserPreferencesResponse fromEntity(UserPreferencesEntity e) {
        return new UserPreferencesResponse(
                Boolean.TRUE.equals(e.getInAppEnabled()),
                Boolean.TRUE.equals(e.getPushEnabled()),
                Boolean.TRUE.equals(e.getNotifyChatMentions()),
                Boolean.TRUE.equals(e.getNotifyChatReplies()),
                Boolean.TRUE.equals(e.getNotifyMeetingStarted()),
                Boolean.TRUE.equals(e.getNotifyTaskAssigned()),
                Boolean.TRUE.equals(e.getNotifyTaskComments()),
                Boolean.TRUE.equals(e.getNotifyDeadlines()),
                Boolean.TRUE.equals(e.getMuteAllNotifications()),
                e.getCalendarDefaultView() != null ? e.getCalendarDefaultView() : "AGENDA",
                e.getCalendarTimeScale() != null ? e.getCalendarTimeScale() : 60,
                Boolean.TRUE.equals(e.getChatEnterToSend()),
                Boolean.TRUE.equals(e.getSoundEffectsEnabled()),
                e.getUpdatedAt());
    }
}
