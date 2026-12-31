package com.taskpilot.projects.chat.service;

import com.taskpilot.contracts.user.dto.CurrentActor;
import com.taskpilot.contracts.user.dto.UserProfileLiteDto;
import com.taskpilot.contracts.user.port.out.UserProfilePort;
import com.taskpilot.infrastructure.exception.BusinessException;
import com.taskpilot.infrastructure.realtime.RealtimeAfterCommitDispatcher;
import com.taskpilot.projects.chat.dto.ChatMessageResponse;
import com.taskpilot.projects.chat.dto.SendChatMessageRequest;
import com.taskpilot.projects.common.entity.ProjectChatMessageEntity;
import com.taskpilot.projects.common.entity.ProjectChatMessageReactionEntity;
import com.taskpilot.projects.common.entity.ProjectFileEntity;
import com.taskpilot.projects.common.repository.ProjectChatMessageReactionRepository;
import com.taskpilot.projects.common.repository.ProjectChatMessageRepository;
import com.taskpilot.projects.common.repository.ProjectFileRepository;
import com.taskpilot.projects.common.service.CollaborationNotificationPublisher;
import com.taskpilot.projects.common.service.ProjectSecurityService;
import com.taskpilot.projects.teamchat.dto.TeamChatMessageResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class ProjectChatService {

    private static final int MAX_SINCE_LIMIT = 100;

    private final ProjectChatMessageRepository chatMessageRepository;
    private final ProjectFileRepository projectFileRepository;
    private final ProjectSecurityService projectSecurityService;
    private final UserProfilePort userProfilePort;
    private final ProjectChatBroadcaster broadcaster;
    private final ProjectChatMessageReactionRepository reactionRepository;
    private CollaborationNotificationPublisher collaborationNotificationPublisher;

    @Autowired(required = false)
    public void setCollaborationNotificationPublisher(CollaborationNotificationPublisher publisher) {
        this.collaborationNotificationPublisher = publisher;
    }

    @Transactional
    public ChatMessageResponse sendMessage(Long projectId, CurrentActor actor, SendChatMessageRequest request) {
        if (request.content() == null || request.content().isBlank()) {
            throw new BusinessException(HttpStatus.BAD_REQUEST.value(), "Message content cannot be blank");
        }

        Long senderId = actor.userId();
        projectSecurityService.requireActiveProject(projectId);
        projectSecurityService.validateMember(projectId, senderId);

        String attachedFileName = null;
        if (request.fileId() != null) {
            attachedFileName = projectFileRepository.findByIdAndProjectId(request.fileId(), projectId)
                    .orElseThrow(() -> new BusinessException(404, "Attachment not found in this project"))
                    .getOriginalName();
        }

        ProjectChatMessageEntity entity = ProjectChatMessageEntity.builder()
                .projectId(projectId)
                .senderId(senderId)
                .content(request.content().trim())
                .messageType(request.messageType() != null ? request.messageType() : "TEXT")
                .fileId(request.fileId())
                .createdAt(Instant.now())
                .build();

        ProjectChatMessageEntity saved = chatMessageRepository.save(entity);

        UserProfileLiteDto profile = userProfilePort.findLiteById(senderId).orElse(null);
        String senderName = profile != null ? profile.fullName() : "User #" + senderId;
        String senderAvatarUrl = profile != null ? profile.avatarUrl() : null;

        ChatMessageResponse response = ChatMessageResponse.fromEntity(
                saved, senderName, actor.currentEmail(), senderAvatarUrl, attachedFileName);

        if (collaborationNotificationPublisher != null) {
            collaborationNotificationPublisher.publishProjectChatMentions(
                    projectId, senderId, senderName, saved.getContent());
        }

        // Broadcast to WebSocket subscribers only after business commit
        RealtimeAfterCommitDispatcher.runAfterCommit(() -> {
            try {
                broadcaster.broadcast(projectId, response);
                log.debug("Broadcasted chat message {} to project {}", response.id(), projectId);
            } catch (Exception e) {
                log.warn("Failed to broadcast chat message over WebSocket: {}", e.getMessage());
            }
        });

        return response;
    }

    @Transactional(readOnly = true)
    public Page<ChatMessageResponse> getChatHistory(Long projectId, Long userId, Pageable pageable) {
        projectSecurityService.requireProjectExists(projectId);
        projectSecurityService.validateMember(projectId, userId);

        Page<ProjectChatMessageEntity> page = chatMessageRepository.findByProjectIdOrderByCreatedAtDesc(projectId, pageable);
        Function<ProjectChatMessageEntity, ChatMessageResponse> mapper = responseMapper(projectId, page.getContent());
        return page.map(mapper::apply);
    }

    /**
     * Messages newer than {@code afterId}, oldest first. Used by clients as a cheap incremental sync:
     * no COUNT query and usually an empty result, so it is safe to call frequently.
     */
    @Transactional(readOnly = true)
    public List<ChatMessageResponse> getMessagesSince(Long projectId, Long userId, Long afterId, int limit) {
        projectSecurityService.requireProjectExists(projectId);
        projectSecurityService.validateMember(projectId, userId);

        long safeAfterId = afterId == null ? 0L : Math.max(0L, afterId);
        int safeLimit = Math.min(Math.max(1, limit), MAX_SINCE_LIMIT);
        List<ProjectChatMessageEntity> entities = chatMessageRepository
                .findByProjectIdAndIdGreaterThanOrderByIdAsc(projectId, safeAfterId, PageRequest.of(0, safeLimit));
        if (entities.isEmpty()) {
            return List.of();
        }
        Function<ProjectChatMessageEntity, ChatMessageResponse> mapper = responseMapper(projectId, entities);
        return entities.stream().map(mapper).toList();
    }

    @Transactional
    public ChatMessageResponse toggleReaction(Long projectId, Long messageId, Long userId, String rawEmoji) {
        projectSecurityService.requireActiveProject(projectId);
        projectSecurityService.validateMember(projectId, userId);

        String emoji = rawEmoji != null ? rawEmoji.trim() : "";
        if (emoji.isEmpty() || emoji.length() > 32) {
            throw new BusinessException(HttpStatus.BAD_REQUEST.value(), "Invalid emoji");
        }

        ProjectChatMessageEntity msg = chatMessageRepository.findByIdAndProjectIdForUpdate(messageId, projectId)
                .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND.value(), "Message not found in project"));

        Optional<ProjectChatMessageReactionEntity> existing =
                reactionRepository.findByMessageIdAndUserIdAndEmoji(messageId, userId, emoji);
        if (existing.isPresent()) {
            reactionRepository.delete(existing.get());
        } else {
            reactionRepository.save(ProjectChatMessageReactionEntity.builder()
                    .projectId(projectId)
                    .messageId(messageId)
                    .userId(userId)
                    .emoji(emoji)
                    .createdAt(Instant.now())
                    .build());
        }

        List<ProjectChatMessageReactionEntity> updatedReactions =
                reactionRepository.findByMessageIdOrderByCreatedAtAsc(messageId);
        List<TeamChatMessageResponse.ReactionSummary> summaries = summarizeReactions(updatedReactions);

        UserProfileLiteDto profile = userProfilePort.findLiteById(msg.getSenderId()).orElse(null);
        String senderName = profile != null ? profile.fullName() : "User #" + msg.getSenderId();
        String senderAvatarUrl = profile != null ? profile.avatarUrl() : null;
        String fileName = msg.getFileId() != null
                ? projectFileRepository.findByIdAndProjectId(msg.getFileId(), projectId)
                        .map(ProjectFileEntity::getOriginalName)
                        .orElse(null)
                : null;

        ChatMessageResponse response = ChatMessageResponse.fromEntity(
                msg, senderName, null, senderAvatarUrl, fileName, summaries);

        RealtimeAfterCommitDispatcher.runAfterCommit(() -> {
            try {
                broadcaster.broadcast(projectId, response);
                log.debug("Broadcasted reaction update for message {} in project {}", response.id(), projectId);
            } catch (Exception e) {
                log.warn("Failed to broadcast reaction update over WebSocket: {}", e.getMessage());
            }
        });

        return response;
    }

    private Function<ProjectChatMessageEntity, ChatMessageResponse> responseMapper(
            Long projectId, List<ProjectChatMessageEntity> entities) {
        Set<Long> senderIds = entities.stream()
                .map(ProjectChatMessageEntity::getSenderId)
                .collect(Collectors.toSet());
        Map<Long, UserProfileLiteDto> profileMap = resolveProfiles(senderIds);

        Set<Long> fileIds = entities.stream()
                .map(ProjectChatMessageEntity::getFileId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, String> fileNames = resolveFileNames(projectId, fileIds);

        Map<Long, List<TeamChatMessageResponse.ReactionSummary>> reactionsByMessageId = Collections.emptyMap();
        if (!entities.isEmpty()) {
            List<Long> messageIds = entities.stream()
                    .map(ProjectChatMessageEntity::getId)
                    .filter(Objects::nonNull)
                    .toList();
            if (!messageIds.isEmpty()) {
                List<ProjectChatMessageReactionEntity> allReactions =
                        reactionRepository.findByMessageIdInOrderByCreatedAtAsc(messageIds);
                reactionsByMessageId = allReactions.stream()
                        .collect(Collectors.groupingBy(ProjectChatMessageReactionEntity::getMessageId))
                        .entrySet().stream()
                        .collect(Collectors.toMap(
                                Map.Entry::getKey,
                                entry -> summarizeReactions(entry.getValue())));
            }
        }
        final Map<Long, List<TeamChatMessageResponse.ReactionSummary>> reactionMap = reactionsByMessageId;

        return msg -> {
            UserProfileLiteDto profile = profileMap.get(msg.getSenderId());
            String name = profile != null ? profile.fullName() : "User #" + msg.getSenderId();
            String avatar = profile != null ? profile.avatarUrl() : null;
            String fileName = msg.getFileId() != null ? fileNames.get(msg.getFileId()) : null;
            List<TeamChatMessageResponse.ReactionSummary> reactions =
                    reactionMap.getOrDefault(msg.getId(), List.of());
            return ChatMessageResponse.fromEntity(msg, name, null, avatar, fileName, reactions);
        };
    }

    private static List<TeamChatMessageResponse.ReactionSummary> summarizeReactions(
            List<ProjectChatMessageReactionEntity> reactions) {
        if (reactions == null || reactions.isEmpty()) {
            return List.of();
        }
        Map<String, List<Long>> grouped = new LinkedHashMap<>();
        for (ProjectChatMessageReactionEntity r : reactions) {
            grouped.computeIfAbsent(r.getEmoji(), k -> new ArrayList<>()).add(r.getUserId());
        }
        return grouped.entrySet().stream()
                .map(entry -> TeamChatMessageResponse.ReactionSummary.builder()
                        .emoji(entry.getKey())
                        .count(entry.getValue().size())
                        .userIds(entry.getValue())
                        .build())
                .toList();
    }

    private Map<Long, UserProfileLiteDto> resolveProfiles(Set<Long> userIds) {
        if (userIds.isEmpty()) return Collections.emptyMap();
        List<UserProfileLiteDto> list = userProfilePort.findLiteByIds(userIds);
        Map<Long, UserProfileLiteDto> map = new HashMap<>();
        for (UserProfileLiteDto p : list) {
            map.put(p.id(), p);
        }
        return map;
    }

    private Map<Long, String> resolveFileNames(Long projectId, Set<Long> fileIds) {
        if (fileIds.isEmpty()) return Collections.emptyMap();
        List<ProjectFileEntity> files = projectFileRepository.findAllById(fileIds);
        Map<Long, String> map = new HashMap<>();
        for (ProjectFileEntity f : files) {
            if (Objects.equals(f.getProjectId(), projectId)) {
                map.put(f.getId(), f.getOriginalName());
            }
        }
        return map;
    }
}
