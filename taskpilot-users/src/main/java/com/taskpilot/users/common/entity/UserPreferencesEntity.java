package com.taskpilot.users.common.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

@Entity
@Table(name = "user_preferences")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UserPreferencesEntity {

    @Id
    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Builder.Default
    @Column(name = "in_app_enabled", nullable = false)
    private Boolean inAppEnabled = Boolean.TRUE;

    @Builder.Default
    @Column(name = "push_enabled", nullable = false)
    private Boolean pushEnabled = Boolean.TRUE;

    @Builder.Default
    @Column(name = "notify_chat_mentions", nullable = false)
    private Boolean notifyChatMentions = Boolean.TRUE;

    @Builder.Default
    @Column(name = "notify_chat_replies", nullable = false)
    private Boolean notifyChatReplies = Boolean.TRUE;

    @Builder.Default
    @Column(name = "notify_meeting_started", nullable = false)
    private Boolean notifyMeetingStarted = Boolean.TRUE;

    @Builder.Default
    @Column(name = "notify_task_assigned", nullable = false)
    private Boolean notifyTaskAssigned = Boolean.TRUE;

    @Builder.Default
    @Column(name = "notify_task_comments", nullable = false)
    private Boolean notifyTaskComments = Boolean.TRUE;

    @Builder.Default
    @Column(name = "notify_deadlines", nullable = false)
    private Boolean notifyDeadlines = Boolean.TRUE;

    @Builder.Default
    @Column(name = "mute_all_notifications", nullable = false)
    private Boolean muteAllNotifications = Boolean.FALSE;

    @Builder.Default
    @Column(name = "calendar_default_view", nullable = false, length = 16)
    private String calendarDefaultView = "AGENDA";

    @Builder.Default
    @Column(name = "calendar_time_scale", nullable = false)
    private Integer calendarTimeScale = 60;

    @Builder.Default
    @Column(name = "chat_enter_to_send", nullable = false)
    private Boolean chatEnterToSend = Boolean.TRUE;

    @Builder.Default
    @Column(name = "sound_effects_enabled", nullable = false)
    private Boolean soundEffectsEnabled = Boolean.TRUE;

    @Builder.Default
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();
}
