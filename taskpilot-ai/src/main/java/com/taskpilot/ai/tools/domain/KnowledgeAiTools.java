package com.taskpilot.ai.tools.domain;

import com.taskpilot.ai.rag.domain.ScoredChunk;
import com.taskpilot.ai.rag.service.ProjectKnowledgeService;
import com.taskpilot.ai.tools.ToolExecutionContext;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

@Slf4j
@Component
@RequiredArgsConstructor
public class KnowledgeAiTools {

    private static final int DEFAULT_EXCERPTS = 6;
    private static final int MAX_EXCERPTS = 10;
    /** The model sends the default it reads here, so it has to be the default that the code uses. */
    public static final String LIMIT_DESCRIPTION = "Optional. Maximum number of document excerpts to return (default "
            + DEFAULT_EXCERPTS + ", max " + MAX_EXCERPTS + ")";

    private final ProjectKnowledgeService projectKnowledgeService;

    @Tool("Search project knowledge base and uploaded documentation (RAG). Retrieves relevant semantic excerpts from project documents (specifications, requirements, architecture, guidelines, etc.). User must be a member of the project.")
    public Object searchProjectKnowledge(
            @P("The project ID to search documentation within") Long projectId,
            @P("The natural language search query or topic to search for in project documents") String query,
            @P(LIMIT_DESCRIPTION) Integer limit) {
        Long userId = ToolExecutionContext.requireUserId();
        log.info("[AiTool] searchProjectKnowledge called for user={}, projectId={}, query='{}', limit={}",
                userId, projectId, query, limit);

        if (projectId == null) {
            return "Project ID is required to search project knowledge.";
        }
        if (query == null || query.isBlank()) {
            return "Search query must not be empty.";
        }

        int maxResults = limit != null && limit > 0 ? Math.min(limit, MAX_EXCERPTS) : DEFAULT_EXCERPTS;
        List<ScoredChunk> chunks = projectKnowledgeService.getContextChunks(projectId, userId, query, maxResults);

        if (chunks.isEmpty()) {
            return "No relevant project documents found for query: " + query;
        }

        return formatChunks(chunks);
    }

    public Object searchProjectKnowledge(Long projectId, Long documentId, String query, Integer limit) {
        if (documentId == null) {
            return searchProjectKnowledge(projectId, query, limit);
        }
        Long userId = ToolExecutionContext.requireUserId();
        log.info("[AiTool] searchProjectKnowledge called for user={}, projectId={}, documentId={}, query='{}', limit={}",
                userId, projectId, documentId, query, limit);

        if (projectId == null) {
            return "Project ID is required to search project knowledge.";
        }
        if (query == null || query.isBlank()) {
            return "Search query must not be empty.";
        }

        int maxResults = limit != null && limit > 0 ? Math.min(limit, MAX_EXCERPTS) : DEFAULT_EXCERPTS;
        List<ScoredChunk> chunks = projectKnowledgeService.getContextChunks(projectId, documentId, userId, query, maxResults);

        if (chunks.isEmpty()) {
            return "No relevant project documents found for query: " + query;
        }

        return formatChunks(chunks);
    }

    private List<Map<String, Object>> formatChunks(List<ScoredChunk> chunks) {
        return chunks.stream()
                .map(c -> {
                    java.util.Map<String, Object> map = new java.util.LinkedHashMap<>();
                    map.put("documentName", c.documentName() != null ? c.documentName() : "Doc #" + c.documentId());
                    map.put("chunkIndex", c.chunkIndex());
                    map.put("similarity", Math.round(c.similarity() * 1000.0) / 1000.0);
                    map.put("content", c.content());
                    return map;
                })
                .toList();
    }
}
