package com.taskpilot.projects.chat.service;

import com.taskpilot.contracts.user.dto.CurrentActor;
import com.taskpilot.contracts.user.dto.UserProfileLiteDto;
import com.taskpilot.contracts.user.port.out.UserProfilePort;
import com.taskpilot.infrastructure.exception.BusinessException;
import com.taskpilot.projects.chat.dto.ChatMessageResponse;
import com.taskpilot.projects.chat.dto.SendChatMessageRequest;
import com.taskpilot.projects.common.entity.ProjectChatMessageEntity;
import com.taskpilot.projects.common.entity.ProjectChatMessageReactionEntity;
import com.taskpilot.projects.common.repository.ProjectChatMessageReactionRepository;
import com.taskpilot.projects.common.repository.ProjectChatMessageRepository;
import com.taskpilot.projects.common.repository.ProjectFileRepository;
import com.taskpilot.projects.common.service.ProjectSecurityService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ProjectChatServiceTest {

    @Mock
    private ProjectChatMessageRepository chatMessageRepository;

    @Mock
    private ProjectFileRepository projectFileRepository;

    @Mock
    private ProjectSecurityService projectSecurityService;

    @Mock
    private UserProfilePort userProfilePort;

    @Mock
    private ProjectChatBroadcaster broadcaster;

    @Mock
    private ProjectChatMessageReactionRepository reactionRepository;

    @InjectMocks
    private ProjectChatService projectChatService;

    private final Long projectId = 5L;
    private final Long userId = 42L;
    private final CurrentActor actor = new CurrentActor(userId, "alice@example.com", "USER", 1L);

    @Test
    void sendMessage_success() {
        SendChatMessageRequest request = new SendChatMessageRequest("Hello team!", "TEXT", null);
        ProjectChatMessageEntity savedEntity = ProjectChatMessageEntity.builder()
                .id(101L)
                .projectId(projectId)
                .senderId(userId)
                .content("Hello team!")
                .messageType("TEXT")
                .build();

        when(chatMessageRepository.save(any())).thenReturn(savedEntity);
        when(userProfilePort.findLiteById(userId)).thenReturn(Optional.of(new UserProfileLiteDto(userId, "Alice", "/avatar.png")));

        ChatMessageResponse response = projectChatService.sendMessage(projectId, actor, request);

        assertNotNull(response);
        assertEquals(101L, response.id());
        assertEquals("Hello team!", response.content());
        assertEquals("Alice", response.senderName());

        verify(projectSecurityService).requireActiveProject(projectId);
        verify(projectSecurityService).validateMember(projectId, userId);
        verify(broadcaster).broadcast(projectId, response);
    }

    @Test
    void sendMessage_blankContent_throwsBadRequest() {
        SendChatMessageRequest request = new SendChatMessageRequest("   ", "TEXT", null);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> projectChatService.sendMessage(projectId, actor, request));
        assertEquals(400, ex.getStatus());
        verify(chatMessageRepository, never()).save(any());
    }

    @Test
    void getChatHistory_success() {
        ProjectChatMessageEntity entity = ProjectChatMessageEntity.builder()
                .id(1L)
                .projectId(projectId)
                .senderId(userId)
                .content("First message")
                .build();
        PageRequest pageRequest = PageRequest.of(0, 50);
        when(chatMessageRepository.findByProjectIdOrderByCreatedAtDesc(projectId, pageRequest))
                .thenReturn(new PageImpl<>(List.of(entity)));
        when(userProfilePort.findLiteByIds(anySet()))
                .thenReturn(List.of(new UserProfileLiteDto(userId, "Alice", "/avatar.png")));

        Page<ChatMessageResponse> history = projectChatService.getChatHistory(projectId, userId, pageRequest);

        assertEquals(1, history.getTotalElements());
        assertEquals("First message", history.getContent().get(0).content());
        assertEquals("Alice", history.getContent().get(0).senderName());
    }

    @Test
    void getMessagesSince_returnsOnlyNewerMessagesOldestFirst() {
        ProjectChatMessageEntity m1 = ProjectChatMessageEntity.builder()
                .id(11L).projectId(projectId).senderId(userId).content("one").build();
        ProjectChatMessageEntity m2 = ProjectChatMessageEntity.builder()
                .id(12L).projectId(projectId).senderId(userId).content("two").build();
        when(chatMessageRepository.findByProjectIdAndIdGreaterThanOrderByIdAsc(eq(projectId), eq(10L), any()))
                .thenReturn(List.of(m1, m2));
        when(userProfilePort.findLiteByIds(anySet()))
                .thenReturn(List.of(new UserProfileLiteDto(userId, "Alice", "/avatar.png")));

        List<ChatMessageResponse> result = projectChatService.getMessagesSince(projectId, userId, 10L, 50);

        assertEquals(List.of(11L, 12L), result.stream().map(ChatMessageResponse::id).toList());
        assertEquals("Alice", result.get(0).senderName());
        verify(projectSecurityService).requireProjectExists(projectId);
        verify(projectSecurityService).validateMember(projectId, userId);
    }

    @Test
    void getMessagesSince_noNewMessages_skipsProfileAndFileLookups() {
        when(chatMessageRepository.findByProjectIdAndIdGreaterThanOrderByIdAsc(eq(projectId), eq(99L), any()))
                .thenReturn(List.of());

        List<ChatMessageResponse> result = projectChatService.getMessagesSince(projectId, userId, 99L, 50);

        assertTrue(result.isEmpty());
        verifyNoInteractions(userProfilePort);
        verifyNoInteractions(projectFileRepository);
    }

    @Test
    void getMessagesSince_clampsLimitAndNegativeAfterId() {
        when(chatMessageRepository.findByProjectIdAndIdGreaterThanOrderByIdAsc(eq(projectId), eq(0L), any()))
                .thenReturn(List.of());

        projectChatService.getMessagesSince(projectId, userId, -5L, 100_000);

        org.mockito.ArgumentCaptor<org.springframework.data.domain.Pageable> captor =
                org.mockito.ArgumentCaptor.forClass(org.springframework.data.domain.Pageable.class);
        verify(chatMessageRepository).findByProjectIdAndIdGreaterThanOrderByIdAsc(eq(projectId), eq(0L), captor.capture());
        assertEquals(100, captor.getValue().getPageSize());
    }

    @Test
    void getMessagesSince_nonMember_isRejectedBeforeQuerying() {
        doThrow(new BusinessException(403, "You are not a member of this project"))
                .when(projectSecurityService).validateMember(projectId, userId);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> projectChatService.getMessagesSince(projectId, userId, 0L, 50));

        assertEquals(403, ex.getStatus());
        verifyNoInteractions(chatMessageRepository);
    }

    @Test
    void toggleReaction_addsAndBroadcastsReaction() {
        ProjectChatMessageEntity entity = ProjectChatMessageEntity.builder()
                .id(101L).projectId(projectId).senderId(userId).content("Ship it").messageType("TEXT").build();
        when(chatMessageRepository.findByIdAndProjectIdForUpdate(101L, projectId)).thenReturn(Optional.of(entity));
        when(reactionRepository.findByMessageIdAndUserIdAndEmoji(101L, userId, "👍")).thenReturn(Optional.empty());
        when(reactionRepository.findByMessageIdOrderByCreatedAtAsc(101L)).thenReturn(List.of(
                ProjectChatMessageReactionEntity.builder().projectId(projectId).messageId(101L).userId(userId).emoji("👍").build()
        ));
        when(userProfilePort.findLiteById(userId)).thenReturn(Optional.of(new UserProfileLiteDto(userId, "Alice", null)));

        ChatMessageResponse response = projectChatService.toggleReaction(projectId, 101L, userId, "👍");

        verify(reactionRepository).save(any(ProjectChatMessageReactionEntity.class));
        assertEquals(1, response.reactions().size());
        assertEquals("👍", response.reactions().getFirst().emoji());
        assertEquals(1L, response.reactions().getFirst().count());
        verify(broadcaster).broadcast(projectId, response);
    }

    @Test
    void toggleReaction_removesExistingReaction() {
        ProjectChatMessageEntity entity = ProjectChatMessageEntity.builder()
                .id(101L).projectId(projectId).senderId(userId).content("Ship it").messageType("TEXT").build();
        ProjectChatMessageReactionEntity existing = ProjectChatMessageReactionEntity.builder()
                .id(9L).projectId(projectId).messageId(101L).userId(userId).emoji("🔥").build();
        when(chatMessageRepository.findByIdAndProjectIdForUpdate(101L, projectId)).thenReturn(Optional.of(entity));
        when(reactionRepository.findByMessageIdAndUserIdAndEmoji(101L, userId, "🔥")).thenReturn(Optional.of(existing));
        when(reactionRepository.findByMessageIdOrderByCreatedAtAsc(101L)).thenReturn(List.of());
        when(userProfilePort.findLiteById(userId)).thenReturn(Optional.of(new UserProfileLiteDto(userId, "Alice", null)));

        ChatMessageResponse response = projectChatService.toggleReaction(projectId, 101L, userId, "🔥");

        verify(reactionRepository).delete(existing);
        assertTrue(response.reactions().isEmpty());
        verify(broadcaster).broadcast(projectId, response);
    }

    @Test
    void toggleReaction_rejectsInvalidEmojiAndForeignMessage() {
        BusinessException badEmoji = assertThrows(BusinessException.class,
                () -> projectChatService.toggleReaction(projectId, 101L, userId, "   "));
        assertEquals(400, badEmoji.getStatus());

        when(chatMessageRepository.findByIdAndProjectIdForUpdate(999L, projectId)).thenReturn(Optional.empty());
        BusinessException notFound = assertThrows(BusinessException.class,
                () -> projectChatService.toggleReaction(projectId, 999L, userId, "👍"));
        assertEquals(404, notFound.getStatus());
    }
}
