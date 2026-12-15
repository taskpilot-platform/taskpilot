package com.taskpilot.ai.adaptive.proposal;

import lombok.Getter;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Structured P9 Adaptive admin API exception rendered by {@link AdaptiveApiExceptionHandler}
 * inside the standard ApiResponse envelope as {@code data: { errorCode, params }}.
 */
@Getter
public class AdaptiveApiException extends RuntimeException {

    private final int status;
    private final String errorCode;
    private final Map<String, Object> params;

    public AdaptiveApiException(int status, String errorCode, String message) {
        this(status, errorCode, message, Map.of());
    }

    public AdaptiveApiException(int status, String errorCode, String message, Map<String, Object> params) {
        super(message);
        this.status = status;
        this.errorCode = errorCode;
        this.params = params == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(params));
    }
}

