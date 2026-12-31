package com.taskpilot.projects.common.service;

import com.taskpilot.contracts.user.dto.NotificationCategoryDto;
import com.taskpilot.contracts.user.dto.NotificationTypeDto;
import com.taskpilot.contracts.user.dto.SystemNotificationCommandDto;
import com.taskpilot.contracts.user.dto.UserMentionTargetDto;
import com.taskpilot.contracts.user.event.UserNotificationsRequestedEvent;
import com.taskpilot.contracts.user.port.out.UserProfilePort;
import com.taskpilot.projects.common.entity.ProjectEntity;
import com.taskpilot.projects.common.entity.ProjectMemberEntity;
import com.taskpilot.projects.common.entity.TeamChatRoomEntity;
import com.taskpilot.projects.common.entity.TeamChatRoomMemberEntity;
import com.taskpilot.projects.common.repository.ProjectMemberRepository;
import com.taskpilot.projects.common.repository.ProjectRepository;
import com.taskpilot.projects.common.repository.TeamChatRoomMemberRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Publishes high-signal collaboration notifications after business commit.
 * Message bodies are intentionally omitted so private text is never sent to push providers.
 */
@Component
@RequiredArgsConstructor
public class CollaborationNotificationPublisher {

    private final ApplicationEventPublisher eventPublisher;
    private final ProjectMemberRepository projectMemberRepository;
    private final TeamChatRoomMemberRepository teamChatRoomMemberRepository;
    private final ProjectRepository projectRepository;
    private final UserProfilePort userProfilePort;
    private final ChatMentionResolver mentionResolver;

    public void publishProjectChatMentions(Long projectId, Long senderId, String senderName, String content) {
        if (projectId == null || content == null || !content.contains("@")) {
            return;
        }
        Set<Long> memberIds = projectMemberRepository.findMembers(projectId).stream()
                .map(ProjectMemberEntity::getUserId)
                .filter(Objects::nonNull)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (memberIds.isEmpty()) {
            return;
        }
        List<UserMentionTargetDto> candidates = userProfilePort.findMentionTargets(memberIds);
        Set<Long> mentionedIds = mentionResolver.resolveMentionedUserIds(content, candidates, senderId);
        if (mentionedIds.isEmpty()) {
            return;
        }

        String projectName = projectRepository.findById(projectId)
                .map(ProjectEntity::getName)
                .filter(n -> n != null && !n.isBlank())
                .orElse("Dự án #" + projectId);
        String safeSender = safeName(senderName, senderId);
        String link = "/chat?project=" + projectId;

        List<SystemNotificationCommandDto> commands = new ArrayList<>(mentionedIds.size());
        for (Long recipientId : mentionedIds) {
            commands.add(new SystemNotificationCommandDto(
                    recipientId,
                    "Nhắc đến bạn trong kênh dự án",
                    safeSender + " đã nhắc đến bạn trong #" + projectName,
                    link,
                    NotificationTypeDto.MENTION,
                    projectId,
                    null,
                    NotificationCategoryDto.CHAT_MENTION));
        }
        eventPublisher.publishEvent(new UserNotificationsRequestedEvent(commands));
    }

