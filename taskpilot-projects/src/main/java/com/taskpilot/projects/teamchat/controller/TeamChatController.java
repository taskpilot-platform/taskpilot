package com.taskpilot.projects.teamchat.controller;

import com.taskpilot.contracts.user.dto.UserProfileLiteDto;
import com.taskpilot.infrastructure.config.security.CurrentActorResolver;
import com.taskpilot.infrastructure.dto.ApiResponse;
import com.taskpilot.projects.files.dto.FileDownloadResource;
import com.taskpilot.projects.teamchat.dto.CreateTeamChatRoomRequest;
import com.taskpilot.projects.teamchat.dto.SendTeamChatMessageRequest;
import com.taskpilot.projects.teamchat.dto.TeamChatAttachmentResponse;
import com.taskpilot.projects.teamchat.dto.TeamChatMessageResponse;
import com.taskpilot.projects.teamchat.dto.TeamChatRoomResponse;
import com.taskpilot.projects.teamchat.dto.ToggleReactionRequest;
import com.taskpilot.projects.teamchat.service.TeamChatAttachmentService;
import com.taskpilot.projects.teamchat.service.TeamChatService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

@Tag(name = "18. Team Group Chat", description = "Persistent real-time group chat rooms, threaded replies, attachments, and emoji reactions")
@RestController
@RequestMapping("/api/v1/team-chat")
@RequiredArgsConstructor
public class TeamChatController {

    private final TeamChatService teamChatService;
    private final TeamChatAttachmentService teamChatAttachmentService;

    public record AddMembersRequest(List<Long> userIds) {}

    public record MarkReadRequest(Long lastReadMessageId) {}

    @Operation(summary = "List user team chat rooms", description = "Return all group chat rooms where the current user is a member")
    @GetMapping("/rooms")
    public ApiResponse<List<TeamChatRoomResponse>> listRooms(Authentication authentication) {
        return ApiResponse.ok("Team chat rooms retrieved",
                teamChatService.listMyRooms(CurrentActorResolver.userId(authentication)));
    }

    @Operation(summary = "Create group chat room", description = "Create a persistent PostgreSQL group chat room and add invited colleagues")
    @PostMapping("/rooms")
    public ApiResponse<TeamChatRoomResponse> createRoom(
            Authentication authentication,
            @Valid @RequestBody CreateTeamChatRoomRequest request) {
        return ApiResponse.created("Team chat room created",
                teamChatService.createGroupRoom(CurrentActorResolver.resolve(authentication), request));
    }

    @Operation(summary = "Add members to group chat room")
    @PostMapping("/rooms/{roomId}/members")
    public ApiResponse<List<TeamChatRoomResponse.MemberSummary>> addMembers(
            @PathVariable Long roomId,
            Authentication authentication,
            @RequestBody AddMembersRequest request) {
        return ApiResponse.ok("Members added",
                teamChatService.addMembers(
                        roomId,
                        CurrentActorResolver.userId(authentication),
                        request != null ? request.userIds() : List.of()));
    }

    @Operation(summary = "Get paginated messages for a team chat room")
    @GetMapping("/rooms/{roomId}/messages")
    public ApiResponse<Page<TeamChatMessageResponse>> getMessages(
            @PathVariable Long roomId,
            Authentication authentication,
            @PageableDefault(size = 50) Pageable pageable) {
        return ApiResponse.ok("Messages retrieved",
                teamChatService.getMessages(roomId, CurrentActorResolver.userId(authentication), pageable));
    }

