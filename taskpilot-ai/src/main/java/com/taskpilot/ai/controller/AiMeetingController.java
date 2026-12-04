package com.taskpilot.ai.controller;

import com.taskpilot.ai.service.MeetingSummarizationService;
import com.taskpilot.contracts.workspace.meeting.MeetingSummaryDto;
import com.taskpilot.infrastructure.config.security.CurrentActorResolver;
import com.taskpilot.infrastructure.dto.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "AI Meeting Summary", description = "AI summarization from meeting transcript, notes, and chat")
@RestController
@RequestMapping({"/api/v1/projects/{projectId}/meetings", "/api/projects/{projectId}/meetings"})
@RequiredArgsConstructor
public class AiMeetingController {

    private final MeetingSummarizationService meetingSummarizationService;

    @Operation(summary = "Summarize meeting with AI", description = "Generate or retrieve cached structured summary and action items from transcript, notes, or chat")
    @PostMapping("/{meetingId}/ai-summary")
    public ApiResponse<MeetingSummaryDto> summarizeMeeting(
            @PathVariable Long projectId,
            @PathVariable Long meetingId,
            @RequestParam(required = false) String sourceKind,
            @RequestParam(defaultValue = "false") boolean forceRegenerate,
            Authentication authentication) {
        MeetingSummaryDto summary = meetingSummarizationService.summarizeMeeting(
                projectId,
                meetingId,
                sourceKind,
                forceRegenerate,
                CurrentActorResolver.userId(authentication));
        return ApiResponse.ok("Meeting summary generated", summary);
    }
}
