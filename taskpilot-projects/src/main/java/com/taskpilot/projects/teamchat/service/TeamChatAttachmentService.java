package com.taskpilot.projects.teamchat.service;

import com.taskpilot.contracts.storage.StorageCleanupPort;
import com.taskpilot.contracts.storage.StorageCleanupRequest;
import com.taskpilot.contracts.storage.StorageObjectLocator;
import com.taskpilot.infrastructure.exception.BusinessException;
import com.taskpilot.infrastructure.storage.StorageService;
import com.taskpilot.projects.common.entity.TeamChatAttachmentEntity;
import com.taskpilot.projects.common.entity.TeamChatRoomEntity;
import com.taskpilot.projects.common.repository.TeamChatAttachmentRepository;
import com.taskpilot.projects.common.repository.TeamChatRoomMemberRepository;
import com.taskpilot.projects.common.repository.TeamChatRoomRepository;
import com.taskpilot.projects.files.dto.FileDownloadResource;
import com.taskpilot.projects.teamchat.dto.TeamChatAttachmentResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;

/**
 * Handles team-chat attachment upload/download WITHOUT holding a DB transaction
 * open across external S3/object-storage network I/O.
 */
@Slf4j
@Service
public class TeamChatAttachmentService {

    static final long MAX_ATTACHMENT_SIZE = 50L * 1024 * 1024; // 50MiB
    static final String DEFAULT_BUCKET = "documents";

    private final TeamChatRoomRepository roomRepository;
    private final TeamChatRoomMemberRepository memberRepository;
    private final TeamChatAttachmentRepository attachmentRepository;
    private final StorageService storageService;
    private final StorageCleanupPort storageCleanupPort;

    @Autowired
    public TeamChatAttachmentService(
            TeamChatRoomRepository roomRepository,
            TeamChatRoomMemberRepository memberRepository,
            TeamChatAttachmentRepository attachmentRepository,
            StorageService storageService,
            @Autowired(required = false) StorageCleanupPort storageCleanupPort) {
        this.roomRepository = roomRepository;
        this.memberRepository = memberRepository;
        this.attachmentRepository = attachmentRepository;
        this.storageService = storageService;
        this.storageCleanupPort = storageCleanupPort;
    }

    public TeamChatAttachmentResponse uploadAttachment(Long roomId, Long userId, MultipartFile file) {
        TeamChatRoomEntity room = requireRoomAndMembership(roomId, userId);

        if (file == null || file.isEmpty()) {
            throw new BusinessException(HttpStatus.BAD_REQUEST.value(), "Attachment file cannot be empty");
        }
        if (file.getSize() > MAX_ATTACHMENT_SIZE) {
            throw new BusinessException(HttpStatus.BAD_REQUEST.value(), "Attachment size exceeds 50MB limit");
        }

        String safeName = sanitizeFilename(file.getOriginalFilename());
        String contentType = sanitizeContentType(file.getContentType());
        String objectKey = storageService.planObjectKey("team-chat/" + roomId + "/attachments", safeName);

        String storedKey;
        try {
            storedKey = storageService.uploadFileAtKey(file, DEFAULT_BUCKET, objectKey);
        } catch (IOException | RuntimeException ex) {
            log.warn("[TeamChat] Failed to upload attachment for room {}: {}", roomId, ex.getMessage());
            enqueueBestEffortCleanup(objectKey, room.getProjectId(), null);
            throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR.value(), "Failed to upload attachment");
        }

        String finalKey = (storedKey != null && !storedKey.isBlank()) ? storedKey : objectKey;
        try {
            TeamChatAttachmentEntity saved = attachmentRepository.save(TeamChatAttachmentEntity.builder()
                    .roomId(roomId)
                    .uploaderId(userId)
                    .originalName(safeName)
                    .contentType(contentType)
                    .fileSize(file.getSize())
                    .storageKey(finalKey)
                    .storageBucket(DEFAULT_BUCKET)
                    .createdAt(Instant.now())
                    .build());
            return TeamChatAttachmentResponse.fromEntity(saved);
        } catch (RuntimeException ex) {
            log.warn("[TeamChat] Failed to persist attachment metadata for room {}: {}", roomId, ex.getMessage());
            enqueueBestEffortCleanup(finalKey, room.getProjectId(), null);
            throw ex;
        }
    }

    public FileDownloadResource downloadAttachment(Long roomId, Long attachmentId, Long userId) {
        requireRoomAndMembership(roomId, userId);

        TeamChatAttachmentEntity attachment = attachmentRepository.findByIdAndRoomId(attachmentId, roomId)
                .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND.value(), "Attachment not found in this chat room"));

        try {
            InputStream stream = storageService.downloadFile(attachment.getStorageBucket(), attachment.getStorageKey());
            return new FileDownloadResource(
                    attachment.getOriginalName(),
                    attachment.getContentType(),
                    attachment.getFileSize() != null ? attachment.getFileSize() : -1L,
                    stream
            );
        } catch (IOException | RuntimeException ex) {
            log.warn("[TeamChat] Failed to download attachment {} in room {}: {}", attachmentId, roomId, ex.getMessage());
            throw new BusinessException(HttpStatus.INTERNAL_SERVER_ERROR.value(), "Failed to download attachment");
        }
    }

    private TeamChatRoomEntity requireRoomAndMembership(Long roomId, Long userId) {
        TeamChatRoomEntity room = roomRepository.findById(roomId)
                .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND.value(), "Chat room not found"));
        memberRepository.findByRoomIdAndUserId(roomId, userId)
                .orElseThrow(() -> new BusinessException(HttpStatus.FORBIDDEN.value(),
                        "You are not a member of this chat room"));
        return room;
    }

    private void enqueueBestEffortCleanup(String objectKey, Long projectId, String sourceId) {
        if (storageCleanupPort == null || objectKey == null || objectKey.isBlank()) {
            return;
        }
        try {
            storageCleanupPort.enqueueCleanup(new StorageCleanupRequest(
                    StorageObjectLocator.of(DEFAULT_BUCKET, objectKey),
                    "TEAM_CHAT_ATTACHMENT",
                    sourceId,
                    projectId,
                    null
            ));
        } catch (RuntimeException ex) {
            log.warn("[TeamChat] Could not enqueue storage cleanup for key {}: {}", objectKey, ex.getMessage());
        }
    }

    static String sanitizeFilename(String rawName) {
        if (rawName == null || rawName.isBlank()) {
            return "unnamed_file";
        }
        String normalized = rawName.replace('\\', '/');
        int slash = normalized.lastIndexOf('/');
        String base = (slash >= 0 ? normalized.substring(slash + 1) : normalized).trim();
        if (base.isEmpty()) {
            return "unnamed_file";
        }
        return base.length() > 255 ? base.substring(0, 255) : base;
    }

    static String sanitizeContentType(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return null;
        }
        String trimmed = contentType.trim();
        return trimmed.length() > 150 ? null : trimmed;
    }
}
