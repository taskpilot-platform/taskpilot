package com.taskpilot.contracts.ai.model;

import java.util.List;

/**
 * Contract port decoupling admin settings validation (taskpilot-users) from AI routing internals (taskpilot-ai).
 */
public interface AiModelCatalogPort {

    AiModelCatalogDto getCatalog();

    /**
     * Validates an {@code ai.model_priority} JSON value against the active backend model policy.
     *
     * @return list of human-readable validation errors; empty when valid (including {@code {"models":[]}}).
     */
    List<String> validateModelPriority(Object valueJson);
}
