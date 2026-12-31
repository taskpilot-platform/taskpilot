package com.taskpilot.app.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.taskpilot.app.TaskPilotApplication;
import com.taskpilot.app.migration.MigrationDatabaseConfiguration;
import com.taskpilot.contracts.task.EvidenceStatus;
import com.taskpilot.infrastructure.notification.OneSignalService;
import com.taskpilot.infrastructure.storage.StorageService;
import com.taskpilot.projects.common.entity.ProjectEntity;
import com.taskpilot.projects.common.entity.ProjectMemberEntity;
import com.taskpilot.projects.common.entity.SprintEntity;
import com.taskpilot.projects.common.entity.TaskEntity;
import com.taskpilot.projects.common.enums.MemberRole;
import com.taskpilot.projects.common.enums.SprintStatus;
import com.taskpilot.projects.common.enums.TaskStatus;
import com.taskpilot.projects.common.repository.ProjectMemberRepository;
import com.taskpilot.projects.common.repository.ProjectRepository;
import com.taskpilot.projects.common.repository.SprintRepository;
import com.taskpilot.projects.common.repository.TaskRepository;
import com.taskpilot.projects.projects.service.ProjectServiceImpl;
import com.taskpilot.projects.sprints.dto.CompleteSprintRequest;
import com.taskpilot.projects.sprints.service.SprintService;
import com.taskpilot.users.common.entity.UserEntity;
import com.taskpilot.users.common.enums.AccountLifecycle;
import com.taskpilot.users.common.enums.UserRole;
import com.taskpilot.users.common.enums.UserStatus;
import com.taskpilot.users.common.repository.UserRepository;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

@Testcontainers
class AnalyticsHistoryIntegrationTest {

    private static final String TEST_JWT_SECRET =
            "p10-analytics-history-test-secret-0123456789abcdef0123456789abcdef";
    private static final Instant PRE_MIGRATION_CREATED_AT = Instant.parse("2026-12-01T08:00:00Z");
    private static final Instant START_TIME = Instant.parse("2026-12-20T09:00:00Z");

    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg17").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("taskpilot")
            .withUsername("test")
            .withPassword("test")
            .withStartupTimeout(Duration.ofSeconds(90));

    private static ConfigurableApplicationContext context;
    private static MutableClock testClock;
    private static JdbcTemplate jdbc;
    private static ProjectRepository projectRepository;
    private static ProjectMemberRepository memberRepository;
    private static SprintRepository sprintRepository;
    private static TaskRepository taskRepository;
    private static UserRepository userRepository;
    private static SprintService sprintService;
    private static ProjectServiceImpl projectService;
    private static TransactionTemplate txTemplate;
    private static Instant upgradeEpochStartedAt;
    private static long upgradedProjectId;
    private static long upgradedTaskId;

    @BeforeAll
    static void startAppAfterUpgradeFromV53ToV54() throws Exception {
        try (Connection c = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement s = c.createStatement()) {
            s.execute("DO $$ BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'anon') THEN CREATE ROLE anon NOLOGIN; END IF; END $$;");
            s.execute("DO $$ BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'authenticated') THEN CREATE ROLE authenticated NOLOGIN; END IF; END $$;");
            s.execute("ALTER DEFAULT PRIVILEGES GRANT ALL ON TABLES TO anon, authenticated");
        }

        // Upgrade test: migrate to V53 first, seed a pre-existing task, then migrate to V54.
        Flyway v53 = MigrationDatabaseConfiguration.configure(
                Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()))
                .target("53")
                .load();
        assertThat(v53.migrate().migrationsExecuted).isGreaterThanOrEqualTo(12);

        try (Connection c = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement s = c.createStatement()) {
            var rsProj = s.executeQuery("""
                    INSERT INTO public.projects (name, status, workflow_mode, timezone_id)
                    VALUES ('Pre-V54 Project', 'ACTIVE', 'SCRUM', 'Asia/Ho_Chi_Minh')
                    RETURNING id
                    """);
            rsProj.next();
            upgradedProjectId = rsProj.getLong(1);
            var rsSprint = s.executeQuery(
                    "INSERT INTO public.sprints (project_id, name, status) VALUES (" + upgradedProjectId + ", 'Old Sprint', 'ACTIVE') RETURNING id");
            rsSprint.next();
            long sprintId = rsSprint.getLong(1);
            try (var ps = c.prepareStatement("""
                    INSERT INTO public.tasks (project_id, sprint_id, title, status, completion_evidence_status, created_at, version)
                    VALUES (?, ?, 'Pre-V54 Legacy Task', 'DONE', 'LEGACY_UNVERIFIED', ?, 3)
                    RETURNING id
                    """)) {
                ps.setLong(1, upgradedProjectId);
                ps.setLong(2, sprintId);
                ps.setTimestamp(3, Timestamp.from(PRE_MIGRATION_CREATED_AT));
                var rsTask = ps.executeQuery();
                rsTask.next();
                upgradedTaskId = rsTask.getLong(1);
            }
        }

