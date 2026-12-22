package com.taskpilot.projects.analytics;

import com.taskpilot.contracts.task.TaskDatePolicy;
import com.taskpilot.infrastructure.config.security.CurrentActorResolver;
import com.taskpilot.infrastructure.dto.ApiResponse;
import com.taskpilot.infrastructure.exception.BusinessException;
import com.taskpilot.projects.analytics.dto.BurndownResponse;
import com.taskpilot.projects.analytics.dto.VelocityResponse;
import com.taskpilot.projects.analytics.dto.WorkloadResponse;
import java.time.LocalDate;
import java.time.ZoneId;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/projects/{projectId}/analytics")
@RequiredArgsConstructor
public class ProjectAnalyticsController {

    private final ProjectAnalyticsService analyticsService;

    @GetMapping("/burndown")
    public ApiResponse<BurndownResponse> burndown(
            @PathVariable Long projectId,
            @RequestParam Long sprintId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String zone,
            Authentication authentication) {
        return ApiResponse.ok(
                "Project burndown retrieved successfully",
                analyticsService.burndown(
                        projectId,
                        sprintId,
                        from,
                        to,
                        parseOptionalZone(zone),
                        CurrentActorResolver.userId(authentication)));
    }

    @GetMapping("/velocity")
    public ApiResponse<VelocityResponse> velocity(
            @PathVariable Long projectId,
            @RequestParam(defaultValue = "12") int limit,
            @RequestParam(required = false) String zone,
            Authentication authentication) {
        return ApiResponse.ok(
                "Project velocity retrieved successfully",
                analyticsService.velocity(
                        projectId,
                        limit,
                        parseOptionalZone(zone),
                        CurrentActorResolver.userId(authentication)));
    }

    @GetMapping("/workload")
    public ApiResponse<WorkloadResponse> workload(
            @PathVariable Long projectId,
            Authentication authentication) {
        return ApiResponse.ok(
                "Project workload retrieved successfully",
                analyticsService.workload(projectId, CurrentActorResolver.userId(authentication)));
    }

    private ZoneId parseOptionalZone(String rawZone) {
        if (rawZone == null || rawZone.isBlank()) {
            return null;
        }
        try {
            return TaskDatePolicy.validateZoneId(rawZone);
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(HttpStatus.BAD_REQUEST.value(), ex.getMessage());
        }
    }
}
