package com.taskpilot.projects.analytics.history;

import com.taskpilot.projects.common.entity.TaskEntity;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.PostUpdate;
import jakarta.persistence.PreRemove;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.Optional;

/** Same-transaction task observations. JDBC avoids recursively flushing the JPA session. */
@Component
public class TaskAnalyticsHistoryListener {
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public TaskAnalyticsHistoryListener(JdbcTemplate jdbc, Optional<Clock> clock) {
        this.jdbc = jdbc;
        this.clock = clock.orElseGet(Clock::systemUTC);
    }

    @PostLoad
    public void afterLoad(TaskEntity task) {
        task.setAnalyticsObservedState(state(task));
    }

    @PostPersist
    @PostUpdate
    public void afterWrite(TaskEntity task) {
        String next = state(task);
        if (task.getProjectId() != null && !next.equals(task.getAnalyticsObservedState())) {
            record(task, "WRITE", task.isDeleted());
        }
        task.setAnalyticsObservedState(next);
    }

    @PreRemove
    public void beforeDelete(TaskEntity task) {
        if (task.getProjectId() != null) record(task, "DELETE", true);
    }

    private void record(TaskEntity task, String kind, boolean deleted) {
        jdbc.update("""
                INSERT INTO public.task_analytics_history
                (project_id,task_id,task_version,sprint_id,status,evidence_status,deleted,event_kind,occurred_at)
                VALUES (?,?,?,?,?,?,?,?,?) ON CONFLICT (task_id,task_version,event_kind) DO NOTHING
                """, task.getProjectId(), task.getId(), task.effectiveVersion(), task.getSprintId(),
                task.getStatus().name(), task.getCompletionEvidenceStatus() == null ? null : task.getCompletionEvidenceStatus().name(),
                deleted, kind, Timestamp.from(clock.instant()));
    }

    private String state(TaskEntity task) {
        return task.getProjectId() + ":" + task.getSprintId() + ":" + task.getStatus() + ":"
                + task.getCompletionEvidenceStatus() + ":" + task.isDeleted();
    }
}