        Flyway v54 = MigrationDatabaseConfiguration.configure(
                Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()))
                .target("54")
                .load();
        assertThat(v54.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(v54.validateWithResult().validationSuccessful).isTrue();

        try (Connection c = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement s = c.createStatement()) {
            var rsEpoch = s.executeQuery("SELECT started_at FROM public.project_analytics_history_epoch WHERE id = 1");
            rsEpoch.next();
            upgradeEpochStartedAt = rsEpoch.getTimestamp(1).toInstant();
        }

        Flyway latest = MigrationDatabaseConfiguration.configure(
                Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()))
                .load();
        latest.migrate();
        assertThat(latest.validateWithResult().validationSuccessful).isTrue();

        context = new SpringApplicationBuilder(TaskPilotApplication.class, AnalyticsHistoryTestConfig.class)
                .run(appArgs());
        ((WebServerApplicationContext) context).getWebServer().getPort();

        testClock = context.getBean(MutableClock.class);
        jdbc = context.getBean(JdbcTemplate.class);
        projectRepository = context.getBean(ProjectRepository.class);
        memberRepository = context.getBean(ProjectMemberRepository.class);
        sprintRepository = context.getBean(SprintRepository.class);
        taskRepository = context.getBean(TaskRepository.class);
        userRepository = context.getBean(UserRepository.class);
        sprintService = context.getBean(SprintService.class);
        projectService = context.getBean(ProjectServiceImpl.class);
        txTemplate = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
    }

    @AfterAll
    static void stopApp() {
        if (context != null) {
            context.close();
        }
    }

    @BeforeEach
    void resetClock() {
        testClock.setInstant(START_TIME);
    }

    @Test
    void upgradeV53ToV54CreatesTruthfulMigrationTimeBaselineAndEnforcesRls() {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT project_id, task_id, task_version, status, evidence_status, deleted, event_kind, occurred_at
                FROM public.task_analytics_history
                WHERE project_id = ? AND task_id = ?
                """, upgradedProjectId, upgradedTaskId);
        assertThat(rows).hasSize(1);
        Map<String, Object> baseline = rows.getFirst();
        assertThat(baseline.get("event_kind")).isEqualTo("BASELINE");
        assertThat(baseline.get("task_version")).isEqualTo(3L);
        assertThat(baseline.get("status")).isEqualTo("DONE");
        assertThat(baseline.get("evidence_status")).isEqualTo("LEGACY_UNVERIFIED");
        assertThat(baseline.get("deleted")).isEqualTo(false);
        Instant occurredAt = ((Timestamp) baseline.get("occurred_at")).toInstant();
        assertThat(occurredAt).isEqualTo(upgradeEpochStartedAt);
        assertThat(occurredAt).isAfter(PRE_MIGRATION_CREATED_AT);

        // Effective RLS enforcement under Supabase-style default grants (matches V44..V53 convention).
        assertThat(jdbc.queryForObject("""
                SELECT c.relrowsecurity FROM pg_class c
                JOIN pg_namespace n ON n.oid = c.relnamespace
                WHERE n.nspname = 'public' AND c.relname = 'task_analytics_history'
                """, Boolean.class)).isTrue();
        assertThat(jdbc.queryForObject("""
                SELECT c.relrowsecurity FROM pg_class c
                JOIN pg_namespace n ON n.oid = c.relnamespace
                WHERE n.nspname = 'public' AND c.relname = 'project_analytics_history_epoch'
                """, Boolean.class)).isTrue();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM pg_policies WHERE schemaname = 'public' AND tablename = 'task_analytics_history' AND policyname = 'deny_all_task_analytics_history'",
                Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM pg_policies WHERE schemaname = 'public' AND tablename = 'project_analytics_history_epoch' AND policyname = 'deny_all_project_analytics_epoch'",
                Integer.class)).isEqualTo(1);

        txTemplate.executeWithoutResult(status -> {
            jdbc.execute("SET LOCAL ROLE anon");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM public.task_analytics_history", Integer.class))
                    .isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM public.project_analytics_history_epoch", Integer.class))
                    .isZero();
            status.setRollbackOnly();
        });
        assertThatThrownBy(() -> txTemplate.executeWithoutResult(status -> {
            jdbc.execute("SET LOCAL ROLE authenticated");
            jdbc.update("""
                    INSERT INTO public.task_analytics_history
                    (project_id, task_id, task_version, sprint_id, status, evidence_status, deleted, event_kind, occurred_at)
                    VALUES (?, ?, 99, NULL, 'TODO', NULL, false, 'WRITE', NOW())
                    """, upgradedProjectId, upgradedTaskId);
        })).hasStackTraceContaining("row-level security");
    }

    @Test
    void springInjectedListenerCapturesFullLifecycleSkipsMetadataAndRollsBackCleanly() {
        UserEntity manager = createUser("manager");
        ProjectEntity project = createProject("Analytics History Lifecycle");
        addMember(project.getId(), manager.getId(), MemberRole.MANAGER);

        SprintEntity sprint1 = createSprint(project.getId(), "Sprint 1", SprintStatus.ACTIVE);
        SprintEntity sprint2 = createSprint(project.getId(), "Sprint 2", SprintStatus.PLANNING);

        // 1. Create task via JPA
        TaskEntity task = taskRepository.saveAndFlush(TaskEntity.builder()
                .projectId(project.getId())
                .sprintId(sprint1.getId())
                .title("Initial Title")
                .status(TaskStatus.TODO)
                .build());

        // 2. Metadata-only edit (must NOT create a history row)
        testClock.setInstant(START_TIME.plus(Duration.ofMinutes(5)));
        txTemplate.executeWithoutResult(status -> {
            TaskEntity loaded = taskRepository.findById(task.getId()).orElseThrow();
            loaded.setTitle("Renamed Title");
            loaded.setDescription("Updated description");
            loaded.markMutated(testClock.instant());
            taskRepository.saveAndFlush(loaded);
        });

        // 3. TODO -> IN_PROGRESS -> REVIEW -> INDEPENDENT_ACCEPTED DONE -> reopen
        advanceAndUpdate(task.getId(), START_TIME.plus(Duration.ofHours(1)), t -> t.setStatus(TaskStatus.IN_PROGRESS));
        advanceAndUpdate(task.getId(), START_TIME.plus(Duration.ofHours(2)), t -> t.setStatus(TaskStatus.REVIEW));
        advanceAndUpdate(task.getId(), START_TIME.plus(Duration.ofHours(3)), t -> {
            t.setStatus(TaskStatus.DONE);
            t.setCompletionEvidenceStatus(EvidenceStatus.INDEPENDENT_ACCEPTED);
        });
        advanceAndUpdate(task.getId(), START_TIME.plus(Duration.ofHours(4)), t -> {
            t.setStatus(TaskStatus.IN_PROGRESS);
            t.setCompletionEvidenceStatus(null);
        });

        // 4. Detached merge sprint move (Sprint 1 -> Sprint 2)
        testClock.setInstant(START_TIME.plus(Duration.ofHours(5)));
        TaskEntity detached = taskRepository.findById(task.getId()).orElseThrow();
        detached.setSprintId(sprint2.getId());
        detached.markMutated(testClock.instant());
        taskRepository.saveAndFlush(detached);

        // 5. Rolled-back mutation must leave NO phantom row
        testClock.setInstant(START_TIME.plus(Duration.ofHours(6)));
        assertThatThrownBy(() -> txTemplate.executeWithoutResult(status -> {
            TaskEntity loaded = taskRepository.findById(task.getId()).orElseThrow();
            loaded.setStatus(TaskStatus.DONE);
            loaded.setCompletionEvidenceStatus(EvidenceStatus.SELF_ATTESTED);
            loaded.markMutated(testClock.instant());
            taskRepository.saveAndFlush(loaded);
            throw new IllegalStateException("force rollback");
        })).hasMessage("force rollback");

        // 6. Soft delete
        advanceAndUpdate(task.getId(), START_TIME.plus(Duration.ofHours(7)), t -> t.setDeletedAt(testClock.instant()));

        // 7. Hard delete removes public.tasks row but retains history for project
        testClock.setInstant(START_TIME.plus(Duration.ofHours(8)));
        txTemplate.executeWithoutResult(status -> {
            TaskEntity loaded = taskRepository.findById(task.getId()).orElseThrow();
            taskRepository.delete(loaded);
            taskRepository.flush();
        });
        assertThat(taskRepository.findById(task.getId())).isEmpty();

        List<Map<String, Object>> events = jdbc.queryForList("""
                SELECT sprint_id, status, evidence_status, deleted, event_kind, occurred_at
                FROM public.task_analytics_history
                WHERE project_id = ? AND task_id = ?
                ORDER BY occurred_at ASC, id ASC
                """, project.getId(), task.getId());

        assertThat(events).hasSize(8);
        assertThat(events).extracting(r -> r.get("event_kind"))
                .containsExactly("WRITE", "WRITE", "WRITE", "WRITE", "WRITE", "WRITE", "WRITE", "DELETE");
        assertThat(events).extracting(r -> r.get("status"))
                .containsExactly("TODO", "IN_PROGRESS", "REVIEW", "DONE", "IN_PROGRESS", "IN_PROGRESS", "IN_PROGRESS", "IN_PROGRESS");
        assertThat(events).extracting(r -> r.get("evidence_status"))
                .containsExactly(null, null, null, "INDEPENDENT_ACCEPTED", null, null, null, null);
        assertThat(events).extracting(r -> r.get("sprint_id"))
                .containsExactly(
                        sprint1.getId(), sprint1.getId(), sprint1.getId(), sprint1.getId(),
                        sprint1.getId(), sprint2.getId(), sprint2.getId(), sprint2.getId());
        assertThat(events).extracting(r -> r.get("deleted"))
                .containsExactly(false, false, false, false, false, false, true, true);
    }

    @Test
    void sprintDeleteUnassignCarryoverAndProjectPurgeCascadeAreRecordedAccurately() {
        UserEntity manager = createUser("sprint-manager");
        ProjectEntity project = createProject("Sprint Scope Project");
        addMember(project.getId(), manager.getId(), MemberRole.MANAGER);
        ProjectEntity otherProject = createProject("Other Project Retained");
        addMember(otherProject.getId(), manager.getId(), MemberRole.MANAGER);

        TaskEntity otherTask = taskRepository.saveAndFlush(TaskEntity.builder()
                .projectId(otherProject.getId())
                .title("Keep Me")
                .status(TaskStatus.TODO)
                .build());

        SprintEntity planningSprint = createSprint(project.getId(), "Planning Delete Me", SprintStatus.PLANNING);
        TaskEntity unassignedTask = taskRepository.saveAndFlush(TaskEntity.builder()
                .projectId(project.getId())
                .sprintId(planningSprint.getId())
                .title("Unassigned On Sprint Delete")
                .status(TaskStatus.TODO)
                .build());

        testClock.setInstant(START_TIME.plus(Duration.ofHours(1)));
        sprintService.deleteSprint(project.getId(), planningSprint.getId(), manager.getId());

        List<Long> unassignedSprints = jdbc.queryForList("""
                SELECT sprint_id FROM public.task_analytics_history
                WHERE project_id = ? AND task_id = ?
                ORDER BY occurred_at ASC, id ASC
                """, Long.class, project.getId(), unassignedTask.getId());
        assertThat(unassignedSprints).containsExactly(planningSprint.getId(), null);

        SprintEntity activeSprint = createSprint(project.getId(), "Active Sprint", SprintStatus.ACTIVE);
        SprintEntity nextSprint = createSprint(project.getId(), "Next Sprint", SprintStatus.PLANNING);
        TaskEntity carriedTask = taskRepository.saveAndFlush(TaskEntity.builder()
                .projectId(project.getId())
                .sprintId(activeSprint.getId())
                .title("Carryover Me")
                .status(TaskStatus.IN_PROGRESS)
                .build());

        testClock.setInstant(START_TIME.plus(Duration.ofHours(2)));
        sprintService.completeSprint(
                project.getId(),
                activeSprint.getId(),
                new CompleteSprintRequest(
                        activeSprint.effectiveVersion(),
                        UUID.randomUUID(),
                        new CompleteSprintRequest.CarryoverSelection("SPRINT", nextSprint.getId()),
                        List.of(carriedTask.getId())),
                manager.getId(),
                null);

        List<Long> carriedSprints = jdbc.queryForList("""
                SELECT sprint_id FROM public.task_analytics_history
                WHERE project_id = ? AND task_id = ?
                ORDER BY occurred_at ASC, id ASC
                """, Long.class, project.getId(), carriedTask.getId());
        assertThat(carriedSprints).containsExactly(activeSprint.getId(), nextSprint.getId());

        // Project purge cascades history for deleted project only
        projectService.deleteProject(project.getId(), manager.getId(), "DELETE " + project.getId(), UUID.randomUUID());
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM public.task_analytics_history WHERE project_id = ?",
                Integer.class, project.getId())).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM public.task_analytics_history WHERE project_id = ? AND task_id = ?",
                Integer.class, otherProject.getId(), otherTask.getId())).isEqualTo(1);
    }

    private void advanceAndUpdate(long taskId, Instant at, java.util.function.Consumer<TaskEntity> mutator) {
        testClock.setInstant(at);
        txTemplate.executeWithoutResult(status -> {
            TaskEntity loaded = taskRepository.findById(taskId).orElseThrow();
            mutator.accept(loaded);
            loaded.markMutated(at);
            taskRepository.saveAndFlush(loaded);
        });
    }

    private UserEntity createUser(String prefix) {
        String email = prefix + "-" + UUID.randomUUID() + "@example.invalid";
        UserEntity user = new UserEntity();
        user.setEmail(email);
        user.setFullName("Test " + prefix);
        user.setPassword("unused");
        user.setRole(UserRole.USER);
        user.setStatus(UserStatus.AVAILABLE);
        user.setAccountState(AccountLifecycle.ACTIVE);
        user.setEmailVerified(true);
        user.setTokenVersion(0L);
        return userRepository.saveAndFlush(user);
    }

    private ProjectEntity createProject(String name) {
        return projectRepository.saveAndFlush(ProjectEntity.builder()
                .name(name)
                .timezoneId("UTC")
                .build());
    }

    private void addMember(long projectId, long userId, MemberRole role) {
        memberRepository.saveAndFlush(ProjectMemberEntity.builder()
                .projectId(projectId)
                .userId(userId)
                .role(role)
                .build());
    }

    private SprintEntity createSprint(long projectId, String name, SprintStatus status) {
        return sprintRepository.saveAndFlush(SprintEntity.builder()
                .projectId(projectId)
                .name(name)
                .status(status)
                .startDate(LocalDate.parse("2026-12-15"))
                .endDate(LocalDate.parse("2026-12-25"))
                .build());
    }

    private static String[] appArgs() {
        return new String[] {
                "--spring.profiles.active=dev",
                "--server.port=0",
                "--server.address=127.0.0.1",
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--spring.datasource.driver-class-name=org.postgresql.Driver",
                "--spring.datasource.hikari.connection-init-sql=SET lock_timeout = '2s'",
                "--spring.jpa.hibernate.ddl-auto=none",
                "--spring.flyway.enabled=false",
                "--spring.mail.host=localhost",
                "--spring.mail.port=1025",
                "--spring.task.scheduling.enabled=false",
                "--ai.gemini.api-key=local-dummy-p10",
                "--ai.groq.enabled=false",
                "--ai.openrouter.enabled=false",
                "--supabase.s3.endpoint=http://127.0.0.1:19999",
                "--supabase.s3.access-key=test-access",
                "--supabase.s3.secret-key=test-secret",
                "--supabase.s3.bucket=test-bucket",
                "--supabase.s3.public-url=http://127.0.0.1:19999/public",
                "--google.drive.folder-id=fake-folder-id",
                "--application.security.jwt.secret-key=" + TEST_JWT_SECRET,
                "--application.security.jwt.issuer=taskpilot",
                "--application.security.jwt.audience=taskpilot-api",
                "--application.security.jwt.expiration=600000",
                "--application.security.jwt.refresh-token.expiration=604800000",
                "--application.security.jwt.blocklist.provider=memory",
                "--application.security.password-reset.rate-limit.provider=memory",
                "--rag.embedding.poll-interval-ms=86400000",
                "--decorator.datasource.p6spy.enable-logging=false",
                "--logging.level.root=WARN"
        };
    }

    @Configuration
    static class AnalyticsHistoryTestConfig {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(START_TIME, ZoneId.of("UTC"));
        }

        @Bean
        @Primary
        OneSignalService fakeOneSignal() {
            return new OneSignalService() {
                @Override
                public void sendNotificationToUser(String targetUserId, String title, String message, String linkAction) {
                }
            };
        }

        @Bean
        @Primary
        JavaMailSender fakeMailSender() {
            return mock(JavaMailSender.class);
        }

        @Bean
        @Primary
        StorageService fakeStorageService() {
            return mock(StorageService.class);
        }
    }

    static class MutableClock extends Clock {
        private volatile Instant instant;
        private final ZoneId zone;

        MutableClock(Instant instant, ZoneId zone) {
            this.instant = instant;
            this.zone = zone;
        }

        void setInstant(Instant instant) {
            this.instant = instant;
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return new MutableClock(instant, zone);
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
