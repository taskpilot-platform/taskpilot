package com.taskpilot.projects.teamchat.dto;

import com.taskpilot.projects.common.entity.TeamChatAttachmentEntity;
import lombok.Builder;

import java.time.Instant;

@Builder
public record TeamChatAttachmentResponse(
        Long id,
        Long roomId,
        String fileName,
        String contentType,
        Long fileSize,
        Instant createdAt
) {
    public static TeamChatAttachmentResponse fromEntity(TeamChatAttachmentEntity entity) {
        return TeamChatAttachmentResponse.builder()
                .id(entity.getId())
                .roomId(entity.getRoomId())
                .fileName(entity.getOriginalName())
                .contentType(entity.getContentType())
                .fileSize(entity.getFileSize())
                .createdAt(entity.getCreatedAt())
                .build();
    }
}
