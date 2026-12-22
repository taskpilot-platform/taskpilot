package com.taskpilot.projects.analytics;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.taskpilot.contracts.aiquery.dto.MemberWorkloadDto;
import com.taskpilot.contracts.aiquery.port.out.MemberAnalyticsPort;
import com.taskpilot.contracts.task.EvidenceStatus;
import com.taskpilot.contracts.task.TaskDatePolicy;
import com.taskpilot.infrastructure.exception.BusinessException;
import com.taskpilot.projects.analytics.dto.BurndownDayDto;
import com.taskpilot.projects.analytics.dto.BurndownResponse;
import com.taskpilot.projects.analytics.dto.CoverageDto;
import com.taskpilot.projects.analytics.dto.VelocityCorrectionDto;
import com.taskpilot.projects.analytics.dto.VelocityResponse;
import com.taskpilot.projects.analytics.dto.VelocitySprintDto;
import com.taskpilot.projects.analytics.dto.WorkloadResponse;
import com.taskpilot.projects.common.entity.ProjectEntity;
import com.taskpilot.projects.common.entity.SprintEntity;
import com.taskpilot.projects.common.repository.SprintRepository;
import com.taskpilot.projects.common.service.ProjectSecurityService;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ProjectAnalyticsService {

    static final String UNIT_TASK_COUNT = "TASK_COUNT";
    static final int MAX_BURNDOWN_DAYS = 90;
    static final int MAX_VELOCITY_SPRINTS = 12;
    static final String WORKLOAD_NOTE = "Operational current task load only; not a measure of personnel quality. Member activeWorkloadScore reflects the user's global profile workload.";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ProjectSecurityService security;
    private final SprintRepository sprints;
    private final AnalyticsHistoryQuery query;
    private final MemberAnalyticsPort workloadPort;
    private final Clock clock;

    public ProjectAnalyticsService(
            ProjectSecurityService security,
            SprintRepository sprints,
            AnalyticsHistoryQuery query,
            MemberAnalyticsPort workloadPort,
            Optional<Clock> clock) {
        this.security = security;
        this.sprints = sprints;
        this.query = query;
        this.workloadPort = workloadPort;
        this.clock = clock.orElseGet(Clock::systemUTC);
    }

    @Transactional(readOnly = true)
    public BurndownResponse burndown(
            Long projectId,
            Long sprintId,
            LocalDate from,
            LocalDate to,
            ZoneId zoneOverride,
            Long actorId) {
        // Authorize current membership before any project/sprint/history read.
        security.validateMember(projectId, actorId);
        ProjectEntity project = security.requireProject(projectId);
        if (sprintId == null) {
            throw new BusinessException(HttpStatus.BAD_REQUEST.value(), "sprintId is required");
        }
        SprintEntity sprint = sprints.findById(sprintId)
                .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND.value(), "Sprint not found"));
        if (!Objects.equals(sprint.getProjectId(), projectId)) {
            throw new BusinessException(HttpStatus.NOT_FOUND.value(), "Sprint not found");
        }

        ZoneId zone = zoneOverride != null
                ? zoneOverride
                : TaskDatePolicy.effectiveProjectZone(project.getTimezoneId());
        LocalDate today = LocalDate.now(clock.withZone(zone));

        boolean explicitRange = from != null || to != null;
        LocalDate effectiveTo = to != null
                ? to
                : (sprint.getEndDate() != null && !sprint.getEndDate().isAfter(today)
                        ? sprint.getEndDate()
                        : today);
        LocalDate effectiveFrom = from != null
                ? from
                : (sprint.getStartDate() != null ? sprint.getStartDate() : effectiveTo.minusDays(13));

        List<String> gaps = new ArrayList<>();
        if (!explicitRange && effectiveFrom.isAfter(today)) {
            return new BurndownResponse(
                    projectId,
                    sprintId,
                    UNIT_TASK_COUNT,
                    zone.getId(),
                    effectiveFrom,
                    effectiveTo,
                    new CoverageDto("NO_HISTORY", null, "TASK_ANALYTICS_HISTORY", List.of("SPRINT_NOT_STARTED")),
                    List.of());
        }
        if (effectiveFrom.isAfter(effectiveTo)) {
            throw new BusinessException(HttpStatus.BAD_REQUEST.value(),
                    "Invalid date range: 'from' must not be after 'to'");
        }
        if (effectiveTo.isAfter(today)) {
            throw new BusinessException(HttpStatus.BAD_REQUEST.value(),
                    "Invalid date range: future dates are not supported");
        }
        long inclusiveDays = ChronoUnit.DAYS.between(effectiveFrom, effectiveTo) + 1;
        if (inclusiveDays > MAX_BURNDOWN_DAYS) {
            if (!explicitRange) {
                effectiveFrom = effectiveTo.minusDays(MAX_BURNDOWN_DAYS - 1);
                inclusiveDays = MAX_BURNDOWN_DAYS;
                gaps.add("Default range clamped to last " + MAX_BURNDOWN_DAYS + " days ending " + effectiveTo);
            } else {
                throw new BusinessException(HttpStatus.BAD_REQUEST.value(),
                        "Invalid date range: maximum " + MAX_BURNDOWN_DAYS + " days allowed");
            }
        }

        Instant fromInclusive = effectiveFrom.atStartOfDay(zone).toInstant();
        Instant toExclusive = effectiveTo.plusDays(1).atStartOfDay(zone).toInstant();

        AnalyticsHistoryQuery.History history = query.history(projectId, fromInclusive, toExclusive);
        Instant availableSince = history.availableSince();
        List<AnalyticsHistoryQuery.TaskState> events = history.events().stream()
                .sorted(Comparator.comparing(AnalyticsHistoryQuery.TaskState::occurredAt)
                        .thenComparingLong(AnalyticsHistoryQuery.TaskState::id))
                .toList();

        List<BurndownDayDto> days = new ArrayList<>((int) inclusiveDays);
        Map<Long, AnalyticsHistoryQuery.TaskState> latestByTask = new HashMap<>();
        int eventIndex = 0;
        int coveredCount = 0;
        int uncoveredCount = 0;
        boolean midDayGap = false;
        LocalDate uncoveredStart = null;
        LocalDate uncoveredEnd = null;

        for (LocalDate day = effectiveFrom; !day.isAfter(effectiveTo); day = day.plusDays(1)) {
            Instant dayStart = day.atStartOfDay(zone).toInstant();
            Instant dayEnd = day.plusDays(1).atStartOfDay(zone).toInstant();

            while (eventIndex < events.size() && events.get(eventIndex).occurredAt().isBefore(dayEnd)) {
                AnalyticsHistoryQuery.TaskState event = events.get(eventIndex++);
                latestByTask.put(event.taskId(), event);
            }

            if (availableSince == null || !availableSince.isBefore(dayEnd)) {
                uncoveredCount++;
                if (uncoveredStart == null) {
                    uncoveredStart = day;
                }
                uncoveredEnd = day;
                days.add(new BurndownDayDto(day, null, null, null, null, null));
                continue;
            }

            if (uncoveredStart != null) {
                gaps.add(formatUncoveredGap(uncoveredStart, uncoveredEnd));
                uncoveredStart = null;
                uncoveredEnd = null;
            }
            if (availableSince.isAfter(dayStart)) {
                midDayGap = true;
                gaps.add("History collection began mid-day on " + day + " at " + availableSince);
            }

            int scopeTasks = 0;
            int acceptedDone = 0;
            int legacyDone = 0;
            int selfAttestedDone = 0;

            for (AnalyticsHistoryQuery.TaskState state : latestByTask.values()) {
                if (state.deleted() || !Objects.equals(state.sprintId(), sprintId)) {
                    continue;
                }
                scopeTasks++;
                if ("DONE".equals(state.status())) {
                    if (EvidenceStatus.INDEPENDENT_ACCEPTED.name().equals(state.evidenceStatus())) {
                        acceptedDone++;
                    } else if (EvidenceStatus.SELF_ATTESTED.name().equals(state.evidenceStatus())) {
                        selfAttestedDone++;
                    } else if (EvidenceStatus.LEGACY_UNVERIFIED.name().equals(state.evidenceStatus())) {
                        legacyDone++;
                    } else {
                        legacyDone++;
                    }
                }
            }
            int remaining = scopeTasks - acceptedDone;
            coveredCount++;
            days.add(new BurndownDayDto(day, scopeTasks, remaining, acceptedDone, legacyDone, selfAttestedDone));
        }

        if (uncoveredStart != null) {
            gaps.add(formatUncoveredGap(uncoveredStart, uncoveredEnd));
        }

        String coverageStatus;
        if (coveredCount == 0) {
            coverageStatus = "NO_HISTORY";
        } else if (uncoveredCount > 0 || midDayGap) {
            coverageStatus = "PARTIAL";
        } else {
            coverageStatus = "COMPLETE";
        }

        return new BurndownResponse(
                projectId,
                sprintId,
                UNIT_TASK_COUNT,
                zone.getId(),
                effectiveFrom,
                effectiveTo,
                new CoverageDto(coverageStatus, availableSince, "TASK_ANALYTICS_HISTORY", gaps),
                days);
    }

    @Transactional(readOnly = true)
    public VelocityResponse velocity(Long projectId, int limit, ZoneId zoneOverride, Long actorId) {
        security.validateMember(projectId, actorId);
        ProjectEntity project = security.requireProject(projectId);
        if (limit < 1 || limit > MAX_VELOCITY_SPRINTS) {
            throw new BusinessException(HttpStatus.BAD_REQUEST.value(),
                    "Velocity limit must be between 1 and " + MAX_VELOCITY_SPRINTS);
        }

        ZoneId zone = zoneOverride != null
                ? zoneOverride
                : TaskDatePolicy.effectiveProjectZone(project.getTimezoneId());

        AnalyticsHistoryQuery.VelocityData data = query.velocity(projectId, limit);
        if (data == null || data.closedSprints().isEmpty()) {
            return new VelocityResponse(
                    projectId,
                    UNIT_TASK_COUNT,
                    zone.getId(),
                    new CoverageDto("NO_HISTORY", null, "SPRINT_CLOSURE_SNAPSHOTS", List.of("NO_CLOSED_SPRINTS")),
                    List.of());
        }

        List<VelocitySprintDto> sprintDtos = new ArrayList<>(data.closedSprints().size());
        List<String> gaps = new ArrayList<>();
        int snapshotCovered = 0;
        int snapshotMissing = 0;
        Instant earliestSnapshot = null;

        for (AnalyticsHistoryQuery.ClosedSprintRow sprintRow : data.closedSprints()) {
            AnalyticsHistoryQuery.ClosureSnapshotRow snapshot = data.snapshotsBySprintId().get(sprintRow.sprintId());
            List<VelocityCorrectionDto> corrections = data.correctionsBySprintId()
                    .getOrDefault(sprintRow.sprintId(), List.of())
                    .stream()
                    .map(c -> new VelocityCorrectionDto(
                            c.id(), c.taskId(), c.correctionType(), c.reason(), c.occurredAt(), c.actorUserId()))
                    .toList();

            if (snapshot == null) {
                snapshotMissing++;
                gaps.add("Missing closure snapshot for sprint " + sprintRow.sprintId() + " (" + sprintRow.sprintName() + ")");
                sprintDtos.add(new VelocitySprintDto(
                        sprintRow.sprintId(),
                        sprintRow.sprintName(),
                        sprintRow.closedAt(),
                        null,
                        null,
                        null,
                        null,
                        null,
                        "MISSING_SNAPSHOT",
                        corrections));
                continue;
            }

            SnapshotCounts counts = parseClosureSnapshot(snapshot.snapshotPayloadJson());
            if (counts == null) {
                snapshotMissing++;
                gaps.add("Unreadable closure snapshot payload for sprint " + sprintRow.sprintId());
                sprintDtos.add(new VelocitySprintDto(
                        sprintRow.sprintId(),
                        sprintRow.sprintName(),
                        snapshot.closedAt(),
                        null,
                        null,
                        null,
                        snapshot.totalTasksAtClose(),
                        snapshot.carriedOverTotal(),
                        "INVALID_SNAPSHOT",
                        corrections));
                continue;
            }

            if (earliestSnapshot == null || snapshot.closedAt().isBefore(earliestSnapshot)) {
                earliestSnapshot = snapshot.closedAt();
            }

            snapshotCovered++;
            sprintDtos.add(new VelocitySprintDto(
                    sprintRow.sprintId(),
                    sprintRow.sprintName(),
                    snapshot.closedAt(),
                    counts.acceptedDone(),
                    counts.legacyDone(),
                    counts.selfAttestedDone(),
                    snapshot.totalTasksAtClose(),
                    snapshot.carriedOverTotal(),
                    "COMPLETE",
                    corrections));
        }

        String status;
        if (snapshotCovered == 0) {
            status = "NO_HISTORY";
        } else if (snapshotMissing > 0) {
            status = "PARTIAL";
        } else {
            status = "COMPLETE";
        }

        return new VelocityResponse(
                projectId,
                UNIT_TASK_COUNT,
                zone.getId(),
                new CoverageDto(status, earliestSnapshot, "SPRINT_CLOSURE_SNAPSHOTS", gaps),
                sprintDtos);
    }

    @Transactional(readOnly = true)
    public WorkloadResponse workload(Long projectId, Long actorId) {
        security.validateMember(projectId, actorId);
        security.requireProject(projectId);
        Instant asOf = clock.instant();
        List<MemberWorkloadDto> members = workloadPort.getMemberWorkloadForProject(projectId, actorId);
        AnalyticsHistoryQuery.UnassignedCounts unassigned = query.countUnassigned(projectId, asOf);
        int unassignedOpen = unassigned != null ? unassigned.openTasks() : 0;
        int unassignedOverdue = unassigned != null ? unassigned.overdueTasks() : 0;
        return new WorkloadResponse(
                projectId,
                asOf,
                "CURRENT_TASK_STATE",
                WORKLOAD_NOTE,
                unassignedOpen,
                unassignedOverdue,
                members != null ? members : List.of());
    }

    private record SnapshotCounts(int acceptedDone, int legacyDone, int selfAttestedDone) {
    }

    private static final java.util.Set<String> SUPPORTED_TASK_STATUSES =
            java.util.Set.of("TODO", "IN_PROGRESS", "REVIEW", "DONE");

    private SnapshotCounts parseClosureSnapshot(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonNode root = MAPPER.readTree(json);
            if (!root.isArray()) {
                return null;
            }
            int accepted = 0;
            int legacy = 0;
            int selfAttested = 0;
            for (JsonNode item : root) {
                if (item == null || !item.isObject()) {
                    return null;
                }
                JsonNode statusNode = item.get("status");
                JsonNode actionNode = item.get("closureAction");
                if (statusNode == null || !statusNode.isTextual()
                        || actionNode == null || !actionNode.isTextual()) {
                    return null;
                }
                String status = statusNode.asText();
                String closureAction = actionNode.asText();
                if (!SUPPORTED_TASK_STATUSES.contains(status)) {
                    return null;
                }
                if ("DONE".equals(status)) {
                    if (!"RETAINED_DONE".equals(closureAction)) {
                        return null;
                    }
                    JsonNode evidenceNode = item.get("completionEvidenceStatus");
                    if (evidenceNode == null || evidenceNode.isNull()) {
                        legacy++;
                    } else if (!evidenceNode.isTextual()) {
                        return null;
                    } else {
                        String evidence = evidenceNode.asText();
                        if (EvidenceStatus.INDEPENDENT_ACCEPTED.name().equals(evidence)) {
                            accepted++;
                        } else if (EvidenceStatus.SELF_ATTESTED.name().equals(evidence)) {
                            selfAttested++;
                        } else if (EvidenceStatus.LEGACY_UNVERIFIED.name().equals(evidence)) {
                            legacy++;
                        } else {
                            return null;
                        }
                    }
                } else if (!"CARRIED_OVER".equals(closureAction)) {
                    return null;
                }
            }
            return new SnapshotCounts(accepted, legacy, selfAttested);
        } catch (Exception ex) {
            return null;
        }
    }

    private String formatUncoveredGap(LocalDate start, LocalDate end) {
        return start.equals(end)
                ? "No history recorded for " + start
                : "No history recorded for " + start + ".." + end;
    }
}
