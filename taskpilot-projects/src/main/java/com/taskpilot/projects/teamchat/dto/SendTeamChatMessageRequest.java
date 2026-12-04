package com.taskpilot.projects.teamchat.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record SendTeamChatMessageRequest(
        @NotBlank(message = "Message content cannot be blank")
        @Size(max = 8000)
        String content,
        String messageType,
        Long replyToId
) {
    public SendTeamChatMessageRequest {
        if (messageType == null || messageType.isBlank()) {
            messageType = "TEXT";
        }
    }
}
