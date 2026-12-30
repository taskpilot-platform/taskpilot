package com.taskpilot.ai.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.taskpilot.ai.tools.ToolExecutionContext;
import com.taskpilot.contracts.aiquery.dto.*;
import com.taskpilot.contracts.aiquery.port.out.*;
import com.taskpilot.contracts.skill.port.out.SkillPort;
import com.taskpilot.contracts.task.TaskDateField;
import com.taskpilot.contracts.task.TaskDatePolicy;
import com.taskpilot.contracts.user.port.out.UserNotificationQueryPort;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

@Slf4j
@Service
public class SmartQueryService {

    private final ProjectInsightsPort projectInsightsPort;
    private final TaskCommandPort taskCommandPort;
    private final MemberAnalyticsPort memberAnalyticsPort;
    private final SprintQueryPort sprintQueryPort;
    private final TaskCommentQueryPort taskCommentQueryPort;
    private final SkillPort skillPort;
    private final UserNotificationQueryPort userNotificationQueryPort;
    private final Clock clock;

    @Autowired
    public SmartQueryService(
            ProjectInsightsPort projectInsightsPort,
            TaskCommandPort taskCommandPort,
            MemberAnalyticsPort memberAnalyticsPort,
            SprintQueryPort sprintQueryPort,
            TaskCommentQueryPort taskCommentQueryPort,
            SkillPort skillPort,
            UserNotificationQueryPort userNotificationQueryPort) {
        this(projectInsightsPort, taskCommandPort, memberAnalyticsPort, sprintQueryPort,
                taskCommentQueryPort, skillPort, userNotificationQueryPort, Clock.systemUTC());
    }

