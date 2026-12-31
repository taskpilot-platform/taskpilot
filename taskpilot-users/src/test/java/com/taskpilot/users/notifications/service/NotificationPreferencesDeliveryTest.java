package com.taskpilot.users.notifications.service;

import com.taskpilot.contracts.user.dto.NotificationCategoryDto;
import com.taskpilot.contracts.user.dto.NotificationTypeDto;
import com.taskpilot.contracts.user.dto.SystemNotificationCommandDto;
import com.taskpilot.contracts.user.port.out.RealtimeSessionAuthorityPort;
import com.taskpilot.infrastructure.notification.OneSignalService;
import com.taskpilot.users.common.repository.NotificationRepository;
import com.taskpilot.users.profile.service.UserPreferencesService;
import com.taskpilot.users.profile.service.UserPreferencesService.DeliveryDecision;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class NotificationPreferencesDeliveryTest {

    @Mock
    private NotificationRepository notificationRepository;
    @Mock
    private NotificationPushDispatcher pushDispatcher;
    @Mock
    private NotificationRealtimeService realtimeService;
    @Mock
    private RealtimeSessionAuthorityPort sessionAuthority;
    @Mock
    private UserPreferencesService preferencesService;
    @Mock
    private OneSignalService oneSignalService;

    @Test
    void mutedCategorySkipsDbSseAndPush() {
        NotificationService service = new NotificationService(
                notificationRepository, pushDispatcher, realtimeService, null, null, null, preferencesService);
        when(preferencesService.resolveDelivery(42L, NotificationCategoryDto.CHAT_MENTION))
                .thenReturn(DeliveryDecision.MUTED);

        var result = service.createNotification(new SystemNotificationCommandDto(
                42L, "Mention", "Alice mentioned you", "/chat?project=1",
                NotificationTypeDto.MENTION, null, null, NotificationCategoryDto.CHAT_MENTION));

        assertThat(result).isNull();
        verifyNoInteractions(notificationRepository, realtimeService, pushDispatcher);
    }

    @Test
    void pushOnlyDispatchesPushWithoutSavingInAppRow() {
        NotificationService service = new NotificationService(
                notificationRepository, pushDispatcher, realtimeService, null, null, null, preferencesService);
        when(preferencesService.resolveDelivery(42L, NotificationCategoryDto.CHAT_REPLY))
                .thenReturn(new DeliveryDecision(false, true));

        SystemNotificationCommandDto cmd = new SystemNotificationCommandDto(
                42L, "Reply", "Alice replied", "/chat?room=5",
                NotificationTypeDto.REPLY, null, null, NotificationCategoryDto.CHAT_REPLY);
        var result = service.createNotification(cmd);

        assertThat(result).isNull();
        verify(notificationRepository, never()).save(any());
        verifyNoInteractions(realtimeService);
        verify(pushDispatcher).dispatch(cmd);
    }

    @Test
    void pushDispatcherRechecksPreferencesBeforeSending() {
        NotificationPushDispatcher dispatcher = new NotificationPushDispatcher(
                oneSignalService, sessionAuthority, null, preferencesService);
        when(sessionAuthority.isAccountActiveInNewTx(42L)).thenReturn(true);
        when(preferencesService.resolveDelivery(42L, NotificationCategoryDto.MEETING_STARTED))
                .thenReturn(DeliveryDecision.MUTED);

        dispatcher.dispatch(new SystemNotificationCommandDto(
                42L, "Meeting", "Alice started meeting", "/projects/1/meetings?join=2",
                NotificationTypeDto.SYSTEM, null, null, NotificationCategoryDto.MEETING_STARTED));

        verifyNoInteractions(oneSignalService);
    }
}
