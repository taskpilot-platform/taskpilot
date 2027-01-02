package com.taskpilot.ai.tools.domain;

import com.taskpilot.ai.dto.AutoAssignmentResponse;
import com.taskpilot.ai.dto.CandidateScore;
import com.taskpilot.ai.dto.ConfirmationRequiredDto;
import com.taskpilot.ai.dto.RecommendAndAssignResult;
import com.taskpilot.ai.dto.RecommendationDecisionResponse;
import com.taskpilot.ai.dto.RecommendationRequestSource;
import com.taskpilot.ai.service.AutoAssignmentService;
import com.taskpilot.ai.service.PendingAiActionService;
import com.taskpilot.ai.service.RecommendationDecisionService;
import com.taskpilot.ai.tools.ToolExecutionContext;
import com.taskpilot.contracts.assignment.port.out.ProjectMemberPort;
import com.taskpilot.contracts.aiquery.dto.*;
import com.taskpilot.contracts.aiquery.port.out.MemberAnalyticsPort;
import com.taskpilot.contracts.aiquery.port.out.ProjectInsightsPort;
import com.taskpilot.contracts.aiquery.port.out.TaskCommandPort;
import com.taskpilot.infrastructure.exception.BusinessException;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.stream.Collectors;

import static com.taskpilot.ai.tools.support.AiToolSupport.*;

@Slf4j
@Component
public class AhpAssignmentAiTools {

    private final AutoAssignmentService autoAssignmentService;
    private final ProjectMemberPort projectMemberPort;
    private final ProjectInsightsPort projectInsightsPort;
    private final MemberAnalyticsPort memberAnalyticsPort;
    private final TaskCommandPort taskCommandPort;
    private final PendingAiActionService pendingAiActionService;
    private final RecommendationDecisionService recommendationDecisionService;

    @Autowired
    public AhpAssignmentAiTools(
            AutoAssignmentService autoAssignmentService,
            ProjectMemberPort projectMemberPort,
            ProjectInsightsPort projectInsightsPort,
            MemberAnalyticsPort memberAnalyticsPort,
            TaskCommandPort taskCommandPort,
            PendingAiActionService pendingAiActionService,
            @Autowired(required = false) RecommendationDecisionService recommendationDecisionService) {
        this.autoAssignmentService = autoAssignmentService;
        this.projectMemberPort = projectMemberPort;
        this.projectInsightsPort = projectInsightsPort;
        this.memberAnalyticsPort = memberAnalyticsPort;
        this.taskCommandPort = taskCommandPort;
        this.pendingAiActionService = pendingAiActionService;
        this.recommendationDecisionService = recommendationDecisionService;
    }

    public AhpAssignmentAiTools(
            AutoAssignmentService autoAssignmentService,
            ProjectMemberPort projectMemberPort,
            ProjectInsightsPort projectInsightsPort,
            MemberAnalyticsPort memberAnalyticsPort,
            TaskCommandPort taskCommandPort,
            PendingAiActionService pendingAiActionService) {
        this(autoAssignmentService, projectMemberPort, projectInsightsPort, memberAnalyticsPort,
                taskCommandPort, pendingAiActionService, null);
    }

    @Tool("Get the workload snapshot of all members in a project. Does not tell who suits a task.")
    public List<MemberWorkloadDto> getMemberWorkload(@P("The ID of the project") String projectId) {
        log.info("[AiTool] getMemberWorkload called for project {}", projectId);
        Long userId = ToolExecutionContext.requireUserId();
        return memberAnalyticsPort.getMemberWorkloadForProject(toLong(projectId), userId);
    }


