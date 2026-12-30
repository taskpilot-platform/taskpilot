package com.taskpilot.ai.tools;

import com.taskpilot.ai.dto.AutoAssignmentResponse;
import com.taskpilot.ai.dto.CandidateScore;
import com.taskpilot.ai.dto.ConfirmationRequiredDto;
import com.taskpilot.ai.dto.RecommendAndAssignResult;
import com.taskpilot.ai.service.AutoAssignmentService;
import com.taskpilot.ai.service.PendingAiActionService;
import com.taskpilot.ai.service.SmartQueryService;
import com.taskpilot.ai.tools.domain.*;
import com.taskpilot.contracts.assignment.dto.ProjectDueDto;
import com.taskpilot.contracts.assignment.port.out.ProjectMemberPort;
import com.taskpilot.contracts.aiquery.dto.*;
import com.taskpilot.contracts.aiquery.port.out.MemberAnalyticsPort;
import com.taskpilot.contracts.aiquery.port.out.ProjectInsightsPort;
import com.taskpilot.contracts.aiquery.port.out.SprintQueryPort;
import com.taskpilot.contracts.aiquery.port.out.TaskCommandPort;
import com.taskpilot.contracts.aiquery.port.out.TaskCommentQueryPort;
import com.taskpilot.contracts.skill.dto.SkillDto;
import com.taskpilot.contracts.skill.port.out.SkillPort;
import com.taskpilot.contracts.user.port.out.UserNotificationQueryPort;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import jakarta.annotation.Nullable;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

@Slf4j
@Component
public class TaskPilotAiTools {

    private final ProjectAiTools projectAiTools;
    private final TaskAiTools taskAiTools;
    private final SprintAiTools sprintAiTools;
    private final CommentAiTools commentAiTools;
    private final NotificationAiTools notificationAiTools;
    private final SkillAiTools skillAiTools;
    private final AhpAssignmentAiTools ahpAssignmentAiTools;
    private final SystemAiTools systemAiTools;
    @Nullable
    private final KnowledgeAiTools knowledgeAiTools;
    @Nullable
    private final FileAiTools fileAiTools;
    @Nullable
    private final ChatAiTools chatAiTools;
    @Nullable
    private final MeetingAiTools meetingAiTools;

    @Autowired
    public TaskPilotAiTools(
            ProjectAiTools projectAiTools,
            TaskAiTools taskAiTools,
            SprintAiTools sprintAiTools,
            CommentAiTools commentAiTools,
            NotificationAiTools notificationAiTools,
            SkillAiTools skillAiTools,
            AhpAssignmentAiTools ahpAssignmentAiTools,
            SystemAiTools systemAiTools,
            @Autowired(required = false) @Nullable KnowledgeAiTools knowledgeAiTools,
            @Autowired(required = false) @Nullable FileAiTools fileAiTools,
            @Autowired(required = false) @Nullable ChatAiTools chatAiTools,
            @Autowired(required = false) @Nullable MeetingAiTools meetingAiTools) {
        this.projectAiTools = projectAiTools;
        this.taskAiTools = taskAiTools;
        this.sprintAiTools = sprintAiTools;
        this.commentAiTools = commentAiTools;
        this.notificationAiTools = notificationAiTools;
        this.skillAiTools = skillAiTools;
        this.ahpAssignmentAiTools = ahpAssignmentAiTools;
        this.systemAiTools = systemAiTools;
        this.knowledgeAiTools = knowledgeAiTools;
        this.fileAiTools = fileAiTools;
        this.chatAiTools = chatAiTools;
        this.meetingAiTools = meetingAiTools;
    }

    public TaskPilotAiTools(
            ProjectAiTools projectAiTools,
            TaskAiTools taskAiTools,
            SprintAiTools sprintAiTools,
            CommentAiTools commentAiTools,
            NotificationAiTools notificationAiTools,
            SkillAiTools skillAiTools,
            AhpAssignmentAiTools ahpAssignmentAiTools,
            SystemAiTools systemAiTools,
            @Nullable KnowledgeAiTools knowledgeAiTools,
            @Nullable FileAiTools fileAiTools,
            @Nullable ChatAiTools chatAiTools) {
        this(projectAiTools, taskAiTools, sprintAiTools, commentAiTools, notificationAiTools,
                skillAiTools, ahpAssignmentAiTools, systemAiTools, knowledgeAiTools, fileAiTools, chatAiTools, null);
    }

    public TaskPilotAiTools(
            ProjectAiTools projectAiTools,
            TaskAiTools taskAiTools,
            SprintAiTools sprintAiTools,
            CommentAiTools commentAiTools,
            NotificationAiTools notificationAiTools,
            SkillAiTools skillAiTools,
            AhpAssignmentAiTools ahpAssignmentAiTools,
            SystemAiTools systemAiTools,
            @Nullable KnowledgeAiTools knowledgeAiTools) {
        this(projectAiTools, taskAiTools, sprintAiTools, commentAiTools, notificationAiTools,
                skillAiTools, ahpAssignmentAiTools, systemAiTools, knowledgeAiTools, null, null);
    }

    public TaskPilotAiTools(
            ProjectAiTools projectAiTools,
            TaskAiTools taskAiTools,
            SprintAiTools sprintAiTools,
            CommentAiTools commentAiTools,
            NotificationAiTools notificationAiTools,
            SkillAiTools skillAiTools,
            AhpAssignmentAiTools ahpAssignmentAiTools,
            SystemAiTools systemAiTools) {
        this(projectAiTools, taskAiTools, sprintAiTools, commentAiTools, notificationAiTools,
                skillAiTools, ahpAssignmentAiTools, systemAiTools, null, null, null);
    }

    public TaskPilotAiTools(
            AutoAssignmentService autoAssignmentService,
            ProjectMemberPort projectMemberPort,
            ProjectInsightsPort projectInsightsPort,
            MemberAnalyticsPort memberAnalyticsPort,
            TaskCommandPort taskCommandPort,
            TaskCommentQueryPort taskCommentQueryPort,
            SprintQueryPort sprintQueryPort,
            SkillPort skillPort,
            UserNotificationQueryPort userNotificationQueryPort,
            PendingAiActionService pendingAiActionService,
            SmartQueryService smartQueryService,
            @Nullable JdbcTemplate jdbcTemplate) {
        this(
                new ProjectAiTools(projectInsightsPort, projectMemberPort, pendingAiActionService),
                new TaskAiTools(taskCommandPort, projectInsightsPort, pendingAiActionService),
                new SprintAiTools(sprintQueryPort, pendingAiActionService),
                new CommentAiTools(taskCommentQueryPort, pendingAiActionService, jdbcTemplate),
                new NotificationAiTools(userNotificationQueryPort, pendingAiActionService),
                new SkillAiTools(skillPort, pendingAiActionService),
                new AhpAssignmentAiTools(autoAssignmentService, projectMemberPort, projectInsightsPort,
                        memberAnalyticsPort, taskCommandPort, pendingAiActionService),
                new SystemAiTools(pendingAiActionService, smartQueryService)
        );
    }

