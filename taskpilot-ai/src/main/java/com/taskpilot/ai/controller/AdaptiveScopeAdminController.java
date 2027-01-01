package com.taskpilot.ai.controller;

import com.taskpilot.ai.adaptive.scope.AdaptivePreviewService;
import com.taskpilot.ai.adaptive.scope.AdaptiveScopeDirectoryService;
import com.taskpilot.ai.adaptive.scope.AdaptiveScopeDtos.ProjectOptionDto;
import com.taskpilot.ai.adaptive.scope.AdaptiveScopeDtos.RankingPreviewDto;
import com.taskpilot.ai.adaptive.scope.AdaptiveScopeDtos.ScopeDetailDto;
import com.taskpilot.ai.adaptive.scope.AdaptiveScopeDtos.ScopePageDto;
import com.taskpilot.ai.adaptive.scope.AdaptiveScopeDtos.ScopeStatus;
import com.taskpilot.infrastructure.dto.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Read-only endpoints that let a global admin find a scope by name and see what a proposal would change. */
@RestController
@RequestMapping("/api/v1/admin/ai/adaptive")
@PreAuthorize("hasRole('ADMIN')")
@RequiredArgsConstructor
@Tag(name = "Admin - AI Adaptive", description = "Admin endpoints for Adaptive dataset-v2 quality reports and P9 batch learning")
public class AdaptiveScopeAdminController {

    private final AdaptiveScopeDirectoryService directoryService;
    private final AdaptivePreviewService previewService;

    @Operation(summary = "List managers with their learning status",
            description = "One row per manager of an unarchived project. Search ignores case and Vietnamese accents.")
    @GetMapping("/scopes")
    public ApiResponse<ScopePageDto> listScopes(
            @RequestParam(required = false) ScopeStatus status,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) Long projectId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size) {
        return ApiResponse.ok("Adaptive scopes retrieved", directoryService.list(status, q, projectId, page, size));
    }

    @Operation(summary = "Search projects for the scope filter")
    @GetMapping("/scopes/projects")
    public ApiResponse<List<ProjectOptionDto>> searchProjects(@RequestParam(required = false) String q) {
        return ApiResponse.ok("Projects retrieved", directoryService.projects(q));
    }

    @Operation(summary = "Get one scope with a suggested learning and check split")
    @GetMapping("/scopes/{projectId}/{managerId}")
    public ApiResponse<ScopeDetailDto> getScope(@PathVariable long projectId, @PathVariable long managerId) {
        return ApiResponse.ok("Adaptive scope retrieved", directoryService.detail(projectId, managerId));
    }

    @Operation(summary = "Rank one open task under the baseline and the proposed weights",
            description = "Stores nothing, calls no AI model and assigns nobody.")
    @GetMapping("/proposals/{id}/preview")
    public ApiResponse<RankingPreviewDto> previewProposal(
            @PathVariable("id") String proposalId,
            @RequestParam(required = false) Long taskId) {
        return ApiResponse.ok("Adaptive preview retrieved", previewService.preview(proposalId, taskId));
    }
}