    @Tool("Search and list members in a specific project, unranked. Does not tell who suits a task. All filters except projectId are optional. Supports sorting.")
    public Object queryProjectMembers(
            @P("The ID of the project") String projectId,
            @P("Optional. Role to filter by (e.g. MANAGER, MEMBER). Can be null/empty.") String role,
            @P("Optional. Search keyword for member name") String searchTerm,
            @P("Optional. Field to sort by: 'fullName', 'role' (default 'fullName')") String sortBy,
            @P("Optional. Sort direction: 'ASC' or 'DESC' (default 'ASC')") String sortDirection,
            @P("Optional. Maximum number of members to return (default 10, max 20)") Integer limit) {
        log.info("[AiTool] queryProjectMembers called for project {} role={} search={} sortBy={} sortDir={}", projectId, role, searchTerm, sortBy, sortDirection);
        Long userId = ToolExecutionContext.requireUserId();
        List<ProjectMemberDto> allMembers = projectInsightsPort.getProjectMembers(toLong(projectId), userId);

        String sortField = sortBy != null ? sortBy.trim().toLowerCase() : "fullname";
        String direction = sortDirection != null ? sortDirection.trim().toUpperCase() : "ASC";
        boolean isAsc = !"DESC".equals(direction);

        java.util.Comparator<ProjectMemberDto> comparator = (m1, m2) -> {
            int comp = 0;
            switch (sortField) {
                case "role":
                    comp = String.valueOf(m1.role()).compareToIgnoreCase(String.valueOf(m2.role()));
                    break;
                case "fullname":
                default:
                    comp = String.valueOf(m1.fullName()).compareToIgnoreCase(String.valueOf(m2.fullName()));
                    break;
            }
            return isAsc ? comp : -comp;
        };

        // Apply filters in-memory for Stage 1
        List<Map<String, Object>> filtered = allMembers.stream()
                .filter(m -> role == null || role.isBlank() || role.equalsIgnoreCase(m.role()))
                .filter(m -> searchTerm == null || searchTerm.isBlank() || 
                        (m.fullName() != null && m.fullName().toLowerCase().contains(searchTerm.toLowerCase())))
                .sorted(comparator)
                .map(m -> {
                    Map<String, Object> map = new LinkedHashMap<>();
                    map.put("memberId", m.memberId());
                    map.put("fullName", m.fullName());
                    map.put("role", m.role());
                    map.put("skills", m.skills() != null ? m.skills() : "");
                    return map;
                })
                .limit(limit != null ? Math.max(1, Math.min(limit, 20)) : 10)
                .collect(Collectors.toList());

        return Map.of("results", filtered, "totalMatched", filtered.size(),
                "note", "Unranked list. Who should do a task is answered by recommendTaskAssignmentCandidates only.");
    }


    @Tool("Get workload details of a specific member by member ID (open tasks, overdue tasks, estimated hours).")
    public MemberWorkloadDto getMemberWorkloadByMemberId(@P("The ID of the member") String memberId) {
        log.info("[AiTool] getMemberWorkloadByMemberId called for member {}", memberId);
        Long userId = ToolExecutionContext.requireUserId();
        return memberAnalyticsPort.getMemberWorkload(toLong(memberId), userId);
    }


    @Tool("Assign a task to a project member by task ID and member ID. Requires expectedTaskVersion and confirmation.")
    public Object assignTaskToMember(
            @P("The ID of the task") String taskId,
            @P("The ID of the member") String memberId,
            @P("Reason for the assignment") String reason,
            @P("The task version observed by caller (required)") Long expectedTaskVersion) {
        log.info("[AiTool] assignTaskToMember called for task {} (v={}) -> member {}",
                taskId, expectedTaskVersion, memberId);
        if (expectedTaskVersion == null) {
            throw new BusinessException(428,
                    "expectedTaskVersion is required; call getTaskDetails first to obtain the current task version");
        }
        Long userId = ToolExecutionContext.requireUserId();
        Long sessionId = ToolExecutionContext.requireSessionId();
        String safeReason = hasText(reason) ? reason : "Task assigned by AI tool";

        Long resolvedTaskId = toLong(taskId);
        Long resolvedMemberId = toLong(memberId);
        UUID requestId = UUID.randomUUID();
        TaskDetailDto task = taskCommandPort.getTaskDetails(resolvedTaskId, userId);
        String recipient = memberName(task, resolvedMemberId, userId);
        if (!recipientMentioned(resolvedMemberId, recipient, userId)) {
            return missingRecipient();
        }
        return pendingAiActionService.create(
                userId,
                sessionId,
                "assignTaskToMember",
                "Giao " + named(resolvedTaskId, task) + " cho " + recipient,
                args("taskId", resolvedTaskId, "memberId", resolvedMemberId, "reason", safeReason,
                        "expectedTaskVersion", expectedTaskVersion, "requestId", requestId.toString()),
                null,
                () -> taskCommandPort.assignTaskToMember(
                        resolvedTaskId, resolvedMemberId, safeReason, expectedTaskVersion, requestId, userId, false));
    }


