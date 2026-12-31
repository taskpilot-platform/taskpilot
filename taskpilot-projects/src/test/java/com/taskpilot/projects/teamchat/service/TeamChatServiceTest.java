package com.taskpilot.projects.teamchat.service;

import com.taskpilot.contracts.storage.StorageCleanupPort;
import com.taskpilot.contracts.storage.StorageCleanupRequest;
import com.taskpilot.contracts.user.dto.CurrentActor;
import com.taskpilot.contracts.user.dto.UserProfileLiteDto;
import com.taskpilot.contracts.user.port.out.UserProfilePort;
import com.taskpilot.infrastructure.exception.BusinessException;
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
import com.taskpilot.projects.teamchat.dto.CreateTeamChatRoomRequest;
import com.taskpilot.projects.teamchat.dto.SendTeamChatMessageRequest;
import com.taskpilot.projects.teamchat.dto.TeamChatMessageResponse;
import com.taskpilot.projects.teamchat.dto.TeamChatRoomResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class TeamChatServiceTest {

    @Mock
    private TeamChatRoomRepository roomRepository;
    @Mock
    private TeamChatRoomMemberRepository memberRepository;
    @Mock
    private TeamChatMessageRepository messageRepository;
    @Mock
    private TeamChatMessageReactionRepository reactionRepository;
    @Mock
    private TeamChatAttachmentRepository attachmentRepository;
    @Mock
    private StorageCleanupPort storageCleanupPort;
    @Mock
    private UserProfilePort userProfilePort;
    @Mock
    private SimpMessagingTemplate messagingTemplate;

    @InjectMocks
    private TeamChatService teamChatService;

    private final CurrentActor actor = new CurrentActor(10L, "alice@taskpilot.io", "USER", 1L);

    @Test
    void createGroupRoom_addsCreatorAndColleaguesAndWelcomeMessage() {
        when(roomRepository.save(any(TeamChatRoomEntity.class))).thenAnswer(inv -> {
            TeamChatRoomEntity e = inv.getArgument(0);
            e.setId(55L);
            return e;
        });
        when(userProfilePort.findLiteByIds(Set.of(10L, 20L))).thenReturn(List.of(
                new UserProfileLiteDto(10L, "Alice", null),
                new UserProfileLiteDto(20L, "Bob", null)
        ));
        when(memberRepository.save(any(TeamChatRoomMemberEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        when(messageRepository.save(any(TeamChatMessageEntity.class))).thenAnswer(inv -> {
            TeamChatMessageEntity m = inv.getArgument(0);
            m.setId(1L);
            return m;
        });

        TeamChatRoomResponse res = teamChatService.createGroupRoom(
                actor,
                new CreateTeamChatRoomRequest("Engineering War Room", List.of(20L), true));

        assertEquals(55L, res.id());
        assertEquals("GROUP", res.type());
        assertEquals(2, res.members().size());
        assertEquals("OWNER", res.members().get(0).role());
        assertTrue(res.lastMessage().contains("Engineering War Room"));
    }

    @Test
    void sendMessage_withReplyToId_populatesReplyPreview() {
        TeamChatRoomEntity room = TeamChatRoomEntity.builder().id(55L).name("War Room").createdBy(10L).build();
        TeamChatRoomMemberEntity membership = TeamChatRoomMemberEntity.builder().roomId(55L).userId(10L).role("OWNER").build();
        TeamChatMessageEntity parent = TeamChatMessageEntity.builder()
                .id(101L).roomId(55L).senderId(20L).content("Deployment window at 5 PM").createdAt(Instant.now()).build();

        when(roomRepository.findById(55L)).thenReturn(Optional.of(room));
        when(memberRepository.findByRoomIdAndUserId(55L, 10L)).thenReturn(Optional.of(membership));
        when(messageRepository.findByIdAndRoomId(101L, 55L)).thenReturn(Optional.of(parent));
        when(messageRepository.save(any(TeamChatMessageEntity.class))).thenAnswer(inv -> {
            TeamChatMessageEntity e = inv.getArgument(0);
            e.setId(102L);
            return e;
        });
        when(userProfilePort.findLiteByIds(Set.of(10L, 20L))).thenReturn(List.of(
                new UserProfileLiteDto(10L, "Alice", null),
                new UserProfileLiteDto(20L, "Bob", null)
        ));

        TeamChatMessageResponse res = teamChatService.sendMessage(
                55L, actor, new SendTeamChatMessageRequest("Got it! 🚀", "TEXT", 101L));

        assertEquals(102L, res.id());
        assertEquals(101L, res.replyToId());
        assertNotNull(res.replyTo());
        assertEquals("Bob", res.replyTo().senderName());
        assertEquals("Deployment window at 5 PM", res.replyTo().content());
    }

    @Test
    void toggleReaction_addsAndRemovesReactionWithAggregatedCounts() {
        TeamChatRoomEntity room = TeamChatRoomEntity.builder().id(55L).name("War Room").createdBy(10L).build();
        TeamChatRoomMemberEntity membership = TeamChatRoomMemberEntity.builder().roomId(55L).userId(10L).role("MEMBER").build();
        TeamChatMessageEntity msg = TeamChatMessageEntity.builder()
                .id(102L).roomId(55L).senderId(20L).content("Shipped PR").isDeleted(false).createdAt(Instant.now()).build();

        when(roomRepository.findById(55L)).thenReturn(Optional.of(room));
        when(memberRepository.findByRoomIdAndUserId(55L, 10L)).thenReturn(Optional.of(membership));
        when(messageRepository.findByIdAndRoomId(102L, 55L)).thenReturn(Optional.of(msg));
        when(reactionRepository.findByMessageIdAndUserIdAndEmoji(102L, 10L, "🔥")).thenReturn(Optional.empty());
        when(reactionRepository.findByMessageIdOrderByCreatedAtAsc(102L)).thenReturn(List.of(
                TeamChatMessageReactionEntity.builder().roomId(55L).messageId(102L).userId(10L).emoji("🔥").build()
        ));
        when(userProfilePort.findLiteByIds(Set.of(20L))).thenReturn(List.of(new UserProfileLiteDto(20L, "Bob", null)));

        TeamChatMessageResponse res = teamChatService.toggleReaction(55L, 102L, 10L, "🔥");

        verify(reactionRepository).save(any(TeamChatMessageReactionEntity.class));
        assertEquals(1, res.reactions().size());
        assertEquals("🔥", res.reactions().getFirst().emoji());
        assertEquals(1L, res.reactions().getFirst().count());
    }

    @Test
    void foreignUserCannotAccessRoom() {
        TeamChatRoomEntity room = TeamChatRoomEntity.builder().id(55L).name("Private").createdBy(99L).build();
        when(roomRepository.findById(55L)).thenReturn(Optional.of(room));
        when(memberRepository.findByRoomIdAndUserId(55L, 10L)).thenReturn(Optional.empty());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> teamChatService.toggleReaction(55L, 1L, 10L, "👍"));
        assertEquals(HttpStatus.FORBIDDEN.value(), ex.getStatus());
    }

    @Test
    void sendMessage_attachmentOnly_derivesImageTypeAndFilename() {
        TeamChatRoomEntity room = TeamChatRoomEntity.builder().id(55L).name("War Room").createdBy(10L).build();
        TeamChatRoomMemberEntity membership = TeamChatRoomMemberEntity.builder().roomId(55L).userId(10L).role("MEMBER").build();
        TeamChatAttachmentEntity att = TeamChatAttachmentEntity.builder()
                .id(77L).roomId(55L).uploaderId(10L).originalName("shot.png")
                .contentType("image/png").fileSize(1234L).storageKey("team-chat/55/attachments/k-shot.png")
                .storageBucket("documents").build();

        when(roomRepository.findById(55L)).thenReturn(Optional.of(room));
        when(memberRepository.findByRoomIdAndUserId(55L, 10L)).thenReturn(Optional.of(membership));
        when(attachmentRepository.findByIdAndRoomId(77L, 55L)).thenReturn(Optional.of(att));
        when(messageRepository.save(any(TeamChatMessageEntity.class))).thenAnswer(inv -> {
            TeamChatMessageEntity e = inv.getArgument(0);
            e.setId(200L);
            return e;
        });
        when(userProfilePort.findLiteByIds(Set.of(10L))).thenReturn(List.of(new UserProfileLiteDto(10L, "Alice", null)));

        TeamChatMessageResponse res = teamChatService.sendMessage(
                55L, actor, new SendTeamChatMessageRequest("   ", "TEXT", null, 77L));

        assertEquals("IMAGE", res.messageType());
        assertEquals("shot.png", res.content());
        assertEquals(77L, res.attachmentId());
        assertEquals("shot.png", res.attachmentFileName());
    }

    @Test
    void sendMessage_rejectsBlankWithoutAttachmentAndForeignUploaderAttachment() {
        TeamChatRoomEntity room = TeamChatRoomEntity.builder().id(55L).name("War Room").createdBy(10L).build();
        TeamChatRoomMemberEntity membership = TeamChatRoomMemberEntity.builder().roomId(55L).userId(10L).role("MEMBER").build();
        when(roomRepository.findById(55L)).thenReturn(Optional.of(room));
        when(memberRepository.findByRoomIdAndUserId(55L, 10L)).thenReturn(Optional.of(membership));

        BusinessException blank = assertThrows(BusinessException.class,
                () -> teamChatService.sendMessage(55L, actor, new SendTeamChatMessageRequest("  ", "TEXT", null, null)));
        assertEquals(400, blank.getStatus());

        TeamChatAttachmentEntity otherUserAtt = TeamChatAttachmentEntity.builder()
                .id(88L).roomId(55L).uploaderId(999L).originalName("secret.pdf").build();
        when(attachmentRepository.findByIdAndRoomId(88L, 55L)).thenReturn(Optional.of(otherUserAtt));
        BusinessException notFound = assertThrows(BusinessException.class,
                () -> teamChatService.sendMessage(55L, actor, new SendTeamChatMessageRequest("hi", "FILE", null, 88L)));
        assertEquals(404, notFound.getStatus());
    }

    @Test
    void deleteMessage_clearsAttachmentAndEnqueuesCleanupWhenUnreferenced() {
        TeamChatRoomEntity room = TeamChatRoomEntity.builder().id(55L).name("War Room").projectId(12L).createdBy(10L).build();
        TeamChatRoomMemberEntity membership = TeamChatRoomMemberEntity.builder().roomId(55L).userId(10L).role("OWNER").build();
        TeamChatMessageEntity msg = TeamChatMessageEntity.builder()
                .id(300L).roomId(55L).senderId(10L).content("pic.png").attachmentId(77L).isDeleted(false).build();
        TeamChatAttachmentEntity att = TeamChatAttachmentEntity.builder()
                .id(77L).roomId(55L).uploaderId(10L).originalName("pic.png")
                .storageKey("team-chat/55/attachments/k-pic.png").storageBucket("documents").build();

        when(memberRepository.findByRoomIdAndUserId(55L, 10L)).thenReturn(Optional.of(membership));
        when(messageRepository.findByIdAndRoomId(300L, 55L)).thenReturn(Optional.of(msg));
        when(roomRepository.findById(55L)).thenReturn(Optional.of(room));
        when(messageRepository.save(any(TeamChatMessageEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        when(messageRepository.existsByAttachmentIdAndIdNot(77L, 300L)).thenReturn(false);
        when(attachmentRepository.findByIdAndRoomId(77L, 55L)).thenReturn(Optional.of(att));
        when(userProfilePort.findLiteByIds(Set.of(10L))).thenReturn(List.of(new UserProfileLiteDto(10L, "Alice", null)));

        TeamChatMessageResponse res = teamChatService.deleteMessage(55L, 300L, 10L);

        assertTrue(res.isDeleted());
        assertNull(res.attachmentId());
        verify(attachmentRepository).delete(att);
        verify(storageCleanupPort).enqueueCleanup(any(StorageCleanupRequest.class));
    }
}
