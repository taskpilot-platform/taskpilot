package com.taskpilot.ai.tools.support;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.taskpilot.contracts.aiquery.dto.TaskDetailDto;
import com.taskpilot.contracts.aiquery.port.out.ProjectInsightsPort;
import com.taskpilot.contracts.aiquery.port.out.SprintQueryPort;
import com.taskpilot.contracts.aiquery.port.out.TaskCommandPort;
import com.taskpilot.contracts.workspace.meeting.ProjectMeetingPort;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * People name things, tools need ids. Every chat tool passes here before it runs, so a model may hand over a project, task,
 * meeting, sprint or member the way the user said it: a number stays, a name is looked up among the records this user may
 * see. What a model should not have to know at all is filled in: the project when there is only one, and the version of
 * the task at the moment a change is proposed.
 */
@Component
@RequiredArgsConstructor
public class ToolReferences {

    public static final String TASK_VERSION = "expectedTaskVersion";

    private static final String PROJECT = "projectId";
    private static final String SEVERAL = "Several records fit. Ask the user which one is meant, by name and not by number.";
    private static final int MOST_OPTIONS = 8;
    /** Without a project a name is searched in this many of the user's active projects. */
    private static final int MOST_PROJECTS = 10;
    private static final Pattern NUMBER = Pattern.compile("(?:#|tp-|(?:task|việc|id) ?#?)? ?(\\d{1,18})",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final ObjectMapper JSON = new ObjectMapper();

    private enum Kind { PROJECT, TASK, MEETING, SPRINT, MEMBER }

    /** In the order they are looked up: a task tells the project in which the others are searched. */
    private static final Map<String, Kind> KINDS = new LinkedHashMap<>();

    static {
        KINDS.put(PROJECT, Kind.PROJECT);
        Stream.of("taskId", "parentTaskId", "parentId", "sourceTaskId").forEach(name -> KINDS.put(name, Kind.TASK));
        KINDS.put("meetingId", Kind.MEETING);
        Stream.of("sprintId", "targetSprintId").forEach(name -> KINDS.put(name, Kind.SPRINT));
        Stream.of("memberId", "assigneeId", "targetUserId").forEach(name -> KINDS.put(name, Kind.MEMBER));
    }

    private final ProjectInsightsPort projects;
    private final TaskCommandPort tasks;
    private final ProjectMeetingPort meetings;
    private final SprintQueryPort sprints;

    /**
     * @param names what the records are called, by argument, for the card of a proposal
     * @param problem what to tell the model instead of running the tool, or null
     */
    public record Resolved(Map<String, String> names, String problem) {
    }

    private record Found(Long id, String name, Long projectId, boolean open) {
    }

    private static final class Unclear extends RuntimeException {
        private Unclear(String answer) {
            super(answer, null, false, false);
        }
    }

    // ---- what the model is shown

    public static ToolSpecification forModel(ToolSpecification declared) {
        JsonObjectSchema parameters = declared.parameters();
        if (parameters == null || parameters.properties() == null
                || parameters.properties().keySet().stream().noneMatch(name -> KINDS.containsKey(name) || TASK_VERSION.equals(name))) {
            return declared;
        }
        JsonObjectSchema.Builder shown = JsonObjectSchema.builder().required(parameters.required().stream()
                .filter(name -> !TASK_VERSION.equals(name) && !PROJECT.equals(name)).toList());
        parameters.properties().forEach((name, schema) -> {
            if (KINDS.containsKey(name)) {
                shown.addProperty(name, JsonStringSchema.builder().description((schema.description() == null ? "" : schema.description() + ". ")
                        + (PROJECT.equals(name) ? "Number or name; leave out if the user has only one" : "Number, or name as the user said it")).build());
            } else if (!TASK_VERSION.equals(name)) {
                shown.addProperty(name, schema);
            }
        });
        return ToolSpecification.builder().name(declared.name()).description(declared.description()).parameters(shown.build()).build();
    }

    // ---- what the tool receives

    /** Replaces names by ids in {@code arguments}. Records the user may not see are never found. */
    public Resolved resolve(ToolSpecification declared, Map<String, Object> arguments, boolean proposesChange, Long userId) {
        JsonObjectSchema parameters = declared.parameters();
        if (parameters == null || parameters.properties() == null) {
            return new Resolved(Map.of(), null);
        }
        try {
            return new Resolved(new Call(declared, arguments, proposesChange, userId).resolve(), null);
        } catch (Unclear unclear) {
            return new Resolved(Map.of(), unclear.getMessage());
        }
    }

    private final class Call {
        private final ToolSpecification tool;
        private final Map<String, Object> arguments;
        private final boolean proposesChange;
        private final Long userId;
        private final Map<String, String> names = new LinkedHashMap<>();
        private List<Found> ownProjects;
        private Long projectId;
        private Long taskId;
        private TaskDetailDto task;

        private Call(ToolSpecification tool, Map<String, Object> arguments, boolean proposesChange, Long userId) {
            this.tool = tool;
            this.arguments = arguments;
            this.proposesChange = proposesChange;
            this.userId = userId;
        }

        private Map<String, String> resolve() {
            Map<String, JsonSchemaElement> declared = tool.parameters().properties();
            KINDS.forEach((argument, kind) -> {
                if (declared.containsKey(argument)) {
                    resolve(argument, kind, declared.get(argument));
                }
            });
            if (declared.containsKey(TASK_VERSION) && arguments.get(TASK_VERSION) == null && task() != null) {
                arguments.put(TASK_VERSION, task().version());
            }
            fillProject(declared.get(PROJECT));
            return names;
        }

        private void resolve(String argument, Kind kind, JsonSchemaElement schema) {
            Object given = arguments.get(argument);
            if (given == null || AiToolSupport.cleanString(given.toString()) == null) {
                return;
            }
            Long id = number(given);
            Found found = id != null ? null : byName(argument, kind, given.toString());
            if (found != null) {
                id = found.id();
                projectId = projectId == null ? found.projectId() : projectId;
            }
            arguments.put(argument, schema instanceof JsonStringSchema ? (Object) String.valueOf(id) : id);
            if (kind == Kind.PROJECT) {
                projectId = id;
            }
            if (kind == Kind.TASK && taskId == null) {
                taskId = id;
            }
            if (proposesChange) {
                String name = found != null ? found.name() : nameOf(kind, id);
                if (AiToolSupport.hasText(name)) {
                    names.put(argument, name);
                }
            }
        }

        private Found byName(String argument, Kind kind, String given) {
            if (kind == Kind.MEMBER && "me".equalsIgnoreCase(given.strip())) {
                return new Found(userId, null, projectId, true);
            }
            List<Found> fitting = matching(candidates(kind), given);
            if (fitting.size() != 1) {
                throw unclear(argument, given, fitting);
            }
            return fitting.getFirst();
        }

        /** A change always concerns one project, and so does a tool that cannot work without it. */
        private void fillProject(JsonSchemaElement schema) {
            if (schema == null || arguments.get(PROJECT) != null || !(proposesChange || tool.parameters().required().contains(PROJECT))) {
                return;
            }
            if (project() == null) {
                List<Found> active = ownProjects().stream().filter(Found::open).toList();
                if (active.size() != 1) {
                    if (tool.parameters().required().contains(PROJECT) && !active.isEmpty()) {
                        throw unclear(PROJECT, null, active, proposesChange ? SEVERAL
                                : "The user has several projects. If the question covers all of them, use smartQuery with projectId \"all\". If one is meant, ask which, by name.");
                    }
                    return;
                }
                projectId = active.getFirst().id();
            }
            if (proposesChange && AiToolSupport.hasText(nameOf(Kind.PROJECT, projectId))) {
                names.put(PROJECT, nameOf(Kind.PROJECT, projectId));
            }
            arguments.put(PROJECT, schema instanceof JsonStringSchema ? (Object) String.valueOf(projectId) : projectId);
        }

        private TaskDetailDto task() {
            if (task == null && taskId != null) {
                task = tasks.getTaskDetails(taskId, userId);
            }
            return task;
        }

        private Long project() {
            if (projectId == null && task() != null) {
                projectId = task().projectId();
            }
            return projectId;
        }

        private List<Found> ownProjects() {
            if (ownProjects == null) {
                ownProjects = nonNull(projects.getMyProjects(userId)).map(project -> new Found(project.projectId(), project.name(),
                        project.projectId(), !List.of("ARCHIVED", "COMPLETED").contains(String.valueOf(project.status())))).toList();
            }
            return ownProjects;
        }

        private List<Found> candidates(Kind kind) {
            if (kind == Kind.PROJECT) {
                return ownProjects();
            }
            List<Long> searched = project() != null ? List.of(projectId)
                    : ownProjects().stream().filter(Found::open).map(Found::id).limit(MOST_PROJECTS).toList();
            return searched.stream().flatMap(id -> in(id, kind)).collect(Collectors.toMap(Found::id, found -> found, (a, b) -> a, LinkedHashMap::new))
                    .values().stream().toList();
        }

        private Stream<Found> in(Long project, Kind kind) {
            return switch (kind) {
                case PROJECT -> ownProjects().stream();
                case TASK -> nonNull(tasks.getTasksByProject(project, userId))
                        .map(each -> new Found(each.id(), each.title(), project, !"DONE".equals(each.status())));
                case MEETING -> nonNull(meetings.listMeetings(project, null, 50, userId)).map(each -> new Found(each.id(), each.title(), project, true));
                case SPRINT -> nonNull(sprints.getSprintsByProject(project, userId))
                        .map(each -> new Found(each.id(), each.name(), project, !"COMPLETED".equals(each.status())));
                case MEMBER -> nonNull(projects.getProjectMembers(project, userId)).map(each -> new Found(each.memberId(), each.fullName(), project, true));
            };
        }

        private String nameOf(Kind kind, Long id) {
            if (kind == Kind.TASK && Objects.equals(taskId, id)) {
                return task() == null ? null : task().title();
            }
            return candidates(kind).stream().filter(found -> Objects.equals(found.id(), id)).map(Found::name).findFirst().orElse(null);
        }
    }

    // ---- names

    private static Long number(Object given) {
        if (given instanceof Number number) {
            return number.longValue();
        }
        Matcher matcher = NUMBER.matcher(given.toString().strip());
        return matcher.matches() ? Long.valueOf(matcher.group(1)) : null;
    }

    /** The same name first, then names that contain every word given, or that stand inside what was given. */
    private static List<Found> matching(List<Found> records, String given) {
        String wanted = AiToolSupport.normalizeName(given);
        if (wanted.isEmpty()) {
            return List.of();
        }
        List<Found> same = records.stream().filter(record -> AiToolSupport.normalizeName(record.name()).equals(wanted)).toList();
        if (!same.isEmpty()) {
            return stillOpen(same);
        }
        List<String> words = Arrays.asList(wanted.split(" "));
        return stillOpen(records.stream().filter(record -> {
            String name = AiToolSupport.normalizeName(record.name());
            return Arrays.asList(name.split(" ")).containsAll(words) || name.contains(" ") && (" " + wanted + " ").contains(" " + name + " ");
        }).toList());
    }

    /** Of several records that fit, people mean the one that is still open. */
    private static List<Found> stillOpen(List<Found> records) {
        List<Found> open = records.stream().filter(Found::open).toList();
        return records.size() > 1 && open.size() == 1 ? open : records;
    }

    private static Unclear unclear(String argument, String given, List<Found> options) {
        return unclear(argument, given, options,
                options.isEmpty() ? "Nothing this user may see has that name. Say so, or try other words of the name." : SEVERAL);
    }

    private static Unclear unclear(String argument, String given, List<Found> options, String reason) {
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("notRun", true);
        answer.put("argument", argument);
        if (given != null) {
            answer.put("given", given);
        }
        answer.put("reason", reason);
        if (!options.isEmpty()) {
            answer.put("options", options.stream().limit(MOST_OPTIONS).map(found -> Map.of("id", found.id(), "name", String.valueOf(found.name()))).toList());
        }
        try {
            return new Unclear(JSON.writeValueAsString(answer));
        } catch (JsonProcessingException e) {
            return new Unclear("Not run: it is unclear which record " + argument + " means. Ask the user.");
        }
    }

    private static <T> Stream<T> nonNull(List<T> records) {
        return records == null ? Stream.empty() : records.stream().filter(Objects::nonNull);
    }
}
