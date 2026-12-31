package com.taskpilot.contracts.user.dto;

public record SystemNotificationCommandDto(
        Long targetUserId,
        String title,
        String message,
        String linkAction,
        NotificationTypeDto type,
        Long projectId,
        Long taskId,
        NotificationCategoryDto category) {

    public SystemNotificationCommandDto(Long targetUserId, String title, String message, String linkAction) {
        this(targetUserId, title, message, linkAction, NotificationTypeDto.SYSTEM, null, null, null);
    }

    public SystemNotificationCommandDto(
            Long targetUserId,
            String title,
            String message,
            String linkAction,
            NotificationTypeDto type) {
        this(targetUserId, title, message, linkAction, type, null, null, null);
    }

    public SystemNotificationCommandDto(
            Long targetUserId,
            String title,
            String message,
            String linkAction,
            NotificationTypeDto type,
            Long projectId,
            Long taskId) {
        this(targetUserId, title, message, linkAction, type, projectId, taskId, null);
    }

    public SystemNotificationCommandDto {
        if (type == null) {
            type = NotificationTypeDto.SYSTEM;
        }
        if (category == null) {
            category = inferCategory(type);
        }
    }

    private static NotificationCategoryDto inferCategory(NotificationTypeDto type) {
        return switch (type) {
            case ASSIGNED -> NotificationCategoryDto.TASK_ASSIGNED;
            case COMMENT, MENTION, REPLY -> NotificationCategoryDto.TASK_COMMENT;
            case DEADLINE_NEAR -> NotificationCategoryDto.DEADLINE;
            case SYSTEM -> NotificationCategoryDto.GENERAL;
        };
    }
}
