package com.taskpilot.projects.meetings.service;

import com.taskpilot.contracts.user.dto.CurrentActor;
import com.taskpilot.contracts.user.dto.UserProfileLiteDto;
import com.taskpilot.contracts.user.port.out.UserProfilePort;
import com.taskpilot.contracts.workspace.meeting.AudioTranscriptionPort;
import com.taskpilot.infrastructure.exception.BusinessException;
import com.taskpilot.projects.common.entity.ProjectMeetingEntity;
import com.taskpilot.projects.common.entity.ProjectMeetingParticipantEntity;
import com.taskpilot.projects.common.enums.ProjectMeetingStatus;
import com.taskpilot.projects.common.repository.ProjectMeetingParticipantRepository;
import com.taskpilot.projects.common.repository.ProjectMeetingRepository;
import com.taskpilot.projects.common.repository.ProjectMemberRepository;
import com.taskpilot.projects.common.service.ProjectSecurityService;
import com.taskpilot.projects.meetings.dto.AppendTranscriptRequest;
import com.taskpilot.projects.meetings.dto.CreateMeetingRequest;
import com.taskpilot.projects.meetings.dto.MeetingTokenResponse;
import com.taskpilot.projects.meetings.dto.MeetingTranscriptResponse;
import com.taskpilot.projects.meetings.dto.ProjectMeetingResponse;
import com.taskpilot.projects.meetings.dto.UpdateTranscriptRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ProjectMeetingServiceTest {

    @Mock
    private ProjectMeetingRepository meetingRepository;

    @Mock
    private ProjectMeetingParticipantRepository participantRepository;

    @Mock
    private ProjectMemberRepository projectMemberRepository;

    @Mock
    private ProjectSecurityService projectSecurityService;

    @Mock
    private LiveKitTokenService liveKitTokenService;

    @Mock
    private UserProfilePort userProfilePort;

    @Mock
    private MeetingRoomGateway roomGateway;
    @Mock
    private MeetingRoomLifecycle roomLifecycle;
    @Mock
    private ClientMeetingRecordingService recordingService;

    @InjectMocks
    private ProjectMeetingService projectMeetingService;

    private final Long projectId = 10L;
    private final Long userId = 100L;
    private final CurrentActor actor = new CurrentActor(userId, "developer@taskpilot.io", "USER", 1L);

    @Test
    void createMeeting_success() {
        CreateMeetingRequest request = new CreateMeetingRequest("Sprint Planning", "Discuss Phase 4", true);

        when(meetingRepository.save(any(ProjectMeetingEntity.class))).thenAnswer(inv -> {
            ProjectMeetingEntity entity = inv.getArgument(0);
            entity.setId(1L);
            return entity;
        });

        UserProfileLiteDto profile = new UserProfileLiteDto(userId, "Alice Dev", "https://avatar.url");
        when(userProfilePort.findLiteById(userId)).thenReturn(Optional.of(profile));

        ProjectMeetingResponse response = projectMeetingService.createMeeting(projectId, userId, request);

        assertNotNull(response);
        assertEquals(1L, response.id());
        assertEquals("Sprint Planning", response.title());
        assertEquals(ProjectMeetingStatus.ACTIVE, response.status());
        assertTrue(response.isHost());
        assertTrue(response.recordingEnabled());
        verify(participantRepository, never()).save(any(ProjectMeetingParticipantEntity.class));
    }

    @Test
    void joinMeeting_success() {
        Long meetingId = 2L;
        ProjectMeetingEntity meeting = ProjectMeetingEntity.builder()
                .id(meetingId)
                .projectId(projectId)
                .hostId(userId)
                .title("Standup")
                .roomName("tp-proj-10-room-abc")
                .status(ProjectMeetingStatus.ACTIVE)
                .startedAt(Instant.now().minusSeconds(60))
                .build();

        when(meetingRepository.findForUpdate(meetingId, projectId)).thenReturn(Optional.of(meeting));
        when(userProfilePort.findLiteById(userId))
                .thenReturn(Optional.of(new UserProfileLiteDto(userId, "Alice Dev", null)));
        when(roomGateway.ensureRoom(meeting.getRoomName())).thenReturn(MeetingRoomGateway.Outcome.SUCCESS);
        when(liveKitTokenService.getLivekitUrl()).thenReturn("wss://livekit.cloud");
        when(liveKitTokenService.createAccessToken(eq("tp-proj-10-room-abc"), eq("user_100"), anyString(), eq(true), anyMap()))
                .thenReturn("mock-signed-jwt-token");

        MeetingTokenResponse tokenResponse = projectMeetingService.joinMeeting(projectId, meetingId, actor);

        assertNotNull(tokenResponse);
        assertEquals("mock-signed-jwt-token", tokenResponse.token());
        assertEquals("wss://livekit.cloud", tokenResponse.livekitUrl());
        assertEquals("tp-proj-10-room-abc", tokenResponse.roomName());
        assertTrue(tokenResponse.isHost());
        verify(participantRepository, never()).save(any(ProjectMeetingParticipantEntity.class));
    }

    @Test
    void joinMeeting_endedMeeting_throwsBadRequest() {
        Long meetingId = 3L;
        ProjectMeetingEntity meeting = ProjectMeetingEntity.builder()
                .id(meetingId)
                .projectId(projectId)
                .hostId(999L)
                .title("Retro")
                .roomName("room-retro")
                .status(ProjectMeetingStatus.ENDED)
                .build();

        when(meetingRepository.findForUpdate(meetingId, projectId)).thenReturn(Optional.of(meeting));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> projectMeetingService.joinMeeting(projectId, meetingId, actor));

        assertEquals(HttpStatus.CONFLICT.value(), ex.getStatus());
        assertTrue(ex.getMessage().contains("ended"));
    }

    @Test
    void endMeetingReflectsPendingProviderTermination() {
        Long meetingId = 4L;
        ProjectMeetingEntity pending = ProjectMeetingEntity.builder()
                .id(meetingId).projectId(projectId).hostId(userId).roomName("room-adhoc")
                .status(ProjectMeetingStatus.ENDING).build();
        when(meetingRepository.findByIdAndProjectId(meetingId, projectId)).thenReturn(Optional.of(pending));

        MeetingRecordingService cloudRecordings = mock(MeetingRecordingService.class);
        projectMeetingService.setMeetingRecordingService(cloudRecordings);
        var response = projectMeetingService.endMeeting(projectId, meetingId, userId);
        verify(cloudRecordings).stopRecordingIfActive(pending);

        verify(roomLifecycle).requestEnd(projectId, meetingId, userId);
        assertEquals(ProjectMeetingStatus.ENDING, response.status());
        assertNull(response.endedAt());
    }

    @Test
    void legacyLinkUsesTheSameRecordingScope() {
        Long meetingId = 5L;
        doThrow(new BusinessException(403, "Only the host can update the recording"))
                .when(recordingService).linkLegacy(projectId, meetingId, userId, 99L);
        assertEquals(403, assertThrows(BusinessException.class,
                () -> projectMeetingService.updateRecordingFile(projectId, meetingId, userId, 99L)).getStatus());
        verifyNoInteractions(meetingRepository);
    }

    @Test
    void appendTranscript_formatsBilingualLinesAndDeduplicatesTail() {
        Long meetingId = 6L;
        ProjectMeetingEntity meeting = ProjectMeetingEntity.builder()
                .id(meetingId)
                .projectId(projectId)
                .hostId(userId)
                .title("Weekly Sync")
                .roomName("room-sync")
                .transcript("[00:12] Minh (VI): Xin chào mọi người")
                .build();

        when(meetingRepository.findByIdAndProjectId(meetingId, projectId)).thenReturn(Optional.of(meeting));
        when(meetingRepository.save(any(ProjectMeetingEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        AppendTranscriptRequest req = new AppendTranscriptRequest(
                List.of(
                        new AppendTranscriptRequest.TranscriptSegmentInput(12, "Minh", "vi-VN", "Xin chào mọi người"),
                        new AppendTranscriptRequest.TranscriptSegmentInput(75, "Sarah", "en-US", "Let's review the sprint goals.")
                ),
                null
        );

        MeetingTranscriptResponse res = projectMeetingService.appendTranscript(projectId, meetingId, userId, req);

        assertTrue(res.hasTranscript());
        assertEquals(
                "[00:12] Minh (VI): Xin chào mọi người\n[01:15] Sarah (EN): Let's review the sprint goals.",
                res.transcript());
        verify(projectSecurityService).requireActiveProject(projectId);
        verify(projectSecurityService).validateMember(projectId, userId);
    }

    @Test
    void updateTranscript_persistsEditedTranscriptAndNotes() {
        Long meetingId = 7L;
        ProjectMeetingEntity meeting = ProjectMeetingEntity.builder()
                .id(meetingId)
                .projectId(projectId)
                .hostId(userId)
                .title("Retro")
                .roomName("room-retro")
                .build();

        when(meetingRepository.findByIdAndProjectId(meetingId, projectId)).thenReturn(Optional.of(meeting));
        when(meetingRepository.save(any(ProjectMeetingEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        MeetingTranscriptResponse res = projectMeetingService.updateTranscript(
                projectId,
                meetingId,
                userId,
                new UpdateTranscriptRequest("[00:05] Alice (EN): Demo ready", "Action: Deploy PR"));

        assertTrue(res.hasTranscript());
        assertEquals("[00:05] Alice (EN): Demo ready", res.transcript());
        assertEquals("Action: Deploy PR", res.notes());
    }

    @Test
    void transcribeAudio_usesAudioTranscriptionPortForUploadedClip() {
        Long meetingId = 8L;
        ProjectMeetingEntity meeting = ProjectMeetingEntity.builder()
                .id(meetingId)
                .projectId(projectId)
                .hostId(userId)
                .title("Design Critique")
                .roomName("room-design")
                .build();

        AudioTranscriptionPort transcriptionPort = mock(AudioTranscriptionPort.class);
        projectMeetingService.setAudioTranscriptionPort(transcriptionPort);

        when(meetingRepository.findByIdAndProjectId(meetingId, projectId)).thenReturn(Optional.of(meeting));
        when(meetingRepository.save(any(ProjectMeetingEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        when(transcriptionPort.transcribe(any(byte[].class), eq("clip.webm"), eq("audio/webm"), eq("vi")))
                .thenReturn(new AudioTranscriptionPort.TranscriptionResult(
                        "Cập nhật tiến độ Sprint 5",
                        "vi",
                        List.of(new AudioTranscriptionPort.TranscriptionSegment(8, 12, "Cập nhật tiến độ Sprint 5"))
                ));

        MockMultipartFile clip = new MockMultipartFile("file", "clip.webm", "audio/webm", "fake-audio".getBytes());
        MeetingTranscriptResponse res = projectMeetingService.transcribeAudio(
                projectId, meetingId, userId, clip, null, "vi", false);

        assertTrue(res.hasTranscript());
        assertEquals("[00:08] Transcript (VI): Cập nhật tiến độ Sprint 5", res.transcript());
    }
}
