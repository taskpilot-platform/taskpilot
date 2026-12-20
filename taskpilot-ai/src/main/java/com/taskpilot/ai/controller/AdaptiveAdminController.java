package com.taskpilot.ai.controller;

import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalDtos.ActivateProposalRequest;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalDtos.ApproveProposalRequest;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalDtos.EvaluateProposalRequest;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalDtos.GenerateProposalRequest;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalDtos.ProposalDetailDto;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalDtos.ProposalListResponse;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalDtos.RollbackScopeRequest;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalDtos.RollbackScopeResponse;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalLifecycleService;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalService;
import com.taskpilot.ai.dto.AdaptiveDatasetQualityReportDto;
import com.taskpilot.ai.service.AdaptiveDatasetService;
import com.taskpilot.contracts.task.TaskEvaluationJournalStatePort;
import com.taskpilot.infrastructure.config.security.CurrentActorResolver;
import com.taskpilot.infrastructure.dto.ApiResponse;
import com.taskpilot.infrastructure.exception.BusinessException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * Global Admin REST controller for Adaptive dataset-v2 quality reports, journal reconciliation,
 * and P9 adaptive batch weight proposal lifecycle.
 * Strictly requires global ADMIN authority under canonical /api/v1/admin/ai/adaptive.
 */
@RestController
@RequestMapping("/api/v1/admin/ai/adaptive")
@PreAuthorize("hasRole('ADMIN')")
@Tag(name = "Admin - AI Adaptive", description = "Admin endpoints for Adaptive dataset-v2 quality reports and P9 batch learning")
public class AdaptiveAdminController {

    private final AdaptiveDatasetService datasetService;
    private final TaskEvaluationJournalStatePort journalStatePort;
    private final AdaptiveProposalService proposalService;
    private final AdaptiveProposalLifecycleService lifecycleService;

    @Autowired
    public AdaptiveAdminController(
            AdaptiveDatasetService datasetService,
            TaskEvaluationJournalStatePort journalStatePort,
            @Autowired(required = false) AdaptiveProposalService proposalService,
            @Autowired(required = false) AdaptiveProposalLifecycleService lifecycleService) {
        this.datasetService = datasetService;
        this.journalStatePort = journalStatePort;
        this.proposalService = proposalService;
        this.lifecycleService = lifecycleService;
    }

    public AdaptiveAdminController(
            AdaptiveDatasetService datasetService,
            TaskEvaluationJournalStatePort journalStatePort) {
        this(datasetService, journalStatePort, null, null);
    }