    public SmartQueryService(
            ProjectInsightsPort projectInsightsPort,
            TaskCommandPort taskCommandPort,
            MemberAnalyticsPort memberAnalyticsPort,
            SprintQueryPort sprintQueryPort,
            TaskCommentQueryPort taskCommentQueryPort,
            SkillPort skillPort,
            UserNotificationQueryPort userNotificationQueryPort,
            Clock clock) {
        this.projectInsightsPort = projectInsightsPort;
        this.taskCommandPort = taskCommandPort;
        this.memberAnalyticsPort = memberAnalyticsPort;
        this.sprintQueryPort = sprintQueryPort;
        this.taskCommentQueryPort = taskCommentQueryPort;
        this.skillPort = skillPort;
        this.userNotificationQueryPort = userNotificationQueryPort;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    /** Filters each entity understands. Any other filter is rejected: ignoring one returns the wrong rows. */
    static final Map<String, List<String>> FILTERS = Map.of(
            "projects", List.of("projectId", "status", "role", "searchTerm"),
            "tasks", List.of("projectId", "sprintId", "taskId", "status", "assigneeId", "unassignedOnly", "dueToday",
                    "isOverdue", "searchTerm"),
            "members", List.of("projectId", "role", "searchTerm"),
            "sprints", List.of("projectId", "status"),
            "workload", List.of("projectId"),
            "comments", List.of("projectId", "taskId", "mentionedMe"),
            "notifications", List.of("unreadOnly"),
            "skills", List.of("keyword"));

    /** IDs a ref can carry over, with the entity each one identifies. */
    private static final Map<String, String> REF_ENTITIES = new LinkedHashMap<>();
    static {
        REF_ENTITIES.put("projectId", "projects");
        REF_ENTITIES.put("sprintId", "sprints");
        REF_ENTITIES.put("taskId", "tasks");
    }

    private static final List<String> PROJECT_STATUSES = List.of("PLANNING", "ACTIVE", "COMPLETED", "ARCHIVED");
    private static final List<String> TASK_STATUSES = List.of("TODO", "IN_PROGRESS", "REVIEW", "DONE");
    private static final List<String> SPRINT_STATUSES = List.of("PLANNING", "ACTIVE", "COMPLETED");
    private static final List<String> PROJECT_ROLES = List.of("MANAGER", "MEMBER");

    private static final String ALL_PROJECTS = "all";
    private static final int MAX_PROJECTS_PER_STEP = 20;
    private static final int PROJECT_READ_TIMEOUT_SECONDS = 5;
    private static final int DEFAULT_ROWS = 10;
    private static final int MAX_ROWS = 50;

    private static final ExecutorService CHAIN_EXECUTOR = Executors.newFixedThreadPool(4);
    private static final ObjectMapper OBJECT_MAPPER = com.fasterxml.jackson.databind.json.JsonMapper.builder()
            .addModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
            .build();

    public SmartQueryResponseDto execute(SmartQueryRequestDto request, Long userId) {
        long start = System.currentTimeMillis();
        List<SmartQueryRequestDto.QueryChain> chains = request.chains();

        if (chains == null || chains.isEmpty()) {
            return new SmartQueryResponseDto(Map.of(), Map.of("chains", "At least one chain with one step is required."),
                    Map.of(), List.of(), System.currentTimeMillis() - start);
        }

        if (chains.size() == 1) {
            // Fast path: chỉ có 1 chuỗi, chạy tuần tự trên thread hiện tại để tối ưu overhead
            return mergeResults(List.of(executeChain(0, chains.get(0), userId)), start);
        }

        // Multi-chain: chạy song song qua Java 25 StructuredTaskScope & Virtual Threads
        final ToolExecutionContext.Context context = ToolExecutionContext.get();
        List<StructuredTaskScope.Subtask<ChainResult>> subtasks = new ArrayList<>();

        try (var scope = StructuredTaskScope.open(StructuredTaskScope.Joiner.<ChainResult>awaitAll())) {
            for (int i = 0; i < chains.size(); i++) {
                final int chainIdx = i;
                final SmartQueryRequestDto.QueryChain chain = chains.get(i);

                StructuredTaskScope.Subtask<ChainResult> subtask = scope.fork(() -> {
                    if (context != null) {
                        return ToolExecutionContext.callWith(context, () -> executeChain(chainIdx, chain, userId));
                    }
                    return executeChain(chainIdx, chain, userId);
                });

                subtasks.add(subtask);
            }

            scope.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Parallel chains execution hit timeout or exception", e);
        }

        List<ChainResult> chainResults = new ArrayList<>();
        for (int i = 0; i < subtasks.size(); i++) {
            var subtask = subtasks.get(i);
            chainResults.add(switch (subtask.state()) {
                case SUCCESS -> subtask.get();
                case FAILED -> ChainResult.failed(i, messageOf(subtask.exception()));
                case UNAVAILABLE -> ChainResult.failed(i, "This chain did not finish.");
            });
        }

        return mergeResults(chainResults, start);
    }

    private ChainResult executeChain(int chainIndex, SmartQueryRequestDto.QueryChain chain, Long userId) {
        if (chain == null || chain.steps() == null || chain.steps().isEmpty()) {
            return ChainResult.failed(chainIndex, "This chain has no steps.");
        }
        long chainStart = System.currentTimeMillis();
        List<SmartQueryRequestDto.QueryStep> steps = chain.steps();
        Map<String, StepResult> chainResults = new LinkedHashMap<>();
        Map<String, String> chainErrors = new LinkedHashMap<>();
        int completed = 0;

        for (SmartQueryRequestDto.QueryStep step : steps) {
            String stepKey = step.key();
            if (stepKey == null || stepKey.isBlank()) {
                stepKey = "step_" + (completed + 1);
            }
            try {
                String entity = entityOf(step);

                // 1. Thay ref bằng ID thật rồi kiểm tra bộ lọc
                Map<String, String> filters = resolveFilters(entity, step, chainResults);

                // 2. Định tuyến truy vấn (entity dispatch)
                StepData data = dispatchQuery(entity, step, filters, userId);

                // 3. Áp dụng sắp xếp và phân trang (sort & paging)
                chainResults.put(stepKey, sortAndPage(entity, step, data));
                completed++;
            } catch (IllegalArgumentException e) {
                log.warn("Rejected step key={} in chain {}: {}", stepKey, chainIndex, e.getMessage());
                chainErrors.put(stepKey, messageOf(e));
                break;
            } catch (Exception e) {
                log.error("Error executing step key={} in chain {}: {}", stepKey, chainIndex, e.getMessage(), e);
                chainErrors.put(stepKey, messageOf(e));
                // Fail-fast: Nếu một bước trong chuỗi bị lỗi, dừng ngay chuỗi đó
                break;
            }
        }

        return new ChainResult(chainIndex, chainResults, chainErrors,
                steps.size(), completed, System.currentTimeMillis() - chainStart);
    }

    private static String messageOf(Throwable error) {
        return error.getMessage() != null ? error.getMessage() : error.getClass().getSimpleName();
    }

    private static String entityOf(SmartQueryRequestDto.QueryStep step) {
        if (step.entity() == null) {
            throw new IllegalArgumentException("Entity type is required in query step");
        }
        String entity = step.entity().trim().toLowerCase();
        if (!FILTERS.containsKey(entity)) {
            throw new IllegalArgumentException("Unknown entity: " + step.entity() + ". Supported entities: "
                    + String.join(", ", new TreeSet<>(FILTERS.keySet())) + ".");
        }
        if (isGiven(step.aggregate()) && !"projects".equals(entity)) {
            throw new IllegalArgumentException("aggregate only selects a project and is not available for " + entity + ".");
        }
        return entity;
    }

    private StepData dispatchQuery(String entity, SmartQueryRequestDto.QueryStep step, Map<String, String> filters, Long userId) {
        return switch (entity) {
            case "projects"      -> resolveProjects(step.aggregate(), filters, userId);
            case "tasks"         -> resolveTasks(filters, userId);
            case "members"       -> resolveMembers(filters, userId);
            case "sprints"       -> resolveSprints(filters, userId);
            case "comments"      -> resolveComments(filters, userId);
            case "workload"      -> readProjects(filters, userId,
                    projectId -> memberAnalyticsPort.getMemberWorkloadForProject(projectId, userId), member -> true);
            case "notifications" -> resolveNotifications(filters, userId);
            case "skills"        -> StepData.of(skillPort.search(filters.getOrDefault("keyword", "")));
            default -> throw new IllegalArgumentException("Unknown entity: " + entity);
        };
    }

    private StepData resolveProjects(String aggregate, Map<String, String> filters, Long userId) {
        Long projectId = ALL_PROJECTS.equalsIgnoreCase(filters.get("projectId")) ? null : id(filters, "projectId");
        List<String> statuses = oneOf(filters, "status", PROJECT_STATUSES);
        List<String> roles = oneOf(filters, "role", PROJECT_ROLES);
        String searchTerm = filters.get("searchTerm");
        List<ProjectOverviewDto> matching = myProjects(userId).stream()
                .filter(p -> projectId == null || projectId.equals(p.projectId()))
                .filter(p -> statuses.isEmpty() || statuses.contains(p.status()))
                .filter(p -> roles.isEmpty() || roles.contains(p.role()))
                .filter(p -> searchTerm == null || containsIgnoreCase(p.name(), searchTerm)
                        || containsIgnoreCase(p.description(), searchTerm))
                .toList();

        if (!isGiven(aggregate)) {
            return StepData.of(matching);
        }
        return StepData.of(switch (aggregate) {
            case "$latest" -> matching.stream()
                    .max(Comparator.comparing(ProjectOverviewDto::joinedAt, Comparator.nullsFirst(String::compareTo)))
                    .map(List::of)
                    .orElse(List.of());
            case "$mostMembers" -> projectWithMost(matching,
                    id -> projectInsightsPort.getProjectMembers(id, userId).size());
            case "$mostTasks" -> projectWithMost(matching,
                    id -> taskCommandPort.getTasksByProject(id, userId).size());
            default -> throw new IllegalArgumentException("Unknown project aggregate: " + aggregate
                    + ". Supported aggregates: $latest, $mostMembers, $mostTasks.");
        });
    }

    private List<ProjectOverviewDto> projectWithMost(List<ProjectOverviewDto> projects, Function<Long, Integer> count) {
        List<CompletableFuture<Integer>> counts = projects.stream().map(p -> readAsync(p.projectId(), count)).toList();
        ProjectOverviewDto largest = null;
        int most = -1;
        for (int i = 0; i < projects.size(); i++) {
            int size;
            try {
                size = counts.get(i).join();
            } catch (CompletionException e) {
                // Không coi dự án đọc lỗi là dự án rỗng: như vậy sẽ chọn nhầm dự án
                throw new IllegalStateException("Project " + nameOf(projects.get(i)) + " could not be counted: "
                        + messageOf(e.getCause()), e);
            }
            if (size > most) {
                most = size;
                largest = projects.get(i);
            }
        }
        return largest == null ? List.of() : List.of(largest);
    }

    private StepData resolveTasks(Map<String, String> filters, Long userId) {
        Long taskId = id(filters, "taskId");
        if (taskId != null && !filters.containsKey("projectId")) {
            TaskDetailDto task = taskCommandPort.getTaskDetails(taskId, userId);
            if (task == null) {
                throw new IllegalArgumentException("Task " + taskId + " was not found.");
            }
            filters.put("projectId", String.valueOf(task.projectId()));
        }
        Long sprintId = id(filters, "sprintId");
        Long assigneeId = "me".equalsIgnoreCase(filters.get("assigneeId")) ? userId : id(filters, "assigneeId");
        List<String> statuses = oneOf(filters, "status", TASK_STATUSES);
        boolean unassignedOnly = flag(filters, "unassignedOnly", false);
        boolean dueToday = flag(filters, "dueToday", false);
        boolean overdue = flag(filters, "isOverdue", false);
        String searchTerm = filters.get("searchTerm");

        return readProjects(filters, userId, projectId -> taskCommandPort.getTasksByProject(projectId, userId),
                (TaskSummaryDto t) -> (taskId == null || taskId.equals(t.id()))
                        && (sprintId == null || sprintId.equals(t.sprintId()))
                        && (statuses.isEmpty() || statuses.contains(t.status()))
                        && (unassignedOnly ? t.assigneeId() == null : assigneeId == null || assigneeId.equals(t.assigneeId()))
                        && (!dueToday || matchesDueDate(t, (dueAt, zone) -> TaskDatePolicy.isDueToday(dueAt, zone, clock)))
                        && (!overdue || matchesDueDate(t, (dueAt, zone) -> TaskDatePolicy.isOverdue(dueAt, t.status(), clock)))
                        && (searchTerm == null || containsIgnoreCase(t.title(), searchTerm)
                                || containsIgnoreCase(t.description(), searchTerm)));
    }

    private static boolean matchesDueDate(TaskSummaryDto task, BiPredicate<Instant, String> condition) {
        if (task.dueDate() == null || task.dueDate().isBlank()) return false;
        try {
            String zone = task.projectTimezoneId() != null ? task.projectTimezoneId()
                    : TaskDatePolicy.DEFAULT_PROJECT_TIMEZONE_ID;
            return condition.test(TaskDatePolicy.parseTaskDate(task.dueDate(), zone, TaskDateField.DUE), zone);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private StepData resolveMembers(Map<String, String> filters, Long userId) {
        List<String> roles = oneOf(filters, "role", PROJECT_ROLES);
        String searchTerm = filters.get("searchTerm");
        return readProjects(filters, userId, projectId -> projectInsightsPort.getProjectMembers(projectId, userId),
                (ProjectMemberDto m) -> (roles.isEmpty() || roles.contains(m.role()))
                        && (searchTerm == null || containsIgnoreCase(m.fullName(), searchTerm)));
    }

    private StepData resolveSprints(Map<String, String> filters, Long userId) {
        List<String> statuses = oneOf(filters, "status", SPRINT_STATUSES);
        return readProjects(filters, userId, projectId -> sprintQueryPort.getSprintsByProject(projectId, userId),
                (SprintSummaryDto s) -> statuses.isEmpty() || statuses.contains(s.status()));
    }

    private StepData resolveComments(Map<String, String> filters, Long userId) {
        Long taskId = id(filters, "taskId");
        boolean mentionedMe = flag(filters, "mentionedMe", false);
        Long projectId = ALL_PROJECTS.equalsIgnoreCase(filters.get("projectId")) ? null : id(filters, "projectId");
        if (taskId != null && projectId != null) {
            TaskDetailDto task = taskCommandPort.getTaskDetails(taskId, userId);
            if (task == null || !projectId.equals(task.projectId())) {
                throw new IllegalArgumentException("Task " + taskId + " is not in project " + projectId
                        + (task == null ? "." : " but in project " + task.projectId() + "."));
            }
        }
        if (taskId != null && !mentionedMe) {
            return StepData.of(taskCommentQueryPort.getTaskComments(taskId, userId));
        }
        return StepData.newest(taskCommentQueryPort.getMyTaskComments(projectId, taskId, mentionedMe, MAX_ROWS, userId),
                "comments");
    }

    private StepData resolveNotifications(Map<String, String> filters, Long userId) {
        return StepData.newest(userNotificationQueryPort.getMyNotifications(
                userId, flag(filters, "unreadOnly", true), MAX_ROWS), "notifications");
    }

    // --- Project scope ---

    /**
     * Reads the project a step names, or every open project of the user when projectId is "all". The project is
     * never guessed: a missing one is only filled in when the user has exactly one open project.
     */
    private <T> StepData readProjects(Map<String, String> filters, Long userId, Function<Long, List<T>> read,
            Predicate<T> matches) {
        Function<Long, List<T>> readMatching = projectId -> {
            List<T> rows = read.apply(projectId);
            return rows == null ? List.of() : rows.stream().filter(matches).toList();
        };
        if (!ALL_PROJECTS.equalsIgnoreCase(filters.get("projectId"))) {
            Long projectId = id(filters, "projectId");
            if (projectId == null) {
                projectId = onlyOpenProject(userId);
            }
            return new StepData(readMatching.apply(projectId), List.of(projectId), List.of());
        }

        List<String> notes = new ArrayList<>();
        List<ProjectOverviewDto> mine = myProjects(userId);
        mine.stream().filter(SmartQueryService::isArchived)
                .forEach(p -> notes.add("Project " + nameOf(p) + " is archived and was not read."));
        List<ProjectOverviewDto> open = openProjects(mine);
        List<ProjectOverviewDto> scope = open.stream().limit(MAX_PROJECTS_PER_STEP).toList();
        if (open.size() > scope.size()) {
            notes.add("Only " + scope.size() + " projects are read at once; not read: "
                    + open.stream().skip(scope.size()).map(SmartQueryService::nameOf).collect(Collectors.joining(", ")) + ".");
        }

        List<CompletableFuture<List<T>>> reads = scope.stream().map(p -> readAsync(p.projectId(), readMatching)).toList();
        List<Object> rows = new ArrayList<>();
        List<Long> projectIds = new ArrayList<>();
        for (int i = 0; i < scope.size(); i++) {
            ProjectOverviewDto project = scope.get(i);
            try {
                reads.get(i).join().forEach(row -> rows.add(withProject(project, row)));
                projectIds.add(project.projectId());
            } catch (CompletionException e) {
                log.warn("Project {} could not be read: {}", project.projectId(), e.getMessage());
                notes.add("Project " + nameOf(project) + " could not be read: " + messageOf(e.getCause()));
            }
        }
        if (projectIds.isEmpty() && !scope.isEmpty()) {
            throw new IllegalStateException(String.join(" ", notes));
        }
        return new StepData(rows, projectIds, notes);
    }

    private static <R> CompletableFuture<R> readAsync(Long projectId, Function<Long, R> read) {
        return CompletableFuture.supplyAsync(() -> read.apply(projectId), CHAIN_EXECUTOR)
                .orTimeout(PROJECT_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    private Long onlyOpenProject(Long userId) {
        List<ProjectOverviewDto> open = openProjects(myProjects(userId));
        if (open.size() == 1) {
            return open.getFirst().projectId();
        }
        if (open.isEmpty()) {
            throw new IllegalArgumentException("The user has no open project. Name an archived one in filters.projectId if it is meant.");
        }
        throw new IllegalArgumentException("projectId is required because the user has " + open.size() + " open projects ("
                + open.stream().limit(MAX_PROJECTS_PER_STEP).map(SmartQueryService::nameOf).collect(Collectors.joining(", "))
                + "). Pass filters.projectId with one of them, or \"all\" if the question covers every project. "
                + "If it is unclear which project is meant, ask the user.");
    }

    private List<ProjectOverviewDto> myProjects(Long userId) {
        List<ProjectOverviewDto> all = projectInsightsPort.getMyProjects(userId);
        return all == null ? List.of() : all;
    }

    private static List<ProjectOverviewDto> openProjects(List<ProjectOverviewDto> projects) {
        return projects.stream().filter(p -> !isArchived(p))
                .sorted(Comparator.comparing(ProjectOverviewDto::projectId)).toList();
    }

    private static boolean isArchived(ProjectOverviewDto project) {
        return "ARCHIVED".equals(project.status());
    }

    private static String nameOf(ProjectOverviewDto project) {
        return project.projectId() + " = " + project.name();
    }

    private static Map<String, Object> withProject(ProjectOverviewDto project, Object row) {
        Map<String, Object> named = new LinkedHashMap<>();
        named.put("projectId", project.projectId());
        named.put("projectName", project.name());
        OBJECT_MAPPER.convertValue(row, new TypeReference<Map<String, Object>>() {}).forEach(named::putIfAbsent);
        return named;
    }

    // --- Filter values ---

    private static boolean isGiven(String value) {
        return value != null && !value.isBlank() && !"null".equalsIgnoreCase(value.trim());
    }

    private static boolean containsIgnoreCase(String text, String searchTerm) {
        return text != null && text.toLowerCase().contains(searchTerm.toLowerCase());
    }

    private static Long id(Map<String, String> filters, String key) {
        String value = filters.get(key);
        if (value == null) return null;
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " must be a numeric ID" + switch (key) {
                case "projectId" -> " or \"all\"";
                case "assigneeId" -> " or \"me\"";
                default -> "";
            } + ", not '" + value + "'." + switch (key) {
                case "projectId" -> " Query projects with searchTerm to find the ID.";
                case "assigneeId" -> " Query members with searchTerm to find the ID.";
                default -> "";
            });
        }
    }

    private static boolean flag(Map<String, String> filters, String key, boolean defaultValue) {
        List<String> values = oneOf(filters, key, List.of("true", "false"));
        return values.isEmpty() ? defaultValue : "true".equals(values.getFirst());
    }

    /** The given values, separated by commas, in the spelling of the supported ones. Empty when not filtered. */
    private static List<String> oneOf(Map<String, String> filters, String key, List<String> supported) {
        String given = filters.get(key);
        if (given == null) return List.of();
        return Arrays.stream(given.split(",")).map(String::trim).filter(value -> !value.isEmpty())
                .map(value -> supported.stream().filter(value::equalsIgnoreCase).findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("Invalid " + key + " '" + value
                                + "'. Supported values: " + String.join(", ", supported) + ".")))
                .toList();
    }

    // --- Core helper: Ref Resolution ---
    /** The filters of a step, with every ref replaced by the ID it points to. */
    private Map<String, String> resolveFilters(String entity, SmartQueryRequestDto.QueryStep step,
            Map<String, StepResult> chainResults) {
        List<String> supported = FILTERS.get(entity);
        Map<String, String> filters = new LinkedHashMap<>();
        if (step.filters() != null) {
            step.filters().forEach((key, value) -> {
                if (!isGiven(value)) return;
                String name = !"id".equals(key) ? key
                        : "tasks".equals(entity) ? "taskId" : "projects".equals(entity) ? "projectId" : key;
                if (!supported.contains(name)) {
                    throw new IllegalArgumentException("Unsupported filter '" + key + "' for " + entity
                            + ". Supported filters: " + String.join(", ", supported) + ".");
                }
                putOnce(filters, name, value.trim());
            });
        }
        if (step.ref() != null) {
            step.ref().forEach((key, sourceKey) -> {
                if (!isGiven(sourceKey)) return;
                if (!REF_ENTITIES.containsKey(key) || !supported.contains(key)) {
                    throw new IllegalArgumentException("Unsupported ref '" + key + "' for " + entity
                            + ". A ref can only carry " + String.join(", ", REF_ENTITIES.keySet())
                            + ". For anything else read the earlier rows and pass the value in filters of a new call.");
                }
                putOnce(filters, key, String.valueOf(resolveRef(key, sourceKey.trim(), chainResults)));
            });
        }
        return filters;
    }

    private static void putOnce(Map<String, String> filters, String key, String value) {
        String other = filters.putIfAbsent(key, value);
        if (other != null && !other.equalsIgnoreCase(value)) {
            throw new IllegalArgumentException(key + " is given twice with different values: " + other + " and " + value + ".");
        }
    }

    /** Resolves a ref only when the earlier step leaves no doubt about which row is meant. */
    private Object resolveRef(String refKey, String sourceKey, Map<String, StepResult> chainResults) {
        StepResult source = chainResults.get(sourceKey);
        if (source == null) {
            throw new IllegalArgumentException("ref " + refKey + " points to '" + sourceKey
                    + "', which is not an earlier step of the same chain. Put both steps in one chain, or pass a known ID in filters.");
        }
        if (source.rows().isEmpty()) {
            throw new IllegalArgumentException("ref " + refKey + " cannot be resolved because step '" + sourceKey
                    + "' returned no rows.");
        }
        int candidates = source.sorted() ? source.rows().size() : source.coverage().totalMatched();
        if (candidates != 1) {
            throw new IllegalArgumentException("ref " + refKey + " needs exactly one row, but step '" + sourceKey + "' matched "
                    + candidates + ". " + ("projectId".equals(refKey)
                    ? "Use filters.projectId with one project, or \"all\" instead of the ref if the question covers every project."
                    : "Narrow that step down with filters, or sort it and set limit 1."));
        }

        Object row = source.rows().getFirst();
        Object value = getFieldValue(row, refKey);
        if (value == null && REF_ENTITIES.get(refKey).equals(source.entity())) {
            value = getFieldValue(row, "id");
        }
        if (value == null) {
            throw new IllegalArgumentException("The row of step '" + sourceKey + "' (" + source.entity() + ") has no " + refKey + ".");
        }
        return value;
    }

    private Object getFieldValue(Object obj, String fieldName) {
        if (obj == null) return null;
        if (obj instanceof Map) {
            return ((Map<?, ?>) obj).get(fieldName);
        }
        if (obj instanceof List) {
            List<?> list = (List<?>) obj;
            if (list.isEmpty()) return null;
            return getFieldValue(list.get(0), fieldName);
        }

        try {
            if (obj.getClass().isRecord()) {
                for (var rc : obj.getClass().getRecordComponents()) {
                    if (rc.getName().equals(fieldName)) {
                        return rc.getAccessor().invoke(obj);
                    }
                }
            }
            // Thử tìm direct getter: fieldName()
            try {
                Method method = obj.getClass().getMethod(fieldName);
                return method.invoke(obj);
            } catch (NoSuchMethodException e) {
                // Thử getFieldName()
                String getterName = "get" + Character.toUpperCase(fieldName.charAt(0)) + fieldName.substring(1);
                try {
                    Method method = obj.getClass().getMethod(getterName);
                    return method.invoke(obj);
                } catch (NoSuchMethodException ex) {
                    // Thử truy cập field trực tiếp
                    var field = obj.getClass().getDeclaredField(fieldName);
                    field.setAccessible(true);
                    return field.get(obj);
                }
            }
        } catch (Exception e) {
            // Fallback: sử dụng ObjectMapper để chuyển đổi
            try {
                Map<?, ?> map = OBJECT_MAPPER.convertValue(obj, Map.class);
                return map.get(fieldName);
            } catch (Exception ex) {
                return null;
            }
        }
    }

    // --- Generic Sort and Paging ---
    private StepResult sortAndPage(String entity, SmartQueryRequestDto.QueryStep step, StepData data) {
        boolean sorted = isGiven(step.sort());
        List<?> rows = sorted ? sort(data.rows(), step.sort().trim()) : data.rows();

        int limit = step.limit() != null ? Math.max(1, Math.min(step.limit(), MAX_ROWS)) : DEFAULT_ROWS;
        int offset = step.offset() != null ? Math.max(0, step.offset()) : 0;
        List<?> page = rows.stream().skip(offset).limit(limit).toList();
        int next = offset + page.size();
        return new StepResult(entity, page, sorted, new SmartQueryResponseDto.Coverage(page.size(), rows.size(),
                next < rows.size() ? next : null, data.projectIds(), data.notes()));
    }

    private List<?> sort(List<?> list, String sort) {
        String[] parts = sort.split("[\\s,]+");
        String field = parts[0];
        boolean asc = parts.length < 2 || !"desc".equalsIgnoreCase(parts[1]);
        if (!list.isEmpty()) {
            Set<?> fields = OBJECT_MAPPER.convertValue(list.getFirst(), Map.class).keySet();
            if (!fields.contains(field)) {
                throw new IllegalArgumentException("Cannot sort by '" + field + "'. Available fields: "
                        + fields.stream().map(String::valueOf).collect(Collectors.joining(", ")) + ".");
            }
        }

        List<Object> mutableList = new ArrayList<>(list);
        mutableList.sort((o1, o2) -> {
            Object v1 = getFieldValue(o1, field);
            Object v2 = getFieldValue(o2, field);
            // Dòng thiếu giá trị luôn đứng cuối, nếu không limit sẽ giữ lại đúng những dòng đó
            if (v1 == null || v2 == null) return v1 == v2 ? 0 : v1 == null ? 1 : -1;

            int cmp;
            if (v1 instanceof Comparable && v2 instanceof Comparable && v1.getClass().isAssignableFrom(v2.getClass())) {
                cmp = ((Comparable<Object>) v1).compareTo(v2);
            } else {
                cmp = v1.toString().compareToIgnoreCase(v2.toString());
            }
            return asc ? cmp : -cmp;
        });
        return mutableList;
    }

    private SmartQueryResponseDto mergeResults(List<ChainResult> chainResults, long startTime) {
        Map<String, Object> results = new LinkedHashMap<>();
        Map<String, String> errors = new LinkedHashMap<>();
        Map<String, SmartQueryResponseDto.Coverage> coverage = new LinkedHashMap<>();
        List<SmartQueryResponseDto.ChainStatus> statuses = new ArrayList<>();

        for (ChainResult cr : chainResults) {
            UnaryOperator<String> uniqueKey = key -> results.containsKey(key) || errors.containsKey(key)
                    ? "chain_" + cr.chainIndex() + "_" + key : key;
            cr.results().forEach((key, step) -> {
                String finalKey = uniqueKey.apply(key);
                results.put(finalKey, step.rows());
                coverage.put(finalKey, step.coverage());
            });
            cr.errors().forEach((key, message) -> errors.put(uniqueKey.apply(key), message));
            statuses.add(new SmartQueryResponseDto.ChainStatus(
                    cr.chainIndex(),
                    cr.totalSteps(),
                    cr.completedSteps(),
                    cr.durationMs()
            ));
        }

        long totalDurationMs = System.currentTimeMillis() - startTime;
        return new SmartQueryResponseDto(results, errors, coverage, statuses, totalDurationMs);
    }

    @PreDestroy
    public void shutdown() {
        log.info("Shutting down SmartQueryService thread pool...");
        CHAIN_EXECUTOR.shutdown();
        try {
            if (!CHAIN_EXECUTOR.awaitTermination(3, TimeUnit.SECONDS)) {
                CHAIN_EXECUTOR.shutdownNow();
            }
        } catch (InterruptedException e) {
            CHAIN_EXECUTOR.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private record ChainResult(
            int chainIndex,
            Map<String, StepResult> results,
            Map<String, String> errors,
            int totalSteps,
            int completedSteps,
            long durationMs
    ) {
        static ChainResult failed(int chainIndex, String message) {
            return new ChainResult(chainIndex, Map.of(), Map.of("chain_" + chainIndex, message), 0, 0, 0);
        }
    }

    /** Every row an entity returned for the filters, before sorting and paging. */
    private record StepData(List<?> rows, List<Long> projectIds, List<String> notes) {
        static StepData of(List<?> rows) {
            return new StepData(rows == null ? List.of() : rows, List.of(), List.of());
        }

        static StepData newest(List<?> rows, String what) {
            return new StepData(rows == null ? List.of() : rows, List.of(),
                    List.of("Covers the " + MAX_ROWS + " newest " + what + " only."));
        }
    }

    /** The page of rows a step returned. sorted: the caller chose which row comes first. */
    private record StepResult(String entity, List<?> rows, boolean sorted, SmartQueryResponseDto.Coverage coverage) {}
}
