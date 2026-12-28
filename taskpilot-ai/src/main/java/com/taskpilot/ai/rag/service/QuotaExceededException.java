package com.taskpilot.ai.rag.service;

import com.taskpilot.infrastructure.exception.BusinessException;

/**
 * Thrown when embedding quota/RPM limit is exhausted.
 * This is explicitly classified as a retryable error in the ingestion pipeline.
 * Over REST it is answered with 429, because the caller can simply try again later.
 */
public class QuotaExceededException extends BusinessException {
    public QuotaExceededException(String message) {
        super(429, "error.ai.quota_exceeded", message);
    }
}
