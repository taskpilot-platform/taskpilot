package com.taskpilot.users.profile.service;

import com.taskpilot.contracts.user.dto.NotificationCategoryDto;
import com.taskpilot.users.common.entity.UserPreferencesEntity;
import com.taskpilot.users.common.repository.UserPreferencesRepository;
import com.taskpilot.users.profile.dto.UpdateUserPreferencesRequest;
import com.taskpilot.users.profile.dto.UserPreferencesResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class UserPreferencesServiceTest {

    @Mock
    private UserPreferencesRepository repository;

    @InjectMocks
    private UserPreferencesService service;

    @Test
    void getPreferencesReturnsDefaultsWithoutInsertingRow() {
        when(repository.findById(10L)).thenReturn(Optional.empty());

        UserPreferencesResponse response = service.getPreferences(10L);

        assertThat(response.inAppEnabled()).isTrue();
        assertThat(response.pushEnabled()).isTrue();
        assertThat(response.muteAllNotifications()).isFalse();
        assertThat(response.calendarDefaultView()).isEqualTo("AGENDA");
        assertThat(response.calendarTimeScale()).isEqualTo(60);
        verify(repository, never()).save(any());
        verify(repository, never()).insertDefaultIfAbsent(any());
    }

    @Test
    void updatePreferencesInsertsIfAbsentAndPersistsAllFields() {
        UserPreferencesEntity existing = UserPreferencesEntity.builder().userId(10L).build();
        when(repository.findById(10L)).thenReturn(Optional.of(existing));
        when(repository.save(any(UserPreferencesEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        UpdateUserPreferencesRequest req = new UpdateUserPreferencesRequest(
                false, true, true, false, true, true, false, true, false,
                "WEEK", 30, false, false);

        UserPreferencesResponse updated = service.updatePreferences(10L, req);

        verify(repository).insertDefaultIfAbsent(10L);
        assertThat(updated.inAppEnabled()).isFalse();
        assertThat(updated.pushEnabled()).isTrue();
        assertThat(updated.notifyChatReplies()).isFalse();
        assertThat(updated.notifyTaskComments()).isFalse();
        assertThat(updated.calendarDefaultView()).isEqualTo("WEEK");
        assertThat(updated.calendarTimeScale()).isEqualTo(30);
        assertThat(updated.chatEnterToSend()).isFalse();
        assertThat(updated.soundEffectsEnabled()).isFalse();
    }

    @Test
    void resolveDeliveryEnforcesMuteAllChannelsAndCategories() {
        UserPreferencesEntity prefs = UserPreferencesEntity.builder()
                .userId(10L)
                .inAppEnabled(false)
                .pushEnabled(true)
                .notifyChatMentions(true)
                .notifyChatReplies(false)
                .notifyMeetingStarted(false)
                .notifyTaskAssigned(true)
                .notifyTaskComments(false)
                .notifyDeadlines(true)
                .muteAllNotifications(false)
                .build();
        when(repository.findById(10L)).thenReturn(Optional.of(prefs));

        assertThat(service.resolveDelivery(10L, NotificationCategoryDto.CHAT_MENTION))
                .isEqualTo(new UserPreferencesService.DeliveryDecision(false, true));
        assertThat(service.resolveDelivery(10L, NotificationCategoryDto.CHAT_REPLY))
                .isEqualTo(UserPreferencesService.DeliveryDecision.MUTED);
        assertThat(service.resolveDelivery(10L, NotificationCategoryDto.CHAT_MENTION_AND_REPLY))
                .isEqualTo(new UserPreferencesService.DeliveryDecision(false, true));
        assertThat(service.resolveDelivery(10L, NotificationCategoryDto.MEETING_STARTED))
                .isEqualTo(UserPreferencesService.DeliveryDecision.MUTED);
        assertThat(service.resolveDelivery(10L, NotificationCategoryDto.TASK_COMMENT))
                .isEqualTo(UserPreferencesService.DeliveryDecision.MUTED);
        assertThat(service.resolveDelivery(10L, NotificationCategoryDto.GENERAL))
                .isEqualTo(new UserPreferencesService.DeliveryDecision(false, true));

        prefs.setMuteAllNotifications(true);
        assertThat(service.resolveDelivery(10L, NotificationCategoryDto.TASK_ASSIGNED))
                .isEqualTo(UserPreferencesService.DeliveryDecision.MUTED);
    }
}
