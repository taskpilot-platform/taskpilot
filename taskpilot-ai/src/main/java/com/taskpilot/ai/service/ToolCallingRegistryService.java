package com.taskpilot.ai.service;

import com.taskpilot.ai.tools.ProviderToolSchemas;
import com.taskpilot.ai.tools.TaskPilotAiTools;
import com.taskpilot.ai.tools.ToolExecutionContext;
import com.taskpilot.ai.tools.selection.ToolSelectionPolicy;
import com.taskpilot.ai.tools.support.ToolReferences;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolService;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Slf4j
@Service
public class ToolCallingRegistryService {

    /** Lets a model ask for tools that the selection for its question left out. */
    public static final String TOOL_FINDER = "findTools";

    private final TaskPilotAiTools taskPilotAiTools;
    private final SmartRoutingService smartRoutingService;
    private final ToolSelectionPolicy toolSelectionPolicy;
    private final AiToolAccessPolicy accessPolicy;
    private final AiToolResultCache localCache;
    private final ToolReferences references;
    private final Map<Long,Instant> warmupTimes = new java.util.LinkedHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public ToolCallingRegistryService(
            TaskPilotAiTools taskPilotAiTools,
            SmartRoutingService smartRoutingService,
            ToolSelectionPolicy toolSelectionPolicy, AiToolAccessPolicy accessPolicy, AiToolResultCache localCache,
            ToolReferences references) {
        this.taskPilotAiTools = taskPilotAiTools;
        this.smartRoutingService = smartRoutingService;
        this.toolSelectionPolicy = toolSelectionPolicy != null ? toolSelectionPolicy : new ToolSelectionPolicy();
        this.accessPolicy = accessPolicy;
        this.localCache = localCache;
        this.references = references;
    }

    public ToolCallingRegistryService(TaskPilotAiTools tools, SmartRoutingService routing, ToolSelectionPolicy selection,
            AiToolAccessPolicy accessPolicy, AiToolResultCache localCache) {
        this(tools, routing, selection, accessPolicy, localCache, null);
    }

    public ToolCallingRegistryService(TaskPilotAiTools tools, SmartRoutingService routing, ToolSelectionPolicy selection) {
        this(tools, routing, selection, null, new AiToolResultCache());
    }

    public ToolCallingRegistryService(
            TaskPilotAiTools taskPilotAiTools,
            SmartRoutingService smartRoutingService) {
        this(taskPilotAiTools, smartRoutingService, new ToolSelectionPolicy());
    }

    /** As the tools declare themselves. The model sees {@link #toolSpecifications} */
    private Map<String, ToolSpecification> declaredTools;
    private List<ToolSpecification> toolSpecifications;
    private Map<String, ToolExecutor> toolExecutors;
    private Map<String, ToolMeta> toolMetadataRegistry;

    @PostConstruct
    public void init() {
        ToolService toolService = new ToolService();
        toolService.tools(List.of(taskPilotAiTools));

        this.declaredTools = toolService.toolSpecifications().stream()
                .collect(Collectors.toUnmodifiableMap(ToolSpecification::name, specification -> specification));
        this.toolSpecifications = toolService.toolSpecifications().stream()
                .map(specification -> references == null ? specification : ToolReferences.forModel(specification)).toList();
        this.toolExecutors = Map.copyOf(toolService.toolExecutors());

        initToolMetadata();

        log.info("[AI Tools] Registered {} tool specifications", this.toolSpecifications.size());
    }

