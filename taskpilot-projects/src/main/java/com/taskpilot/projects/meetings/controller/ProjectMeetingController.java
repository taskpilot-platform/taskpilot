package com.taskpilot.projects.meetings.controller;

import com.taskpilot.infrastructure.dto.ApiResponse;
import com.taskpilot.infrastructure.config.security.CurrentActorResolver;
import com.taskpilot.projects.common.enums.ProjectMeetingStatus;
import com.taskpilot.projects.meetings.dto.AppendTranscriptRequest;
import com.taskpilot.projects.meetings.dto.CompleteRecordingUploadRequest;
import com.taskpilot.projects.meetings.dto.CreateMeetingRequest;
import com.taskpilot.projects.meetings.dto.MeetingParticipantResponse;
import com.taskpilot.projects.meetings.dto.MeetingRecordingPlaybackResponse;
import com.taskpilot.projects.meetings.dto.MeetingTokenResponse;
import com.taskpilot.projects.meetings.dto.MeetingTranscriptResponse;
import com.taskpilot.projects.meetings.dto.PresignRecordingUploadRequest;
import com.taskpilot.projects.meetings.dto.PresignRecordingUploadResponse;
import com.taskpilot.projects.meetings.dto.ProjectMeetingResponse;
import com.taskpilot.projects.meetings.dto.UpdateMeetingRecordingRequest;
import com.taskpilot.projects.meetings.dto.UpdateTranscriptRequest;
import com.taskpilot.projects.meetings.service.MeetingRecordingService;
import com.taskpilot.projects.meetings.service.ProjectMeetingService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

@Tag(name = "17. Project Meetings", description = "APIs for project video conference and meetings powered by LiveKit")
@RestController
@RequestMapping({"/api/v1/projects/{projectId}/meetings", "/api/projects/{projectId}/meetings"})
@RequiredArgsConstructor
public class ProjectMeetingController {

    private final ProjectMeetingService meetingService;
    private final MeetingRecordingService meetingRecordingService;

    public record ParticipantSession(@NotBlank @Size(max = 96) String participantSid) {}

    @PostMapping("/{meetingId}/attendance")
    public ApiResponse<Void> confirmAttendance(
            @PathVariable Long projectId,
            @PathVariable Long meetingId,
            Authentication authentication,
            @Valid @RequestBody ParticipantSession session) {
        meetingService.confirmAttendance(projectId, meetingId, CurrentActorResolver.userId(authentication), session.participantSid());
        return ApiResponse.ok("Attendance verified", null);
    }

    @Operation(summary = "Create project meeting", description = "Create a new meeting room in the project")
    @PostMapping
    public ApiResponse<ProjectMeetingResponse> createMeeting(
            @PathVariable Long projectId,
            Authentication authentication,
            @Valid @RequestBody CreateMeetingRequest request) {
        return ApiResponse.created("Meeting created successfully",
                meetingService.createMeeting(projectId, CurrentActorResolver.userId(authentication), request));
    }

    @Operation(summary = "List project meetings", description = "Get list of meetings for project, optionally filtered by status")
    @GetMapping
    public ApiResponse<List<ProjectMeetingResponse>> getMeetings(
            @PathVariable Long projectId,
            Authentication authentication,
            @RequestParam(required = false) ProjectMeetingStatus status) {
        return ApiResponse.ok("Meetings retrieved successfully",
                meetingService.getMeetings(projectId, CurrentActorResolver.userId(authentication), status));
    }

    @Operation(summary = "Get active project meeting", description = "Get current active meeting in project if one exists")
    @GetMapping("/active")
    public ApiResponse<ProjectMeetingResponse> getActiveMeeting(
            @PathVariable Long projectId,
            Authentication authentication) {
        return ApiResponse.ok("Active meeting retrieved successfully",
                meetingService.getActiveMeeting(projectId, CurrentActorResolver.userId(authentication)).orElse(null));
    }

    @Operation(summary = "Get meeting details", description = "Get detail of a specific meeting")
    @GetMapping("/{meetingId}")
    public ApiResponse<ProjectMeetingResponse> getMeetingById(
            @PathVariable Long projectId,
            @PathVariable Long meetingId,
            Authentication authentication) {
        return ApiResponse.ok("Meeting retrieved successfully",
                meetingService.getMeetingById(projectId, meetingId, CurrentActorResolver.userId(authentication)));
    }