    public TaskPilotAiTools(
            AutoAssignmentService autoAssignmentService,
            ProjectMemberPort projectMemberPort,
            ProjectInsightsPort projectInsightsPort,
            MemberAnalyticsPort memberAnalyticsPort,
            TaskCommandPort taskCommandPort,
            TaskCommentQueryPort taskCommentQueryPort,
            SprintQueryPort sprintQueryPort,
            SkillPort skillPort,
            UserNotificationQueryPort userNotificationQueryPort,
            PendingAiActionService pendingAiActionService,
            SmartQueryService smartQueryService) {
        this(autoAssignmentService, projectMemberPort, projectInsightsPort, memberAnalyticsPort,
                taskCommandPort, taskCommentQueryPort, sprintQueryPort, skillPort, userNotificationQueryPort,
                pendingAiActionService, smartQueryService, null);
    }

    public record AiQueryTaskDto(
            Long id,
            Long projectId,
            Long sprintId,
            Long parentTaskId,
            String title,
            String description,
            String status,
            String priority,
            Integer difficulty,
            String requiredSkills,
            Long assigneeId,
            String assigneeName,
            String dueDate,
            String createdAt
    ) {}

    @Tool("Search for projects the current user participates in. All filters are optional (can be null/empty). Supports keyword search and sorting.")
    public Object queryProjects(
            @P(value = "Optional. Status to filter by (e.g. PLANNING, ACTIVE, COMPLETED, ARCHIVED). Use null/empty to get all statuses.", required = false) String status,
            @P(value = "Optional. Role of the user in the project (e.g. MANAGER, MEMBER). Use null/empty to get all roles.", required = false) String role,
            @P(value = "Optional. Search keyword for project name or description", required = false) String searchTerm,
            @P(value = "Optional. Field to sort by: 'name', 'startDate', 'endDate', 'status' (default 'name')", required = false) String sortBy,
            @P(value = "Optional. Sort direction: 'ASC' or 'DESC' (default 'ASC')", required = false) String sortDirection,
            @P(value = "Optional. Maximum number of projects to return (default 10, max 20)", required = false) Integer limit) {
        return projectAiTools.queryProjects(status, role, searchTerm, sortBy, sortDirection, limit);
    }

    @Tool("Get the status, progress, and health summary of a project by its project ID.")
    public ProjectStatusDto getProjectStatus(@P("The ID of the project to query") String projectId) {
        return projectAiTools.getProjectStatus(projectId);
    }

    @Tool("Get the workload snapshot of all members in a project by project ID.")
    public List<MemberWorkloadDto> getMemberWorkload(@P("The ID of the project") String projectId) {
        return ahpAssignmentAiTools.getMemberWorkload(projectId);
    }

    @Tool("Search and list members in a specific project. All filters except projectId are optional. Supports sorting.")
    public Object queryProjectMembers(
            @P("The ID of the project") String projectId,
            @P(value = "Optional. Role to filter by (e.g. MANAGER, MEMBER). Can be null/empty.", required = false) String role,
            @P(value = "Optional. Search keyword for member name", required = false) String searchTerm,
            @P(value = "Optional. Field to sort by: 'fullName', 'role' (default 'fullName')", required = false) String sortBy,
            @P(value = "Optional. Sort direction: 'ASC' or 'DESC' (default 'ASC')", required = false) String sortDirection,
            @P(value = "Optional. Maximum number of members to return (default 10, max 20)", required = false) Integer limit) {
        return ahpAssignmentAiTools.queryProjectMembers(projectId, role, searchTerm, sortBy, sortDirection, limit);
    }

    @Tool("Fetch all labels configured for a project by project ID.")
    public List<LabelSummaryDto> getProjectLabels(@P("The ID of the project") String projectId) {
        return projectAiTools.getProjectLabels(projectId);
    }

    @Tool("Get workload details of a specific member by member ID (open tasks, overdue tasks, estimated hours).")
    public MemberWorkloadDto getMemberWorkloadByMemberId(@P("The ID of the member") String memberId) {
        return ahpAssignmentAiTools.getMemberWorkloadByMemberId(memberId);
    }

    @Tool("Get task details (title, description, status, priority, difficulty, required skills, due date) by task ID.")
    public TaskDetailDto getTaskDetails(@P("The ID of the task") String taskId) {
        return taskAiTools.getTaskDetails(taskId);
    }

    @Tool("Search the global system skill directory by keyword (use empty string to list default active skills).")
    public List<SkillDto> searchSystemSkills(
            @P(value = "Optional. Skill search keyword. Leave it out to list common active skills.", required = false) String keyword) {
        return skillAiTools.searchSystemSkills(keyword);
    }

    @Tool("Create a new system skill in the shared skill directory. Requires confirmation.")
    public Object createSystemSkill(
            @P("Skill name") String name,
            @P(value = "Optional skill description", required = false) String description) {
        return skillAiTools.createSystemSkill(name, description);
    }

    @Tool("Partially update a system skill. Send patchData map containing changed fields (name, description). Requires confirmation.")
    public Object patchSystemSkill(
            @P("The ID of the skill") Long skillId,
            @P("Map containing only changed fields") Object patchData,
            @P(value = "Optional reason for the change", required = false) String reason) {
        return skillAiTools.patchSystemSkill(skillId, patchData, reason);
    }

    @Tool("Delete or deactivate a system skill in the shared directory by skill ID. Requires confirmation.")
    public Object deleteSystemSkill(@P("System skill ID to deactivate") Long skillId) {
        return skillAiTools.deleteSystemSkill(skillId);
    }

    @Tool("List the current user's personal skills.")
    public Object getMySkills() {
        return skillAiTools.getMySkills();
    }

    @Tool("Add a system skill that does NOT exist in the current user's personal skills with a level (1-5). CRITICAL: If the user already has this skill and you want to update or change its level, you MUST call patchMySkill instead! If adding common skills like Java, use the ID mentioned in parameter descriptions (e.g. 1 for Java) directly! DO NOT call searchSystemSkills to look up ID. Requires confirmation.")
    public Object addMySkill(
            @P("System skill ID (e.g. 1 for Java)") Long skillId,
            @P("Skill level from 1 to 5") Integer level) {
        return skillAiTools.addMySkill(skillId, level);
    }

    @Tool("Partially update an existing personal skill (e.g. update its level). Send patchData map containing changed fields (level 1-5). CRITICAL: If you want to update or change the level of a skill the user already has, you MUST call this tool (patchMySkill) instead of addMySkill! Requires confirmation.")
    public Object patchMySkill(
            @P("The ID of the skill (e.g. 1 for Java)") Long skillId,
            @P("Map containing only changed fields") Object patchData,
            @P(value = "Optional reason for the change", required = false) String reason) {
        return skillAiTools.patchMySkill(skillId, patchData, reason);
    }

