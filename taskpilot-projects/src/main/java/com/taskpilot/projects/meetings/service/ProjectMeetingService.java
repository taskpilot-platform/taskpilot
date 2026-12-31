package com.taskpilot.projects.meetings.service;

import com.taskpilot.contracts.user.dto.CurrentActor;
import com.taskpilot.contracts.user.dto.UserProfileLiteDto;
import com.taskpilot.contracts.user.port.out.UserProfilePort;
import com.taskpilot.contracts.workspace.meeting.AudioTranscriptionPort;
import com.taskpilot.infrastructure.exception.BusinessException;
import com.taskpilot.projects.common.entity.ProjectMeetingEntity;
import com.taskpilot.projects.common.entity.ProjectMeetingParticipantEntity;
import com.taskpilot.projects.common.entity.ProjectMemberEntity;
import com.taskpilot.projects.common.enums.MeetingRecordingStatus;
import com.taskpilot.projects.common.enums.MemberRole;
import com.taskpilot.projects.common.enums.ProjectMeetingStatus;
import com.taskpilot.projects.common.repository.ProjectMeetingParticipantRepository;
import com.taskpilot.projects.common.repository.ProjectMeetingRepository;
import com.taskpilot.projects.common.repository.ProjectMemberRepository;
import com.taskpilot.projects.common.service.CollaborationNotificationPublisher;
import com.taskpilot.projects.common.service.ProjectSecurityService;
import com.taskpilot.projects.files.dto.FileDownloadResource;
import com.taskpilot.projects.files.service.ProjectFileService;
import com.taskpilot.projects.meetings.dto.AppendTranscriptRequest;
import com.taskpilot.projects.meetings.dto.CreateMeetingRequest;
import com.taskpilot.projects.meetings.dto.MeetingParticipantResponse;
import com.taskpilot.projects.meetings.dto.MeetingTokenResponse;
import com.taskpilot.projects.meetings.dto.MeetingTranscriptResponse;
import com.taskpilot.projects.meetings.dto.ProjectMeetingResponse;
import com.taskpilot.projects.meetings.dto.UpdateTranscriptRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class ProjectMeetingService {

    private final ProjectMeetingRepository meetingRepository;
    private final ProjectMeetingParticipantRepository participantRepository;
    private final ProjectMemberRepository projectMemberRepository;
    private final ProjectSecurityService projectSecurityService;
    private final LiveKitTokenService liveKitTokenService;
    private final UserProfilePort userProfilePort;
    private final MeetingRoomGateway roomGateway;
    private final MeetingRoomLifecycle roomLifecycle;
    private final ClientMeetingRecordingService recordingService;

    private MeetingRecordingService meetingRecordingService;
    private AudioTranscriptionPort audioTranscriptionPort;
    private ProjectFileService projectFileService;
    private CollaborationNotificationPublisher collaborationNotificationPublisher;

    private static final long MAX_TRANSCRIBE_BYTES = 25L * 1024 * 1024;

    @Autowired(required = false)
    public void setCollaborationNotificationPublisher(CollaborationNotificationPublisher publisher) {
        this.collaborationNotificationPublisher = publisher;
    }

    @Autowired(required = false)
    public void setMeetingRecordingService(@Lazy MeetingRecordingService meetingRecordingService) {
        this.meetingRecordingService = meetingRecordingService;
    }

    @Autowired(required = false)
    public void setAudioTranscriptionPort(AudioTranscriptionPort audioTranscriptionPort) {
        this.audioTranscriptionPort = audioTranscriptionPort;
    }

    @Autowired(required = false)
    public void setProjectFileService(@Lazy ProjectFileService projectFileService) {
        this.projectFileService = projectFileService;
    }

    @Transactional
    public ProjectMeetingResponse createMeeting(Long projectId, Long userId, CreateMeetingRequest request) {
        projectSecurityService.requireActiveProject(projectId);
        projectSecurityService.validateMember(projectId, userId);

        String roomName = "tp-proj-" + projectId + "-m-" + UUID.randomUUID().toString();

        boolean isScheduled = request.scheduledStartTime() != null 
                && request.scheduledStartTime().isAfter(Instant.now());
        ProjectMeetingStatus initialStatus = isScheduled 
                ? ProjectMeetingStatus.SCHEDULED 
                : ProjectMeetingStatus.ACTIVE;
        Instant startedAt = isScheduled ? null : Instant.now();

        ProjectMeetingEntity meeting = ProjectMeetingEntity.builder()
                .projectId(projectId)
                .hostId(userId)
                .title(request.title().trim())
                .description(request.description() != null ? request.description().trim() : null)
                .roomName(roomName)
                .status(initialStatus)
                .recordingEnabled(Boolean.TRUE.equals(request.recordingEnabled()))
                .scheduledStartTime(request.scheduledStartTime())
                .scheduledEndTime(request.scheduledEndTime())
                .startedAt(startedAt)
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build();

        ProjectMeetingEntity saved = meetingRepository.save(meeting);
        ProjectMeetingResponse response = mapToResponse(saved, userId);

        if (collaborationNotificationPublisher != null && saved.getStatus() == ProjectMeetingStatus.ACTIVE) {
            collaborationNotificationPublisher.publishMeetingStarted(
                    projectId, saved.getId(), saved.getTitle(), userId, response.hostName());
        }

        return response;
    }

    @Transactional(readOnly = true)
    public List<ProjectMeetingResponse> getMeetings(Long projectId, Long userId, ProjectMeetingStatus status) {
        projectSecurityService.requireProject(projectId);
        projectSecurityService.validateMember(projectId, userId);

        List<ProjectMeetingEntity> entities;
        if (status != null) {
            entities = meetingRepository.findByProjectIdAndStatusOrderByStartedAtDesc(projectId, status);
        } else {
            entities = meetingRepository.findByProjectIdOrderByCreatedAtDesc(projectId);
        }

        return entities.stream()
                .map(m -> mapToResponse(m, userId))
                .collect(Collectors.toList());
    }

    @Transactional(readOnly = true)
    public Optional<ProjectMeetingResponse> getActiveMeeting(Long projectId, Long userId) {
        projectSecurityService.requireProject(projectId);
        projectSecurityService.validateMember(projectId, userId);

        return meetingRepository.findFirstByProjectIdAndStatusOrderByStartedAtDesc(projectId, ProjectMeetingStatus.ACTIVE)
                .map(m -> mapToResponse(m, userId));
    }

    @Transactional(readOnly = true)
    public ProjectMeetingResponse getMeetingById(Long projectId, Long meetingId, Long userId) {
        projectSecurityService.requireProject(projectId);
        projectSecurityService.validateMember(projectId, userId);

        ProjectMeetingEntity meeting = meetingRepository.findByIdAndProjectId(meetingId, projectId)
                .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND.value(), "Meeting not found"));

        return mapToResponse(meeting, userId);
    }

    @Transactional
    public MeetingTokenResponse joinMeeting(Long projectId, Long meetingId, CurrentActor actor) {
        Long userId = actor.userId();
        projectSecurityService.requireActiveProject(projectId);
        projectSecurityService.validateMember(projectId, userId);

        ProjectMeetingEntity meeting = meetingRepository.findForUpdate(meetingId, projectId)
                .orElseThrow(() -> new BusinessException(404, "Meeting not found"));

        if (meeting.getStatus() == ProjectMeetingStatus.ENDED || meeting.getStatus() == ProjectMeetingStatus.ENDING) {
            throw new BusinessException(409, "This meeting has ended or is closing");
        }
        boolean isHost = Objects.equals(meeting.getHostId(), userId) || isProjectManager(projectId, userId);

        UserProfileLiteDto profile = userProfilePort.findLiteById(userId).orElse(null);
        String displayName = profile != null && profile.fullName() != null && !profile.fullName().isBlank()
                ? profile.fullName()
                : "User #" + userId;
        String identity = "user_" + userId;

        Map<String, Object> metadata = new HashMap<>();
        metadata.put("userId", userId);
        metadata.put("role", isHost ? "HOST" : "PARTICIPANT");
        if (profile != null && profile.avatarUrl() != null) {
            metadata.put("avatarUrl", profile.avatarUrl());
        }

        String token = liveKitTokenService.createAccessToken(
                meeting.getRoomName(),
                identity,
                displayName,
                isHost,
                metadata
        );

        if (roomGateway.ensureRoom(meeting.getRoomName()) != MeetingRoomGateway.Outcome.SUCCESS) {
            throw new BusinessException(503, "LiveKit is unavailable");
        }

        ProjectMeetingResponse meetingResponse = mapToResponse(meeting, userId);

        return MeetingTokenResponse.builder()
                .token(token)
                .livekitUrl(liveKitTokenService.getLivekitUrl())
                .roomName(meeting.getRoomName())
                .identity(identity)
                .participantName(displayName)
                .isHost(isHost)
                .meeting(meetingResponse)
                .build();
    }

    public void leaveMeeting(Long projectId, Long meetingId, Long userId, String participantSid) {
        roomLifecycle.leave(projectId, meetingId, userId, participantSid);
    }

    public void reconcileVerifiedRoomEvent(String roomName) {
        roomLifecycle.reconcileRoomFromProvider(roomName);
    }

    public void confirmAttendance(Long projectId, Long meetingId, Long userId, String participantSid) {
        roomLifecycle.confirmAttendance(projectId, meetingId, userId, participantSid);
    }

    public ProjectMeetingResponse endMeeting(Long projectId, Long meetingId, Long userId) {
        roomLifecycle.requestEnd(projectId, meetingId, userId);
        if (meetingRecordingService != null) {
            meetingRepository.findByIdAndProjectId(meetingId, projectId)
                    .ifPresent(meetingRecordingService::stopRecordingIfActive);
        }
        return getMeetingById(projectId, meetingId, userId);
    }

    public ProjectMeetingResponse updateRecordingFile(Long projectId, Long meetingId, Long userId, Long recordingFileId) {
        recordingService.linkLegacy(projectId, meetingId, userId, recordingFileId);
        return getMeetingById(projectId, meetingId, userId);
    }

    @Transactional(readOnly = true)
    public MeetingTranscriptResponse getTranscript(Long projectId, Long meetingId, Long userId) {
        projectSecurityService.requireProject(projectId);
        projectSecurityService.validateMember(projectId, userId);
        ProjectMeetingEntity meeting = meetingRepository.findByIdAndProjectId(meetingId, projectId)
                .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND.value(), "Meeting not found"));
        return toTranscriptResponse(meeting);
    }

    @Transactional
    public MeetingTranscriptResponse updateTranscript(
            Long projectId,
            Long meetingId,
            Long userId,
            UpdateTranscriptRequest request) {
        projectSecurityService.requireActiveProject(projectId);
        projectSecurityService.validateMember(projectId, userId);
        ProjectMeetingEntity meeting = meetingRepository.findByIdAndProjectId(meetingId, projectId)
                .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND.value(), "Meeting not found"));

        if (request != null) {
            if (request.transcript() != null) {
                meeting.setTranscript(request.transcript().trim());
            }
            if (request.notes() != null) {
                meeting.setNotes(request.notes().trim());
            }
        }
        meeting.setUpdatedAt(Instant.now());
        ProjectMeetingEntity saved = meetingRepository.save(meeting);
        return toTranscriptResponse(saved);
    }

    @Transactional
    public MeetingTranscriptResponse appendTranscript(
            Long projectId,
            Long meetingId,
            Long userId,
            AppendTranscriptRequest request) {
        projectSecurityService.requireActiveProject(projectId);
        projectSecurityService.validateMember(projectId, userId);
        ProjectMeetingEntity meeting = meetingRepository.findByIdAndProjectId(meetingId, projectId)
                .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND.value(), "Meeting not found"));

        if (request == null) {
            return toTranscriptResponse(meeting);
        }

        List<String> incomingLines = new ArrayList<>();
        if (request.segments() != null) {
            for (AppendTranscriptRequest.TranscriptSegmentInput seg : request.segments()) {
                if (seg == null || seg.text() == null || seg.text().isBlank()) {
                    continue;
                }
                incomingLines.add(formatTranscriptLine(
                        seg.timestampSec(),
                        seg.speakerName(),
                        seg.language(),
                        seg.text()));
            }
        }
        if (request.rawText() != null && !request.rawText().isBlank()) {
            for (String line : request.rawText().split("\\R")) {
                if (!line.isBlank()) {
                    incomingLines.add(line.trim());
                }
            }
        }

        if (incomingLines.isEmpty()) {
            return toTranscriptResponse(meeting);
        }

        String merged = appendLinesWithTailDedup(meeting.getTranscript(), incomingLines);
        meeting.setTranscript(merged);
        meeting.setUpdatedAt(Instant.now());
        ProjectMeetingEntity saved = meetingRepository.save(meeting);
        return toTranscriptResponse(saved);
    }

    public MeetingTranscriptResponse transcribeAudio(
            Long projectId,
            Long meetingId,
            Long userId,
            MultipartFile file,
            Long recordingFileId,
            String language,
            boolean append) {
        projectSecurityService.requireActiveProject(projectId);
        projectSecurityService.validateMember(projectId, userId);
        ProjectMeetingEntity meeting = meetingRepository.findByIdAndProjectId(meetingId, projectId)
                .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND.value(), "Meeting not found"));

        if (audioTranscriptionPort == null) {
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE.value(),
                    "Audio transcription service is not available");
        }

        byte[] audioBytes;
        String fileName;
        String contentType;

        if (file != null && !file.isEmpty()) {
            if (file.getSize() > MAX_TRANSCRIBE_BYTES) {
                throw new BusinessException(HttpStatus.BAD_REQUEST.value(),
                        "Audio/video file exceeds 25 MB transcription limit");
            }
            try {
                audioBytes = file.getBytes();
            } catch (IOException e) {
                throw new BusinessException(HttpStatus.BAD_REQUEST.value(), "Unable to read uploaded audio file");
            }
            fileName = file.getOriginalFilename();
            contentType = file.getContentType();
        } else {
            Long targetFileId = recordingFileId != null ? recordingFileId : meeting.getRecordingFileId();
            if (targetFileId == null) {
                throw new BusinessException(HttpStatus.BAD_REQUEST.value(),
                        "Please provide an audio/video file or ensure the meeting has a saved recording");
            }
            if (projectFileService == null) {
                throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE.value(),
                        "Project file storage service is unavailable");
            }
            FileDownloadResource resource = projectFileService.downloadFile(projectId, targetFileId, userId);
            if (resource.fileSize() > MAX_TRANSCRIBE_BYTES) {
                throw new BusinessException(HttpStatus.BAD_REQUEST.value(),
                        "Recording exceeds 25 MB direct transcription limit; upload a compressed audio track instead");
            }
            audioBytes = readBoundedBytes(resource.inputStream(), MAX_TRANSCRIBE_BYTES);
            fileName = resource.fileName();
            contentType = resource.contentType();
        }

        AudioTranscriptionPort.TranscriptionResult result;
        try {
            result = audioTranscriptionPort.transcribe(audioBytes, fileName, contentType, language);
        } catch (IllegalStateException ex) {
            if ("GROQ_AUDIO_NOT_CONFIGURED".equals(ex.getMessage())) {
                throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE.value(),
                        "Whisper AI transcription requires GROQ_API_KEY configuration on backend; use Live CC in browser during meetings");
            }
            throw new BusinessException(HttpStatus.BAD_GATEWAY.value(),
                    "Failed to transcribe meeting audio: " + ex.getMessage());
        }

        String langTag = normalizeTranscriptLangTag(result.language());
        List<String> lines = new ArrayList<>();
        if (result.segments() != null && !result.segments().isEmpty()) {
            for (AudioTranscriptionPort.TranscriptionSegment seg : result.segments()) {
                if (seg.text() != null && !seg.text().isBlank()) {
                    lines.add(formatTranscriptLine(seg.startSec(), "Transcript", langTag, seg.text()));
                }
            }
        } else if (result.text() != null && !result.text().isBlank()) {
            lines.add(formatTranscriptLine(0, "Transcript", langTag, result.text()));
        }

        String nextTranscript = append
                ? appendLinesWithTailDedup(meeting.getTranscript(), lines)
                : String.join("\n", lines);
        meeting.setTranscript(nextTranscript);
        meeting.setUpdatedAt(Instant.now());
        ProjectMeetingEntity saved = meetingRepository.save(meeting);
        return toTranscriptResponse(saved);
    }

    private MeetingTranscriptResponse toTranscriptResponse(ProjectMeetingEntity meeting) {
        String transcript = meeting.getTranscript();
        return MeetingTranscriptResponse.builder()
                .meetingId(meeting.getId())
                .projectId(meeting.getProjectId())
                .transcript(transcript != null ? transcript : "")
                .notes(meeting.getNotes() != null ? meeting.getNotes() : "")
                .hasTranscript(transcript != null && !transcript.isBlank())
                .updatedAt(meeting.getUpdatedAt())
                .build();
    }

    private static String formatTranscriptLine(Integer timestampSec, String speakerName, String language, String text) {
        int sec = timestampSec != null ? Math.max(0, timestampSec) : 0;
        int hours = sec / 3600;
        int mins = (sec % 3600) / 60;
        int remSecs = sec % 60;
        String timeLabel = hours > 0
                ? String.format("%02d:%02d:%02d", hours, mins, remSecs)
                : String.format("%02d:%02d", mins, remSecs);
        String speaker = (speakerName != null && !speakerName.isBlank()) ? speakerName.trim() : "Speaker";
        String langTag = normalizeTranscriptLangTag(language);
        String suffix = langTag != null ? " (" + langTag + ")" : "";
        return "[" + timeLabel + "] " + speaker + suffix + ": " + text.trim();
    }

    private static String normalizeTranscriptLangTag(String language) {
        if (language == null || language.isBlank()) {
            return null;
        }
        String lower = language.trim().toLowerCase(Locale.ROOT);
        if (lower.startsWith("vi")) {
            return "VI";
        }
        if (lower.startsWith("en")) {
            return "EN";
        }
        if (lower.equals("auto")) {
            return "AUTO";
        }
        return language.trim().toUpperCase(Locale.ROOT);
    }

    private static String appendLinesWithTailDedup(String existing, List<String> incomingLines) {
        List<String> lines = new ArrayList<>();
        if (existing != null && !existing.isBlank()) {
            for (String line : existing.split("\\R")) {
                if (!line.isBlank()) {
                    lines.add(line);
                }
            }
        }
        for (String line : incomingLines) {
            if (lines.isEmpty() || !lines.get(lines.size() - 1).equals(line)) {
                lines.add(line);
            }
        }
        return String.join("\n", lines);
    }

    private static byte[] readBoundedBytes(InputStream stream, long maxBytes) {
        if (stream == null) {
            throw new BusinessException(HttpStatus.BAD_REQUEST.value(), "Empty recording stream");
        }
        try (InputStream in = stream; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            long total = 0;
            int read;
            while ((read = in.read(buf)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new BusinessException(HttpStatus.BAD_REQUEST.value(),
                            "Recording exceeds 25 MB direct transcription limit; upload a compressed audio track instead");
                }
                out.write(buf, 0, read);
            }
            return out.toByteArray();
        } catch (IOException e) {
            throw new BusinessException(HttpStatus.BAD_GATEWAY.value(), "Failed to read stored recording audio");
        }
    }

    @Transactional(readOnly = true)
    public List<MeetingParticipantResponse> getParticipants(Long projectId, Long meetingId, Long userId) {
        projectSecurityService.requireProject(projectId);
        projectSecurityService.validateMember(projectId, userId);
        meetingRepository.findByIdAndProjectId(meetingId, projectId)
                .orElseThrow(() -> new BusinessException(404, "Meeting not found"));

        List<ProjectMeetingParticipantEntity> participants =
                participantRepository.findByMeetingIdOrderByJoinedAtAsc(meetingId);

        Set<Long> userIds = participants.stream()
                .map(ProjectMeetingParticipantEntity::getUserId)
                .collect(Collectors.toSet());

        Map<Long, UserProfileLiteDto> profiles = userProfilePort.findLiteByIds(userIds).stream()
                .collect(Collectors.toMap(UserProfileLiteDto::id, p -> p, (a, b) -> a));

        return participants.stream().map(p -> {
            UserProfileLiteDto prof = profiles.get(p.getUserId());
            String name = prof != null && prof.fullName() != null ? prof.fullName() : "User #" + p.getUserId();
            String avatarUrl = prof != null ? prof.avatarUrl() : null;

            return MeetingParticipantResponse.builder()
                    .id(p.getId())
                    .meetingId(p.getMeetingId())
                    .userId(p.getUserId())
                    .name(name)
                    .avatarUrl(avatarUrl)
                    .role(p.getRole())
                    .joinedAt(p.getJoinedAt())
                    .leftAt(p.getLeftAt())
                    .isActive(p.getLeftAt() == null)
                    .build();
        }).collect(Collectors.toList());
    }

    private ProjectMeetingResponse mapToResponse(ProjectMeetingEntity entity, Long currentUserId) {
        UserProfileLiteDto hostProfile = entity.getHostId() != null
                ? userProfilePort.findLiteById(entity.getHostId()).orElse(null)
                : null;

        String hostName = hostProfile != null && hostProfile.fullName() != null
                ? hostProfile.fullName()
                : (entity.getHostId() != null ? "User #" + entity.getHostId() : "System");
        String hostAvatar = hostProfile != null ? hostProfile.avatarUrl() : null;

        long activeCount = participantRepository.countByMeetingIdAndLeftAtIsNull(entity.getId());
        long totalCount = participantRepository.countByMeetingId(entity.getId());

        Long durationSeconds = null;
        if (entity.getStartedAt() != null) {
            Instant end = entity.getEndedAt() != null ? entity.getEndedAt() : Instant.now();
            durationSeconds = Duration.between(entity.getStartedAt(), end).getSeconds();
        }

        boolean isHost = Objects.equals(entity.getHostId(), currentUserId) || isProjectManager(entity.getProjectId(), currentUserId);

        return ProjectMeetingResponse.builder()
                .id(entity.getId())
                .projectId(entity.getProjectId())
                .hostId(entity.getHostId())
                .hostName(hostName)
                .hostAvatarUrl(hostAvatar)
                .title(entity.getTitle())
                .description(entity.getDescription())
                .roomName(entity.getRoomName())
                .status(entity.getStatus())
                .recordingEnabled(entity.getRecordingEnabled())
                .recordingFileId(entity.getRecordingFileId())
                .egressId(entity.getEgressId())
                .recordingStatus(entity.getRecordingStatus() != null ? entity.getRecordingStatus() : MeetingRecordingStatus.IDLE)
                .recordingError(entity.getRecordingError())
                .backupStorageUsed(Boolean.TRUE.equals(entity.getBackupStorageUsed()))
                .scheduledStartTime(entity.getScheduledStartTime())
                .scheduledEndTime(entity.getScheduledEndTime())
                .startedAt(entity.getStartedAt())
                .endedAt(entity.getEndedAt())
                .durationSeconds(durationSeconds)
                .activeParticipantsCount(activeCount)
                .totalParticipantsCount(totalCount)
                .isHost(isHost)
                .hasTranscript(entity.getTranscript() != null && !entity.getTranscript().isBlank())
                .build();
    }

    @Transactional(readOnly = true)
    public List<ProjectMeetingResponse> getMyMeetings(Long userId) {
        List<ProjectMemberEntity> memberships = projectMemberRepository.findByUserId(userId);
        if (memberships.isEmpty()) {
            return Collections.emptyList();
        }
        List<Long> projectIds = memberships.stream().map(ProjectMemberEntity::getProjectId).distinct().toList();
        return meetingRepository.findByProjectIdInOrderByCreatedAtDesc(projectIds)
                .stream()
                .map(m -> mapToResponse(m, userId))
                .collect(Collectors.toList());
    }

    private boolean isProjectManager(Long projectId, Long userId) {
        return projectMemberRepository.findByProjectIdAndUserId(projectId, userId)
                .map(m -> m.getRole() == MemberRole.MANAGER)
                .orElse(false);
    }
}
