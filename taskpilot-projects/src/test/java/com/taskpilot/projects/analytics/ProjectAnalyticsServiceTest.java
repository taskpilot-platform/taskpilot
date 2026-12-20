package com.taskpilot.projects.analytics;

import com.taskpilot.contracts.aiquery.port.out.MemberAnalyticsPort;
import com.taskpilot.projects.common.entity.ProjectEntity;
import com.taskpilot.projects.common.entity.SprintEntity;
import com.taskpilot.projects.common.repository.SprintRepository;
import com.taskpilot.projects.common.service.ProjectSecurityService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ProjectAnalyticsServiceTest {
    final ProjectSecurityService security = mock(ProjectSecurityService.class);
    final SprintRepository sprints = mock(SprintRepository.class);
    final AnalyticsHistoryQuery query = mock(AnalyticsHistoryQuery.class);
    final MemberAnalyticsPort workload = mock(MemberAnalyticsPort.class);
    ProjectAnalyticsService service;
    @BeforeEach void setup() {
        service = new ProjectAnalyticsService(security, sprints, query, workload,
                Optional.of(Clock.fixed(Instant.parse("2026-12-20T12:00:00Z"), ZoneOffset.UTC)));
        when(security.requireProject(1L)).thenReturn(ProjectEntity.builder().id(1L).timezoneId("UTC").build());
        when(sprints.findById(10L)).thenReturn(Optional.of(SprintEntity.builder().id(10L).projectId(1L)
                .startDate(LocalDate.parse("2026-12-17")).endDate(LocalDate.parse("2026-12-20")).build()));
    }
    AnalyticsHistoryQuery.TaskState state(long id, long task, Long sprint, String status, String evidence, boolean deleted, String time) {
        return new AnalyticsHistoryQuery.TaskState(id, task, sprint, status, evidence, deleted, Instant.parse(time));
    }
    @Test void reconstructsAcceptanceReopenAndDeletionWithoutUsingCurrentTaskStatus() {
        when(query.history(eq(1L), any(), any())).thenReturn(new AnalyticsHistoryQuery.History(Instant.parse("2026-12-17T00:00:00Z"), List.of(
                state(1,1,10L,"TODO",null,false,"2026-12-17T09:00:00Z"),
                state(2,2,10L,"TODO",null,false,"2026-12-17T09:00:00Z"),
                state(3,1,10L,"DONE","INDEPENDENT_ACCEPTED",false,"2026-12-18T09:00:00Z"),
                state(4,2,10L,"TODO",null,true,"2026-12-18T10:00:00Z"),
                state(5,1,10L,"REVIEW",null,false,"2026-12-19T09:00:00Z"))));
        var response = service.burndown(1L,10L,LocalDate.parse("2026-12-17"),LocalDate.parse("2026-12-19"),null,2L);
        assertThat(response.unit()).isEqualTo("TASK_COUNT");
        assertThat(response.coverage().status()).isEqualTo("COMPLETE");
        assertThat(response.days()).extracting(day -> day.remainingTasks()).containsExactly(2,0,1);
        assertThat(response.days()).extracting(day -> day.acceptedDoneTasks()).containsExactly(0,1,0);
        assertThat(response.days()).extracting(day -> day.scopeTasks()).containsExactly(2,1,1);
    }
    @Test void returnsNullBeforeCollectionAndKeepsLegacyAndSelfAttestedSeparate() {
        when(query.history(eq(1L), any(), any())).thenReturn(new AnalyticsHistoryQuery.History(Instant.parse("2026-12-18T12:00:00Z"), List.of(
                state(1,1,10L,"DONE","LEGACY_UNVERIFIED",false,"2026-12-18T12:00:00Z"),
                state(2,2,10L,"DONE","SELF_ATTESTED",false,"2026-12-18T12:00:00Z"))));
        var response = service.burndown(1L,10L,LocalDate.parse("2026-12-17"),LocalDate.parse("2026-12-19"),null,2L);
        assertThat(response.coverage().status()).isEqualTo("PARTIAL");
        assertThat(response.days().getFirst().remainingTasks()).isNull();
        assertThat(response.days().getLast().acceptedDoneTasks()).isZero();
        assertThat(response.days().getLast().legacyDoneTasks()).isEqualTo(1);
        assertThat(response.days().getLast().selfAttestedDoneTasks()).isEqualTo(1);
    }
    @Test void authorizationRunsBeforeAnyAnalyticsReadAndScopeCannotCrossProjects() {
        doThrow(new IllegalStateException("denied")).when(security).validateMember(1L,99L);
        assertThatThrownBy(() -> service.workload(1L,99L)).hasMessage("denied");
        verifyNoInteractions(query, workload);
        when(sprints.findById(10L)).thenReturn(Optional.of(SprintEntity.builder().id(10L).projectId(9L).build()));
        assertThatThrownBy(() -> service.burndown(1L,10L,null,null,null,2L)).hasMessageContaining("Sprint");
        verifyNoInteractions(query);
    }
    @Test void rejectsUnboundedReversedAndFutureRangesAndVelocityLimits() {
        assertThatThrownBy(() -> service.burndown(1L,10L,LocalDate.parse("2026-01-01"),LocalDate.parse("2026-12-20"),null,2L)).hasMessageContaining("90");
        assertThatThrownBy(() -> service.burndown(1L,10L,LocalDate.parse("2026-12-20"),LocalDate.parse("2026-12-19"),null,2L)).hasMessageContaining("range");
        assertThatThrownBy(() -> service.burndown(1L,10L,LocalDate.parse("2026-12-20"),LocalDate.parse("2026-12-21"),null,2L)).hasMessageContaining("future");
        assertThatThrownBy(() -> service.velocity(1L,13,null,2L)).hasMessageContaining("12");
        verifyNoInteractions(query);
    }
    @Test void scopeMovesAndZoneBoundariesAreCountedAtTheActualInstant() {
        when(query.history(eq(1L), any(), any())).thenReturn(new AnalyticsHistoryQuery.History(Instant.parse("2026-12-16T00:00:00Z"),List.of(
                state(1,1,10L,"TODO",null,false,"2026-12-17T01:00:00Z"),
                state(2,1,11L,"TODO",null,false,"2026-12-18T00:30:00Z"))));
        var response = service.burndown(1L,10L,LocalDate.parse("2026-12-16"),LocalDate.parse("2026-12-18"),ZoneId.of("America/New_York"),2L);
        assertThat(response.zone()).isEqualTo("America/New_York");
        assertThat(response.days()).extracting(day -> day.scopeTasks()).containsExactly(1,0,0);
    }
}
