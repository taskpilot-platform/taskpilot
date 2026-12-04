package com.taskpilot.projects.meetings.dto;

import jakarta.validation.constraints.Size;

public record UpdateTranscriptRequest(
        @Size(max = 200000) String transcript,
        @Size(max = 50000) String notes
) {}
