package com.taskpilot.ai.adaptive.proposal;

import com.taskpilot.ai.controller.AdaptiveAdminController;
import com.taskpilot.ai.controller.AdaptiveScopeAdminController;
import com.taskpilot.infrastructure.dto.ApiResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Scoped exception handler for P9 Adaptive Admin endpoints.
 * Preserves the global {@link ApiResponse} envelope {@code {status, message, data, timestamp}}
 * while returning structured {@code data.errorCode} and {@code data.params} for P9 errors.
 */
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(assignableTypes = {AdaptiveAdminController.class, AdaptiveScopeAdminController.class})
public class AdaptiveApiExceptionHandler {

    @ExceptionHandler(AdaptiveApiException.class)
    public ResponseEntity<ApiResponse<Map<String, Object>>> handleAdaptiveApiException(AdaptiveApiException ex) {
        Map<String, Object> errorData = new LinkedHashMap<>();
        errorData.put("errorCode", ex.getErrorCode());
        errorData.put("params", ex.getParams());
        return ResponseEntity.status(ex.getStatus())
                .body(ApiResponse.error(ex.getStatus(), ex.getMessage(), errorData));
    }
}