    @Tool("Remove a skill from the current user's personal skills. Requires confirmation.")
    public Object deleteMySkill(@P("System skill ID to remove from my skills (e.g. 1 for Java)") Long skillId) {
        return skillAiTools.deleteMySkill(skillId);
    }

    @Tool("List notifications for the current user. Set unreadOnly=true to get unread notifications only.")
    public String getMyNotifications(
            @P(value = "Optional. Return only unread notifications when true", required = false) Boolean unreadOnly,
            @P(value = "Optional. Maximum number of notifications to return (default 20, max 50)", required = false) Integer limit) {
        return notificationAiTools.getMyNotifications(unreadOnly, limit);
    }

    @Tool("Get the count of unread notifications for the current user.")
    public Object getUnreadNotificationCount() {
        return notificationAiTools.getUnreadNotificationCount();
    }

    @Tool("Mark a specific notification as read by its ID. Requires confirmation.")
    public Object markNotificationRead(@P("The ID of the notification to mark as read") Long notificationId) {
        return notificationAiTools.markNotificationRead(notificationId);
    }

    @Tool("Mark all notifications for the current user as read. Requires confirmation.")
    public Object markAllNotificationsRead() {
        return notificationAiTools.markAllNotificationsRead();
    }

    @Tool("Assign a task to a project member by task ID and member ID. Requires expectedTaskVersion and confirmation.")
    public Object assignTaskToMember(
            @P("The ID of the task") String taskId,
            @P("The ID of the member") String memberId,
            @P(value = "Optional. Reason for the assignment", required = false) String reason,
            @P("The task version observed by caller (required)") Long expectedTaskVersion) {
        return ahpAssignmentAiTools.assignTaskToMember(taskId, memberId, reason, expectedTaskVersion);
    }

    @Tool("Assign a task to a project member by task ID and member name. Resolves project and member. Requires expectedTaskVersion and confirmation.")
    public Object assignTaskToMemberByName(
            @P("The ID of the task") String taskId,
            @P("Full or partial member name, e.g. Julia Design") String memberName,
            @P(value = "Optional. Reason for the assignment", required = false) String reason,
            @P("The task version observed by caller (required)") Long expectedTaskVersion) {
        return ahpAssignmentAiTools.assignTaskToMemberByName(taskId, memberName, reason, expectedTaskVersion);
    }

    @Tool("Recommend the top candidate and assign the task to them in a single write operation. Requires expectedTaskVersion and confirmation.")
    public Object recommendAndAssignTask(
            @P("The ID of the task to assign") String taskId,
            @P(value = "Optional project ID. If omitted, it is read from task details", required = false) String projectId,
            @P(value = "Optional comma-separated required skill names. If omitted, task required skills are used", required = false) String skills,
            @P(value = "Optional task difficulty 1-10. If omitted, task difficulty is used. Note: send as string like '5'", required = false) String difficulty,
            @P(value = "Optional. Reason to store with the assignment", required = false) String reason,
            @P("The task version observed by caller (required)") Long expectedTaskVersion) {
        return ahpAssignmentAiTools.recommendAndAssignTask(taskId, projectId, skills, difficulty, reason, expectedTaskVersion);
    }

    @Tool("Update required skills for a task (comma-separated skill names). Requires expectedTaskVersion and confirmation.")
    public Object updateTaskRequiredSkills(
            @P("The ID of the task") Long taskId,
            @P("Comma-separated active skill names from the system skill directory") String skills,
            @P("The task version observed by caller (required)") Long expectedTaskVersion) {
        return taskAiTools.updateTaskRequiredSkills(taskId, skills, expectedTaskVersion);
    }

    @Tool("Confirm and execute a pending write action by its unique action ID.")
    public Object confirmPendingAction(@P("Pending action ID returned by a confirmationRequired tool result") String actionId) {
        return systemAiTools.confirmPendingAction(actionId);
    }

    public Object confirmLatestPendingAction() {
        return systemAiTools.confirmLatestPendingAction();
    }

    @Tool("Cancel a pending write action by its unique action ID.")
    public Object cancelPendingAction(@P("Pending action ID to cancel") String actionId) {
        return systemAiTools.cancelPendingAction(actionId);
    }

    @Tool("Recommend ranked candidates for a project based on skills and difficulty (1-10, default is 5). Read-only.")
    public AutoAssignmentResponse recommendAssignmentCandidates(
            @P("The project ID") String projectId,
            @P(value = "Optional. Comma-separated list of required skill names", required = false) String skills,
            @P(value = "Optional. Task difficulty 1-10. Note: send as string like '5'", required = false) String difficulty) {
        return ahpAssignmentAiTools.recommendAssignmentCandidates(projectId, skills, difficulty);
    }

    @Tool("Recommend and compare candidates specifically for a task ID, reading its metrics automatically. Supports filters. Read-only.")
    public AutoAssignmentResponse recommendTaskAssignmentCandidates(
            @P("The ID of the task") String taskId,
            @P(value = "Optional comma-separated required skill names or IDs. Use this when the task is missing skills and the user provided them in a form.", required = false) String skills,
            @P(value = "Optional task difficulty 1-10. If omitted, task difficulty is used. Note: send as string like '5'", required = false) String difficulty,
            @P(value = "Optional comma-separated member names to compare/include, e.g. 'Julia Design, Evan Ops'", required = false) String includeMemberNames,
            @P(value = "Optional comma-separated member/user IDs to compare/include, e.g. '10,5'", required = false) String includeMemberIds,
            @P(value = "Optional comma-separated member names to exclude", required = false) String excludeMemberNames,
            @P(value = "Optional comma-separated member/user IDs to exclude", required = false) String excludeMemberIds,
            @P(value = "Optional. Set true to exclude the task's current assignee", required = false) String excludeCurrentAssignee) {
        return ahpAssignmentAiTools.recommendTaskAssignmentCandidates(taskId, skills, difficulty, includeMemberNames, includeMemberIds, excludeMemberNames, excludeMemberIds, excludeCurrentAssignee);
    }

    @Tool("Fetch projects due soon within a number-of-days window (daysAhead, default is 7).")
    public String getUpcomingProjects(
            @P(value = "Optional. Number of days ahead to check (default 7). Note: send as string like '7'", required = false) String daysAhead) {
        return projectAiTools.getUpcomingProjects(daysAhead);
    }

    @Tool("Find projects due within a concrete date range (fromDate and toDate in YYYY-MM-DD format).")
    public String findProjectsDue(
            @P("Start date in YYYY-MM-DD format") String fromDate,
            @P("End date in YYYY-MM-DD format") String toDate) {
        return projectAiTools.findProjectsDue(fromDate, toDate);
    }