    @Tool("Assign a task to a project member by task ID and member name. Resolves project and member. Requires expectedTaskVersion and confirmation.")
    public Object assignTaskToMemberByName(
            @P("The ID of the task") String taskId,
            @P("Full or partial member name, e.g. Julia Design") String memberName,
            @P("Reason for the assignment") String reason,
            @P("The task version observed by caller (required)") Long expectedTaskVersion) {
        log.info("[AiTool] assignTaskToMemberByName called for task {} (v={}) -> {}",
                taskId, expectedTaskVersion, memberName);
        if (expectedTaskVersion == null) {
            throw new BusinessException(428,
                    "expectedTaskVersion is required; call getTaskDetails first to obtain the current task version");
        }
        Long userId = ToolExecutionContext.requireUserId();
        Long sessionId = ToolExecutionContext.requireSessionId();

        Long resolvedTaskId = toLong(taskId);
        TaskDetailDto task = taskCommandPort.getTaskDetails(resolvedTaskId, userId);
        ProjectMemberDto member = resolveProjectMemberByName(projectInsightsPort, task.projectId(), memberName, userId);
        if (!recipientMentioned(member.memberId(), memberName, userId)) {
            return missingRecipient();
        }
        String safeReason = hasText(reason)
                ? reason
                : "User explicitly requested assignment to " + member.fullName() + ".";
        UUID requestId = UUID.randomUUID();

        return pendingAiActionService.create(
                userId,
                sessionId,
                "assignTaskToMember",
                "Giao " + named(resolvedTaskId, task) + " cho " + member.fullName(),
                args("taskId", resolvedTaskId, "memberId", member.memberId(), "memberName", member.fullName(),
                        "reason", safeReason, "source", "user_specified_assignee",
                        "expectedTaskVersion", expectedTaskVersion, "requestId", requestId.toString()),
                Map.of("taskId", resolvedTaskId, "memberId", member.memberId(), "memberName", member.fullName(),
                        "projectId", task.projectId(), "reason", safeReason,
                        "expectedTaskVersion", expectedTaskVersion),
                () -> taskCommandPort.assignTaskToMember(
                        resolvedTaskId, member.memberId(), safeReason, expectedTaskVersion, requestId, userId, false));
    }


