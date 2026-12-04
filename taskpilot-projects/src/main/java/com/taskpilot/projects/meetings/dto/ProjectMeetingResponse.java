package com.taskpilot.projects.meetings.dto;

import com.taskpilot.projects.common.enums.MeetingRecordingStatus;
import com.taskpilot.projects.common.enums.ProjectMeetingStatus;
import lombok.Builder;

import java.time.Instant;

@Builder(toBuilder = true)
public record ProjectMeetingResponse(
        Long id,
        Long projectId,
        Long hostId,
        String hostName,
        String hostAvatarUrl,
        String title,
        String description,
        String roomName,
        ProjectMeetingStatus status,
        Boolean recordingEnabled,
        Long recordingFileId,
        String egressId,
        MeetingRecordingStatus recordingStatus,
        String recordingError,
        Boolean backupStorageUsed,
        Instant scheduledStartTime,
        Instant scheduledEndTime,
        Instant startedAt,
        Instant endedAt,
        Long durationSeconds,
        long activeParticipantsCount,
        long totalParticipantsCount,
        boolean isHost,
        Long completedRecordingFileId,
        boolean hasTranscript
) {
    public ProjectMeetingResponse(
            Long id,
            Long projectId,
            Long hostId,
            String hostName,
            String hostAvatarUrl,
            String title,
            String description,
            String roomName,
            ProjectMeetingStatus status,
            Boolean recordingEnabled,
            Long recordingFileId,
            String egressId,
            MeetingRecordingStatus recordingStatus,
            String recordingError,
            Boolean backupStorageUsed,
            Instant scheduledStartTime,
            Instant scheduledEndTime,
            Instant startedAt,
            Instant endedAt,
            Long durationSeconds,
            long activeParticipantsCount,
            long totalParticipantsCount,
            boolean isHost) {
        this(id, projectId, hostId, hostName, hostAvatarUrl, title, description, roomName, status,
                recordingEnabled, recordingFileId, egressId, recordingStatus, recordingError, backupStorageUsed,
                scheduledStartTime, scheduledEndTime, startedAt, endedAt, durationSeconds,
                activeParticipantsCount, totalParticipantsCount, isHost, null, false);
    }

    public ProjectMeetingResponse(
            Long id,
            Long projectId,
            Long hostId,
            String hostName,
            String hostAvatarUrl,
            String title,
            String description,
            String roomName,
            ProjectMeetingStatus status,
            Boolean recordingEnabled,
            Long recordingFileId,
            String egressId,
            MeetingRecordingStatus recordingStatus,
            String recordingError,
            Boolean backupStorageUsed,
            Instant scheduledStartTime,
            Instant scheduledEndTime,
            Instant startedAt,
            Instant endedAt,
            Long durationSeconds,
            long activeParticipantsCount,
            long totalParticipantsCount,
            boolean isHost,
            Long completedRecordingFileId) {
        this(id, projectId, hostId, hostName, hostAvatarUrl, title, description, roomName, status,
                recordingEnabled, recordingFileId, egressId, recordingStatus, recordingError, backupStorageUsed,
                scheduledStartTime, scheduledEndTime, startedAt, endedAt, durationSeconds,
                activeParticipantsCount, totalParticipantsCount, isHost, completedRecordingFileId, false);
    }
}