    private void initToolMetadata() {
        toolMetadataRegistry = new HashMap<>();
        
        // GENERAL / PROJECT
        register("queryProjects", Set.of(ToolScope.PROJECT, ToolScope.GENERAL, ToolScope.TASK), List.of("project", "du an", "my", "da", "task", "tao task", "tạo task"), 50, true);
        register("getProjectStatus", Set.of(ToolScope.PROJECT), List.of("status", "tinh trang", "tien do"), 40, false);
        register("getProjectLabels", Set.of(ToolScope.PROJECT), List.of("label", "nhan"), 10, false);
        registerMutation("createProject", Set.of(ToolScope.PROJECT), List.of("create project", "tao du an", "lap project", "lap du an"), 30, false);
        registerMutation("updateProject", Set.of(ToolScope.PROJECT), List.of("update project", "cap nhat du an"), 20, false);
        registerMutation("patchProject", Set.of(ToolScope.PROJECT), List.of("update project", "cap nhat du an", "sua du an", "deadline project", "doi han du an"), 45, false);
        registerMutation("archiveProject", Set.of(ToolScope.PROJECT), List.of("archive", "luu tru", "luu tru du an", "luu tru project"), 10, false);
        registerMutation("restoreProject", Set.of(ToolScope.PROJECT), List.of("restore", "khoi phuc", "khôi phục", "khoi phuc du an", "khôi phục dự án", "restore project"), 50, false);
        registerMutation("deleteProject", Set.of(ToolScope.PROJECT), List.of("delete project", "xoa du an", "xóa dự án"), 45, false);
        registerMutation("joinProject", Set.of(ToolScope.PROJECT), List.of("join", "tham gia", "tham gia du an", "tham gia project"), 10, false);
        registerMutation("leaveProject", Set.of(ToolScope.PROJECT), List.of("leave", "roi khoi", "roi khoi du an", "roi khoi project"), 10, false);
        registerMutation("createProjectLabel", Set.of(ToolScope.PROJECT), List.of("create label", "tao nhan", "tạo nhãn", "tao label", "tạo label", "them nhan", "thêm nhãn"), 50, false);
        registerMutation("deleteProjectLabel", Set.of(ToolScope.PROJECT), List.of("delete label", "xoa nhan"), 10, false);
        register("getUpcomingProjects", Set.of(ToolScope.PROJECT), List.of("upcoming", "sap den", "deadline"), 20, false);
        register("findProjectsDue", Set.of(ToolScope.PROJECT), List.of("due", "den han"), 20, false);
        register("searchProjectKnowledge", Set.of(ToolScope.KNOWLEDGE, ToolScope.PROJECT, ToolScope.GENERAL), List.of("tai lieu", "tài liệu", "document", "docs", "knowledge", "rag", "kien thuc", "kiến thức", "quy dinh", "quy định", "specification", "yeu cau", "yêu cầu", "thiet ke", "thiết kế", "de cuong", "outline", "proposal"), 55, false);

        // TASK
        register("getTaskDetails", Set.of(ToolScope.TASK), List.of("chi tiet", "detail", "cv", "nv"), 50, true);
        register("queryTasks", Set.of(ToolScope.TASK, ToolScope.PROJECT, ToolScope.ASSIGNMENT), List.of("list task", "danh sach task", "cac cong viec", "cv", "nv", "unassigned", "not assigned", "chua gan", "chua phan cong", "chua duoc phan cong", "trong", "ch"), 60, true);
        register("getSubtasks", Set.of(ToolScope.TASK), List.of("subtask", "task con"), 20, false);
        registerMutation("createTask", Set.of(ToolScope.TASK), List.of("create task", "new task", "tao task", "tạo task", "tao cong viec", "tạo công việc", "tao viec", "them task", "them cong viec"), 60, false);
        registerMutation("createSuccessorTask", Set.of(ToolScope.TASK), List.of("successor", "follow up", "follow-up", "bug tiep theo", "task ke tiep"), 35, false);
        registerMutation("submitTaskWork", Set.of(ToolScope.TASK), List.of("submit", "nop bai", "nop task", "gui duyet", "submit task", "hoan thanh", "xong", "done"), 45, false);
        registerMutation("withdrawTaskSubmission", Set.of(ToolScope.TASK), List.of("withdraw", "rut lai", "huy nop", "rut bai nop"), 40, false);
        registerMutation("reviewTaskSubmission", Set.of(ToolScope.TASK), List.of("review task", "duyet task", "duyet bai", "self attest", "cham diem task", "hoan thanh", "xong", "done"), 45, false);
        registerMutation("reopenTask", Set.of(ToolScope.TASK), List.of("reopen", "mo lai", "mo lai task"), 40, false);
        registerMutation("supersedeTaskEvaluation", Set.of(ToolScope.TASK), List.of("supersede", "sua danh gia", "cap nhat danh gia"), 35, false);
        registerMutation("updateTask", Set.of(ToolScope.TASK), List.of("update task", "cap nhat cong viec", "sua task"), 30, false);
        registerMutation("patchTask", Set.of(ToolScope.TASK, ToolScope.ASSIGNMENT), List.of("han", "update task", "cap nhat cong viec", "sua task", "deadline", "due date", "han chot", "hạn chót", "doi han", "đổi hạn", "reassign", "phan cong lai", "phân công lại", "assign", "giao task", "gan cho", "giao cho", "gán task", "phân công"), 65, false);
        registerMutation("updateTaskStatus", Set.of(ToolScope.TASK), List.of("status", "trang thai", "hoan thanh", "done", "todo", "chuyen", "chuyen trang thai", "chuyen sang"), 40, false);
        registerMutation("deleteTask", Set.of(ToolScope.TASK), List.of("delete task", "xoa task"), 45, false);
        registerMutation("moveTaskKanban", Set.of(ToolScope.TASK, ToolScope.PROJECT), List.of("move", "kanban", "board", "chuyen", "di chuyen", "cot", "chuyen cot"), 20, false);

        // SPRINT
        register("getSprintsByProject", Set.of(ToolScope.SPRINT, ToolScope.PROJECT, ToolScope.TASK), List.of("sprint", "chu ky", "danh sach sprint"), 40, false);
        register("getSprintBacklog", Set.of(ToolScope.SPRINT, ToolScope.PROJECT, ToolScope.TASK), List.of("backlog"), 30, false);
        register("getSprintBoard", Set.of(ToolScope.SPRINT, ToolScope.PROJECT), List.of("board", "bang"), 30, false);
        registerMutation("createSprint", Set.of(ToolScope.SPRINT), List.of("create sprint", "tao sprint"), 30, false);
        registerMutation("updateSprint", Set.of(ToolScope.SPRINT), List.of("full update sprint", "cap nhat toan bo sprint"), 10, false);
        registerMutation("patchSprint", Set.of(ToolScope.SPRINT), List.of("update sprint", "sua sprint", "doi han sprint", "deadline sprint", "goal sprint", "doi ten sprint", "đổi tên sprint", "rename sprint", "ten sprint", "tên sprint", "cap nhat sprint", "cập nhật sprint"), 45, false);
        registerMutation("deleteSprint", Set.of(ToolScope.SPRINT), List.of("delete sprint", "xoa sprint"), 45, false);
        registerMutation("startSprint", Set.of(ToolScope.SPRINT), List.of("start", "bat dau"), 30, false);
        registerMutation("completeSprint", Set.of(ToolScope.SPRINT), List.of("complete", "hoan thanh"), 30, false);
        registerMutation("assignTaskToSprint", Set.of(ToolScope.SPRINT, ToolScope.TASK), List.of("assign sprint", "dua vao sprint", "vao sprint", "chuyen vao sprint", "dua task"), 30, false);

        // COMMENT
        register("getMyTaskComments", Set.of(ToolScope.COMMENT, ToolScope.TASK, ToolScope.GENERAL), List.of("my comments", "comment cua toi", "comment cua minh", "binh luan cua toi", "binh luận của tôi", "toi da comment", "cmt", "comment của tôi", "comment của mình", "binh luan", "comment", "binh luan cua tui", "comment cua tui"), 60, false);
        register("getTaskComments", Set.of(ToolScope.COMMENT, ToolScope.TASK), List.of("comment", "comments", "binh luan", "binh luận", "comment cua toi", "comment cua minh", "cmt", "danh sach binh luan", "danh sách bình luận", "lay binh luan", "lấy bình luận"), 50, false);
        registerMutation("createTaskComment", Set.of(ToolScope.COMMENT, ToolScope.TASK), List.of("create comment", "add comment", "reply", "them comment", "them binh luan", "tra loi comment", "cmt", "tao binh luan", "tạo bình luận", "binh luan", "binh luận", "viet comment", "viết comment", "them binh luan", "thêm bình luận"), 50, false);
        registerMutation("updateTaskComment", Set.of(ToolScope.COMMENT, ToolScope.TASK), List.of("update comment", "edit comment", "sua comment", "sua binh luan", "sửa comment", "sửa bình luận", "cap nhat binh luan", "cập nhật bình luận"), 30, false);
        registerMutation("patchTaskComment", Set.of(ToolScope.COMMENT, ToolScope.TASK), List.of("update comment", "edit comment", "sua comment", "sua binh luan", "mention", "sửa comment", "sửa bình luận", "cap nhat binh luan", "cập nhật bình luận"), 45, false);
        registerMutation("deleteTaskComment", Set.of(ToolScope.COMMENT, ToolScope.TASK), List.of("delete comment", "remove comment", "xoa comment", "xoa binh luan", "xóa comment", "xóa bình luận"), 30, false);

        // NOTIFICATION
        register("getMyNotifications", Set.of(ToolScope.NOTIFICATION, ToolScope.GENERAL), List.of("notification", "notifications", "unread", "thong bao", "thông báo", "chua doc", "chưa đọc", "tb", "ch"), 60, false);
        register("getUnreadNotificationCount", Set.of(ToolScope.NOTIFICATION, ToolScope.GENERAL), List.of("unread count", "so thong bao", "số thông báo", "bao nhieu thong bao", "chua doc", "chưa đọc", "tb", "ch"), 50, false);
        registerMutation("markNotificationRead", Set.of(ToolScope.NOTIFICATION), List.of("mark read", "da doc", "đã đọc", "doc thong bao", "đọc thông báo", "danh dau"), 50, false);
        registerMutation("markAllNotificationsRead", Set.of(ToolScope.NOTIFICATION), List.of("mark all read", "doc tat ca thong bao", "đọc tất cả thông báo", "tat ca da doc", "tat ca thong bao", "danh dau tat ca"), 50, false);

        // MEMBER / ASSIGNMENT / AHP
        register("queryProjectMembers", Set.of(ToolScope.MEMBER, ToolScope.PROJECT), List.of("member", "thanh vien"), 40, false);
        register("getMemberWorkload", Set.of(ToolScope.MEMBER, ToolScope.PROJECT), List.of("workload", "khoi luong", "ban"), 30, false);
        register("getMemberWorkloadByMemberId", Set.of(ToolScope.MEMBER), List.of("workload", "khoi luong"), 20, false);
        registerMutation("updateMemberRole", Set.of(ToolScope.MEMBER, ToolScope.PROJECT), List.of("role", "vai tro", "quyen", "sua role", "doi role", "doi vai tro", "cap nhat vai tro"), 20, false);
        registerMutation("removeMember", Set.of(ToolScope.MEMBER, ToolScope.PROJECT), List.of("remove member", "xoa thanh vien", "kick"), 20, false);
        register("searchSystemSkills", Set.of(ToolScope.MEMBER, ToolScope.AHP, ToolScope.ASSIGNMENT), List.of("skill", "ky nang"), 30, false);
        registerMutation("createSystemSkill", Set.of(ToolScope.MEMBER, ToolScope.GENERAL), List.of("create system skill", "tao system skill", "tao ky nang he thong", "thêm skill hệ thống", "tạo skill", "thêm skill", "tạo kỹ năng", "thêm kỹ năng"), 55, false);
        registerMutation("patchSystemSkill", Set.of(ToolScope.MEMBER), List.of("update system skill", "sua system skill", "cap nhat ky nang he thong", "sửa skill hệ thống"), 45, false);
        registerMutation("deleteSystemSkill", Set.of(ToolScope.MEMBER), List.of("delete system skill", "xoa system skill", "xoa ky nang he thong", "xóa skill hệ thống"), 30, false);
        register("getMySkills", Set.of(ToolScope.MEMBER, ToolScope.GENERAL), List.of("my skill", "skill cua toi", "ky nang cua toi", "kỹ năng của tôi", "ky nang hien tai", "kỹ năng hiện tại", "ky nang cua tui", "kỹ năng của tui", "ky nang", "danh sach ky nang", "profile"), 35, false);
        registerMutation("addMySkill", Set.of(ToolScope.MEMBER), List.of("add skill", "them skill", "them ky nang", "thêm kỹ năng", "tao ky nang", "tao skill"), 35, false);
        registerMutation("patchMySkill", Set.of(ToolScope.MEMBER), List.of("update skill", "cap nhat skill", "sua skill", "doi level skill", "đổi level skill", "doi level", "doi level ky nang", "tang level", "tang skill", "tang ky nang", "giam level", "giam skill", "giam ky nang", "giam cap", "giam xuong", "nang level", "nang skill", "nang ky nang", "nang cap", "ha level", "ha skill", "ha ky nang", "ha cap"), 45, false);
        registerMutation("deleteMySkill", Set.of(ToolScope.MEMBER), List.of("delete skill", "remove skill", "xoa skill", "xóa kỹ năng", "xoa ky nang"), 30, false);
        registerMutation("updateTaskRequiredSkills", Set.of(ToolScope.TASK, ToolScope.AHP, ToolScope.ASSIGNMENT), List.of("required skill", "ky nang can thiet", "ky nang yeu cau", "kỹ năng yêu cầu", "cap nhat ky nang", "cập nhật kỹ năng"), 60, false);
        registerMutation("assignTaskToMember", Set.of(ToolScope.ASSIGNMENT, ToolScope.TASK), List.of("assign", "giao", "phan cong", "gan cho", "gan luon", "lam task"), 65, false);
        registerMutation("assignTaskToMemberByName", Set.of(ToolScope.ASSIGNMENT, ToolScope.TASK), List.of("assign by name", "giao cho", "phân công cho", "phan cong cho", "gan cho", "gan luon", "lam task"), 65, false);
        register("recommendAssignmentCandidates", Set.of(ToolScope.AHP, ToolScope.ASSIGNMENT, ToolScope.MEMBER), List.of("recommend", "goi y"), 30, false);
        register("recommendTaskAssignmentCandidates", Set.of(ToolScope.TASK, ToolScope.AHP, ToolScope.ASSIGNMENT, ToolScope.MEMBER), List.of("recommend task", "goi y task", "rcm", "nguoi khac", "người khác", "so sanh", "so sánh", "compare", "reassign"), 70, false);
        registerMutation("recommendAndAssignTask", Set.of(ToolScope.TASK, ToolScope.ASSIGNMENT, ToolScope.AHP, ToolScope.MEMBER), List.of("assign", "giao viec", "phan cong", "gan luon", "phu hop", "best member", "nguoi phu hop"), 50, false);
        
        // GENERAL / ACTIONS
        register(TOOL_FINDER, Set.of(ToolScope.GENERAL), List.of(), 10, true);
        registerMutation("confirmPendingAction", Set.of(ToolScope.GENERAL), List.of("confirm", "dong y", "xac nhan"), 40, false);
        registerMutation("cancelPendingAction", Set.of(ToolScope.GENERAL), List.of("cancel", "huy", "tu choi"), 40, false);
        register("smartQuery", Set.of(ToolScope.GENERAL, ToolScope.PROJECT, ToolScope.TASK, ToolScope.MEMBER, ToolScope.SPRINT, ToolScope.NOTIFICATION), List.of("smart query", "multi query", "truy van nhieu", "lay nhieu du lieu", "du an va thanh vien", "du an va task", "nhieu thong tin", "project and members", "batch query", "parallel"), 95, false);

        // PHASE 3: FILE
        register("listProjectFiles", Set.of(ToolScope.FILE, ToolScope.PROJECT), List.of("file", "tep", "tai lieu", "danh sach file", "dinh kem", "attachment", "files"), 60, false);
        register("getProjectFileDetails", Set.of(ToolScope.FILE, ToolScope.PROJECT), List.of("chi tiet file", "thong tin file", "kich thuoc file", "dung luong", "file detail"), 50, false);
        register("searchProjectFiles", Set.of(ToolScope.FILE, ToolScope.PROJECT), List.of("tim file", "search file", "tim kiem file", "file pdf", "file anh", "file doc"), 55, false);
        register("getProjectFileLink", Set.of(ToolScope.FILE, ToolScope.PROJECT), List.of("link file", "tai file", "download file", "duong dan file", "lay link"), 55, false);

        // PHASE 3: CHAT
        register("getChannelMessages", Set.of(ToolScope.CHAT, ToolScope.PROJECT), List.of("chat", "tin nhan", "hoi thoai", "nhom chat", "channel", "message", "trao doi"), 60, false);
        register("searchChatMessages", Set.of(ToolScope.CHAT, ToolScope.PROJECT), List.of("tim tin nhan", "search chat", "search message", "loc tin nhan", "tim trong chat"), 55, false);
        registerMutation("sendChannelAnnouncement", Set.of(ToolScope.CHAT, ToolScope.PROJECT), List.of("gui thong bao", "thong bao len chat", "announcement", "gui len kenh", "gui vao nhom"), 50, false);

        // PHASE 4: MEETING
        register("listProjectMeetings", Set.of(ToolScope.MEETING, ToolScope.PROJECT), List.of("cuoc hop", "hop", "lich hop", "meeting", "danh sach hop", "cac cuoc hop"), 60, false);
        register("getMeetingDetails", Set.of(ToolScope.MEETING, ToolScope.PROJECT), List.of("chi tiet cuoc hop", "noi dung hop", "bien ban", "meeting detail"), 50, false);
        registerMutation("scheduleMeeting", Set.of(ToolScope.MEETING, ToolScope.PROJECT), List.of("dat lich hop", "tao cuoc hop", "schedule meeting", "hen lich", "len lich hop"), 60, false);
        register("summarizeMeeting", Set.of(ToolScope.MEETING, ToolScope.PROJECT), List.of("tom tat cuoc hop", "summarize meeting", "ket luan hop", "bien ban hop", "noi dung cuoc hop"), 65, false);
        registerMutation("createTasksFromMeetingActionItems", Set.of(ToolScope.MEETING, ToolScope.PROJECT, ToolScope.TASK), List.of("tao task tu cuoc hop", "action item", "bien ban hop", "giao task tu hop", "task tu cuoc hop"), 65, false);
    }