    @Tool("Recommend the top candidate and assign the task to them in a single write operation. Requires expectedTaskVersion and confirmation.")
    public Object recommendAndAssignTask(
            @P("The ID of the task to assign") String taskId,
            @P("Optional project ID. If omitted, it is read from task details") String projectId,
            @P("Optional comma-separated required skill names. If omitted, task required skills are used") String skills,
            @P("Optional task difficulty 1-10. If omitted, task difficulty is used. Note: send as string like '5'") String difficulty,
            @P("Reason to store with the assignment") String reason,
            @P("The task version observed by caller (required)") Long expectedTaskVersion) {
        log.info("[AiTool] recommendAndAssignTask called for task {} (v={})", taskId, expectedTaskVersion);
        if (expectedTaskVersion == null) {
            throw new BusinessException(428,
                    "expectedTaskVersion is required; call getTaskDetails first to obtain the current task version");
        }
        Long userId = ToolExecutionContext.requireUserId();
        Long sessionId = ToolExecutionContext.requireSessionId();

        Long resolvedTaskId = toLong(taskId);
        TaskDetailDto task = taskCommandPort.getTaskDetails(resolvedTaskId, userId);
        Long resolvedProjectId = hasText(projectId) ? toLong(projectId) : task.projectId();
        String resolvedSkills = hasText(skills) ? skills : task.requiredSkills();
        boolean shouldPersistProvidedSkills = hasText(skills) && !hasText(task.requiredSkills());

        int parsedDifficulty = task.difficultyLevel() != null ? task.difficultyLevel() : 5;
        if (difficulty != null && !difficulty.isBlank()) {
            try { parsedDifficulty = Integer.parseInt(difficulty.trim()); } catch (Exception ignored) {}
        }
        int resolvedDifficulty = Math.max(1, Math.min(10, parsedDifficulty));

        AutoAssignmentResponse recommendation = recommendationDecisionService != null
                ? autoAssignmentService.recommendCandidates(
                        resolvedProjectId,
                        resolvedTaskId,
                        parseSkills(resolvedSkills),
                        resolvedDifficulty,
                        userId,
                        Set.of(),
                        Set.of(),
                        RecommendationRequestSource.AI_TOOL_RECOMMEND_AND_ASSIGN)
                : autoAssignmentService.recommendCandidates(
                        resolvedProjectId,
                        parseSkills(resolvedSkills),
                        resolvedDifficulty,
                        userId);

        if (recommendation.candidates() == null || recommendation.candidates().isEmpty()) {
            return new RecommendAndAssignResult(false, resolvedTaskId, resolvedProjectId, null, null, reason,
                    recommendation, null,
                    "No eligible candidate found for task " + taskId + ".");
        }

        CandidateScore selected = recommendation.candidates().get(0);
        final Long selectedUserId = selected.getUserId();
        final String selectedName = selected.getFullName();
        final String snapshotId = recommendation.snapshotId();
        String safeReason = hasText(reason)
                ? reason
                : "AI selected the top-ranked candidate based on skill fit, workload, and project heuristic mode.";
        RecommendAndAssignResult preview = new RecommendAndAssignResult(false, resolvedTaskId, resolvedProjectId,
                selectedUserId, selectedName, safeReason, recommendation, null,
                "Ready to assign task " + taskId + " to " + selectedName + " after confirmation.");
        UUID skillsRequestId = UUID.randomUUID();
        UUID assignRequestId = UUID.randomUUID();

        Map<String, Object> pendingArgs = args("taskId", resolvedTaskId, "projectId", resolvedProjectId,
                "skills", resolvedSkills, "difficulty", resolvedDifficulty, "memberId", selectedUserId,
                "reason", safeReason, "persistSkills", shouldPersistProvidedSkills,
                "expectedTaskVersion", expectedTaskVersion, "requestId", assignRequestId.toString());
        if (snapshotId != null) {
            pendingArgs = new LinkedHashMap<>(pendingArgs);
            pendingArgs.put("snapshotId", snapshotId);
        }

        return pendingAiActionService.create(
                userId,
                sessionId,
                "recommendAndAssignTask",
                (shouldPersistProvidedSkills ? "Lưu kỹ năng cần rồi giao " : "Giao ")
                        + named(resolvedTaskId, task) + " cho " + selectedName + " (đứng đầu gợi ý)",
                pendingArgs,
                preview,
                () -> {
                    Long versionForAssign = expectedTaskVersion;
                    if (shouldPersistProvidedSkills) {
                        TaskSummaryDto updated = taskCommandPort.updateTaskRequiredSkills(
                                resolvedTaskId, resolvedSkills, expectedTaskVersion, skillsRequestId, userId);
                        if (updated != null && updated.version() != null) {
                            versionForAssign = updated.version();
                        }
                    }
                    String committedDecisionId = null;
                    TaskAssignmentResultDto assignment;
                    if (snapshotId != null && recommendationDecisionService != null) {
                        RecommendationDecisionResponse decision = recommendationDecisionService.commitToolAcceptedAssignment(
                                userId,
                                snapshotId,
                                resolvedTaskId,
                                selectedUserId,
                                versionForAssign,
                                assignRequestId,
                                safeReason,
                                shouldPersistProvidedSkills);
                        committedDecisionId = decision.decisionId();
                        assignment = decision.assignmentResult();
                    } else {
                        assignment = taskCommandPort.assignTaskToMember(
                                resolvedTaskId,
                                selectedUserId,
                                safeReason,
                                versionForAssign,
                                assignRequestId,
                                userId,
                                false);
                    }
                    return new RecommendAndAssignResult(true, resolvedTaskId, resolvedProjectId, selectedUserId,
                            selectedName, safeReason, recommendation, assignment,
                            "Task " + taskId + " assigned to " + selectedName + ".", committedDecisionId);
                },
                snapshotId != null && recommendationDecisionService != null
                        ? () -> recommendationDecisionService.recordRejectedIfUndecided(
                                userId, snapshotId, "USER_CANCELLED_CONFIRMATION", null)
                        : null);
    }


