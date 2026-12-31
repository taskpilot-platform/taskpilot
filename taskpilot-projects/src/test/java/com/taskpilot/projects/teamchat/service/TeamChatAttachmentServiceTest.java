package com.taskpilot.projects.teamchat.service;

import com.taskpilot.contracts.storage.StorageCleanupPort;
import com.taskpilot.contracts.storage.StorageCleanupRequest;
import com.taskpilot.infrastructure.exception.BusinessException;
import com.taskpilot.infrastructure.storage.StorageService;
import com.taskpilot.projects.common.entity.TeamChatAttachmentEntity;
import com.taskpilot.projects.common.entity.TeamChatRoomEntity;
import com.taskpilot.projects.common.entity.TeamChatRoomMemberEntity;
import com.taskpilot.projects.common.repository.TeamChatAttachmentRepository;
import com.taskpilot.projects.common.repository.TeamChatRoomMemberRepository;
import com.taskpilot.projects.common.repository.TeamChatRoomRepository;
import com.taskpilot.projects.files.dto.FileDownloadResource;
import com.taskpilot.projects.teamchat.dto.TeamChatAttachmentResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class TeamChatAttachmentServiceTest {

    @Mock
    private TeamChatRoomRepository roomRepository;
    @Mock
    private TeamChatRoomMemberRepository memberRepository;
    @Mock
    private TeamChatAttachmentRepository attachmentRepository;
    @Mock
    private StorageService storageService;
    @Mock
    private StorageCleanupPort storageCleanupPort;

    private TeamChatAttachmentService service;

    @BeforeEach
    void setUp() {
        service = new TeamChatAttachmentService(
                roomRepository, memberRepository, attachmentRepository, storageService, storageCleanupPort);
    }

    private void stubMember(long roomId, long userId) {
        when(roomRepository.findById(roomId)).thenReturn(Optional.of(
                TeamChatRoomEntity.builder().id(roomId).name("Room").projectId(7L).createdBy(userId).build()));
        when(memberRepository.findByRoomIdAndUserId(roomId, userId)).thenReturn(Optional.of(
                TeamChatRoomMemberEntity.builder().roomId(roomId).userId(userId).role("MEMBER").build()));
    }

    @Test
    void uploadAttachment_rejectsEmptyAndOversizedFiles() {
        stubMember(55L, 10L);
        MockMultipartFile empty = new MockMultipartFile("file", "a.png", "image/png", new byte[0]);
        BusinessException ex1 = assertThrows(BusinessException.class, () -> service.uploadAttachment(55L, 10L, empty));
        assertEquals(400, ex1.getStatus());

        MockMultipartFile huge = new MockMultipartFile("file", "a.bin", "application/octet-stream", new byte[1]) {
            @Override
            public long getSize() {
                return TeamChatAttachmentService.MAX_ATTACHMENT_SIZE + 1;
            }
        };
        BusinessException ex2 = assertThrows(BusinessException.class, () -> service.uploadAttachment(55L, 10L, huge));
        assertEquals(400, ex2.getStatus());
        verifyNoInteractions(storageService, attachmentRepository);
    }

    @Test
    void uploadAttachment_enqueuesCleanupWhenStorageOrSaveFails() throws Exception {
        stubMember(55L, 10L);
        MockMultipartFile file = new MockMultipartFile("file", "dir/photo.png", "image/png", "img".getBytes());
        when(storageService.planObjectKey("team-chat/55/attachments", "photo.png"))
                .thenReturn("team-chat/55/attachments/uuid-photo.png");
        when(storageService.uploadFileAtKey(file, "documents", "team-chat/55/attachments/uuid-photo.png"))
                .thenThrow(new IOException("S3 down"));

        BusinessException ex = assertThrows(BusinessException.class, () -> service.uploadAttachment(55L, 10L, file));
        assertEquals(500, ex.getStatus());
        verify(storageCleanupPort).enqueueCleanup(any(StorageCleanupRequest.class));
    }

    @Test
    void uploadAndDownloadAttachment_succeedForMember() throws Exception {
        stubMember(55L, 10L);
        MockMultipartFile file = new MockMultipartFile("file", "C:\\tmp\\shot.png", "image/png", "img".getBytes());
        when(storageService.planObjectKey("team-chat/55/attachments", "shot.png"))
                .thenReturn("team-chat/55/attachments/uuid-shot.png");
        when(storageService.uploadFileAtKey(file, "documents", "team-chat/55/attachments/uuid-shot.png"))
                .thenReturn("team-chat/55/attachments/uuid-shot.png");
        when(attachmentRepository.save(any(TeamChatAttachmentEntity.class))).thenAnswer(inv -> {
            TeamChatAttachmentEntity e = inv.getArgument(0);
            e.setId(99L);
            return e;
        });

        TeamChatAttachmentResponse res = service.uploadAttachment(55L, 10L, file);
        assertEquals(99L, res.id());
        assertEquals("shot.png", res.fileName());
        assertEquals("image/png", res.contentType());

        TeamChatAttachmentEntity saved = TeamChatAttachmentEntity.builder()
                .id(99L).roomId(55L).uploaderId(10L).originalName("shot.png")
                .contentType("image/png").fileSize(3L).storageBucket("documents")
                .storageKey("team-chat/55/attachments/uuid-shot.png").build();
        when(attachmentRepository.findByIdAndRoomId(99L, 55L)).thenReturn(Optional.of(saved));
        when(storageService.downloadFile("documents", "team-chat/55/attachments/uuid-shot.png"))
                .thenReturn(new ByteArrayInputStream("img".getBytes()));

        FileDownloadResource dl = service.downloadAttachment(55L, 99L, 10L);
        assertEquals("shot.png", dl.fileName());
        assertEquals(3L, dl.fileSize());
    }
}
