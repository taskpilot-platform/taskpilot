package com.taskpilot.ai.tools.domain;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.taskpilot.contracts.aiquery.dto.SmartQueryRequestDto;
import com.taskpilot.ai.service.PendingAiActionService;
import com.taskpilot.ai.service.SmartQueryService;
import com.taskpilot.ai.tools.ToolExecutionContext;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.*;

import static com.taskpilot.ai.tools.support.AiToolSupport.*;

@Slf4j
@Component
public class SystemAiTools {

    public static final String SMART_QUERY_DESCRIPTION =
            "Execute multiple query chains in parallel. Each chain is a sequence of dependent queries. " +
            "Entities with their filters: projects(projectId, status, role, searchTerm), " +
            "tasks(projectId, sprintId, taskId, status, assigneeId, unassignedOnly, dueToday, isOverdue, searchTerm), " +
            "members(projectId, role, searchTerm), sprints(projectId, status), workload(projectId), " +
            "comments(projectId, taskId, mentionedMe), notifications(unreadOnly), skills(keyword). " +
            "status accepts several values separated by commas; assigneeId is a numeric ID or \"me\". " +
            "tasks, members, sprints and workload need filters.projectId: one project ID, or \"all\" only when the question covers every project of the user. " +
            "'ref' passes projectId, sprintId or taskId from an earlier step of the SAME chain that returns exactly one row. " +
            "'aggregate' selects one project: $latest, $mostMembers, $mostTasks. " +
            "Read long lists with 'sort' (e.g. \"dueDate ASC\"), 'limit' (max 50) and 'offset'. " +
            "In the result, 'errors' says how to correct a rejected step; 'coverage' says which projects were read, how many rows matched and what is missing. " +
            "CRITICAL: Do NOT call this tool if the request involves any write/CUD operations (e.g. createTask, patchTask, createProject). You MUST call the specific CUD tool directly in the first turn.";

    public static final String SMART_QUERY_CHAINS_DESCRIPTION =
            "List of query chains. Each chain is a list of sequential query steps. " +
            "Example: " +
            "[{\"steps\": [{\"key\":\"p\", \"entity\":\"projects\", \"aggregate\":\"$latest\"}, " +
            "{\"key\":\"t\", \"entity\":\"tasks\", \"ref\":{\"projectId\":\"p\"}, \"filters\":{\"dueToday\":\"true\"}}]}, " +
            "{\"steps\": [{\"key\":\"w\", \"entity\":\"workload\", \"filters\":{\"projectId\":\"all\"}, \"sort\":\"activeWorkloadScore DESC\", \"limit\":1}]}]";

    private final PendingAiActionService pendingAiActionService;
    private final SmartQueryService smartQueryService;

    @Autowired
    public SystemAiTools(
            PendingAiActionService pendingAiActionService,
            SmartQueryService smartQueryService) {
        this.pendingAiActionService = pendingAiActionService;
        this.smartQueryService = smartQueryService;
    }

    @Tool("Executes nothing: a pending action only runs when the user presses its confirmation button. Never call this for an action you have just proposed.")
    public Object confirmPendingAction(@P("Pending action ID returned by a confirmationRequired tool result") String actionId) {
        return "Confirmation requires the application's explicit action button; chat text cannot execute writes.";
    }

    public Object confirmLatestPendingAction() {
        return "Confirm one explicit action through the application.";
    }

    @Tool("Cancel a pending write action by its unique action ID.")
    public Object cancelPendingAction(@P("Pending action ID to cancel") String actionId) {
        Long userId = ToolExecutionContext.requireUserId();
        Long sessionId = ToolExecutionContext.requireSessionId();
        pendingAiActionService.cancel(actionId, userId, sessionId);
        return Map.of("cancelled", true, "actionId", actionId);
    }


    @Tool(SMART_QUERY_DESCRIPTION)
    public Object smartQuery(
        @P(SMART_QUERY_CHAINS_DESCRIPTION)
        List<java.util.Map> chains
    ) {
        Long userId = ToolExecutionContext.requireUserId();
        log.info("[AiTool] smartQuery called by user {} with chains raw: {}", userId, chains);
        
        List<SmartQueryRequestDto.QueryChain> parsedChains = normalizeAndParseChains(chains);
        SmartQueryRequestDto request = new SmartQueryRequestDto(parsedChains);
        validateRequest(request);
        return smartQueryService.execute(request, userId);
    }

    @SuppressWarnings("unchecked")
    private List<SmartQueryRequestDto.QueryChain> normalizeAndParseChains(List<java.util.Map> chainsRaw) {
        if (chainsRaw == null) {
            return List.of();
        }
        for (java.util.Map chain : chainsRaw) {
            if (chain == null) continue;
            Object stepsObj = chain.get("steps");
            if (stepsObj instanceof List<?> stepsList) {
                for (Object stepObj : stepsList) {
                    if (stepObj instanceof java.util.Map<?, ?> stepMap) {
                        java.util.Map<String, Object> typedStepMap = (java.util.Map<String, Object>) stepMap;
                        normalizeMapValuesToString(typedStepMap, "filters");
                        normalizeMapValuesToString(typedStepMap, "ref");
                    }
                }
            }
        }
        return PATCH_OBJECT_MAPPER.convertValue(chainsRaw, new com.fasterxml.jackson.core.type.TypeReference<List<SmartQueryRequestDto.QueryChain>>() {});
    }

    @SuppressWarnings("unchecked")
    private void normalizeMapValuesToString(java.util.Map<String, Object> stepMap, String key) {
        Object valObj = stepMap.get(key);
        if (valObj instanceof java.util.Map<?, ?> valMap) {
            java.util.Map<String, Object> typedMap = (java.util.Map<String, Object>) valMap;
            java.util.Map<String, String> stringMap = new java.util.HashMap<>();
            for (java.util.Map.Entry<String, Object> entry : typedMap.entrySet()) {
                Object entryVal = entry.getValue();
                stringMap.put(entry.getKey(), entryVal != null ? String.valueOf(entryVal) : null);
            }
            stepMap.put(key, stringMap);
        }
    }
    
    private void validateRequest(SmartQueryRequestDto request) {
        if (request == null || request.chains() == null) {
            throw new IllegalArgumentException("Request chains cannot be null");
        }
        if (request.chains().size() > 4) {
            throw new IllegalArgumentException("Maximum of 4 parallel chains is allowed");
        }
        int totalSteps = 0;
        for (var chain : request.chains()) {
            if (chain == null || chain.steps() == null) continue;
            if (chain.steps().size() > 5) {
                throw new IllegalArgumentException("Maximum of 5 steps per chain is allowed");
            }
            totalSteps += chain.steps().size();
        }
        if (totalSteps > 15) {
            throw new IllegalArgumentException("Maximum of 15 total steps across all chains is allowed");
        }
    }
}