    /** A name supplied by the model alone is not a user's choice. Ranked requests have their own tool. */
    private static boolean recipientMentioned(Long memberId, String suppliedName, Long userId) {
        var context = ToolExecutionContext.get();
        if (context == null || context.allowedTools() == null) {
            return true; // No model is involved.
        }
        String input = " " + normalizeName(context.userInput()) + " ";
        if (input.contains(" " + memberId + " ")) {
            return true;
        }
        if (Objects.equals(memberId, userId) && (input.contains(" cho toi ") || input.contains(" cho minh ")
                || input.contains(" to me ") || input.contains(" myself "))) {
            return true;
        }
        String name = normalizeName(suppliedName);
        return !name.isEmpty() && input.contains(" " + name + " ");
    }

    private static Map<String, Object> missingRecipient() {
        return Map.of("notRun", true, "reason",
                "The user did not name this person. If asked to assign the best match, call recommendAndAssignTask "
                + "with the task only. If a name was given, use exactly the words the user typed. Otherwise ask who they mean.");
    }

    /** The card is all a person sees before agreeing, so it names the task and not only its number. */
    private static String named(Long taskId, TaskDetailDto task) {
        return task == null || !hasText(task.title()) ? "việc #" + taskId : "việc \"" + task.title() + "\" (#" + taskId + ")";
    }

    private String memberName(TaskDetailDto task, Long memberId, Long userId) {
        List<ProjectMemberDto> members = task == null ? null : projectInsightsPort.getProjectMembers(task.projectId(), userId);
        return members == null ? "thành viên #" + memberId : members.stream()
                .filter(member -> memberId != null && memberId.equals(member.memberId()))
                .map(ProjectMemberDto::fullName).findFirst().orElse("thành viên #" + memberId);
    }


    @Tool("Recommend ranked candidates for a project using declared skills, active project tasks and reviewed quality. Difficulty is descriptive. Read-only.")
    public AutoAssignmentResponse recommendAssignmentCandidates(
            @P("The project ID") String projectId,
            @P("Comma-separated list of required skill names") String skills,
            @P("Task difficulty 1-10. Note: send as string like '5'") String difficulty) {
        log.info("[AiTool] recommendAssignmentCandidates called for project {}", projectId);

        Long userId = ToolExecutionContext.requireUserId();
        int parsedDifficulty = 5;
        if (difficulty != null && !difficulty.isBlank()) {
            try { parsedDifficulty = Integer.parseInt(difficulty.trim()); } catch (Exception ignored) {}
        }
        int safeDifficulty = Math.max(1, Math.min(10, parsedDifficulty));
        List<String> requiredSkills = parseSkills(skills);

        return autoAssignmentService.recommendCandidates(toLong(projectId), requiredSkills, safeDifficulty, userId);
    }