    public void publishTeamChatNotifications(
            TeamChatRoomEntity room,
            Long senderId,
            String senderName,
            String content,
            Long replyParentSenderId) {
        if (room == null || room.getId() == null) {
            return;
        }
        boolean mayHaveMentions = content != null && content.contains("@");
        boolean hasReply = replyParentSenderId != null && !Objects.equals(replyParentSenderId, senderId);
        if (!mayHaveMentions && !hasReply) {
            return;
        }

        Set<Long> memberIds = teamChatRoomMemberRepository.findByRoomId(room.getId()).stream()
                .map(TeamChatRoomMemberEntity::getUserId)
                .filter(Objects::nonNull)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (memberIds.isEmpty()) {
            return;
        }

        Set<Long> mentionedIds = Set.of();
        if (mayHaveMentions) {
            List<UserMentionTargetDto> candidates = userProfilePort.findMentionTargets(memberIds);
            mentionedIds = mentionResolver.resolveMentionedUserIds(content, candidates, senderId);
        }

        Long eligibleReplyUserId = (hasReply && memberIds.contains(replyParentSenderId))
                ? replyParentSenderId
                : null;
        if (mentionedIds.isEmpty() && eligibleReplyUserId == null) {
            return;
        }

        String roomName = (room.getName() != null && !room.getName().isBlank())
                ? room.getName()
                : "Phòng chat #" + room.getId();
        String safeSender = safeName(senderName, senderId);
        String link = "/chat?room=" + room.getId();
        Long projectId = room.getProjectId();

        List<SystemNotificationCommandDto> commands = new ArrayList<>();
        for (Long recipientId : mentionedIds) {
            boolean alsoReplied = Objects.equals(recipientId, eligibleReplyUserId);
            NotificationCategoryDto category = alsoReplied
                    ? NotificationCategoryDto.CHAT_MENTION_AND_REPLY
                    : NotificationCategoryDto.CHAT_MENTION;
            String message = alsoReplied
                    ? safeSender + " đã trả lời và nhắc đến bạn trong \"" + roomName + "\""
                    : safeSender + " đã nhắc đến bạn trong \"" + roomName + "\"";
            commands.add(new SystemNotificationCommandDto(
                    recipientId,
                    alsoReplied ? "Trả lời & nhắc đến bạn" : "Nhắc đến bạn trong phòng chat",
                    message,
                    link,
                    NotificationTypeDto.MENTION,
                    projectId,
                    null,
                    category));
        }

        if (eligibleReplyUserId != null && !mentionedIds.contains(eligibleReplyUserId)) {
            commands.add(new SystemNotificationCommandDto(
                    eligibleReplyUserId,
                    "Trả lời tin nhắn của bạn",
                    safeSender + " đã trả lời tin nhắn của bạn trong \"" + roomName + "\"",
                    link,
                    NotificationTypeDto.REPLY,
                    projectId,
                    null,
                    NotificationCategoryDto.CHAT_REPLY));
        }

        if (!commands.isEmpty()) {
            eventPublisher.publishEvent(new UserNotificationsRequestedEvent(commands));
        }
    }

    public void publishMeetingStarted(
            Long projectId,
            Long meetingId,
            String meetingTitle,
            Long hostId,
            String hostName) {
        if (projectId == null || meetingId == null) {
            return;
        }
        Set<Long> recipientIds = projectMemberRepository.findMembers(projectId).stream()
                .map(ProjectMemberEntity::getUserId)
                .filter(id -> id != null && !Objects.equals(id, hostId))
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (recipientIds.isEmpty()) {
            return;
        }

        String safeHost = safeName(hostName, hostId);
        String safeTitle = (meetingTitle != null && !meetingTitle.isBlank()) ? meetingTitle.trim() : "Cuộc họp mới";
        String link = "/projects/" + projectId + "/meetings?join=" + meetingId;

        List<SystemNotificationCommandDto> commands = new ArrayList<>(recipientIds.size());
        for (Long recipientId : recipientIds) {
            commands.add(new SystemNotificationCommandDto(
                    recipientId,
                    "Cuộc họp đang diễn ra",
                    safeHost + " đã bắt đầu cuộc họp \"" + safeTitle + "\"",
                    link,
                    NotificationTypeDto.SYSTEM,
                    projectId,
                    null,
                    NotificationCategoryDto.MEETING_STARTED));
        }
        eventPublisher.publishEvent(new UserNotificationsRequestedEvent(commands));
    }

    private static String safeName(String name, Long userId) {
        if (name != null && !name.isBlank()) {
            return name.trim();
        }
        return userId != null ? "User #" + userId : "Thành viên";
    }
}