    @Tool("Search, query, and filter tasks in a project. All filters except projectId are optional (can be null/empty). Supports keyword search and sorting.")
    public Object queryTasks(
            @P("The ID of the project") String projectId,
            @P(value = "Optional. Filter by assignee ID. Can be null/empty.", required = false) String assigneeId,
            @P(value = "Optional. Filter by status (TODO, IN_PROGRESS, REVIEW, DONE). Can be null/empty.", required = false) String status,
            @P(value = "Optional. Set to true to find overdue tasks (dueDate < today). Can be null/empty.", required = false) Boolean isOverdue,
            @P(value = "Optional. Set to true to find tasks with dueDate = today. Can be null/empty.", required = false) Boolean dueToday,
            @P(value = "Optional. Set to true to find tasks that have NO assignee. Can be null/empty.", required = false) Boolean unassignedOnly,
            @P(value = "Optional. Search keyword for task title or description. Can be null/empty.", required = false) String searchTerm,
            @P(value = "Optional. Field to sort by: 'title', 'dueDate', 'priority', 'difficultyLevel' (default 'title')", required = false) String sortBy,
            @P(value = "Optional. Sort direction: 'ASC' or 'DESC' (default 'ASC')", required = false) String sortDirection,
            @P(value = "Optional. Maximum number of results to return (default 10, max 50).", required = false) Integer limit) {
        return taskAiTools.queryTasks(projectId, assigneeId, status, isOverdue, dueToday, unassignedOnly, searchTerm, sortBy, sortDirection, limit);
    }

    @Tool("Fetch subtasks belonging to a specific parent task ID.")
    public Object getSubtasks(@P("The ID of the parent task") Long parentTaskId) {
        return taskAiTools.getSubtasks(parentTaskId);
    }

    @Tool("Fetch comments made on a specific task by task ID.")
    public String getTaskComments(
            @P("The ID of the task") Long taskId,
            @P(value = "Optional. Maximum number of comments to return. Default 10, max 30.", required = false) Integer limit) {
        return commentAiTools.getTaskComments(taskId, limit);
    }

    @Tool("Fetch comments authored by or mentioning the current user, across projects/tasks. Set mentionedMe=true for mentions.")
    public String getMyTaskComments(
            @P(value = "Optional project ID filter", required = false) Long projectId,
            @P(value = "Optional task ID filter", required = false) Long taskId,
            @P(value = "Optional. True when the user asks for comments mentioning them", required = false) Boolean mentionedMe,
            @P(value = "Optional. Maximum number of comments to return (default 20, max 50)", required = false) Integer limit) {
        return commentAiTools.getMyTaskComments(projectId, taskId, mentionedMe, limit);
    }

    @Tool("Create a comment or reply to a comment on a task. Requires confirmation.")
    public Object createTaskComment(
            @P("The ID of the task") Long taskId,
            @P("Comment content") String content,
            @P(value = "Optional parent comment ID when replying", required = false) Long parentCommentId,
            @P(value = "Optional mentioned user IDs", required = false) List<Long> mentionedUserIds) {
        return commentAiTools.createTaskComment(taskId, content, parentCommentId, mentionedUserIds);
    }

    @Tool("Update the content of an existing task comment authored by the current user. Requires confirmation.")
    public Object updateTaskComment(
            @P("The ID of the task") Long taskId,
            @P("The ID of the comment") Long commentId,
            @P("Updated comment content") String content,
            @P(value = "Optional mentioned user IDs", required = false) List<Long> mentionedUserIds) {
        return commentAiTools.updateTaskComment(taskId, commentId, content, mentionedUserIds);
    }

    @Tool("Partially update a task comment. Send patchData map containing changed fields (content, mentionedUserIds). Requires confirmation.")
    public Object patchTaskComment(
            @Nullable @P(value = "Optional. The ID of the task. If not provided, the system will resolve it automatically.", required = false) Long taskId,
            @P("The ID of the comment to patch") Long commentId,
            @P("Map containing only changed fields") Object patchData,
            @P(value = "Optional reason for the change", required = false) String reason) {
        return commentAiTools.patchTaskComment(taskId, commentId, patchData, reason);
    }

    @Tool("Delete a comment from a task. Requires confirmation.")
    public Object deleteTaskComment(
            @Nullable @P(value = "Optional. The ID of the task. If not provided, the system will resolve it automatically.", required = false) Long taskId,
            @P("The ID of the comment") Long commentId) {
        return commentAiTools.deleteTaskComment(taskId, commentId);
    }

    @Tool("Update the status of a task (TODO, IN_PROGRESS). Requires expectedTaskVersion and confirmation.")
    public Object updateTaskStatus(
            @P("The ID of the task") Long taskId,
            @P("The new status (TODO, IN_PROGRESS)") String status,
            @P("The task version observed by caller (required)") Long expectedTaskVersion) {
        return taskAiTools.updateTaskStatus(taskId, status, expectedTaskVersion);
    }

    @Tool("Update multiple fields of a task. Omit unchanged parameters. Requires expectedTaskVersion and confirmation.")
    public Object updateTask(
            @P("The ID of the task") Long taskId,
            @P(value = "Optional title", required = false) String title,
            @P(value = "Optional description", required = false) String description,
            @P(value = "Optional status (TODO, IN_PROGRESS)", required = false) String status,
            @P(value = "Optional priority (LOW, MEDIUM, HIGH, URGENT)", required = false) String priority,
            @P(value = "Optional kanban position", required = false) Float position,
            @P(value = "Optional full replacement label ID list", required = false) List<Long> labelIds,
            @P(value = "Optional difficulty 1-10. Note: send as string like '5'", required = false) String difficultyLevel,
            @P(value = "Optional full replacement required skill ID list", required = false) List<Long> requiredSkillIds,
            @P(value = "Optional assignee user ID", required = false) Long assigneeId,
            @P(value = "Optional start date as ISO-8601 instant or YYYY-MM-DD", required = false) String startDate,
            @P(value = "Optional due date as ISO-8601 instant or YYYY-MM-DD", required = false) String dueDate,
            @P("The task version observed by caller (required)") Long expectedTaskVersion) {
        return taskAiTools.updateTask(taskId, title, description, status, priority, position, labelIds,
                difficultyLevel, requiredSkillIds, assigneeId, startDate, dueDate, expectedTaskVersion);
    }

    @Tool("Partially update a task. Send patchData map containing changed fields (title, description, status, priority, position, labelIds, difficultyLevel, requiredSkillIds, assigneeId, startDate, dueDate, sprintId). Use null for nullable fields to clear them. Requires expectedTaskVersion and confirmation.")
    public Object patchTask(
            @P("The ID of the task") Long taskId,
            @P("Map containing only changed fields; explicit null clears nullable fields") Object patchData,
            @P("The task version observed by caller (required)") Long expectedTaskVersion,
            @P(value = "Optional reason for the change", required = false) String reason) {
        return taskAiTools.patchTask(taskId, patchData, expectedTaskVersion, reason);
    }

