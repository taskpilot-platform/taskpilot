package com.taskpilot.projects.analytics;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Bounded, project-scoped bulk reads for P10.1 analytics (no per-day or N+1 queries). */
@Repository
public class AnalyticsHistoryQuery {

    private final JdbcTemplate jdbc;

    public AnalyticsHistoryQuery(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record TaskState(
            long id,
            long taskId,
            Long sprintId,
            String status,
            String evidenceStatus,
            boolean deleted,
            Instant occurredAt
    ) {
    }

    public record History(Instant availableSince, List<TaskState> events) {
    }

    public record ClosedSprintRow(Long sprintId, String sprintName, Instant closedAt) {
    }

    public record ClosureSnapshotRow(
            Long sprintId,
            Instant closedAt,
            int totalTasksAtClose,
            int carriedOverTotal,
            String snapshotPayloadJson
    ) {
    }

    public record CorrectionRow(
            Long id,
            Long sprintId,
            Long taskId,
            String correctionType,
            String reason,
            Instant occurredAt,
            Long actorUserId
    ) {
    }

    public record VelocityData(
            List<ClosedSprintRow> closedSprints,
            Map<Long, ClosureSnapshotRow> snapshotsBySprintId,
            Map<Long, List<CorrectionRow>> correctionsBySprintId
    ) {
    }

    public record UnassignedCounts(int openTasks, int overdueTasks) {
    }

    public History history(Long projectId, Instant fromInclusive, Instant toExclusive) {
        List<Timestamp> epochs = jdbc.query(
                "SELECT started_at FROM public.project_analytics_history_epoch WHERE id = 1",
                (rs, rowNum) -> rs.getTimestamp(1));
        Instant availableSince = epochs.isEmpty() || epochs.getFirst() == null
                ? null
                : epochs.getFirst().toInstant();

        Timestamp fromTs = Timestamp.from(fromInclusive);
        Timestamp toTs = Timestamp.from(toExclusive);
        List<TaskState> events = jdbc.query("""
                WITH latest_before AS (
                    SELECT DISTINCT ON (task_id)
                        id, task_id, sprint_id, status, evidence_status, deleted, occurred_at
                    FROM public.task_analytics_history
                    WHERE project_id = ? AND occurred_at < ?
                    ORDER BY task_id, occurred_at DESC, id DESC
                ),
                in_range AS (
                    SELECT id, task_id, sprint_id, status, evidence_status, deleted, occurred_at
                    FROM public.task_analytics_history
                    WHERE project_id = ? AND occurred_at >= ? AND occurred_at < ?
                )
                SELECT id, task_id, sprint_id, status, evidence_status, deleted, occurred_at FROM latest_before
                UNION ALL
                SELECT id, task_id, sprint_id, status, evidence_status, deleted, occurred_at FROM in_range
                ORDER BY occurred_at ASC, id ASC
                """,
                (rs, rowNum) -> new TaskState(
                        rs.getLong("id"),
                        rs.getLong("task_id"),
                        rs.getObject("sprint_id", Long.class),
                        rs.getString("status"),
                        rs.getString("evidence_status"),
                        rs.getBoolean("deleted"),
                        rs.getTimestamp("occurred_at").toInstant()),
                projectId, fromTs, projectId, fromTs, toTs);
        return new History(availableSince, events);
    }

    public VelocityData velocity(Long projectId, int limit) {
        List<ClosedSprintRow> closed = new ArrayList<>(jdbc.query("""
                SELECT id, name, completed_at
                FROM public.sprints
                WHERE project_id = ? AND status = 'COMPLETED'
                ORDER BY completed_at DESC NULLS LAST, id DESC
                LIMIT ?
                """,
                (rs, rowNum) -> {
                    Timestamp completedAt = rs.getTimestamp("completed_at");
                    return new ClosedSprintRow(
                            rs.getLong("id"),
                            rs.getString("name"),
                            completedAt == null ? null : completedAt.toInstant());
                },
                projectId, limit));
        if (closed.isEmpty()) {
            return new VelocityData(List.of(), Map.of(), Map.of());
        }
        Collections.reverse(closed);

        List<Long> sprintIds = closed.stream().map(ClosedSprintRow::sprintId).toList();
        String placeholders = sprintIds.stream().map(id -> "?").collect(Collectors.joining(","));

        List<Object> params = new ArrayList<>(sprintIds.size() + 1);
        params.add(projectId);
        params.addAll(sprintIds);

        Map<Long, ClosureSnapshotRow> snapshots = new LinkedHashMap<>();
        jdbc.query(
                """
                SELECT sprint_id, closed_at, total_tasks_at_close, carried_over_total, snapshot_payload_json
                FROM public.sprint_closure_snapshots
                WHERE project_id = ? AND sprint_id IN (%s)
                """.formatted(placeholders),
                rs -> {
                    long sprintId = rs.getLong("sprint_id");
                    snapshots.put(sprintId, new ClosureSnapshotRow(
                            sprintId,
                            rs.getTimestamp("closed_at").toInstant(),
                            rs.getInt("total_tasks_at_close"),
                            rs.getInt("carried_over_total"),
                            rs.getString("snapshot_payload_json")));
                },
                params.toArray());

        Map<Long, List<CorrectionRow>> corrections = new LinkedHashMap<>();
        jdbc.query(
                """
                SELECT id, sprint_id, task_id, correction_type, reason, occurred_at, actor_user_id
                FROM public.sprint_closure_corrections
                WHERE project_id = ? AND sprint_id IN (%s)
                ORDER BY occurred_at ASC, id ASC
                """.formatted(placeholders),
                rs -> {
                    CorrectionRow row = new CorrectionRow(
                            rs.getLong("id"),
                            rs.getLong("sprint_id"),
                            rs.getObject("task_id", Long.class),
                            rs.getString("correction_type"),
                            rs.getString("reason"),
                            rs.getTimestamp("occurred_at").toInstant(),
                            rs.getLong("actor_user_id"));
                    corrections.computeIfAbsent(row.sprintId(), k -> new ArrayList<>()).add(row);
                },
                params.toArray());

        return new VelocityData(closed, snapshots, corrections);
    }

    public UnassignedCounts countUnassigned(Long projectId, Instant now) {
        Timestamp nowTs = Timestamp.from(now);
        List<UnassignedCounts> rows = jdbc.query("""
                SELECT
                    COUNT(*) FILTER (WHERE status <> 'DONE') AS open_tasks,
                    COUNT(*) FILTER (WHERE status <> 'DONE' AND due_date IS NOT NULL AND due_date < ?) AS overdue_tasks
                FROM public.tasks
                WHERE project_id = ? AND deleted_at IS NULL AND assignee_id IS NULL
                """,
                (rs, rowNum) -> new UnassignedCounts(rs.getInt("open_tasks"), rs.getInt("overdue_tasks")),
                nowTs, projectId);
        return rows.isEmpty() ? new UnassignedCounts(0, 0) : rows.getFirst();
    }
}
