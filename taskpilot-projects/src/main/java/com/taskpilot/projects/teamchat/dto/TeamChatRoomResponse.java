package com.taskpilot.projects.teamchat.dto;

import lombok.Builder;

import java.time.Instant;
import java.util.List;

@Builder
public record TeamChatRoomResponse(
        Long id,
        Long projectId,
        String name,
        String type,
        boolean isPrivate,
        Long createdBy,
        Instant createdAt,
        Instant updatedAt,
        String lastMessage,
        Instant lastMessageAt,
        long unreadCount,
        List<MemberSummary> members
) {
    @Builder
    public record MemberSummary(
            Long userId,
            String fullName,
            String email,
            String avatarUrl,
            String role,
            Instant joinedAt
    ) {}
}