    @Tool("Delete a task by task ID. Requires expectedTaskVersion and confirmation.")
    public Object deleteTask(
            @P("The ID of the task to delete") Long taskId,
            @P("The task version observed by caller (required)") Long expectedTaskVersion) {
        return taskAiTools.deleteTask(taskId, expectedTaskVersion);
    }

    @Tool("Move a task on the kanban board by updating status and position. Requires expectedTaskVersion and confirmation.")
    public Object moveTaskKanban(
            @P("The ID of the task") String taskId,
            @P("Target status (TODO, IN_PROGRESS)") String status,
            @P("Target kanban position") Float position,
            @P("The task version observed by caller (required)") Long expectedTaskVersion) {
        return taskAiTools.moveTaskKanban(taskId, status, position, expectedTaskVersion);
    }

    @Tool("Submit an IN_PROGRESS task for review with summary and optional evidence project file IDs. Requires expectedTaskVersion and confirmation.")
    public Object submitTaskWork(
            @P("The ID of the task") Long taskId,
            @P("The task version observed by caller (required)") Long expectedTaskVersion,
            @P("Summary of completed work and verification") String summary,
            @P(value = "Optional list of same-project file IDs as evidence", required = false) List<Long> evidenceProjectFileIds) {
        return taskAiTools.submitTaskWork(taskId, expectedTaskVersion, summary, evidenceProjectFileIds);
    }

    @Tool("Withdraw a pending submission on a REVIEW task before it is reviewed. Requires submissionId, expectedTaskVersion, and confirmation.")
    public Object withdrawTaskSubmission(
            @P("The ID of the task") Long taskId,
            @P("The ID of the current pending submission") Long submissionId,
            @P("The task version observed by caller (required)") Long expectedTaskVersion,
            @P(value = "Optional reason for withdrawal", required = false) String reason) {
        return taskAiTools.withdrawTaskSubmission(taskId, submissionId, expectedTaskVersion, reason);
    }

    @Tool("Review a submitted task (ACCEPT with quality-v1 rating 1-5, RETURN for revision, or SELF_ATTEST when sole active manager). Requires submissionId, expectedTaskVersion, and confirmation.")
    public Object reviewTaskSubmission(
            @P("The ID of the task") Long taskId,
            @P("The ID of the current pending submission") Long submissionId,
            @P("The task version observed by caller (required)") Long expectedTaskVersion,
            @P("Review decision: ACCEPT, RETURN, or SELF_ATTEST") String decision,
            @P(value = "Optional. Quality rating 1-5: required for ACCEPT, leave it out for RETURN and SELF_ATTEST", required = false) Integer qualityRating,
            @P("Feedback / rationale / reason (required)") String feedback,
            @P(value = "Optional. Anchor and evidence summary: required for ACCEPT", required = false) String evidenceSummary) {
        return taskAiTools.reviewTaskSubmission(taskId, submissionId, expectedTaskVersion, decision,
                qualityRating, feedback, evidenceSummary);
    }

    @Tool("Reopen a DONE task back to IN_PROGRESS with an audited reason. Requires expectedTaskVersion and confirmation.")
    public Object reopenTask(
            @P("The ID of the task") Long taskId,
            @P("The task version observed by caller (required)") Long expectedTaskVersion,
            @P("Reason for reopening the task (required)") String reason) {
        return taskAiTools.reopenTask(taskId, expectedTaskVersion, reason);
    }

    @Tool("Supersede a current task evaluation on a DONE task with a new independent quality-v1 rating (1-5). Requires exact submission, evaluation ID/version, task version, and confirmation.")
    public Object supersedeTaskEvaluation(
            @P("The ID of the task") Long taskId,
            @P("The ID of the accepted submission") Long submissionId,
            @P("The current evaluation ID to supersede") Long expectedEvaluationId,
            @P("The current evaluation version to supersede") Long expectedEvaluationVersion,
            @P("The task version observed by caller (required)") Long expectedTaskVersion,
            @P("New quality-v1 rating 1-5") Integer qualityRating,
            @P("Reason for supersession/correction (required)") String reason,
            @P("Anchor and evidence summary (required)") String evidenceSummary) {
        return taskAiTools.supersedeTaskEvaluation(taskId, submissionId, expectedEvaluationId,
                expectedEvaluationVersion, expectedTaskVersion, qualityRating, reason, evidenceSummary);
    }

    @Tool("Create a linked follow-up/successor task for a completed or closed-sprint task without mutating historical records. Requires confirmation.")
    public Object createSuccessorTask(
            @P("The source task ID to create a follow-up successor for") Long sourceTaskId,
            @P(value = "Optional title for the follow-up task", required = false) String title,
            @P(value = "Optional description for the follow-up task", required = false) String description,
            @P(value = "Optional priority (LOW, MEDIUM, HIGH, URGENT)", required = false) String priority,
            @P(value = "Optional writable target sprint ID (null for backlog)", required = false) Long sprintId,
            @P(value = "Optional difficulty 1-10", required = false) Integer difficultyLevel,
            @P(value = "Optional assignee user ID", required = false) Long assigneeId,
            @P(value = "Optional start date (YYYY-MM-DD or ISO-8601)", required = false) String startDate,
            @P(value = "Optional due date (YYYY-MM-DD or ISO-8601)", required = false) String dueDate) {
        return taskAiTools.createSuccessorTask(sourceTaskId, title, description, priority, sprintId,
                difficultyLevel, assigneeId, startDate, dueDate);
    }

    @Tool("Fetch all sprints belonging to a project. Supports optional status filter.")
    public Object getSprintsByProject(
            @P("The ID of the project") String projectId,
            @P(value = "Optional. Filter sprints by status (e.g. ACTIVE, PLANNING, COMPLETED)", required = false) String status,
            @P(value = "Optional. Maximum number of results to return. Default 10, max 30.", required = false) Integer limit) {
        return sprintAiTools.getSprintsByProject(projectId, status, limit);
    }

    @Tool("Create a new label in a project with optional name and hex color. Requires confirmation.")
    public Object createProjectLabel(
            @P("The ID of the project") Long projectId,
            @P("Label name") String name,
            @P(value = "Optional hex color, e.g. #6366F1", required = false) String color) {
        return projectAiTools.createProjectLabel(projectId, name, color);
    }

    @Tool("Delete a label from a project by project ID and label ID. Requires confirmation.")
    public Object deleteProjectLabel(
            @P("The ID of the project") Long projectId,
            @P("The ID of the label") Long labelId) {
        return projectAiTools.deleteProjectLabel(projectId, labelId);
    }

    @Tool("Create a new project. Supports optional description, startDate, endDate. Requires confirmation.")
    public Object createProject(
            @P(value = "Name of the project. If the user has not given one, still call this tool without it: it returns a form to fill in.", required = false) String projectName,
            @P(value = "Optional description of the project", required = false) String description,
            @P(value = "Optional start date in YYYY-MM-DD format", required = false) String startDate,
            @P(value = "Optional end date in YYYY-MM-DD format", required = false) String endDate) {
        return projectAiTools.createProject(projectName, description, startDate, endDate);
    }