    private void register(String name, Set<ToolScope> scopes, List<String> keywords, int priorityScore, boolean essential) {
        List<String> allKeywords = new java.util.ArrayList<>(keywords);
        allKeywords.add(name.toLowerCase());
        toolMetadataRegistry.put(name, new ToolMeta(name, scopes, allKeywords, priorityScore, essential));
    }

    private void registerMutation(String name, Set<ToolScope> scopes, List<String> keywords, int priorityScore, boolean essential) {
        List<String> allKeywords = new java.util.ArrayList<>(keywords);
        allKeywords.add(name.toLowerCase());
        toolMetadataRegistry.put(name, new ToolMeta(name, scopes, allKeywords, priorityScore, essential, false, false, false));
    }

    public List<String> selectToolNames(String message, int maxTools, boolean expanded) {
        return selectToolNames(message, maxTools, expanded, List.of());
    }

    /** @param needed tools this turn depends on, whatever the message is about */
    public List<String> selectToolNames(String message, int maxTools, boolean expanded, List<String> needed) {
        String formTool = smartRoutingService.formTool(message);
        List<String> neededFirst = new java.util.ArrayList<>(needed);
        if (formTool != null) {
            neededFirst.addFirst(formTool);
        }
        String outerMessage = smartRoutingService.stripQuotedPayloads(message);
        Set<ToolScope> activeScopes = smartRoutingService.detectScopes(outerMessage);
        // A form is a command for its own tool only; what the user typed into it must not bring in others
        boolean isWriteIntent = formTool == null && smartRoutingService.isWriteIntent(message);

        return toolSelectionPolicy.selectTools(
                outerMessage,
                toolMetadataRegistry,
                activeScopes,
                isWriteIntent,
                expanded,
                null,
                maxTools,
                neededFirst
        );
    }
    
