package com.taskpilot.ai.rag.service;

import com.taskpilot.ai.rag.config.RagEmbeddingProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Single application-level choke point for all embedding traffic.
 * Governs shared RPM and TPM quota admission between high-priority interactive search
 * and lower-priority background ingestion batches, with normal sliding-window pacing.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EmbeddingGateway {

    private final EmbeddingService embeddingService;
    private final RpmRateLimiter rpmRateLimiter;
    private final RagEmbeddingProperties properties;

    /**
     * Interactive search embedding request.
     * Higher priority: checks admission against the shared global RPM and TPM limit.
     */
    public float[] embedForSearch(String text) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("Search query text must not be null or blank");
        }

        String prompt = EmbeddingPrompt.forQuery(text);
        int estimatedTokens = RpmRateLimiter.estimateTokens(prompt);
        if (!rpmRateLimiter.tryAcquireInteractive(estimatedTokens)) {
            throw new QuotaExceededException("Embedding quota exhausted for interactive search. Please retry shortly.");
        }

        log.debug("Dispatching interactive embedding request to provider (estimated tokens: {})", estimatedTokens);
        return embeddingService.embedText(prompt);
    }

    /**
     * Background document ingestion embedding request. The texts must be in the {@link EmbeddingPrompt#forDocument} format.
     * Enforces that sub-batches never exceed maxBatchSize (<= 100).
     * Enforces rate limiting per sub-batch, respecting interactive headroom and applying normal pacing.
     */
    public List<float[]> embedForIngestion(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return Collections.emptyList();
        }

        int maxBatchSize = properties.getMaxBatchSize();
        List<float[]> allEmbeddings = new ArrayList<>(texts.size());

        for (int i = 0; i < texts.size(); i += maxBatchSize) {
            int end = Math.min(i + maxBatchSize, texts.size());
            List<String> batch = texts.subList(i, end);
            int httpRequestCount = 1;
            int providerRequestUnits = batch.size();
            int estimatedTokens = RpmRateLimiter.estimateTokens(batch);

            // Local quota limiter accounts providerRequestUnits for provider RPM accounting
            rpmRateLimiter.acquireBackgroundOrYield(providerRequestUnits, estimatedTokens);

            log.info("Background embedding admitted: providerRequestUnits={}, estimatedTokens={}, httpRequestCount={}",
                    providerRequestUnits, estimatedTokens, httpRequestCount);

            log.info("Dispatching background embedding batch: offset={}, batchSize={}, estimatedTokens={}, httpRequestCount={}, total={}",
                    i, batch.size(), estimatedTokens, httpRequestCount, texts.size());
            List<float[]> batchEmbeddings = embeddingService.embedBatch(batch);
            if (batchEmbeddings.size() != batch.size()) {
                throw new IllegalStateException(String.format(
                        "Provider returned %d embeddings for batch of %d items", batchEmbeddings.size(), batch.size()));
            }
            allEmbeddings.addAll(batchEmbeddings);
        }

        return allEmbeddings;
    }

    public int getDimension() {
        return embeddingService.getDimension();
    }
}