    @Tool("Update multiple fields of an existing project. Omit unchanged parameters. Requires confirmation.")
    public Object updateProject(
            @P("The ID of the project to update") Long projectId,
            @P(value = "Optional name of the project", required = false) String name,
            @P(value = "Optional description", required = false) String description,
            @P(value = "Optional status (ACTIVE, COMPLETED, ARCHIVED)", required = false) String status,
            @P(value = "Optional heuristic mode (BALANCED, SKILL_FIT_ONLY, WORKLOAD_ONLY)", required = false) String heuristicMode,
            @P(value = "Optional workflow mode (STANDARD, SCRUM, KANBAN)", required = false) String workflowMode,
            @P(value = "Optional start date in YYYY-MM-DD format", required = false) String startDate,
            @P(value = "Optional end date in YYYY-MM-DD format", required = false) String endDate) {
        return projectAiTools.updateProject(projectId, name, description, status, heuristicMode, workflowMode, startDate, endDate);
    }

    @Tool("Partially update a project. Send patchData map containing changed fields (name, status, endDate, etc). Requires confirmation.")
    public Object patchProject(
            @P("The ID of the project to update") Long projectId,
            @P("Map containing only changed fields") Object patchData,
            @P(value = "Optional reason for the change", required = false) String reason) {
        return projectAiTools.patchProject(projectId, patchData, reason);
    }

    @Tool("Join an existing project using an invitation code. Requires confirmation.")
    public Object joinProject(@P("The invitation project code") String projectCode) {
        return projectAiTools.joinProject(projectCode);
    }

    @Tool("Leave a project by project ID. Requires confirmation.")
    public Object leaveProject(@P("The ID of the project to leave") Long projectId) {
        return projectAiTools.leaveProject(projectId);
    }

    @Tool("Update a project member's role (MANAGER, MEMBER). Requires confirmation.")
    public Object updateMemberRole(
            @P("The ID of the project") Long projectId,
            @P("The ID of the target user to update role") Long targetUserId,
            @P("The new role (MANAGER, MEMBER)") String role) {
        return ahpAssignmentAiTools.updateMemberRole(projectId, targetUserId, role);
    }

    @Tool("Remove a member from a project by user ID. Requires confirmation.")
    public Object removeMember(
            @P("The ID of the project") Long projectId,
            @P("The ID of the target user to remove") Long targetUserId) {
        return ahpAssignmentAiTools.removeMember(projectId, targetUserId);
    }

    @Tool("Archive a project to make it read-only. Requires confirmation.")
    public Object archiveProject(@P("The ID of the project to archive") Long projectId) {
        return projectAiTools.archiveProject(projectId);
    }

    @Tool("Restore an archived project to active status. Requires confirmation.")
    public Object restoreProject(@P("The ID of the project to restore") Long projectId) {
        return projectAiTools.restoreProject(projectId);
    }

    @Tool("Permanently delete a project and all its data. Requires confirmation.")
    public Object deleteProject(@P("The ID of the project to delete") Long projectId) {
        return projectAiTools.deleteProject(projectId);
    }

    @Tool("""
            Create a new task in a project. Required: projectId, title. Optional: description, priority, sprintId, difficultyLevel (1-10 as string), labelIds, requiredSkillIds, assigneeId, startDate, dueDate, parentId.
            CRITICAL INSTRUCTION: If you do not know the user's projectId, DO NOT output a form! You MUST call queryProjects tool right now to get the project list!
            Requires confirmation.
            """)
    public Object createTask(
            @P(value = "Optional. The project ID. Resolve it with queryProjects when the user names a project. Leave it out for a subtask: the project of the parent task is used.", required = false) Long projectId,
            @P(value = "Title of the task. If the user has not given one, still call this tool without it: it returns a form to fill in.", required = false) String title,
            @P(value = "Optional. Priority: LOW, MEDIUM, HIGH, or URGENT (default MEDIUM)", required = false) String priority,
            @P(value = "Optional description", required = false) String description,
            @P(value = "Optional sprint ID to place the task in", required = false) Long sprintId,
            @P(value = "Optional task difficulty 1-10. Send as string e.g. '5'", required = false) String difficultyLevel,
            @P(value = "Optional label ID list", required = false) List<Long> labelIds,
            @P(value = "Optional required skill ID list", required = false) List<Long> requiredSkillIds,
            @P(value = "Optional assignee user ID. Leave it out unless the user explicitly asked for an assignee. Do NOT guess or invent IDs.", required = false) Long assigneeId,
            @P(value = "Optional start date as ISO-8601 or YYYY-MM-DD", required = false) String startDate,
            @P(value = "Optional due date as ISO-8601 or YYYY-MM-DD", required = false) String dueDate,
            @P(value = "Optional parent task ID if this is a subtask", required = false) Long parentId) {
        return taskAiTools.createTask(projectId, title, priority, description, sprintId, difficultyLevel, labelIds, requiredSkillIds, assigneeId, startDate, dueDate, parentId);
    }

    @Tool("Fetch the sprint backlog of a project (unscheduled tasks and sprints).")
    public Object getSprintBacklog(
            @P("The ID of the project") Long projectId,
            @P(value = "Optional. Maximum number of tasks to return per sprint/unscheduled. Default 10, max 30.", required = false) Integer limit) {
        return sprintAiTools.getSprintBacklog(projectId, limit);
    }

    @Tool("Fetch the active sprint board for a project (tasks in the active sprint organized by column).")
    public Object getSprintBoard(
            @P("The ID of the project") Long projectId,
            @P(value = "Optional. Maximum number of active tasks to return. Default 15, max 30.", required = false) Integer limit) {
        return sprintAiTools.getSprintBoard(projectId, limit);
    }

    @Tool("Plan and create a new sprint in a project. Requires confirmation.")
    public Object createSprint(
            @P(value = "The project ID. If it is not known, still call this tool without it: it returns a form to fill in.", required = false) Long projectId,
            @P(value = "Name of the sprint, e.g. 'Sprint 3'. If the user has not given one, still call this tool without it: it returns a form to fill in.", required = false) String name,
            @P(value = "Optional start date in YYYY-MM-DD format", required = false) String startDate,
            @P(value = "Optional end date in YYYY-MM-DD format", required = false) String endDate,
            @P(value = "Optional goal or objective of the sprint", required = false) String goal) {
        return sprintAiTools.createSprint(projectId, name, startDate, endDate, goal);
    }

