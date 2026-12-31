package com.taskpilot.users.profile.service;

import com.taskpilot.contracts.user.dto.NotificationCategoryDto;
import com.taskpilot.users.common.entity.UserPreferencesEntity;
import com.taskpilot.users.common.repository.UserPreferencesRepository;
import com.taskpilot.users.profile.dto.UpdateUserPreferencesRequest;
import com.taskpilot.users.profile.dto.UserPreferencesResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class UserPreferencesService {

    public record DeliveryDecision(boolean inApp, boolean push) {
        public static final DeliveryDecision ALL_ENABLED = new DeliveryDecision(true, true);
        public static final DeliveryDecision MUTED = new DeliveryDecision(false, false);
    }

    private final UserPreferencesRepository preferencesRepository;

    @Transactional(readOnly = true)
    public UserPreferencesResponse getPreferences(long userId) {
        return preferencesRepository.findById(userId)
                .map(UserPreferencesResponse::fromEntity)
                .orElseGet(UserPreferencesResponse::defaults);
    }

    @Transactional
    public UserPreferencesResponse updatePreferences(long userId, UpdateUserPreferencesRequest request) {
        preferencesRepository.insertDefaultIfAbsent(userId);
        UserPreferencesEntity entity = preferencesRepository.findById(userId)
                .orElseGet(() -> UserPreferencesEntity.builder().userId(userId).build());

        entity.setInAppEnabled(request.inAppEnabled());
        entity.setPushEnabled(request.pushEnabled());
        entity.setNotifyChatMentions(request.notifyChatMentions());
        entity.setNotifyChatReplies(request.notifyChatReplies());
        entity.setNotifyMeetingStarted(request.notifyMeetingStarted());
        entity.setNotifyTaskAssigned(request.notifyTaskAssigned());
        entity.setNotifyTaskComments(request.notifyTaskComments());
        entity.setNotifyDeadlines(request.notifyDeadlines());
        entity.setMuteAllNotifications(request.muteAllNotifications());
        entity.setCalendarDefaultView(request.calendarDefaultView());
        entity.setCalendarTimeScale(request.calendarTimeScale());
        entity.setChatEnterToSend(request.chatEnterToSend());
        entity.setSoundEffectsEnabled(request.soundEffectsEnabled());
        entity.setUpdatedAt(Instant.now());

        return UserPreferencesResponse.fromEntity(preferencesRepository.save(entity));
    }

    @Transactional(readOnly = true)
    public DeliveryDecision resolveDelivery(long userId, NotificationCategoryDto category) {
        Optional<UserPreferencesEntity> optional = preferencesRepository.findById(userId);
        if (optional.isEmpty()) {
            return DeliveryDecision.ALL_ENABLED;
        }
        UserPreferencesEntity prefs = optional.get();
        if (Boolean.TRUE.equals(prefs.getMuteAllNotifications())) {
            return DeliveryDecision.MUTED;
        }
        if (!isCategoryEnabled(prefs, category)) {
            return DeliveryDecision.MUTED;
        }
        return new DeliveryDecision(
                Boolean.TRUE.equals(prefs.getInAppEnabled()),
                Boolean.TRUE.equals(prefs.getPushEnabled()));
    }

    private static boolean isCategoryEnabled(UserPreferencesEntity prefs, NotificationCategoryDto category) {
        if (category == null) {
            return true;
        }
        return switch (category) {
            case GENERAL -> true;
            case TASK_ASSIGNED -> Boolean.TRUE.equals(prefs.getNotifyTaskAssigned());
            case TASK_COMMENT -> Boolean.TRUE.equals(prefs.getNotifyTaskComments());
            case DEADLINE -> Boolean.TRUE.equals(prefs.getNotifyDeadlines());
            case CHAT_MENTION -> Boolean.TRUE.equals(prefs.getNotifyChatMentions());
            case CHAT_REPLY -> Boolean.TRUE.equals(prefs.getNotifyChatReplies());
            case CHAT_MENTION_AND_REPLY -> Boolean.TRUE.equals(prefs.getNotifyChatMentions())
                    || Boolean.TRUE.equals(prefs.getNotifyChatReplies());
            case MEETING_STARTED -> Boolean.TRUE.equals(prefs.getNotifyMeetingStarted());
        };
    }
}
