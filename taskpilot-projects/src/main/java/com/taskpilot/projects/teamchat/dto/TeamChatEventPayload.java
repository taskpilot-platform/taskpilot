package com.taskpilot.projects.teamchat.dto;

import lombok.Builder;

import java.util.List;

@Builder
public record TeamChatEventPayload(
        String eventType,
        Long roomId,
        Long messageId,
        TeamChatMessageResponse message,
        List<TeamChatMessageResponse.ReactionSummary> reactions
) {}
