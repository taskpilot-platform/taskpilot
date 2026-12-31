package com.taskpilot.projects.teamchat.service;

import com.taskpilot.contracts.storage.StorageCleanupPort;
import com.taskpilot.contracts.storage.StorageCleanupRequest;
import com.taskpilot.contracts.storage.StorageObjectLocator;
import com.taskpilot.contracts.user.dto.CurrentActor;
import com.taskpilot.contracts.user.dto.UserProfileLiteDto;
import com.taskpilot.contracts.user.port.out.UserProfilePort;
import com.taskpilot.infrastructure.exception.BusinessException;
import com.taskpilot.infrastructure.realtime.RealtimeAfterCommitDispatcher;
import com.taskpilot.projects.common.entity.TeamChatAttachmentEntity;
import com.taskpilot.projects.common.entity.TeamChatMessageEntity;
import com.taskpilot.projects.common.entity.TeamChatMessageReactionEntity;
import com.taskpilot.projects.common.entity.TeamChatRoomEntity;
import com.taskpilot.projects.common.entity.TeamChatRoomMemberEntity;
import com.taskpilot.projects.common.repository.TeamChatAttachmentRepository;
import com.taskpilot.projects.common.repository.TeamChatMessageReactionRepository;
import com.taskpilot.projects.common.repository.TeamChatMessageRepository;
import com.taskpilot.projects.common.repository.TeamChatRoomMemberRepository;
import com.taskpilot.projects.common.repository.TeamChatRoomRepository;
import com.taskpilot.projects.common.service.CollaborationNotificationPublisher;
import com.taskpilot.projects.teamchat.dto.CreateTeamChatRoomRequest;
import com.taskpilot.projects.teamchat.dto.SendTeamChatMessageRequest;
import com.taskpilot.projects.teamchat.dto.TeamChatEventPayload;
import com.taskpilot.projects.teamchat.dto.TeamChatMessageResponse;
import com.taskpilot.projects.teamchat.dto.TeamChatRoomResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class TeamChatService {

    private static final String SYSTEM_TYPE = "SYSTEM";
    private static final String GROUP_TYPE = "GROUP";

    private final TeamChatRoomRepository roomRepository;
    private final TeamChatRoomMemberRepository memberRepository;
    private final TeamChatMessageRepository messageRepository;
    private final TeamChatMessageReactionRepository reactionRepository;
    private final TeamChatAttachmentRepository attachmentRepository;
    private final StorageCleanupPort storageCleanupPort;
    private final UserProfilePort userProfilePort;
    private final SimpMessagingTemplate messagingTemplate;
    private CollaborationNotificationPublisher collaborationNotificationPublisher;

    @Autowired(required = false)
    public void setCollaborationNotificationPublisher(CollaborationNotificationPublisher publisher) {
        this.collaborationNotificationPublisher = publisher;
    }

    @Transactional(readOnly = true)
    public List<TeamChatRoomResponse> listMyRooms(Long userId) {
        List<TeamChatRoomMemberEntity> memberships = memberRepository.findByUserId(userId);
        if (memberships.isEmpty()) {
            return Collections.emptyList();
        }

        List<Long> roomIds = memberships.stream()
                .map(TeamChatRoomMemberEntity::getRoomId)
                .distinct()
                .toList();
        Map<Long, TeamChatRoomMemberEntity> myMembershipByRoom = memberships.stream()
                .collect(Collectors.toMap(TeamChatRoomMemberEntity::getRoomId, m -> m, (a, b) -> a));

        List<TeamChatRoomEntity> rooms = roomRepository.findByIdInOrderByUpdatedAtDesc(roomIds);
        List<TeamChatRoomMemberEntity> allMembers = memberRepository.findByRoomIdIn(roomIds);

        Set<Long> allUserIds = allMembers.stream()
                .map(TeamChatRoomMemberEntity::getUserId)
                .collect(Collectors.toSet());
        Map<Long, UserProfileLiteDto> profileMap = resolveProfiles(allUserIds);

        Map<Long, List<TeamChatRoomMemberEntity>> membersByRoom = allMembers.stream()
                .collect(Collectors.groupingBy(TeamChatRoomMemberEntity::getRoomId));

        List<TeamChatRoomResponse> result = new ArrayList<>(rooms.size());
        for (TeamChatRoomEntity room : rooms) {
            TeamChatRoomMemberEntity myMember = myMembershipByRoom.get(room.getId());
            Optional<TeamChatMessageEntity> lastMsgOpt = messageRepository.findFirstByRoomIdOrderByIdDesc(room.getId());
            long unreadCount = computeUnreadCount(room.getId(), myMember);

            String lastPreview = lastMsgOpt
                    .map(msg -> {
                        if (Boolean.TRUE.equals(msg.getIsDeleted())) {
                            return "Tin nhắn đã thu hồi";
                        }
                        if (msg.getAttachmentId() != null) {
                            return "📎 " + msg.getContent();
                        }
                        return msg.getContent();
                    })
                    .orElse(null);
            Instant lastAt = lastMsgOpt.map(TeamChatMessageEntity::getCreatedAt).orElse(room.getCreatedAt());

            List<TeamChatRoomResponse.MemberSummary> memberSummaries = membersByRoom
                    .getOrDefault(room.getId(), Collections.emptyList())
                    .stream()
                    .map(m -> toMemberSummary(m, profileMap.get(m.getUserId())))
                    .toList();

            result.add(TeamChatRoomResponse.builder()
                    .id(room.getId())
                    .projectId(room.getProjectId())
                    .name(room.getName())
                    .type(room.getType())
                    .isPrivate(Boolean.TRUE.equals(room.getIsPrivate()))
                    .createdBy(room.getCreatedBy())
                    .createdAt(room.getCreatedAt())
                    .updatedAt(room.getUpdatedAt())
                    .lastMessage(lastPreview)
                    .lastMessageAt(lastAt)
                    .unreadCount(unreadCount)
                    .members(memberSummaries)
                    .build());
        }
        return result;
    }

    @Transactional
    public TeamChatRoomResponse createGroupRoom(CurrentActor actor, CreateTeamChatRoomRequest request) {
        Long creatorId = actor.userId();
        String trimmedName = request.name() != null ? request.name().trim() : "";
        if (trimmedName.isEmpty()) {
            throw new BusinessException(HttpStatus.BAD_REQUEST.value(), "Room name cannot be blank");
        }

        Instant now = Instant.now();
        TeamChatRoomEntity room = roomRepository.save(TeamChatRoomEntity.builder()
                .projectId(null)
                .name(trimmedName)
                .type(GROUP_TYPE)
                .isPrivate(request.isPrivate() == null || request.isPrivate())
                .createdBy(creatorId)
                .createdAt(now)
                .updatedAt(now)
                .build());

        Set<Long> targetUserIds = new LinkedHashSet<>();
        targetUserIds.add(creatorId);
        if (request.memberIds() != null) {
            for (Long uid : request.memberIds()) {
                if (uid != null && uid > 0) {
                    targetUserIds.add(uid);
                }
            }
        }

        Map<Long, UserProfileLiteDto> validProfiles = resolveProfiles(targetUserIds);
        if (!validProfiles.containsKey(creatorId)) {
            userProfilePort.findLiteById(creatorId).ifPresent(p -> validProfiles.put(creatorId, p));
        }

        List<TeamChatRoomMemberEntity> savedMembers = new ArrayList<>();
        for (Long uid : targetUserIds) {
            if (!uid.equals(creatorId) && !validProfiles.containsKey(uid)) {
                continue;
            }
            savedMembers.add(memberRepository.save(TeamChatRoomMemberEntity.builder()
                    .roomId(room.getId())
                    .userId(uid)
                    .role(uid.equals(creatorId) ? "OWNER" : "MEMBER")
                    .joinedAt(now)
                    .build()));
        }

        TeamChatMessageEntity welcome = messageRepository.save(TeamChatMessageEntity.builder()
                .roomId(room.getId())
                .senderId(creatorId)
                .content("Nhóm trò chuyện \"" + trimmedName + "\" đã được tạo")
                .messageType(SYSTEM_TYPE)
                .isDeleted(false)
                .createdAt(now)
                .updatedAt(now)
                .build());

        List<TeamChatRoomResponse.MemberSummary> memberSummaries = savedMembers.stream()
                .map(m -> toMemberSummary(m, validProfiles.get(m.getUserId())))
                .toList();

        return TeamChatRoomResponse.builder()
                .id(room.getId())
                .projectId(room.getProjectId())
                .name(room.getName())
                .type(room.getType())
                .isPrivate(Boolean.TRUE.equals(room.getIsPrivate()))
                .createdBy(room.getCreatedBy())
                .createdAt(room.getCreatedAt())
                .updatedAt(room.getUpdatedAt())
                .lastMessage(welcome.getContent())
                .lastMessageAt(welcome.getCreatedAt())
                .unreadCount(0)
                .members(memberSummaries)
                .build();
    }

    @Transactional
    public List<TeamChatRoomResponse.MemberSummary> addMembers(Long roomId, Long actorUserId, List<Long> userIds) {
        TeamChatRoomEntity room = roomRepository.findById(roomId)
                .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND.value(), "Chat room not found"));
        requireMembership(roomId, actorUserId);

        if (userIds != null && !userIds.isEmpty()) {
            Set<Long> candidateIds = userIds.stream()
                    .filter(Objects::nonNull)
                    .filter(id -> id > 0)
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            Map<Long, UserProfileLiteDto> profiles = resolveProfiles(candidateIds);
            Instant now = Instant.now();
            for (Long uid : candidateIds) {
                if (profiles.containsKey(uid) && !memberRepository.existsByRoomIdAndUserId(roomId, uid)) {
                    memberRepository.save(TeamChatRoomMemberEntity.builder()
                            .roomId(room.getId())
                            .userId(uid)
                            .role("MEMBER")
                            .joinedAt(now)
                            .build());
                }
            }
        }

        List<TeamChatRoomMemberEntity> all = memberRepository.findByRoomId(roomId);
        Map<Long, UserProfileLiteDto> profileMap = resolveProfiles(
                all.stream().map(TeamChatRoomMemberEntity::getUserId).collect(Collectors.toSet()));
        return all.stream().map(m -> toMemberSummary(m, profileMap.get(m.getUserId()))).toList();
    }

    @Transactional(readOnly = true)
    public Page<TeamChatMessageResponse> getMessages(Long roomId, Long userId, Pageable pageable) {
        requireRoomAndMembership(roomId, userId);

        Page<TeamChatMessageEntity> page = messageRepository.findByRoomIdOrderByIdDesc(roomId, pageable);
        List<TeamChatMessageEntity> entities = page.getContent();
        if (entities.isEmpty()) {
            return page.map(e -> null);
        }

        List<Long> messageIds = entities.stream().map(TeamChatMessageEntity::getId).toList();
        List<Long> replyToIds = entities.stream()
                .map(TeamChatMessageEntity::getReplyToId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();

        Map<Long, TeamChatMessageEntity> parentById = replyToIds.isEmpty()
                ? Collections.emptyMap()
                : messageRepository.findByRoomIdAndIdIn(roomId, replyToIds).stream()
                        .collect(Collectors.toMap(TeamChatMessageEntity::getId, m -> m));

        Set<Long> senderIds = new HashSet<>();
        entities.forEach(m -> senderIds.add(m.getSenderId()));
        parentById.values().forEach(p -> senderIds.add(p.getSenderId()));
        Map<Long, UserProfileLiteDto> profiles = resolveProfiles(senderIds);

        List<TeamChatMessageReactionEntity> reactions = reactionRepository.findByMessageIdInOrderByCreatedAtAsc(messageIds);
        Map<Long, List<TeamChatMessageReactionEntity>> reactionsByMsgId = reactions.stream()
                .collect(Collectors.groupingBy(TeamChatMessageReactionEntity::getMessageId));

        List<Long> attachmentIds = entities.stream()
                .map(TeamChatMessageEntity::getAttachmentId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        Map<Long, TeamChatAttachmentEntity> attachmentsById = attachmentIds.isEmpty()
                ? Collections.emptyMap()
                : attachmentRepository.findByIdIn(attachmentIds).stream()
                        .filter(a -> Objects.equals(a.getRoomId(), roomId))
                        .collect(Collectors.toMap(TeamChatAttachmentEntity::getId, a -> a, (a, b) -> a));

        return page.map(msg -> toMessageResponse(
                msg,
                profiles,
                parentById.get(msg.getReplyToId()),
                reactionsByMsgId.getOrDefault(msg.getId(), Collections.emptyList()),
                msg.getAttachmentId() != null ? attachmentsById.get(msg.getAttachmentId()) : null));
    }

    @Transactional
    public TeamChatMessageResponse sendMessage(Long roomId, CurrentActor actor, SendTeamChatMessageRequest request) {
        Long senderId = actor.userId();
        TeamChatRoomEntity room = requireRoomAndMembership(roomId, senderId);

        TeamChatAttachmentEntity attachment = null;
        if (request.attachmentId() != null) {
            attachment = attachmentRepository.findByIdAndRoomId(request.attachmentId(), roomId)
                    .filter(att -> Objects.equals(att.getUploaderId(), senderId))
                    .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND.value(),
                            "Attachment not found in this chat room"));
        }

        String trimmed = request.content() != null ? request.content().trim() : "";
        if (trimmed.isEmpty() && attachment == null) {
            throw new BusinessException(HttpStatus.BAD_REQUEST.value(), "Message content cannot be blank");
        }
        String finalContent = !trimmed.isEmpty() ? trimmed : attachment.getOriginalName();
        String finalType;
        if (attachment != null) {
            String ct = attachment.getContentType();
            finalType = (ct != null && ct.toLowerCase(Locale.ROOT).startsWith("image/")) ? "IMAGE" : "FILE";
        } else {
            finalType = (request.messageType() != null && !request.messageType().isBlank())
                    ? request.messageType()
                    : "TEXT";
        }

        TeamChatMessageEntity parentEntity = null;
        if (request.replyToId() != null) {
            parentEntity = messageRepository.findByIdAndRoomId(request.replyToId(), roomId)
                    .orElseThrow(() -> new BusinessException(HttpStatus.BAD_REQUEST.value(),
                            "Replied message not found in this chat room"));
        }

        Instant now = Instant.now();
        TeamChatMessageEntity saved = messageRepository.save(TeamChatMessageEntity.builder()
                .roomId(roomId)
                .senderId(senderId)
                .content(finalContent)
                .messageType(finalType)
                .replyToId(parentEntity != null ? parentEntity.getId() : null)
                .attachmentId(attachment != null ? attachment.getId() : null)
                .isDeleted(false)
                .createdAt(now)
                .updatedAt(now)
                .build());

        room.setUpdatedAt(now);
        roomRepository.save(room);

        Set<Long> userIds = new HashSet<>();
        userIds.add(senderId);
        if (parentEntity != null) {
            userIds.add(parentEntity.getSenderId());
        }
        Map<Long, UserProfileLiteDto> profiles = resolveProfiles(userIds);
        TeamChatMessageResponse response = toMessageResponse(saved, profiles, parentEntity, Collections.emptyList(), attachment);

        if (collaborationNotificationPublisher != null) {
            UserProfileLiteDto senderProfile = profiles.get(senderId);
            String senderName = senderProfile != null ? senderProfile.fullName() : null;
            Long parentSenderId = parentEntity != null ? parentEntity.getSenderId() : null;
            collaborationNotificationPublisher.publishTeamChatNotifications(
                    room, senderId, senderName, finalContent, parentSenderId);
        }

        broadcastEvent(roomId, TeamChatEventPayload.builder()
                .eventType("MESSAGE")
                .roomId(roomId)
                .messageId(saved.getId())
                .message(response)
                .build());

        return response;
    }

    @Transactional
    public TeamChatMessageResponse toggleReaction(Long roomId, Long messageId, Long userId, String rawEmoji) {
        requireRoomAndMembership(roomId, userId);

        String emoji = rawEmoji != null ? rawEmoji.trim() : "";
        if (emoji.isEmpty() || emoji.length() > 32) {
            throw new BusinessException(HttpStatus.BAD_REQUEST.value(), "Invalid emoji");
        }

        TeamChatMessageEntity msg = messageRepository.findByIdAndRoomId(messageId, roomId)
                .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND.value(), "Message not found in room"));
        if (Boolean.TRUE.equals(msg.getIsDeleted())) {
            throw new BusinessException(HttpStatus.BAD_REQUEST.value(), "Cannot react to a deleted message");
        }

        Optional<TeamChatMessageReactionEntity> existing =
                reactionRepository.findByMessageIdAndUserIdAndEmoji(messageId, userId, emoji);
        if (existing.isPresent()) {
            reactionRepository.delete(existing.get());
        } else {
            reactionRepository.save(TeamChatMessageReactionEntity.builder()
                    .roomId(roomId)
                    .messageId(messageId)
                    .userId(userId)
                    .emoji(emoji)
                    .createdAt(Instant.now())
                    .build());
        }

        TeamChatMessageEntity parentEntity = msg.getReplyToId() != null
                ? messageRepository.findByIdAndRoomId(msg.getReplyToId(), roomId).orElse(null)
                : null;
        Set<Long> userIds = new HashSet<>();
        userIds.add(msg.getSenderId());
        if (parentEntity != null) userIds.add(parentEntity.getSenderId());

        List<TeamChatMessageReactionEntity> updatedReactions =
                reactionRepository.findByMessageIdOrderByCreatedAtAsc(messageId);
        TeamChatAttachmentEntity attachment = msg.getAttachmentId() != null
                ? attachmentRepository.findByIdAndRoomId(msg.getAttachmentId(), roomId).orElse(null)
                : null;
        TeamChatMessageResponse updated = toMessageResponse(msg, resolveProfiles(userIds), parentEntity, updatedReactions, attachment);

        broadcastEvent(roomId, TeamChatEventPayload.builder()
                .eventType("REACTION_UPDATED")
                .roomId(roomId)
                .messageId(messageId)
                .message(updated)
                .reactions(updated.reactions())
                .build());

        return updated;
    }

    @Transactional
    public TeamChatMessageResponse deleteMessage(Long roomId, Long messageId, Long userId) {
        TeamChatRoomMemberEntity membership = requireMembership(roomId, userId);
        TeamChatMessageEntity msg = messageRepository.findByIdAndRoomId(messageId, roomId)
                .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND.value(), "Message not found in room"));

        boolean isModerator = "OWNER".equalsIgnoreCase(membership.getRole()) || "ADMIN".equalsIgnoreCase(membership.getRole());
        if (!Objects.equals(msg.getSenderId(), userId) && !isModerator) {
            throw new BusinessException(HttpStatus.FORBIDDEN.value(), "Only sender or room admin can delete this message");
        }

        TeamChatRoomEntity room = roomRepository.findById(roomId)
                .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND.value(), "Chat room not found"));

        Long oldAttachmentId = msg.getAttachmentId();
        msg.setIsDeleted(true);
        msg.setContent("Tin nhắn đã được thu hồi");
        msg.setAttachmentId(null);
        msg.setUpdatedAt(Instant.now());
        TeamChatMessageEntity saved = messageRepository.save(msg);

        if (oldAttachmentId != null && !messageRepository.existsByAttachmentIdAndIdNot(oldAttachmentId, messageId)) {
            attachmentRepository.findByIdAndRoomId(oldAttachmentId, roomId).ifPresent(att -> {
                attachmentRepository.delete(att);
                if (storageCleanupPort != null) {
                    storageCleanupPort.enqueueCleanup(new StorageCleanupRequest(
                            StorageObjectLocator.of(att.getStorageBucket(), att.getStorageKey()),
                            "TEAM_CHAT_ATTACHMENT",
                            String.valueOf(att.getId()),
                            room.getProjectId(),
                            null
                    ));
                }
            });
        }

        TeamChatMessageResponse updated = toMessageResponse(
                saved,
                resolveProfiles(Set.of(saved.getSenderId())),
                null,
                Collections.emptyList(),
                null);

        broadcastEvent(roomId, TeamChatEventPayload.builder()
                .eventType("MESSAGE_DELETED")
                .roomId(roomId)
                .messageId(messageId)
                .message(updated)
                .build());

        return updated;
    }

    @Transactional
    public void markRead(Long roomId, Long userId, Long lastReadMessageId) {
        TeamChatRoomMemberEntity member = requireMembership(roomId, userId);
        Long targetId = lastReadMessageId;
        if (targetId == null) {
            targetId = messageRepository.findFirstByRoomIdOrderByIdDesc(roomId)
                    .map(TeamChatMessageEntity::getId)
                    .orElse(null);
        }
        if (targetId != null) {
            member.setLastReadMessageId(targetId);
            member.setLastReadAt(Instant.now());
            memberRepository.save(member);
        }
    }

    @Transactional(readOnly = true)
    public List<UserProfileLiteDto> searchColleagues(Long currentUserId, String keyword) {
        String q = keyword != null ? keyword.trim() : "";
        return userProfilePort.searchLite(q, 25).stream()
                .filter(u -> u.id() != null && !Objects.equals(u.id(), currentUserId))
                .toList();
    }

    private TeamChatRoomEntity requireRoomAndMembership(Long roomId, Long userId) {
        TeamChatRoomEntity room = roomRepository.findById(roomId)
                .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND.value(), "Chat room not found"));
        requireMembership(roomId, userId);
        return room;
    }

    private TeamChatRoomMemberEntity requireMembership(Long roomId, Long userId) {
        return memberRepository.findByRoomIdAndUserId(roomId, userId)
                .orElseThrow(() -> new BusinessException(HttpStatus.FORBIDDEN.value(),
                        "You are not a member of this chat room"));
    }

    private long computeUnreadCount(Long roomId, TeamChatRoomMemberEntity myMember) {
        if (myMember == null || myMember.getLastReadMessageId() == null) {
            return messageRepository.countByRoomId(roomId);
        }
        return messageRepository.countByRoomIdAndIdGreaterThan(roomId, myMember.getLastReadMessageId());
    }

    private TeamChatMessageResponse toMessageResponse(
            TeamChatMessageEntity msg,
            Map<Long, UserProfileLiteDto> profiles,
            TeamChatMessageEntity parent,
            List<TeamChatMessageReactionEntity> reactions,
            TeamChatAttachmentEntity attachment) {
        UserProfileLiteDto sender = profiles.get(msg.getSenderId());
        String senderName = sender != null && sender.fullName() != null ? sender.fullName() : "User #" + msg.getSenderId();
        String senderAvatar = sender != null ? sender.avatarUrl() : null;

        TeamChatMessageResponse.ReplyPreview replyPreview = null;
        if (parent != null) {
            UserProfileLiteDto pSender = profiles.get(parent.getSenderId());
            String pName = pSender != null && pSender.fullName() != null ? pSender.fullName() : "User #" + parent.getSenderId();
            boolean parentDeleted = Boolean.TRUE.equals(parent.getIsDeleted());
            replyPreview = TeamChatMessageResponse.ReplyPreview.builder()
                    .id(parent.getId())
                    .senderId(parent.getSenderId())
                    .senderName(pName)
                    .content(parentDeleted ? "Tin nhắn đã được thu hồi" : parent.getContent())
                    .isDeleted(parentDeleted)
                    .build();
        }

        Map<String, List<Long>> grouped = new LinkedHashMap<>();
        for (TeamChatMessageReactionEntity r : reactions) {
            grouped.computeIfAbsent(r.getEmoji(), k -> new ArrayList<>()).add(r.getUserId());
        }
        List<TeamChatMessageResponse.ReactionSummary> reactionSummaries = grouped.entrySet().stream()
                .map(entry -> TeamChatMessageResponse.ReactionSummary.builder()
                        .emoji(entry.getKey())
                        .count(entry.getValue().size())
                        .userIds(entry.getValue())
                        .build())
                .toList();

        boolean deleted = Boolean.TRUE.equals(msg.getIsDeleted());
        return TeamChatMessageResponse.builder()
                .id(msg.getId())
                .roomId(msg.getRoomId())
                .senderId(msg.getSenderId())
                .senderName(senderName)
                .senderAvatarUrl(senderAvatar)
                .content(deleted ? "Tin nhắn đã được thu hồi" : msg.getContent())
                .messageType(msg.getMessageType())
                .replyToId(msg.getReplyToId())
                .replyTo(replyPreview)
                .isDeleted(deleted)
                .createdAt(msg.getCreatedAt())
                .updatedAt(msg.getUpdatedAt())
                .reactions(reactionSummaries)
                .attachmentId(!deleted && attachment != null ? attachment.getId() : null)
                .attachmentFileName(!deleted && attachment != null ? attachment.getOriginalName() : null)
                .attachmentContentType(!deleted && attachment != null ? attachment.getContentType() : null)
                .attachmentFileSize(!deleted && attachment != null ? attachment.getFileSize() : null)
                .build();
    }

    private TeamChatRoomResponse.MemberSummary toMemberSummary(
            TeamChatRoomMemberEntity member,
            UserProfileLiteDto profile) {
        return TeamChatRoomResponse.MemberSummary.builder()
                .userId(member.getUserId())
                .fullName(profile != null && profile.fullName() != null ? profile.fullName() : "User #" + member.getUserId())
                .email(null)
                .avatarUrl(profile != null ? profile.avatarUrl() : null)
                .role(member.getRole())
                .joinedAt(member.getJoinedAt())
                .build();
    }

    private Map<Long, UserProfileLiteDto> resolveProfiles(Set<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<Long, UserProfileLiteDto> map = new HashMap<>();
        for (UserProfileLiteDto profile : userProfilePort.findLiteByIds(userIds)) {
            if (profile.id() != null) {
                map.put(profile.id(), profile);
            }
        }
        return map;
    }

    private void broadcastEvent(Long roomId, TeamChatEventPayload payload) {
        String destination = "/topic/team-chat/rooms/" + roomId;
        RealtimeAfterCommitDispatcher.runAfterCommit(() -> {
            try {
                messagingTemplate.convertAndSend(destination, payload);
            } catch (Exception e) {
                log.warn("[TeamChat] Failed to broadcast {} to {}: {}", payload.eventType(), destination, e.getMessage());
            }
        });
    }
}
