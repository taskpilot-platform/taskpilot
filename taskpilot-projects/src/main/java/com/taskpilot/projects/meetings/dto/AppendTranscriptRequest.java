package com.taskpilot.projects.meetings.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

public record AppendTranscriptRequest(
        @Valid List<TranscriptSegmentInput> segments,
        @Size(max = 20000) String rawText
) {
    public record TranscriptSegmentInput(
            Integer timestampSec,
            @Size(max = 120) String speakerName,
            @Size(max = 24) String language,
            @NotBlank @Size(max = 4000) String text
    ) {}
}
