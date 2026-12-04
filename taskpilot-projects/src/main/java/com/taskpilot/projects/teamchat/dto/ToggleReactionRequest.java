package com.taskpilot.projects.teamchat.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record ToggleReactionRequest(
        @NotBlank(message = "Emoji cannot be blank")
        @Size(max = 32)
        String emoji
) {}
