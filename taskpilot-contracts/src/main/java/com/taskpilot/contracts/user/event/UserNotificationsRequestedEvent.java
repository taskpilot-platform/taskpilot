package com.taskpilot.contracts.user.event;

import com.taskpilot.contracts.user.dto.SystemNotificationCommandDto;

import java.util.List;

public record UserNotificationsRequestedEvent(List<SystemNotificationCommandDto> commands) {
    public UserNotificationsRequestedEvent {
        commands = commands == null ? List.of() : List.copyOf(commands);
    }
}
