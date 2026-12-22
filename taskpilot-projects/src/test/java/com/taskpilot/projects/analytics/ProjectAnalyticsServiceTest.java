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
        assertThatThrownBy(() -> service.burndown(1L,10L,null,null,null,2L)).hasMessage("Sprint not found");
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
    @Test void handlesVelocitySnapshotsCorrectionsMissingSnapshotsAndEmptyProject() {
        when(query.velocity(1L, 12)).thenReturn(new AnalyticsHistoryQuery.VelocityData(
                List.of(
                        new AnalyticsHistoryQuery.ClosedSprintRow(11L, "Legacy Sprint", Instant.parse("2026-12-01T10:00:00Z")),
                        new AnalyticsHistoryQuery.ClosedSprintRow(12L, "Snapshotted Sprint", Instant.parse("2026-12-10T10:00:00Z"))
                ),
                Map.of(12L, new AnalyticsHistoryQuery.ClosureSnapshotRow(
                        12L, Instant.parse("2026-12-10T10:00:00Z"), 4, 1,
                        """
                        [
                          {"taskId":1,"status":"DONE","completionEvidenceStatus":"INDEPENDENT_ACCEPTED","closureAction":"RETAINED_DONE"},
                          {"taskId":2,"status":"DONE","completionEvidenceStatus":"LEGACY_UNVERIFIED","closureAction":"RETAINED_DONE"},
                          {"taskId":3,"status":"DONE","completionEvidenceStatus":"SELF_ATTESTED","closureAction":"RETAINED_DONE"},
                          {"taskId":4,"status":"REVIEW","completionEvidenceStatus":null,"closureAction":"CARRIED_OVER"}
                        ]
                        """)),
                Map.of(12L, List.of(new AnalyticsHistoryQuery.CorrectionRow(
                        77L, 12L, 1L, "AUDITED_CORRECTION", "Customer reported bug",
                        Instant.parse("2026-12-12T08:00:00Z"), 2L)))
        ));
        var res = service.velocity(1L, 12, null, 2L);
        assertThat(res.unit()).isEqualTo("TASK_COUNT");
        assertThat(res.coverage().status()).isEqualTo("PARTIAL");
        assertThat(res.sprints()).hasSize(2);
        assertThat(res.sprints().getFirst().coverageStatus()).isEqualTo("MISSING_SNAPSHOT");
        assertThat(res.sprints().getFirst().acceptedDoneTasks()).isNull();
        assertThat(res.sprints().getLast().acceptedDoneTasks()).isEqualTo(1);
        assertThat(res.sprints().getLast().legacyDoneTasks()).isEqualTo(1);
        assertThat(res.sprints().getLast().selfAttestedDoneTasks()).isEqualTo(1);
        assertThat(res.sprints().getLast().carriedOverTotal()).isEqualTo(1);
        assertThat(res.sprints().getLast().corrections()).hasSize(1);
        assertThat(res.sprints().getLast().corrections().getFirst().correctionType()).isEqualTo("AUDITED_CORRECTION");

        when(query.velocity(1L, 5)).thenReturn(new AnalyticsHistoryQuery.VelocityData(List.of(), Map.of(), Map.of()));
        var empty = service.velocity(1L, 5, null, 2L);
        assertThat(empty.coverage().status()).isEqualTo("NO_HISTORY");
        assertThat(empty.sprints()).isEmpty();
    }
    @Test void dstSpringForwardBoundaryUsesExactLocalMidnight() {
        ZoneId ny = ZoneId.of("America/New_York");
        // 2026-03-08 is US spring-forward (23-hour day; EST -05:00 -> EDT -04:00 at 07:00Z).
        // 2026-03-09T03:30:00Z is 2026-03-08 23:30 EDT (still March 8!).
        // 2026-03-09T04:30:00Z is 2026-03-09 00:30 EDT (already March 9!).
        when(query.history(eq(1L), any(), any())).thenReturn(new AnalyticsHistoryQuery.History(
                Instant.parse("2026-03-07T00:00:00Z"),
                List.of(
                        state(1, 1, 10L, "TODO", null, false, "2026-03-08T06:00:00Z"),
                        state(2, 1, 10L, "DONE", "INDEPENDENT_ACCEPTED", false, "2026-03-09T03:30:00Z"),
                        state(3, 2, 10L, "TODO", null, false, "2026-03-09T04:30:00Z")
                )));
        var response = service.burndown(1L, 10L, LocalDate.parse("2026-03-08"), LocalDate.parse("2026-03-09"), ny, 2L);
        assertThat(response.days()).extracting(d -> d.acceptedDoneTasks()).containsExactly(1, 1);
        assertThat(response.days()).extracting(d -> d.scopeTasks()).containsExactly(1, 2);
        assertThat(response.days()).extracting(d -> d.remainingTasks()).containsExactly(0, 1);
    }
    @Test void rejectsLimitZeroAndReturnsNoHistoryWhenAllDaysPrecedeCollection() {
        assertThatThrownBy(() -> service.velocity(1L, 0, null, 2L)).hasMessageContaining("12");
        when(query.history(eq(1L), any(), any())).thenReturn(new AnalyticsHistoryQuery.History(
                Instant.parse("2026-12-20T00:00:00Z"), List.of()));
        var res = service.burndown(1L, 10L, LocalDate.parse("2026-12-17"), LocalDate.parse("2026-12-19"), null, 2L);
        assertThat(res.coverage().status()).isEqualTo("NO_HISTORY");
        assertThat(res.days()).allMatch(d -> d.scopeTasks() == null && d.remainingTasks() == null);
    }
    @Test void defaultsOldSprintWithoutStartDateAndClampsOverNinetyDaysWithoutExplicitRange() {
        when(sprints.findById(20L)).thenReturn(Optional.of(SprintEntity.builder()
                .id(20L).projectId(1L).startDate(null).endDate(LocalDate.parse("2026-10-15")).build()));
        when(query.history(eq(1L), any(), any())).thenReturn(new AnalyticsHistoryQuery.History(
                Instant.parse("2026-10-01T00:00:00Z"), List.of()));
        var oldRes = service.burndown(1L, 20L, null, null, null, 2L);
        assertThat(oldRes.from()).isEqualTo(LocalDate.parse("2026-10-02"));
        assertThat(oldRes.to()).isEqualTo(LocalDate.parse("2026-10-15"));
        assertThat(oldRes.days()).hasSize(14);

        when(sprints.findById(21L)).thenReturn(Optional.of(SprintEntity.builder()
                .id(21L).projectId(1L)
                .startDate(LocalDate.parse("2026-01-01"))
                .endDate(LocalDate.parse("2026-12-20")).build()));
        var longRes = service.burndown(1L, 21L, null, null, null, 2L);
        assertThat(longRes.days()).hasSize(90);
        assertThat(longRes.to()).isEqualTo(LocalDate.parse("2026-12-20"));
        assertThat(longRes.from()).isEqualTo(LocalDate.parse("2026-09-22"));
        assertThat(longRes.coverage().gaps()).anyMatch(g -> g.contains("clamped"));
    }
    @Test void midDayCollectionStartMarksCoveragePartial() {
        when(query.history(eq(1L), any(), any())).thenReturn(new AnalyticsHistoryQuery.History(
                Instant.parse("2026-12-17T12:00:00Z"), List.of()));
        var res = service.burndown(1L, 10L, LocalDate.parse("2026-12-17"), LocalDate.parse("2026-12-19"), null, 2L);
        assertThat(res.coverage().status()).isEqualTo("PARTIAL");
        assertThat(res.coverage().gaps()).anyMatch(g -> g.contains("mid-day"));
    }
    @Test void rejectsMalformedOrUnsupportedClosureSnapshotElementsWithoutZeroCounts() {
        List<String> invalidPayloads = List.of(
                "[null]",
                "[{}]",
                "[{\"taskId\":1,\"status\":\"BLOCKED\",\"closureAction\":\"CARRIED_OVER\"}]",
                "[{\"taskId\":1,\"status\":\"DONE\",\"closureAction\":\"CARRIED_OVER\",\"completionEvidenceStatus\":\"INDEPENDENT_ACCEPTED\"}]",
                "[{\"taskId\":1,\"status\":\"TODO\",\"closureAction\":\"RETAINED_DONE\"}]",
                "[{\"taskId\":1,\"status\":\"DONE\",\"closureAction\":\"UNKNOWN\"}]",
                "[{\"taskId\":1,\"status\":\"DONE\",\"closureAction\":\"RETAINED_DONE\",\"completionEvidenceStatus\":\"BOGUS\"}]",
                "[{\"taskId\":1,\"status\":\"DONE\",\"closureAction\":\"RETAINED_DONE\",\"completionEvidenceStatus\":123}]"
        );
        for (int i = 0; i < invalidPayloads.size(); i++) {
            String payload = invalidPayloads.get(i);
            long sprintId = 100L + i;
            Instant invalidClosedAt = Instant.parse("2026-11-01T10:00:00Z");
            Instant validClosedAt = Instant.parse("2026-12-01T10:00:00Z");
            when(query.velocity(1L, 12)).thenReturn(new AnalyticsHistoryQuery.VelocityData(
                    List.of(
                            new AnalyticsHistoryQuery.ClosedSprintRow(sprintId, "Corrupt Sprint", invalidClosedAt),
                            new AnalyticsHistoryQuery.ClosedSprintRow(200L, "Legacy Null Evidence Sprint", validClosedAt)
                    ),
                    Map.of(
                            sprintId, new AnalyticsHistoryQuery.ClosureSnapshotRow(sprintId, invalidClosedAt, 7, 2, payload),
                            200L, new AnalyticsHistoryQuery.ClosureSnapshotRow(
                                    200L, validClosedAt, 1, 0,
                                    "[{\"taskId\":9,\"status\":\"DONE\",\"closureAction\":\"RETAINED_DONE\",\"completionEvidenceStatus\":null}]")
                    ),
                    Map.of()
            ));
            var res = service.velocity(1L, 12, null, 2L);
            assertThat(res.coverage().status()).as("payload=%s", payload).isEqualTo("PARTIAL");
            assertThat(res.coverage().availableSince()).as("invalid snapshot must not shift availableSince for payload=%s", payload).isEqualTo(validClosedAt);
            var bad = res.sprints().getFirst();
            assertThat(bad.coverageStatus()).as("payload=%s", payload).isEqualTo("INVALID_SNAPSHOT");
            assertThat(bad.acceptedDoneTasks()).as("payload=%s", payload).isNull();
            assertThat(bad.legacyDoneTasks()).as("payload=%s", payload).isNull();
            assertThat(bad.selfAttestedDoneTasks()).as("payload=%s", payload).isNull();
            var legacyNull = res.sprints().getLast();
            assertThat(legacyNull.coverageStatus()).isEqualTo("COMPLETE");
            assertThat(legacyNull.legacyDoneTasks()).isEqualTo(1);
            assertThat(legacyNull.acceptedDoneTasks()).isZero();
        }
    }
}
