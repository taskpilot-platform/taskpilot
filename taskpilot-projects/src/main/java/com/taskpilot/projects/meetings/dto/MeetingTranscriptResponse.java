package com.taskpilot.projects.meetings.dto;

import lombok.Builder;

import java.time.Instant;

@Builder
public record MeetingTranscriptResponse(
        Long meetingId,
        Long projectId,
        String transcript,
        String notes,
        boolean hasTranscript,
        Instant updatedAt
) {}
