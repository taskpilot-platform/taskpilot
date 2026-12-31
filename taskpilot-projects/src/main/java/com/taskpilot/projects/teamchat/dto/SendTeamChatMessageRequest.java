package com.taskpilot.projects.teamchat.dto;

import jakarta.validation.constraints.Size;

public record SendTeamChatMessageRequest(
        @Size(max = 8000)
        String content,
        String messageType,
        Long replyToId,
        Long attachmentId
) {
    public SendTeamChatMessageRequest(String content, String messageType, Long replyToId) {
        this(content, messageType, replyToId, null);
    }

    public SendTeamChatMessageRequest {
        if (messageType == null || messageType.isBlank()) {
            messageType = "TEXT";
        }
    }
}
