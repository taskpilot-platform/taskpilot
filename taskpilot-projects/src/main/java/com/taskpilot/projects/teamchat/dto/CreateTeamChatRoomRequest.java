package com.taskpilot.projects.teamchat.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

public record CreateTeamChatRoomRequest(
        @NotBlank(message = "Room name cannot be blank")
        @Size(max = 100)
        String name,
        List<Long> memberIds,
        Boolean isPrivate
) {}