    @Operation(summary = "Upload an image or file attachment for a team chat room")
    @PostMapping(value = "/rooms/{roomId}/attachments", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<TeamChatAttachmentResponse> uploadAttachment(
            @PathVariable Long roomId,
            Authentication authentication,
            @RequestParam("file") MultipartFile file) {
        return ApiResponse.created("Attachment uploaded",
                teamChatAttachmentService.uploadAttachment(roomId, CurrentActorResolver.userId(authentication), file));
    }

    @Operation(summary = "Download an attachment from a team chat room")
    @GetMapping("/rooms/{roomId}/attachments/{attachmentId}/download")
    public ResponseEntity<Resource> downloadAttachment(
            @PathVariable Long roomId,
            @PathVariable Long attachmentId,
            Authentication authentication) {
        FileDownloadResource result = teamChatAttachmentService.downloadAttachment(
                roomId, attachmentId, CurrentActorResolver.userId(authentication));
        try {
            String encodedFilename = URLEncoder.encode(result.fileName(), StandardCharsets.UTF_8).replace("+", "%20");
            MediaType mediaType = MediaType.APPLICATION_OCTET_STREAM;
            if (result.contentType() != null && !result.contentType().isBlank()) {
                try {
                    mediaType = MediaType.parseMediaType(result.contentType());
                } catch (Exception ignored) {
                }
            }
            HttpHeaders headers = new HttpHeaders();
            headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + encodedFilename);
            ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                    .headers(headers)
                    .contentType(mediaType);
            if (result.fileSize() >= 0) {
                builder.contentLength(result.fileSize());
            }
            return builder.body(new InputStreamResource(result.inputStream()));
        } catch (RuntimeException ex) {
            closeQuietly(result.inputStream());
            throw ex;
        }
    }

    @Operation(summary = "Send message (supports replyToId and attachmentId) to a team chat room and broadcast via STOMP")
    @PostMapping("/rooms/{roomId}/messages")
    public ApiResponse<TeamChatMessageResponse> sendMessage(
            @PathVariable Long roomId,
            Authentication authentication,
            @Valid @RequestBody SendTeamChatMessageRequest request) {
        return ApiResponse.created("Message sent",
                teamChatService.sendMessage(roomId, CurrentActorResolver.resolve(authentication), request));
    }

    @Operation(summary = "Toggle emoji reaction on a team chat message and broadcast via STOMP")
    @PostMapping("/rooms/{roomId}/messages/{messageId}/reactions/toggle")
    public ApiResponse<TeamChatMessageResponse> toggleReaction(
            @PathVariable Long roomId,
            @PathVariable Long messageId,
            Authentication authentication,
            @Valid @RequestBody ToggleReactionRequest request) {
        return ApiResponse.ok("Reaction updated",
                teamChatService.toggleReaction(
                        roomId,
                        messageId,
                        CurrentActorResolver.userId(authentication),
                        request.emoji()));
    }

    @Operation(summary = "Soft-delete / recall a message in a team chat room")
    @DeleteMapping("/rooms/{roomId}/messages/{messageId}")
    public ApiResponse<TeamChatMessageResponse> deleteMessage(
            @PathVariable Long roomId,
            @PathVariable Long messageId,
            Authentication authentication) {
        return ApiResponse.ok("Message recalled",
                teamChatService.deleteMessage(roomId, messageId, CurrentActorResolver.userId(authentication)));
    }

    @Operation(summary = "Mark messages read in a team chat room")
    @PostMapping("/rooms/{roomId}/read")
    public ApiResponse<Void> markRead(
            @PathVariable Long roomId,
            Authentication authentication,
            @RequestBody(required = false) MarkReadRequest request) {
        teamChatService.markRead(
                roomId,
                CurrentActorResolver.userId(authentication),
                request != null ? request.lastReadMessageId() : null);
        return ApiResponse.ok("Room marked as read", null);
    }

    @Operation(summary = "Search colleagues to invite into a group chat room")
    @GetMapping("/users/search")
    public ApiResponse<List<UserProfileLiteDto>> searchColleagues(
            @RequestParam(value = "q", required = false, defaultValue = "") String keyword,
            Authentication authentication) {
        return ApiResponse.ok("Colleagues retrieved",
                teamChatService.searchColleagues(CurrentActorResolver.userId(authentication), keyword));
    }

    private static void closeQuietly(InputStream stream) {
        if (stream != null) {
            try {
                stream.close();
            } catch (IOException ignored) {
            }
        }
    }
}