    @Tool("Update multiple fields of a planning or active sprint. CRITICAL: Use patchSprint instead if you are partially updating a sprint (like renaming it or changing dates/goal). Requires confirmation.")
    public Object updateSprint(
            @P("The project ID") Long projectId,
            @P("The ID of the sprint") Long sprintId,
            @P(value = "Optional sprint name", required = false) String name,
            @P(value = "Optional start date in YYYY-MM-DD format", required = false) String startDate,
            @P(value = "Optional end date in YYYY-MM-DD format", required = false) String endDate,
            @P(value = "Optional sprint goal", required = false) String goal) {
        return sprintAiTools.updateSprint(projectId, sprintId, name, startDate, endDate, goal);
    }

    @Tool("Partially update a sprint (e.g. rename it, change goal, or change dates). Send patchData map containing changed fields (name, goal, dates). CRITICAL: If you are changing the name, goal, or dates of a sprint, you MUST use this tool (patchSprint) instead of updateSprint! Requires confirmation.")
    public Object patchSprint(
            @P("The project ID") Long projectId,
            @P("The ID of the sprint") Long sprintId,
            @P("Map containing only changed fields") Object patchData,
            @P(value = "Optional reason for the change", required = false) String reason) {
        return sprintAiTools.patchSprint(projectId, sprintId, patchData, reason);
    }

    @Tool("Delete a planned sprint by sprint ID and project ID. Requires confirmation.")
    public Object deleteSprint(
            @P("The project ID") Long projectId,
            @P("The ID of the sprint") Long sprintId) {
        return sprintAiTools.deleteSprint(projectId, sprintId);
    }

    @Tool("Start a planned sprint in a project. Requires confirmation.")
    public Object startSprint(
            @P("The project ID") Long projectId,
            @P("The ID of the sprint to start") Long sprintId) {
        return sprintAiTools.startSprint(projectId, sprintId);
    }

    @Tool("Mark an active sprint as completed and carry over unfinished TODO/IN_PROGRESS/REVIEW tasks to BACKLOG or a writable target sprint. Requires expectedSprintVersion, carryoverDestination (BACKLOG or SPRINT), and confirmation.")
    public Object completeSprint(
            @P("The project ID") Long projectId,
            @P("The ID of the sprint to complete") Long sprintId,
            @P("The sprint version observed by caller (required)") Long expectedSprintVersion,
            @P("Explicit carryover destination for unfinished tasks: BACKLOG or SPRINT") String carryoverDestination,
            @P(value = "Optional. Target sprint ID, needed only when carryoverDestination is SPRINT", required = false) Long targetSprintId) {
        return sprintAiTools.completeSprint(projectId, sprintId, expectedSprintVersion, carryoverDestination, targetSprintId);
    }

    @Tool("Move or assign a task to a sprint (or set sprintId=null to move to backlog). Requires expectedTaskVersion and confirmation.")
    public Object assignTaskToSprint(
            @P("The ID of the task") Long taskId,
            @P("The ID of the target sprint, or null to move it to the backlog") Long sprintId,
            @P("The task version observed by caller (required)") Long expectedTaskVersion) {
        return sprintAiTools.assignTaskToSprint(taskId, sprintId, expectedTaskVersion);
    }

    @Tool("Execute multiple query chains in parallel. Each chain is a sequence of dependent queries. " +
          "Chains run simultaneously on separate threads for maximum speed. " +
          "Entities: projects, tasks, members, sprints, comments, workload, notifications. " +
          "Use 'ref' within a chain to reference previous step results by key name. " +
          "Use 'aggregate' for special project selection: $latest, $mostMembers, $mostTasks. " +
          "CRITICAL: Do NOT call this tool if the request involves any write/CUD operations (e.g. createTask, patchTask, createProject). You MUST call the specific CUD tool directly in the first turn.")
    public Object smartQuery(
        @P("List of query chains. Each chain is a list of sequential query steps. " +
           "Example: " +
           "[{\"steps\": [{\"key\":\"p\", \"entity\":\"projects\", \"aggregate\":\"$latest\"}, " +
           "{\"key\":\"t\", \"entity\":\"tasks\", \"ref\":{\"projectId\":\"p\"}, \"filters\":{\"dueToday\":\"true\"}}]}, " +
           "{\"steps\": [{\"key\":\"all\", \"entity\":\"projects\"}, " +
           "{\"key\":\"w\", \"entity\":\"workload\", \"ref\":{\"projectId\":\"all\"}, \"sort\":\"activeWorkloadScore DESC\", \"limit\":1}]}]") 
        List<java.util.Map> chains
    ) {
        return systemAiTools.smartQuery(chains);
    }

    @Tool("Search project knowledge base and uploaded documentation (RAG). Retrieves relevant semantic excerpts from project documents (specifications, requirements, architecture, guidelines, etc.). User must be a member of the project.")
    public Object searchProjectKnowledge(
            @P("The project ID to search documentation within") Long projectId,
            @P("The natural language search query or topic to search for in project documents") String query,
            @P(value = KnowledgeAiTools.LIMIT_DESCRIPTION, required = false) Integer limit) {
        if (knowledgeAiTools == null) {
            return "Project knowledge search tool is currently unavailable";
        }
        return knowledgeAiTools.searchProjectKnowledge(projectId, query, limit);
    }

    public Object searchProjectKnowledge(Long projectId, Long documentId, String query, Integer limit) {
        if (knowledgeAiTools == null) {
            return "Project knowledge search tool is currently unavailable";
        }
        return knowledgeAiTools.searchProjectKnowledge(projectId, documentId, query, limit);
    }

    // ==========================================
    // PHASE 3: WORKSPACE FILE AI TOOLS
    // ==========================================

    @Tool("Liệt kê các tệp/tài liệu trong dự án theo danh mục (DOCUMENT, SPREADSHEET, PRESENTATION, IMAGE, VIDEO, AUDIO, ARCHIVE, CODE, RECORDING, OTHER) hoặc mới nhất")
    public Object listProjectFiles(
            @P("ID dự án cần xem danh sách tệp") Long projectId,
            @P(value = "Optional. Danh mục tệp (ví dụ: DOCUMENT, SPREADSHEET, IMAGE, RECORDING)", required = false) String category,
            @P(value = "Optional. Số lượng tệp tối đa (mặc định 10, tối đa 50)", required = false) Integer limit) {
        if (fileAiTools == null) {
            return "File AI tools currently unavailable";
        }
        return fileAiTools.listProjectFiles(projectId, category, limit);
    }

    @Tool("Tìm kiếm tệp trong dự án theo từ khóa tên tệp hoặc mô tả")
    public Object searchProjectFiles(
            @P("ID dự án cần tìm kiếm tệp") Long projectId,
            @P("Từ khóa tìm kiếm (tên tệp hoặc định dạng như pdf, docx, png)") String keyword,
            @P(value = "Optional. Danh mục tệp để lọc kết quả", required = false) String category,
            @P(value = "Optional. Số lượng tệp tối đa (mặc định 10, tối đa 50)", required = false) Integer limit) {
        if (fileAiTools == null) {
            return "File AI tools currently unavailable";
        }
        return fileAiTools.searchProjectFiles(projectId, keyword, category, limit);
    }