    @Operation(summary = "Get Adaptive Dataset-v2 Quality Report",
            description = "Inspect scoped evidence counts, exclusion reasons, and deterministic SHA-256 dataset hash.")
    @GetMapping("/dataset-report")
    public ApiResponse<AdaptiveDatasetQualityReportDto> getDatasetReport(
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) Long managerId,
            @RequestParam(defaultValue = "BALANCED") String mode,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "200") int limit,
            Authentication authentication) {
        verifyAdminAuthority(authentication);
        AdaptiveDatasetQualityReportDto report = datasetService.generateQualityReport(
                projectId, managerId, mode, page, limit);
        return ApiResponse.ok("Adaptive dataset quality report retrieved successfully", report);
    }

    @Operation(summary = "Replay Due Evaluation Journal Entries",
            description = "Manually trigger replay of due pending/retry-pending evaluation journal entries.")
    @PostMapping("/journal/replay")
    public ApiResponse<Map<String, Object>> replayDueJournalEntries(Authentication authentication) {
        verifyAdminAuthority(authentication);
        int replayed = journalStatePort.replayDueEntries();
        TaskEvaluationJournalStatePort.JournalHealthSummary summary = journalStatePort.summarize(null);
        return ApiResponse.ok("Evaluation journal replay completed", Map.of(
                "replayedCount", replayed,
                "pendingCount", summary.pendingCount() + summary.retryPendingCount(),
                "failedCount", summary.failedCount()));
    }

    @Operation(summary = "Generate Frozen Adaptive Batch Weight Proposal")
    @PostMapping("/proposals")
    public ApiResponse<ProposalDetailDto> generateProposal(
            @Valid @RequestBody GenerateProposalRequest request,
            Authentication authentication) {
        long actorId = requireAdminActorId(authentication);
        ProposalDetailDto detail = requireProposalService().generateProposal(actorId, request);
        return ApiResponse.ok("Adaptive batch proposal generated", detail);
    }

    @Operation(summary = "List Scoped Adaptive Batch Proposals")
    @GetMapping("/proposals")
    public ApiResponse<ProposalListResponse> listProposals(
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) Long managerId,
            @RequestParam(required = false) String mode,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            Authentication authentication) {
        verifyAdminAuthority(authentication);
        ProposalListResponse response = requireProposalService().listProposals(projectId, managerId, mode, page, size);
        return ApiResponse.ok("Adaptive batch proposals retrieved", response);
    }

    @Operation(summary = "Get Adaptive Batch Proposal Detail")
    @GetMapping("/proposals/{id}")
    public ApiResponse<ProposalDetailDto> getProposalDetail(
            @PathVariable("id") String proposalId,
            Authentication authentication) {
        verifyAdminAuthority(authentication);
        ProposalDetailDto detail = requireProposalService().getProposalDetail(proposalId);
        return ApiResponse.ok("Adaptive batch proposal detail retrieved", detail);
    }

    @Operation(summary = "Evaluate Adaptive Batch Proposal on Temporal Holdout")
    @PostMapping("/proposals/{id}/evaluate")
    public ApiResponse<ProposalDetailDto> evaluateProposal(
            @PathVariable("id") String proposalId,
            @Valid @RequestBody EvaluateProposalRequest request,
            Authentication authentication) {
        long actorId = requireAdminActorId(authentication);
        ProposalDetailDto detail = requireLifecycleService().evaluateProposal(actorId, proposalId, request);
        return ApiResponse.ok("Adaptive batch proposal evaluated", detail);
    }

    @Operation(summary = "Approve Reviewable Adaptive Batch Proposal")
    @PostMapping("/proposals/{id}/approve")
    public ApiResponse<ProposalDetailDto> approveProposal(
            @PathVariable("id") String proposalId,
            @Valid @RequestBody ApproveProposalRequest request,
            Authentication authentication) {
        long actorId = requireAdminActorId(authentication);
        ProposalDetailDto detail = requireLifecycleService().approveProposal(actorId, proposalId, request);
        return ApiResponse.ok("Adaptive batch proposal approved", detail);
    }

    @Operation(summary = "Activate Approved Adaptive Batch Proposal for Scope")
    @PostMapping("/proposals/{id}/activate")
    public ApiResponse<ProposalDetailDto> activateProposal(
            @PathVariable("id") String proposalId,
            @Valid @RequestBody ActivateProposalRequest request,
            Authentication authentication) {
        long actorId = requireAdminActorId(authentication);
        ProposalDetailDto detail = requireLifecycleService().activateProposal(actorId, proposalId, request);
        return ApiResponse.ok("Adaptive batch proposal activated", detail);
    }

    @Operation(summary = "Rollback Active Scope Weights to Previous Valid Proposal or Baseline")
    @PostMapping("/scopes/rollback")
    public ApiResponse<RollbackScopeResponse> rollbackScope(
            @Valid @RequestBody RollbackScopeRequest request,
            Authentication authentication) {
        long actorId = requireAdminActorId(authentication);
        RollbackScopeResponse response = requireLifecycleService().rollbackScope(actorId, request);
        return ApiResponse.ok("Adaptive batch scope rolled back", response);
    }

    private AdaptiveProposalService requireProposalService() {
        if (proposalService == null) {
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE.value(), "Adaptive proposal service unavailable");
        }
        return proposalService;
    }

    private AdaptiveProposalLifecycleService requireLifecycleService() {
        if (lifecycleService == null) {
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE.value(), "Adaptive lifecycle service unavailable");
        }
        return lifecycleService;
    }

    private static long requireAdminActorId(Authentication authentication) {
        verifyAdminAuthority(authentication);
        return CurrentActorResolver.userId(authentication);
    }

    private static void verifyAdminAuthority(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED.value(), "Authentication required");
        }
        boolean isAdmin = authentication.getAuthorities() != null && authentication.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()) || "ADMIN".equals(a.getAuthority()));
        if (!isAdmin) {
            throw new BusinessException(HttpStatus.FORBIDDEN.value(), "Access denied. Admin role required.");
        }
    }
}