    @Operation(summary = "Join meeting and get LiveKit token", description = "Join meeting room and acquire signed LiveKit access token")
    @PostMapping("/{meetingId}/join")
    public ApiResponse<MeetingTokenResponse> joinMeeting(
            @PathVariable Long projectId,
            @PathVariable Long meetingId,
            Authentication authentication) {
        return ApiResponse.ok("Joined meeting successfully",
                meetingService.joinMeeting(projectId, meetingId, CurrentActorResolver.resolve(authentication)));
    }

    @Operation(summary = "Leave meeting", description = "Record participant departure from meeting")
    @PostMapping("/{meetingId}/leave")
    public ApiResponse<Void> leaveMeeting(
            @PathVariable Long projectId,
            @PathVariable Long meetingId,
            Authentication authentication,
            @Valid @RequestBody(required = false) ParticipantSession session) {
        meetingService.leaveMeeting(projectId, meetingId, CurrentActorResolver.userId(authentication),
                session != null ? session.participantSid() : null);
        return ApiResponse.ok("Left meeting successfully", null);
    }

    @Operation(summary = "End meeting", description = "End meeting for all participants (Host or Project Manager only)")
    @PatchMapping("/{meetingId}/end")
    public ResponseEntity<ApiResponse<ProjectMeetingResponse>> endMeeting(
            @PathVariable Long projectId,
            @PathVariable Long meetingId,
            Authentication authentication) {
        ProjectMeetingResponse meeting = meetingService.endMeeting(projectId, meetingId, CurrentActorResolver.userId(authentication));
        if (meeting.status() == ProjectMeetingStatus.ENDING) {
            return ResponseEntity.accepted().body(ApiResponse.ok("Room termination is pending", meeting));
        }
        return ResponseEntity.ok(ApiResponse.ok("Meeting ended", meeting));
    }

    @Operation(summary = "Link meeting recording", description = "Attach an uploaded project file as the meeting recording")
    @PatchMapping("/{meetingId}/recording")
    public ApiResponse<ProjectMeetingResponse> updateRecording(
            @PathVariable Long projectId,
            @PathVariable Long meetingId,
            Authentication authentication,
            @Valid @RequestBody UpdateMeetingRecordingRequest request) {
        return ApiResponse.ok("Meeting recording linked successfully",
                meetingService.updateRecordingFile(projectId, meetingId, CurrentActorResolver.userId(authentication), request.recordingFileId()));
    }

    @Operation(summary = "Start cloud Egress recording", description = "Start LiveKit Cloud RoomComposite Egress recording to Backblaze B2 (Host or Project Manager only)")
    @PostMapping("/{meetingId}/recording/start")
    public ApiResponse<ProjectMeetingResponse> startRecording(
            @PathVariable Long projectId,
            @PathVariable Long meetingId,
            Authentication authentication) {
        return ApiResponse.ok("Cloud recording started successfully",
                meetingRecordingService.startRecording(projectId, meetingId, CurrentActorResolver.userId(authentication)));
    }

    @Operation(summary = "Stop cloud Egress recording", description = "Stop active LiveKit Cloud Egress recording (Host or Project Manager only)")
    @PostMapping("/{meetingId}/recording/stop")
    public ApiResponse<ProjectMeetingResponse> stopRecording(
            @PathVariable Long projectId,
            @PathVariable Long meetingId,
            Authentication authentication) {
        return ApiResponse.ok("Cloud recording stopped successfully",
                meetingRecordingService.stopRecording(projectId, meetingId, CurrentActorResolver.userId(authentication)));
    }

    @Operation(summary = "Synchronize cloud recording status", description = "Query LiveKit ListEgress to recover status if webhook was missed")
    @PostMapping("/{meetingId}/recording/sync")
    public ApiResponse<ProjectMeetingResponse> syncRecording(
            @PathVariable Long projectId,
            @PathVariable Long meetingId,
            Authentication authentication) {
        return ApiResponse.ok("Recording status synchronized successfully",
                meetingRecordingService.syncRecordingStatus(projectId, meetingId, CurrentActorResolver.userId(authentication)));
    }

    @Operation(summary = "Get recording playback URL", description = "Returns authenticated backend Range-streaming proxy URL with project/file-scoped stream token and live RBAC revocation checks")
    @GetMapping("/{meetingId}/recording/playback-url")
    public ApiResponse<MeetingRecordingPlaybackResponse> getRecordingPlaybackUrl(
            @PathVariable Long projectId,
            @PathVariable Long meetingId,
            @RequestParam(value = "fileId", required = false) Long fileId,
            Authentication authentication) {
        return ApiResponse.ok("Recording playback URL retrieved successfully",
                meetingRecordingService.getPlaybackUrl(projectId, meetingId, CurrentActorResolver.userId(authentication), fileId));
    }

