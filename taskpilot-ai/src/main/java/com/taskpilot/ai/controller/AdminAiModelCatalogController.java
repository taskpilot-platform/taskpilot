package com.taskpilot.ai.controller;

import com.taskpilot.contracts.ai.model.AiModelCatalogDto;
import com.taskpilot.contracts.ai.model.AiModelCatalogPort;
import com.taskpilot.infrastructure.dto.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Exposes the backend-owned Copilot AI model catalog to Global Admin settings UI.
 */
@RestController
@RequestMapping("/api/v1/admin/ai")
@PreAuthorize("hasRole('ADMIN')")
@RequiredArgsConstructor
@Tag(name = "Admin - AI Model Catalog", description = "Canonical model registry and availability for Copilot routing")
public class AdminAiModelCatalogController {

    private final AiModelCatalogPort modelCatalogPort;

    @Operation(summary = "Get Copilot AI Model Catalog",
            description = "Returns verified, blocked, retired patterns, supported providers, and default chain.")
    @GetMapping("/models")
    public ApiResponse<AiModelCatalogDto> getModelCatalog() {
        return ApiResponse.ok("AI model catalog retrieved successfully", modelCatalogPort.getCatalog());
    }
}
