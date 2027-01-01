package com.taskpilot.ai.tools.selection;

import com.taskpilot.ai.service.ToolMeta;
import com.taskpilot.ai.service.ToolScope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class ToolSelectionPolicy {

    private static final Logger log = LoggerFactory.getLogger(ToolSelectionPolicy.class);

    public static final int DEFAULT_MAX_TOOLS = 12;
    public static final int EXPANDED_MAX_TOOLS = 15;

    private static final Set<String> CORE_ESSENTIAL_TOOLS = Set.of(
        "queryProjects",
        "confirmPendingAction",
        "cancelPendingAction"
    );

    private static final String TASK_READER = "getTaskDetails";

    /** These tools refuse to run without the task's current version, which {@link #TASK_READER} returns. */
    private static final Set<String> NEEDS_TASK_VERSION = Set.of(
        "assignTaskToMember", "assignTaskToMemberByName", "assignTaskToSprint", "createSuccessorTask", "deleteTask",
        "moveTaskKanban", "patchTask", "recommendAndAssignTask", "reopenTask", "reviewTaskSubmission",
        "submitTaskWork", "supersedeTaskEvaluation", "updateTask", "updateTaskRequiredSkills", "updateTaskStatus",
        "withdrawTaskSubmission"
    );

    private static final List<String> ASKS_WHO = List.of(
        "giao cho ai", "giao ai", "gan cho ai", "gan ai", "phan cong cho ai", "phan cong ai", "chon ai", "ai nen",
        "ai phu hop", "ai hop", "nguoi phu hop", "goi y nguoi", "goi y lai nguoi", "goi y ai", "de xuat nguoi",
        "de xuat ai", "de xuat nhan su", "nguoi nhan viec", "who should", "best person", "recommend assignee",
        "recommend someone", "suggest assignee", "suggest someone"
    );
    private static final List<String> NAMES_A_TASK = List.of("task", "viec", "cong viec", "nhiem vu");
    private static final List<String> NAMES_A_DOCUMENT = List.of("tai lieu", "quy dinh", "quy trinh", "quy uoc", "dac ta");
    private static final List<String> RANKS_PEOPLE_FOR_A_TASK = List.of("recommendTaskAssignmentCandidates", "queryTasks");

    /**
     * "Who should do this task" has one answer in the product, the ranking on the task page. Given lists of people,
     * skills or workload instead, a model makes up its own.
     */
    private static final Set<String> TEMPTS_TO_RANK_BY_ITSELF = Set.of(
        "getMemberWorkload", "getMemberWorkloadByMemberId", "getMySkills", "queryProjectMembers",
        "recommendAssignmentCandidates", "searchProjectKnowledge", "searchSystemSkills", "smartQuery"
    );

    private static final Pattern NUMBERED_TASK = Pattern.compile("\\b(?:task|cong viec|nhiem vu)\\s+(?:id\\s+|so\\s+)?\\d+\\b");

    private static final Set<String> REDUNDANT_UPDATE_TOOLS = Set.of(
        "updateProject",
        "updateTask",
        "updateSprint",
        "updateTaskComment"
    );

    public List<String> selectTools(
            String message,
            Map<String, ToolMeta> allTools,
            Set<ToolScope> detectedScopes,
            boolean isWriteIntent,
            boolean expanded,
            Long currentProjectId) {
        return selectTools(message, allTools, detectedScopes, isWriteIntent, expanded, currentProjectId, 0);
    }

    public List<String> selectTools(
            String message,
            Map<String, ToolMeta> allTools,
            Set<ToolScope> detectedScopes,
            boolean isWriteIntent,
            boolean expanded,
            Long currentProjectId,
            int requestedMaxTools) {
        return selectTools(message, allTools, detectedScopes, isWriteIntent, expanded, currentProjectId,
                requestedMaxTools, List.of());
    }

    /** @param needed tools this turn depends on. They come before the ranked ones and count towards the limit */
    public List<String> selectTools(
            String message,
            Map<String, ToolMeta> allTools,
            Set<ToolScope> detectedScopes,
            boolean isWriteIntent,
            boolean expanded,
            Long currentProjectId,
            int requestedMaxTools,
            List<String> needed) {

        int policyCap = expanded ? EXPANDED_MAX_TOOLS : DEFAULT_MAX_TOOLS;
        int maxTools = requestedMaxTools > 0 ? Math.min(requestedMaxTools, policyCap) : policyCap;
        String normalized = KeywordMatcher.normalize(message);

        Set<String> selected = new LinkedHashSet<>();

        // 1. Always include core essential tools that exist in registry
        for (String core : CORE_ESSENTIAL_TOOLS) {
            if (allTools.containsKey(core)) {
                selected.add(core);
            }
        }

        // A numbered task: its project and current version are only known after reading it
        if (NUMBERED_TASK.matcher(normalized).find() && allTools.containsKey(TASK_READER)) {
            selected.add(TASK_READER);
        }

        boolean asksWho = asksWhoShouldDoATask(message);
        Set<String> withheld = asksWho ? TEMPTS_TO_RANK_BY_ITSELF : Set.of();
        if (asksWho) {
            RANKS_PEOPLE_FOR_A_TASK.stream().filter(allTools::containsKey).forEach(selected::add);
        }

        needed.stream().filter(allTools::containsKey).filter(tool -> !withheld.contains(tool))
                .limit(Math.max(0, maxTools - selected.size())).forEach(selected::add);

        // 2. Knowledge / Document inquiry heuristic
        boolean isKnowledgeInquiry = detectedScopes.contains(ToolScope.KNOWLEDGE)
            || (message != null && message.contains("?"))
            || KeywordMatcher.matchesAny(normalized, List.of(
                "tai lieu", "quy dinh", "quy trinh", "dac ta", "chinh sach", "noi quy", "huong dan", "spec", "rag",
                "de cuong", "outline", "proposal"
            ))
            || KeywordMatcher.matchesAny(normalized, List.of("la gi", "the nao", "nhu the nao", "o dau", "sao"));

        if (isKnowledgeInquiry && !withheld.contains("searchProjectKnowledge") && selected.size() < maxTools
            && allTools.containsKey("searchProjectKnowledge")) {
            selected.add("searchProjectKnowledge");
        }

        // 3. Disambiguation rules
        boolean isAnnouncementIntent = KeywordMatcher.matchesAny(normalized, List.of("thong bao", "announce"))
            && KeywordMatcher.matchesAny(normalized, List.of("gui", "dang", "len", "cho nhom", "kenh", "chat", "broadcast"));

        boolean isMyNotificationIntent = KeywordMatcher.matchesAny(normalized, List.of("thong bao"))
            && KeywordMatcher.matchesAny(normalized, List.of("cua toi", "cua minh", "chua doc", "moi", "danh dau"));

        // 4. Score all available tools
        List<ScoredCandidate> scoredList = new ArrayList<>();

        for (ToolMeta meta : allTools.values()) {
            String name = meta.toolName();

            // Skip redundant full-update tools in favor of patch
            if (REDUNDANT_UPDATE_TOOLS.contains(name) || withheld.contains(name)) {
                continue;
            }

            // Exclude notification/chat crossed tools
            if (isAnnouncementIntent && name.equals("getMyNotifications")) {
                continue;
            }
            if (isMyNotificationIntent && name.equals("sendChannelAnnouncement")) {
                continue;
            }

            // Disambiguate meeting vs member recommendation ("phù hợp" vs "họp")
            if (name.equals("scheduleMeeting") || name.equals("listProjectMeetings") || name.equals("summarizeMeeting")) {
                boolean hasExplicitMeeting = KeywordMatcher.matchesAny(normalized, List.of("cuoc hop", "lich hop", "meeting", "buoi hop", "bien ban", "recording", "ban ghi"));
                if (!hasExplicitMeeting) {
                    continue;
                }
            }

            // If not write intent, filter out dangerous write tools
            if (!isWriteIntent && !meta.readOnly() && !meta.essential()) {
                continue;
            }

            int score = meta.priorityScore();

            // Boost if scopes match
            boolean scopeMatched = false;
            if (meta.scopes() != null && detectedScopes != null) {
                for (ToolScope scope : meta.scopes()) {
                    if (detectedScopes.contains(scope)) {
                        score += 30;
                        scopeMatched = true;
                        break;
                    }
                }
            }

            // Keyword matches (direct keyword relevance outweighs generic scope/priority bystanders)
            int kwMatches = KeywordMatcher.countMatches(normalized, meta.keywords());
            if (kwMatches > 0) {
                score += 30 + kwMatches * 35;
            }

            // Must have an explicit relevance signal (keyword match or scope match) unless essential
            if (!meta.essential() && kwMatches == 0 && !scopeMatched) {
                continue;
            }

            // Write intent boost plus verb-family alignment for natural phrasing (e.g. "lập giùm tôi 1 cái project")
            if (isWriteIntent && !meta.readOnly()) {
                score += 25;
                if (matchesActionVerbFamily(name, normalized)) {
                    score += 40;
                }
            }

            scoredList.add(new ScoredCandidate(name, score));
        }

        // Sort scored candidates descending
        scoredList.sort(Comparator.comparingInt(ScoredCandidate::score).reversed());

        // Add to selected until maxTools reached
        for (ScoredCandidate cand : scoredList) {
            if (selected.size() >= maxTools) {
                break;
            }
            // "Giao việc này cho Minh" names no number, yet the assignment still needs the task's version
            if (NEEDS_TASK_VERSION.contains(cand.name()) && selected.size() + 1 < maxTools && allTools.containsKey(TASK_READER)) {
                selected.add(TASK_READER);
            }
            selected.add(cand.name());
        }

        log.info("[ToolSelectionPolicy] Selected {} tools (max={}) for message: \"{}\" -> {}",
                selected.size(), maxTools, normalized.length() > 50 ? normalized.substring(0, 50) + "..." : normalized, selected);

        return new ArrayList<>(selected);
    }

    public static boolean asksWhoShouldDoATask(String message) {
        String normalized = KeywordMatcher.normalize(message);
        return KeywordMatcher.matchesAny(normalized, ASKS_WHO) && KeywordMatcher.matchesAny(normalized, NAMES_A_TASK)
            && !KeywordMatcher.matchesAny(normalized, NAMES_A_DOCUMENT);
    }

    private boolean matchesActionVerbFamily(String toolName, String normalized) {
        if (toolName.startsWith("create") || toolName.startsWith("add")) {
            return KeywordMatcher.matchesAny(normalized, List.of("tao", "lap", "khoi tao", "them", "create", "add"));
        }
        if (toolName.startsWith("patch") || toolName.startsWith("update")) {
            return KeywordMatcher.matchesAny(normalized, List.of("sua", "chinh sua", "cap nhat", "doi", "thay doi", "rename", "update", "patch"));
        }
        if (toolName.startsWith("delete") || toolName.startsWith("remove")) {
            return KeywordMatcher.matchesAny(normalized, List.of("xoa", "go bo", "kick", "delete", "remove"));
        }
        if (toolName.startsWith("archive")) {
            return KeywordMatcher.matchesAny(normalized, List.of("archive", "luu tru"));
        }
        if (toolName.startsWith("restore")) {
            return KeywordMatcher.matchesAny(normalized, List.of("restore", "khoi phuc"));
        }
        if (toolName.startsWith("join")) {
            return KeywordMatcher.matchesAny(normalized, List.of("join", "tham gia"));
        }
        if (toolName.startsWith("leave")) {
            return KeywordMatcher.matchesAny(normalized, List.of("leave", "roi khoi"));
        }
        if (toolName.startsWith("move")) {
            return KeywordMatcher.matchesAny(normalized, List.of("move", "di chuyen", "kanban", "chuyen cot"));
        }
        if (toolName.startsWith("assign") || toolName.equals("recommendAndAssignTask")) {
            return KeywordMatcher.matchesAny(normalized, List.of("assign", "reassign", "giao", "gan", "phan cong", "vao sprint", "dua vao sprint"));
        }
        if (toolName.startsWith("start")) {
            return KeywordMatcher.matchesAny(normalized, List.of("start", "bat dau"));
        }
        if (toolName.startsWith("complete")) {
            return KeywordMatcher.matchesAny(normalized, List.of("complete", "hoan thanh"));
        }
        if (toolName.startsWith("mark")) {
            return KeywordMatcher.matchesAny(normalized, List.of("danh dau", "mark read", "mark all read", "da doc"));
        }
        if (toolName.startsWith("send")) {
            return KeywordMatcher.matchesAny(normalized, List.of("gui thong bao", "dang thong bao", "broadcast", "announcement", "gui len kenh", "gui vao nhom"));
        }
        if (toolName.startsWith("schedule")) {
            return KeywordMatcher.matchesAny(normalized, List.of("dat lich", "len lich", "tao cuoc hop", "schedule meeting", "hen lich"));
        }
        if (toolName.startsWith("submit")) {
            return KeywordMatcher.matchesAny(normalized, List.of("nop", "gui duyet", "submit", "hoan thanh", "xong", "done"));
        }
        if (toolName.startsWith("withdraw")) {
            return KeywordMatcher.matchesAny(normalized, List.of("rut", "huy nop", "withdraw"));
        }
        if (toolName.startsWith("review")) {
            return KeywordMatcher.matchesAny(normalized, List.of("duyet", "cham diem", "self attest", "review task", "review submission"));
        }
        if (toolName.startsWith("reopen")) {
            return KeywordMatcher.matchesAny(normalized, List.of("mo lai", "reopen"));
        }
        if (toolName.startsWith("supersede")) {
            return KeywordMatcher.matchesAny(normalized, List.of("sua danh gia", "cap nhat danh gia", "supersede"));
        }
        return false;
    }

    private record ScoredCandidate(String name, int score) {}
}
