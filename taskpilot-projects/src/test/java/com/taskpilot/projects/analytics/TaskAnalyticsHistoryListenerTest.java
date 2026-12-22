package com.taskpilot.projects.analytics;

import com.taskpilot.projects.analytics.history.TaskAnalyticsHistoryListener;
import com.taskpilot.projects.common.entity.TaskEntity;
import com.taskpilot.projects.common.enums.TaskStatus;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TaskAnalyticsHistoryListenerTest {
    @Test
    void recordsCreationStatusScopeAndDeletionButSkipsUnchangedWrites() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        var listener = new TaskAnalyticsHistoryListener(jdbc, Optional.of(Clock.fixed(Instant.parse("2026-12-20T10:00:00Z"), ZoneOffset.UTC)));
        TaskEntity task = TaskEntity.builder().id(40L).projectId(2L).sprintId(3L).title("Task").build();
        listener.afterWrite(task);
        listener.afterWrite(task);
        verify(jdbc, times(1)).update(anyString(), any(Object[].class));
        task.setVersion(1L);
        task.setStatus(TaskStatus.REVIEW);
        listener.afterWrite(task);
        task.setVersion(2L);
        task.setSprintId(4L);
        listener.afterWrite(task);
        listener.beforeDelete(task);
        verify(jdbc, times(4)).update(anyString(), any(Object[].class));
    }

    @Test
    void loadedUnchangedTaskDoesNotInventAnEventAndMetadataUpdatesDoNotChangeCounts() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        var listener = new TaskAnalyticsHistoryListener(jdbc, Optional.empty());
        TaskEntity task = TaskEntity.builder().id(41L).projectId(2L).title("Before").build();
        listener.afterLoad(task);
        task.setTitle("After");
        task.setVersion(1L);
        listener.afterWrite(task);
        verifyNoInteractions(jdbc);
    }
}