    @Tool("Lấy thông tin chi tiết của một tệp trong dự án bao gồm kích thước, loại tệp, người tải lên và liên kết tải/xem")
    public Object getProjectFileDetails(
            @P("ID dự án chứa tệp") Long projectId,
            @P("ID của tệp cần xem chi tiết") Long fileId) {
        if (fileAiTools == null) {
            return "File AI tools currently unavailable";
        }
        return fileAiTools.getProjectFileDetails(projectId, fileId);
    }

    @Tool("Lấy đường dẫn liên kết tải xuống hoặc truy cập tệp trong dự án")
    public Object getProjectFileLink(
            @P("ID dự án chứa tệp") Long projectId,
            @P("ID của tệp cần lấy liên kết") Long fileId) {
        if (fileAiTools == null) {
            return "File AI tools currently unavailable";
        }
        return fileAiTools.getProjectFileLink(projectId, fileId);
    }

    // ==========================================
    // PHASE 3: WORKSPACE CHAT AI TOOLS
    // ==========================================

    @Tool("Đọc các tin nhắn trao đổi gần đây trong kênh thảo luận nhóm của dự án")
    public Object getChannelMessages(
            @P("ID dự án cần đọc tin nhắn") Long projectId,
            @P(value = "Optional. Số lượng tin nhắn tối đa cần lấy (mặc định 20, tối đa 50)", required = false) Integer limit) {
        if (chatAiTools == null) {
            return "Chat AI tools currently unavailable";
        }
        return chatAiTools.getChannelMessages(projectId, limit);
    }

    @Tool("Tìm kiếm tin nhắn trong kênh thảo luận nhóm của dự án theo từ khóa nội dung hoặc tên người gửi")
    public Object searchChatMessages(
            @P("ID dự án cần tìm kiếm tin nhắn") Long projectId,
            @P(value = "Optional. Từ khóa nội dung tin nhắn cần tìm", required = false) String keyword,
            @P(value = "Optional. Tên người gửi cần tìm", required = false) String senderName,
            @P(value = "Optional. Số lượng tin nhắn tối đa (mặc định 20, tối đa 50)", required = false) Integer limit) {
        if (chatAiTools == null) {
            return "Chat AI tools currently unavailable";
        }
        return chatAiTools.searchChatMessages(projectId, keyword, senderName, limit);
    }

    @Tool("Gửi thông báo quan trọng lên kênh thảo luận nhóm dự án (cần người dùng xác nhận trước khi gửi)")
    public Object sendChannelAnnouncement(
            @P("ID dự án cần gửi thông báo") Long projectId,
            @P("Nội dung thông báo cần gửi lên kênh nhóm") String content) {
        if (chatAiTools == null) {
            return "Chat AI tools currently unavailable";
        }
        return chatAiTools.sendChannelAnnouncement(projectId, content);
    }

    // ==========================================
    // PHASE 4: WORKSPACE VIDEO MEETING AI TOOLS
    // ==========================================

    @Tool("Liệt kê danh sách các cuộc họp video trong dự án (có thể lọc theo trạng thái ACTIVE, SCHEDULED, ENDED)")
    public Object listProjectMeetings(
            @P("ID dự án cần xem cuộc họp") Long projectId,
            @P(value = "Optional. Trạng thái cuộc họp: ACTIVE, SCHEDULED, ENDED (bỏ qua nếu lấy tất cả)", required = false) String status,
            @P(value = "Optional. Số lượng kết quả tối đa (mặc định 20)", required = false) Integer limit) {
        if (meetingAiTools == null) {
            return "Meeting AI tools currently unavailable";
        }
        return meetingAiTools.listProjectMeetings(projectId, status, limit);
    }

    @Tool("Xem thông tin chi tiết cuộc họp (bao gồm danh sách người tham gia, liên kết ghi hình, ghi chú và tóm tắt AI)")
    public Object getMeetingDetails(
            @P("ID dự án") Long projectId,
            @P("ID cuộc họp cần xem") Long meetingId) {
        if (meetingAiTools == null) {
            return "Meeting AI tools currently unavailable";
        }
        return meetingAiTools.getMeetingDetails(projectId, meetingId);
    }

    @Tool("Lên lịch một cuộc họp video mới cho dự án (yêu cầu người dùng xác nhận trước khi tạo)")
    public Object scheduleMeeting(
            @P("ID dự án cần tạo cuộc họp") Long projectId,
            @P("Tiêu đề cuộc họp") String title,
            @P(value = "Optional. Mô tả hoặc mục tiêu cuộc họp", required = false) String description,
            @P("Thời gian bắt đầu (định dạng ISO-8601 ví dụ 2026-11-04T09:00:00Z hoặc YYYY-MM-DDTHH:mm)") String startTime,
            @P(value = "Optional. Thời gian kết thúc (định dạng ISO-8601 hoặc YYYY-MM-DDTHH:mm)", required = false) String endTime,
            @P(value = "Optional. Bật tự động ghi hình khi phòng mở (mặc định true)", required = false) Boolean recordingEnabled) {
        if (meetingAiTools == null) {
            return "Meeting AI tools currently unavailable";
        }
        return meetingAiTools.scheduleMeeting(projectId, title, description, startTime, endTime, recordingEnabled);
    }

    @Tool("Tự động tóm tắt nội dung cuộc họp từ bản ghi âm, ghi chú hoặc tin nhắn chat. Trích xuất tổng quan, quyết định then chốt, action items và câu hỏi còn tồn đọng.")
    public Object summarizeMeeting(
            @P("ID dự án") Long projectId,
            @P("ID cuộc họp cần tóm tắt") Long meetingId,
            @P(value = "Optional. Nguồn dữ liệu ưu tiên: TRANSCRIPT, NOTES, CHAT_WINDOW", required = false) String sourceKind,
            @P(value = "Optional. Bắt buộc tạo mới, bỏ qua bản tóm tắt đã lưu trong cache (mặc định false)", required = false) Boolean forceRegenerate) {
        if (meetingAiTools == null) {
            return "Meeting AI tools currently unavailable";
        }
        return meetingAiTools.summarizeMeeting(projectId, meetingId, sourceKind, forceRegenerate);
    }

    @Tool("Tạo hàng loạt task mới trong dự án dựa trên các action items đã được trích xuất từ cuộc họp (yêu cầu người dùng xác nhận trước khi tạo)")
    public Object createTasksFromMeetingActionItems(
            @P("ID dự án") Long projectId,
            @P("ID cuộc họp chứa các action items") Long meetingId,
            @P(value = "Optional. Danh sách action items người dùng đã chỉnh sửa trước khi tạo; bỏ qua để dùng action items của cuộc họp", required = false) List<Map> customActionItems) {
        if (meetingAiTools == null) {
            return "Meeting AI tools currently unavailable";
        }
        return meetingAiTools.createTasksFromMeetingActionItems(projectId, meetingId, customActionItems);
    }
}
