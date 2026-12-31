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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CollaborationNotificationPublisherTest {

    @Mock
    private ApplicationEventPublisher eventPublisher;
    @Mock
    private ProjectMemberRepository projectMemberRepository;
    @Mock
    private TeamChatRoomMemberRepository teamChatRoomMemberRepository;
    @Mock
    private ProjectRepository projectRepository;
    @Mock
    private UserProfilePort userProfilePort;

    private CollaborationNotificationPublisher publisher() {
        return new CollaborationNotificationPublisher(
                eventPublisher,
                projectMemberRepository,
                teamChatRoomMemberRepository,
                projectRepository,
                userProfilePort,
                new ChatMentionResolver());
    }

    @Test
    void teamChatDeduplicatesMentionAndReplyForSameUserAndOmitsMessageBody() {
        TeamChatRoomEntity room = TeamChatRoomEntity.builder()
                .id(77L)
                .projectId(10L)
                .name("Core Dev")
                .build();
        when(teamChatRoomMemberRepository.findByRoomId(77L)).thenReturn(List.of(
                TeamChatRoomMemberEntity.builder().roomId(77L).userId(1L).build(),
                TeamChatRoomMemberEntity.builder().roomId(77L).userId(2L).build(),
                TeamChatRoomMemberEntity.builder().roomId(77L).userId(3L).build()
        ));
        when(userProfilePort.findMentionTargets(Set.of(1L, 2L, 3L))).thenReturn(List.of(
                new UserMentionTargetDto(1L, "Alice", "alice@example.com"),
                new UserMentionTargetDto(2L, "Bob", "bob@example.com"),
                new UserMentionTargetDto(3L, "Carol", "carol@example.com")
        ));

        publisher().publishTeamChatNotifications(room, 1L, "Alice", "secret-body @Bob check", 2L);

        ArgumentCaptor<UserNotificationsRequestedEvent> captor =
                ArgumentCaptor.forClass(UserNotificationsRequestedEvent.class);
        verify(eventPublisher).publishEvent(captor.capture());

        List<SystemNotificationCommandDto> commands = captor.getValue().commands();
        assertThat(commands).hasSize(1);
        SystemNotificationCommandDto cmd = commands.getFirst();
        assertThat(cmd.targetUserId()).isEqualTo(2L);
        assertThat(cmd.type()).isEqualTo(NotificationTypeDto.MENTION);
        assertThat(cmd.category()).isEqualTo(NotificationCategoryDto.CHAT_MENTION_AND_REPLY);
        assertThat(cmd.linkAction()).isEqualTo("/chat?room=77");
        assertThat(cmd.projectId()).isEqualTo(10L);
        assertThat(cmd.message()).doesNotContain("secret-body");
    }

    @Test
    void projectChatMentionsSkipLookupWhenNoAtSymbol() {
        publisher().publishProjectChatMentions(10L, 1L, "Alice", "normal chat message");
        verifyNoInteractions(projectMemberRepository, userProfilePort, eventPublisher);
    }

    @Test
    void projectChatMentionsPublishWithoutMessageBody() {
        when(projectMemberRepository.findMembers(10L)).thenReturn(List.of(
                ProjectMemberEntity.builder().projectId(10L).userId(1L).build(),
                ProjectMemberEntity.builder().projectId(10L).userId(2L).build()
        ));
        when(userProfilePort.findMentionTargets(Set.of(1L, 2L))).thenReturn(List.of(
                new UserMentionTargetDto(1L, "Alice", "a@x.com"),
                new UserMentionTargetDto(2L, "Bob", "b@x.com")
        ));
        when(projectRepository.findById(10L)).thenReturn(Optional.of(ProjectEntity.builder().id(10L).name("TaskPilot").build()));

        publisher().publishProjectChatMentions(10L, 1L, "Alice", "top-secret @Bob");

        ArgumentCaptor<UserNotificationsRequestedEvent> captor =
                ArgumentCaptor.forClass(UserNotificationsRequestedEvent.class);
        verify(eventPublisher).publishEvent(captor.capture());

        SystemNotificationCommandDto cmd = captor.getValue().commands().getFirst();
        assertThat(cmd.targetUserId()).isEqualTo(2L);
        assertThat(cmd.category()).isEqualTo(NotificationCategoryDto.CHAT_MENTION);
        assertThat(cmd.linkAction()).isEqualTo("/chat?project=10");
        assertThat(cmd.message()).contains("Alice").contains("TaskPilot").doesNotContain("top-secret");
    }

    @Test
    void meetingStartedNotifiesAllMembersExceptHost() {
        when(projectMemberRepository.findMembers(10L)).thenReturn(List.of(
                ProjectMemberEntity.builder().projectId(10L).userId(1L).build(),
                ProjectMemberEntity.builder().projectId(10L).userId(2L).build(),
                ProjectMemberEntity.builder().projectId(10L).userId(3L).build()
        ));

        publisher().publishMeetingStarted(10L, 55L, "Daily Standup", 1L, "Alice");

        ArgumentCaptor<UserNotificationsRequestedEvent> captor =
                ArgumentCaptor.forClass(UserNotificationsRequestedEvent.class);
        verify(eventPublisher).publishEvent(captor.capture());

        List<SystemNotificationCommandDto> commands = captor.getValue().commands();
        assertThat(commands).extracting(SystemNotificationCommandDto::targetUserId).containsExactlyInAnyOrder(2L, 3L);
        assertThat(commands).allSatisfy(cmd -> {
            assertThat(cmd.category()).isEqualTo(NotificationCategoryDto.MEETING_STARTED);
            assertThat(cmd.type()).isEqualTo(NotificationTypeDto.SYSTEM);
            assertThat(cmd.linkAction()).isEqualTo("/projects/10/meetings?join=55");
        });
    }
}