    @Operation(summary = "Request presigned B2 PUT URL for fallback browser recording",
            description = "Server generates a scoped object key and short-lived Content-Type-locked B2 PUT URL (Host or Project Manager only)")
    @PostMapping("/{meetingId}/recording/presign-upload")
    public ApiResponse<PresignRecordingUploadResponse> presignFallbackUpload(
            @PathVariable Long projectId,
            @PathVariable Long meetingId,
            Authentication authentication,
            @Valid @RequestBody PresignRecordingUploadRequest request) {
        return ApiResponse.ok("Presigned recording upload URL generated",
                meetingRecordingService.presignFallbackUpload(projectId, meetingId, CurrentActorResolver.userId(authentication), request));
    }

    @Operation(summary = "Complete fallback browser recording upload",
            description = "Verifies server-issued uploadToken, checks object size on B2 via HeadObject, and links the recording to the meeting")
    @PostMapping("/{meetingId}/recording/complete-upload")
    public ApiResponse<ProjectMeetingResponse> completeFallbackUpload(
            @PathVariable Long projectId,
            @PathVariable Long meetingId,
            Authentication authentication,
            @Valid @RequestBody CompleteRecordingUploadRequest request) {
        return ApiResponse.ok("Fallback recording completed and linked successfully",
                meetingRecordingService.completeFallbackUpload(projectId, meetingId, CurrentActorResolver.userId(authentication), request));
    }

    @Operation(summary = "List meeting participants", description = "Get participants who joined the meeting")
    @GetMapping("/{meetingId}/participants")
    public ApiResponse<List<MeetingParticipantResponse>> getParticipants(
            @PathVariable Long projectId,
            @PathVariable Long meetingId,
            Authentication authentication) {
        return ApiResponse.ok("Participants retrieved successfully",
                meetingService.getParticipants(projectId, meetingId, CurrentActorResolver.userId(authentication)));
    }

    @Operation(summary = "Get meeting script / transcript", description = "Retrieve timestamped transcript script and notes for a meeting")
    @GetMapping("/{meetingId}/transcript")
    public ApiResponse<MeetingTranscriptResponse> getTranscript(
            @PathVariable Long projectId,
            @PathVariable Long meetingId,
            Authentication authentication) {
        return ApiResponse.ok("Meeting transcript retrieved successfully",
                meetingService.getTranscript(projectId, meetingId, CurrentActorResolver.userId(authentication)));
    }

    @Operation(summary = "Save or update meeting script / transcript", description = "Update full transcript script or notes for a meeting")
    @PutMapping("/{meetingId}/transcript")
    public ApiResponse<MeetingTranscriptResponse> updateTranscript(
            @PathVariable Long projectId,
            @PathVariable Long meetingId,
            Authentication authentication,
            @Valid @RequestBody UpdateTranscriptRequest request) {
        return ApiResponse.ok("Meeting transcript updated successfully",
                meetingService.updateTranscript(projectId, meetingId, CurrentActorResolver.userId(authentication), request));
    }

    @Operation(summary = "Append live caption segments to meeting transcript", description = "Persist finalized Live CC speech segments (Vietnamese/English) with timestamps into the meeting script")
    @PostMapping("/{meetingId}/transcript/append")
    public ApiResponse<MeetingTranscriptResponse> appendTranscript(
            @PathVariable Long projectId,
            @PathVariable Long meetingId,
            Authentication authentication,
            @Valid @RequestBody AppendTranscriptRequest request) {
        return ApiResponse.ok("Meeting transcript appended successfully",
                meetingService.appendTranscript(projectId, meetingId, CurrentActorResolver.userId(authentication), request));
    }

    @Operation(summary = "Transcribe recording or uploaded audio via AI Whisper", description = "Generate timestamped Vietnamese/English video script from an audio upload or linked recording file")
    @PostMapping(value = "/{meetingId}/transcript/transcribe", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<MeetingTranscriptResponse> transcribeAudio(
            @PathVariable Long projectId,
            @PathVariable Long meetingId,
            @RequestPart(value = "file", required = false) MultipartFile file,
            @RequestParam(value = "fileId", required = false) Long fileId,
            @RequestParam(value = "language", required = false, defaultValue = "auto") String language,
            @RequestParam(value = "append", required = false, defaultValue = "false") boolean append,
            Authentication authentication) {
        return ApiResponse.ok("Meeting audio transcribed successfully",
                meetingService.transcribeAudio(projectId, meetingId, CurrentActorResolver.userId(authentication), file, fileId, language, append));
    }
}