    private int calculateScore(ToolMeta meta, Set<ToolScope> activeScopes, String normalizedMsg, boolean expanded, boolean isWriteIntent) {
        int score = 0;
        boolean matched = false;
        
        if (isWriteIntent && !isReadOnlyTool(meta.toolName())) {
            score += 100;
            matched = true;
        }

        if (meta.essential()) {
            score += 100;
            matched = true;
        }
        
        if (meta.scopes().stream().anyMatch(activeScopes::contains)) {
            score += 50;
            matched = true;
        }
        
        for (String kw : meta.keywords()) {
            String normalizedKw = smartRoutingService.normalize(kw);
            if (normalizedKw.isBlank()) continue;
            String[] kwWords = normalizedKw.split("\\s+");
            boolean allWordsMatched = true;
            for (String word : kwWords) {
                if (!normalizedMsg.contains(word)) {
                    allWordsMatched = false;
                    break;
                }
            }
            if (allWordsMatched) {
                score += 100;
                matched = true;
            }
        }
        
        if (expanded) {
            if (meta.scopes().contains(ToolScope.GENERAL)) { score += 30; matched = true; }
            if (meta.scopes().contains(ToolScope.PROJECT)) { score += 20; matched = true; }
            if (meta.scopes().contains(ToolScope.MEMBER)) { score += 20; matched = true; }
        }
        
        if (!matched) return 0;
        
        score += meta.priorityScore();
        return score;
    }