    @Tool("Who should do a task: ranks the project's members for it, exactly as the task page does. The only source for this answer. Supports filters. Read-only.")
    public AutoAssignmentResponse recommendTaskAssignmentCandidates(
            @P("The ID of the task") String taskId,
            @P("Optional comma-separated required skill names or IDs. Use this when the task is missing skills and the user provided them in a form.") String skills,
            @P("Optional task difficulty 1-10. If omitted, task difficulty is used. Note: send as string like '5'") String difficulty,
            @P("Optional comma-separated member names to compare/include, e.g. 'Julia Design, Evan Ops'") String includeMemberNames,
            @P("Optional comma-separated member/user IDs to compare/include, e.g. '10,5'") String includeMemberIds,
            @P("Optional comma-separated member names to exclude") String excludeMemberNames,
            @P("Optional comma-separated member/user IDs to exclude") String excludeMemberIds,
            @P("Set true to exclude the task's current assignee") String excludeCurrentAssignee) {
        Long userId = ToolExecutionContext.requireUserId();
        Long resolvedTaskId = toLong(taskId);
        TaskDetailDto task = taskCommandPort.getTaskDetails(resolvedTaskId, userId);
        Long projectId = task.projectId();
        String resolvedSkills = hasText(skills) ? skills : task.requiredSkills();

        Set<Long> includeIds = parseIdSet(includeMemberIds);
        includeIds.addAll(resolveProjectMemberIdsByNames(projectInsightsPort, projectId, includeMemberNames, userId));

        Set<Long> excludeIds = parseIdSet(excludeMemberIds);
        excludeIds.addAll(resolveProjectMemberIdsByNames(projectInsightsPort, projectId, excludeMemberNames, userId));
        if (isTruthy(excludeCurrentAssignee) && task.assigneeId() != null) {
            excludeIds.add(task.assigneeId());
        }

        int parsedDifficulty = task.difficultyLevel() == null ? 5 : task.difficultyLevel();
        if (hasText(difficulty)) {
            try { parsedDifficulty = Integer.parseInt(difficulty.trim()); } catch (Exception ignored) {}
        }
        int resolvedDifficulty = Math.max(1, Math.min(10, parsedDifficulty));
        AutoAssignmentResponse response = recommendationDecisionService != null
                ? autoAssignmentService.recommendCandidates(
                        projectId,
                        resolvedTaskId,
                        parseSkills(resolvedSkills),
                        resolvedDifficulty,
                        userId,
                        includeIds,
                        excludeIds,
                        RecommendationRequestSource.AI_TOOL_TASK_RECOMMENDATION)
                : autoAssignmentService.recommendCandidates(
                        projectId,
                        parseSkills(resolvedSkills),
                        resolvedDifficulty,
                        userId,
                        includeIds,
                        excludeIds);

        String explanation = response.aiExplanation();
        if ((explanation == null || explanation.isBlank()) && isTruthy(excludeCurrentAssignee) && task.assigneeName() != null) {
            explanation = "Excluded current assignee " + task.assigneeName() + " for this recommendation.";
        }
        return response.toBuilder().aiExplanation(explanation).build();
    }


    @Tool("Update a project member's role (MANAGER, MEMBER). Requires confirmation.")
    public Object updateMemberRole(
            @P("The ID of the project") Long projectId,
            @P("The ID of the target user to update role") Long targetUserId,
            @P("The new role (MANAGER, MEMBER)") String role) {
        log.info("[AiTool] updateMemberRole called for project {} target {} role {}", projectId, targetUserId, role);
        Long userId = ToolExecutionContext.requireUserId();
        Long sessionId = ToolExecutionContext.requireSessionId();

        return pendingAiActionService.create(
                userId,
                sessionId,
                "updateMemberRole",
                "Update member role of user " + targetUserId + " to " + role + " in project " + projectId,
                args("projectId", projectId, "targetUserId", targetUserId, "role", role),
                null,
                () -> {
                    projectInsightsPort.updateMemberRole(projectId, targetUserId, role, userId);
                    return "Member role updated successfully";
                });
    }


    @Tool("Remove a member from a project by user ID. Requires confirmation.")
    public Object removeMember(
            @P("The ID of the project") Long projectId,
            @P("The ID of the target user to remove") Long targetUserId) {
        log.info("[AiTool] removeMember called for project {} target {}", projectId, targetUserId);
        Long userId = ToolExecutionContext.requireUserId();
        Long sessionId = ToolExecutionContext.requireSessionId();

        return pendingAiActionService.create(
                userId,
                sessionId,
                "removeMember",
                "Remove member " + targetUserId + " from project " + projectId,
                args("projectId", projectId, "targetUserId", targetUserId),
                null,
                () -> {
                    projectInsightsPort.removeMember(projectId, targetUserId, userId);
                    return "Member removed successfully";
                });
    }


}
