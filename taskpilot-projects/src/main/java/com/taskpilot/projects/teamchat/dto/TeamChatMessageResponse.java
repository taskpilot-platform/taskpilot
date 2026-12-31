package com.taskpilot.projects.teamchat.dto;

import lombok.Builder;

import java.time.Instant;
import java.util.List;

@Builder
public record TeamChatMessageResponse(
        Long id,
        Long roomId,
        Long senderId,
        String senderName,
        String senderAvatarUrl,
        String content,
        String messageType,
        Long replyToId,
        ReplyPreview replyTo,
        boolean isDeleted,
        Instant createdAt,
        Instant updatedAt,
        List<ReactionSummary> reactions,
        Long attachmentId,
        String attachmentFileName,
        String attachmentContentType,
        Long attachmentFileSize
) {
    @Builder
    public record ReplyPreview(
            Long id,
            Long senderId,
            String senderName,
            String content,
            boolean isDeleted
    ) {}

    @Builder
    public record ReactionSummary(
            String emoji,
            long count,
            List<Long> userIds
    ) {}
}