    public List<ToolSpecification> toolSpecifications() {
        return toolSpecifications;
    }

    public List<ToolSpecification> toolSpecificationsByName(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return List.of();
        }
        return toolSpecifications.stream()
                .filter(spec -> toolName.equals(spec.name()))
                .collect(Collectors.toList());
    }

    public List<ToolSpecification> toolSpecificationsByNames(List<String> toolNames) {
        if (toolNames == null || toolNames.isEmpty()) {
            return List.of();
        }
        return toolSpecifications.stream()
                .filter(spec -> toolNames.contains(spec.name()))
                .collect(Collectors.toList());
    }


    private String findTools(String argumentsJson) {
        List<String> found = openedTools(argumentsJson);
        return found.isEmpty()
                ? "All tools: " + declaredTools.keySet().stream().sorted().collect(Collectors.joining(", "))
                        + ". Call " + TOOL_FINDER + " with the names you need."
                : "Offered from your next step on: " + String.join(", ", found) + ".";
    }

    /** The existing tools named in a call of {@link #TOOL_FINDER}. */
    public List<String> openedTools(String argumentsJson) {
        try {
            String names = COMPACT_MAPPER.readTree(argumentsJson == null ? "{}" : argumentsJson).path("names").asText("");
            return java.util.Arrays.stream(names.split("[,\\s]+")).filter(declaredTools::containsKey).distinct().toList();
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return List.of();
        }
    }

    private boolean isReadOnlyTool(String toolName) {
        if (toolName == null) return false;
        String lower = toolName.toLowerCase();
        if ("recommendtaskassignmentcandidates".equals(lower) || "recommendassignmentcandidates".equals(lower)) {
            return true;
        }
        return (lower.startsWith("get") || lower.startsWith("query") || lower.startsWith("recommend") || lower.startsWith("search"))
                && !lower.contains("create")
                && !lower.contains("patch")
                && !lower.contains("update")
                && !lower.contains("delete")
                && !lower.contains("assign")
                && !lower.contains("confirm")
                && !lower.contains("remove")
                && !lower.contains("add");
    }

    public String execute(ToolExecutionRequest request) { return execute(request, false); }

    private String execute(ToolExecutionRequest request, boolean bypassCache) {
        String toolName = request.name();
        if (toolName != null && toolName.contains(":")) {
            String originalName = toolName;
            toolName = toolName.substring(toolName.lastIndexOf(":") + 1);
            log.info("[AI Tools] Strip namespace prefix from tool name: {} -> {}", originalName, toolName);
            request = dev.langchain4j.agent.tool.ToolExecutionRequest.builder()
                    .id(request.id())
                    .name(toolName)
                    .arguments(request.arguments())
                    .build();
        }

        // Auto alias for patchUserSkill -> patchMySkill
        if ("patchUserSkill".equals(toolName)) {
            log.info("[AI Tools] Aliasing patchUserSkill to patchMySkill to handle Gemini hallucination");
            toolName = "patchMySkill";
            request = dev.langchain4j.agent.tool.ToolExecutionRequest.builder()
                    .id(request.id())
                    .name(toolName)
                    .arguments(request.arguments())
                    .build();
        }

        ToolExecutor executor = toolExecutors.get(toolName);
        if (executor == null) {
            return "Tool not available: " + request.name();
        }

        ToolExecutionContext.Context ctx = ToolExecutionContext.get();
        Long userId = ctx != null ? ctx.userId() : null;
        Long sessionId = ctx != null ? ctx.sessionId() : null;

        java.util.Collection<String> recordNames = List.of();
        try {
            if (ctx != null && ctx.allowedTools() != null) {
                if (!ctx.allowedTools().contains(toolName)) {
                    log.warn("[AI Tools] Tool {} is not allowed in this turn. Allowed tools: {}", toolName, ctx.allowedTools());
                    throw new IllegalArgumentException("Tool '" + toolName + "' is not available in the current context. You must only call tools that were explicitly provided in the 'tools' parameter. Available tools: " + ctx.allowedTools());
                }
            }

            if (accessPolicy != null) {
                accessPolicy.authorizeSession(userId, sessionId);
            }

            String args = request.arguments() == null && references != null ? "{}" : request.arguments();
            if (args != null) {
                String trimmed = args.trim();
                boolean isJsonObj = trimmed.startsWith("{") && trimmed.endsWith("}");
                if (!isJsonObj) {
                    log.warn("[AI Tools] Tool {} arguments is not a valid JSON object: '{}'. Overriding with '{}'", toolName, args, "{}");
                    trimmed = "{}";
                }
                try {
                    com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
                    java.util.Map<String, Object> map = mapper.readValue(trimmed, new com.fasterxml.jackson.core.type.TypeReference<java.util.Map<String, Object>>() {});
                    normalizeToolArguments(toolName, map);
                    if (references != null && userId != null) {
                        ToolMeta meta = toolMetadataRegistry.get(toolName);
                        ToolReferences.Resolved records = references.resolve(
                                declaredTools.get(toolName), map, meta == null || !meta.readOnly(), userId);
                        if (records.problem() != null) {
                            return records.problem();
                        }
                        recordNames = records.names().values();
                    }
                    List<String> missing = missingArguments(toolName, map);
                    if (!missing.isEmpty()) {
                        return "Tool execution failed: Missing required argument(s) for " + toolName + ": " + String.join(", ", missing)
                                + ". Look the value up with a query tool, or ask the user.";
                    }
                    map.values().removeIf(java.util.Objects::isNull);
                    args = mapper.writeValueAsString(map);
                } catch (com.taskpilot.infrastructure.exception.BusinessException denied) {
                    // The record does not exist or is not this user's: the tool must not run with what was given
                    throw denied;
                } catch (Exception e) {
                    log.warn("[AI Tools] Failed to normalize arguments for {}: {}", toolName, e.getMessage());
                }

                request = dev.langchain4j.agent.tool.ToolExecutionRequest.builder()
                        .id(request.id())
                        .name(toolName)
                        .arguments(args)
                        .build();
            }

            final String finalArgs = request.arguments() != null ? request.arguments() : "";

            AiToolResultCache.Key cacheKey = null;
            if (accessPolicy != null && accessPolicy.cacheable(toolName)) {
                var parsed = COMPACT_MAPPER.readValue(finalArgs.isBlank() ? "{}" : finalArgs,
                        new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>() {});
                String revision = accessPolicy.fingerprint(toolName, parsed, userId, sessionId, false);
                cacheKey = new AiToolResultCache.Key(userId, sessionId, toolName, finalArgs, revision);
                String cached = bypassCache ? null : localCache.get(cacheKey);
                if (cached != null) return cached;
            }

            if ("smartQuery".equals(toolName)) {
                String cleanedArgs = cleanSmartQueryArguments(request.arguments());
                request = dev.langchain4j.agent.tool.ToolExecutionRequest.builder()
                        .id(request.id())
                        .name(request.name())
                        .arguments(cleanedArgs)
                        .build();
            }

            if (TOOL_FINDER.equals(toolName)) {
                return findTools(request.arguments());
            }

            final ToolExecutionRequest ready = request;
            String result = recordNames.isEmpty() ? executor.execute(ready, null)
                    : ToolExecutionContext.callWith(ctx.with(recordNames), () -> executor.execute(ready, null));
            String minimizedResult = minimizeJson(result);

            if (cacheKey != null && minimizedResult != null && !minimizedResult.startsWith("ERROR")
                    && !minimizedResult.startsWith("Tool execution failed")) {
                localCache.put(cacheKey, minimizedResult);
            } else if (!isReadOnlyTool(toolName)) {
                localCache.invalidateSession(sessionId);
            }

            return minimizedResult;
        } catch (Exception ex) {
            log.error("[AI Tools] Tool execution failed for {}: {}", toolName, ex.getMessage(), ex);
            return "Tool execution failed: " + ex.getMessage();
        }
    }

    /** Required arguments the model left out. A null is only an answer where the tool gives it a meaning. */
    private List<String> missingArguments(String toolName, Map<String, Object> args) {
        ToolSpecification declared = declaredTools.get(toolName);
        return declared == null || declared.parameters() == null ? List.of() : declared.parameters().required().stream()
                // Filled in from the task, so without a task it is the task that is missing
                .filter(name -> references == null || !ToolReferences.TASK_VERSION.equals(name))
                .filter(name -> !args.containsKey(name)
                        || (args.get(name) == null && !ProviderToolSchemas.nullHasMeaning(toolName, name)))
                .toList();
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper COMPACT_MAPPER = com.fasterxml.jackson.databind.json.JsonMapper.builder()
            .addModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
            .build();

    private String minimizeJson(String text) {
        if (text == null || text.isBlank()) {
            return text;
        }
        String trimmed = text.trim();
        if ((trimmed.startsWith("{") && trimmed.endsWith("}")) || (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
            try {
                Object json = COMPACT_MAPPER.readTree(trimmed);
                return COMPACT_MAPPER.writeValueAsString(json);
            } catch (Exception e) {
                return text;
            }
        }
        return text;
    }

    private void normalizeToolArguments(String toolName, Map<String, Object> args) {
        if (args == null) {
            return;
        }
        if (toolName != null && toolName.startsWith("patch")) {
            if (!args.containsKey("patchData")) {
                if (args.get("patch") != null) {
                    args.put("patchData", args.get("patch"));
                } else if (args.get("patchJson") != null) {
                    args.put("patchData", args.get("patchJson"));
                }
            }
        }
        if ("patchMySkill".equals(toolName)) {
            if (!args.containsKey("patchData") && args.get("level") != null) {
                Map<String, Object> patchData = new java.util.HashMap<>();
                patchData.put("level", args.get("level"));
                args.put("patchData", patchData);
                args.remove("level");
            }
        }
    }

    private String cleanSmartQueryArguments(String argumentsJson) {
        try {
            if (argumentsJson == null || argumentsJson.isBlank()) {
                return argumentsJson;
            }
            com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            com.fasterxml.jackson.databind.JsonNode root = mapper.readTree(argumentsJson);
            if (root.has("chains") && root.get("chains").isArray()) {
                for (com.fasterxml.jackson.databind.JsonNode chainNode : root.get("chains")) {
                    if (chainNode.has("steps") && chainNode.get("steps").isArray()) {
                        for (com.fasterxml.jackson.databind.JsonNode stepNode : chainNode.get("steps")) {
                            if (stepNode instanceof com.fasterxml.jackson.databind.node.ObjectNode objectNode) {
                                // Fix "filters" if it is text
                                if (stepNode.has("filters")) {
                                    com.fasterxml.jackson.databind.JsonNode filtersNode = stepNode.get("filters");
                                    if (filtersNode.isTextual()) {
                                        String filtersStr = filtersNode.asText();
                                        if (filtersStr.trim().startsWith("{")) {
                                            try {
                                                com.fasterxml.jackson.databind.JsonNode parsed = mapper.readTree(filtersStr);
                                                objectNode.set("filters", parsed);
                                            } catch (Exception ignored) {}
                                        } else if ("{}".equals(filtersStr.trim()) || filtersStr.isBlank()) {
                                            objectNode.set("filters", mapper.createObjectNode());
                                        }
                                    }
                                }
                                // Fix "ref" if it is text
                                if (stepNode.has("ref")) {
                                    com.fasterxml.jackson.databind.JsonNode refNode = stepNode.get("ref");
                                    if (refNode.isTextual()) {
                                        String refStr = refNode.asText();
                                        if (refStr.trim().startsWith("{")) {
                                            try {
                                                com.fasterxml.jackson.databind.JsonNode parsed = mapper.readTree(refStr);
                                                objectNode.set("ref", parsed);
                                            } catch (Exception ignored) {}
                                        } else if ("{}".equals(refStr.trim()) || refStr.isBlank()) {
                                            objectNode.set("ref", mapper.createObjectNode());
                                        }
                                    }
                                }
                                // Fix "sort" if it is textual but has quotes inside
                                if (stepNode.has("sort")) {
                                    com.fasterxml.jackson.databind.JsonNode sortNode = stepNode.get("sort");
                                    if (sortNode.isTextual()) {
                                        String sortStr = sortNode.asText();
                                        if (sortStr.startsWith("\"") && sortStr.endsWith("\"") && sortStr.length() >= 2) {
                                            objectNode.put("sort", sortStr.substring(1, sortStr.length() - 1));
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            return mapper.writeValueAsString(root);
        } catch (Exception e) {
            log.warn("[AI Tools] Failed to clean smartQuery arguments: {}", e.getMessage());
            return argumentsJson;
        }
    }

    public void reserveWarmup(Long userId, Long sessionId) {
        if (accessPolicy == null) throw new IllegalStateException("Warmup requires current authorization");
        accessPolicy.authorizeSession(userId, sessionId);
        synchronized (warmupTimes) {
            Instant now=Instant.now();
            warmupTimes.entrySet().removeIf(e -> e.getValue().isBefore(now.minusSeconds(60)));
            if (warmupTimes.containsKey(userId) || warmupTimes.size() >= 1000)
                throw new com.taskpilot.infrastructure.exception.BusinessException(429, "Warmup budget exhausted; retry later");
            warmupTimes.put(userId, now);
        }
    }

    @org.springframework.scheduling.annotation.Async
    public void warmupCache(Long userId, Long sessionId) {
        if (accessPolicy == null) return;
        // Recheck after enqueue: a deleted session/revoked account must never be warmed.
        accessPolicy.authorizeSession(userId, sessionId);
        try {
            ToolExecutionContext.set(new ToolExecutionContext.Context(userId, sessionId, ""));
            execute(ToolExecutionRequest.builder().name("queryProjects").arguments("{}").build());
        } finally { ToolExecutionContext.clear(); }
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 60000)
    public void refreshActiveCache() {
        localCache.prune();
        if (accessPolicy == null) return;
        for (AiToolResultCache.Key key : localCache.claimRefreshes()) {
            try {
                accessPolicy.authorizeSession(key.userId(), key.sessionId());
                ToolExecutionContext.set(new ToolExecutionContext.Context(key.userId(), key.sessionId(), ""));
                localCache.remove(key);
                execute(ToolExecutionRequest.builder().name(key.tool()).arguments(key.arguments()).build(), true);
            } catch (RuntimeException ex) {
                localCache.invalidateSession(key.sessionId());
                log.debug("Cache refresh no longer eligible: {}", ex.getClass().getSimpleName());
            } finally { ToolExecutionContext.clear(); }
        }
    }
}
