package com.taskpilot.app.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.taskpilot.app.TaskPilotApplication;
import com.taskpilot.app.migration.MigrationDatabaseConfiguration;
import com.taskpilot.contracts.task.EvidenceStatus;
import com.taskpilot.infrastructure.notification.OneSignalService;
import com.taskpilot.infrastructure.storage.StorageService;
import com.taskpilot.projects.common.entity.ProjectEntity;
import com.taskpilot.projects.common.entity.ProjectMemberEntity;
import com.taskpilot.projects.common.entity.SprintClosureCorrectionEntity;
import com.taskpilot.projects.common.entity.SprintClosureSnapshotEntity;
import com.taskpilot.projects.common.entity.SprintEntity;
import com.taskpilot.projects.common.entity.TaskEntity;
import com.taskpilot.projects.common.enums.MemberRole;
import com.taskpilot.projects.common.enums.SprintStatus;
import com.taskpilot.projects.common.enums.TaskStatus;
import com.taskpilot.projects.common.repository.ProjectMemberRepository;
import com.taskpilot.projects.common.repository.ProjectRepository;
import com.taskpilot.projects.common.repository.SprintClosureCorrectionRepository;
import com.taskpilot.projects.common.repository.SprintClosureSnapshotRepository;
import com.taskpilot.projects.common.repository.SprintRepository;
import com.taskpilot.projects.common.repository.TaskRepository;
import com.taskpilot.users.common.entity.UserEntity;
import com.taskpilot.users.common.enums.AccountLifecycle;
import com.taskpilot.users.common.enums.UserRole;
import com.taskpilot.users.common.enums.UserStatus;
import com.taskpilot.users.common.repository.UserRepository;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

@Testcontainers
class ProjectAnalyticsControllerIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private static final String TEST_JWT_SECRET =
            "p10-analytics-controller-test-secret-0123456789abcdef0123456789abc";
    private static final Instant FIXED_NOW = Instant.parse("2026-12-20T12:00:00Z");
    private static final AtomicInteger SQL_COUNT = new AtomicInteger();

    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg17").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("taskpilot")
            .withUsername("test")
            .withPassword("test")
            .withStartupTimeout(Duration.ofSeconds(90));

    private static ConfigurableApplicationContext context;
    private static String baseUrl;
    private static PasswordEncoder passwordEncoder;
    private static JdbcTemplate jdbc;
    private static UserRepository userRepository;
    private static ProjectRepository projectRepository;
    private static ProjectMemberRepository memberRepository;
    private static SprintRepository sprintRepository;
    private static SprintClosureSnapshotRepository snapshotRepository;
    private static SprintClosureCorrectionRepository correctionRepository;
    private static TaskRepository taskRepository;

    @BeforeAll
    static void startApp() throws Exception {
        try (Connection c = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement s = c.createStatement()) {
            s.execute("DO $$ BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'anon') THEN CREATE ROLE anon NOLOGIN; END IF; END $$;");
            s.execute("DO $$ BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'authenticated') THEN CREATE ROLE authenticated NOLOGIN; END IF; END $$;");
            s.execute("ALTER DEFAULT PRIVILEGES GRANT ALL ON TABLES TO anon, authenticated");
        }

        Flyway flyway = MigrationDatabaseConfiguration.configure(
                Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()))
                .load();
        assertThat(flyway.migrate().migrationsExecuted).isGreaterThanOrEqualTo(13);
        assertThat(flyway.validateWithResult().validationSuccessful).isTrue();

        context = new SpringApplicationBuilder(TaskPilotApplication.class, AnalyticsApiTestConfig.class)
                .run(appArgs());
        int port = ((WebServerApplicationContext) context).getWebServer().getPort();
        baseUrl = "http://127.0.0.1:" + port;

        passwordEncoder = context.getBean(PasswordEncoder.class);
        jdbc = context.getBean(JdbcTemplate.class);
        userRepository = context.getBean(UserRepository.class);
        projectRepository = context.getBean(ProjectRepository.class);
        memberRepository = context.getBean(ProjectMemberRepository.class);
        sprintRepository = context.getBean(SprintRepository.class);
        snapshotRepository = context.getBean(SprintClosureSnapshotRepository.class);
        correctionRepository = context.getBean(SprintClosureCorrectionRepository.class);
        taskRepository = context.getBean(TaskRepository.class);
    }

    @AfterAll
    static void stopApp() {
        if (context != null) {
            context.close();
        }
    }

    @Test
    void enforcesAuthMembershipRevocationForeignSprintAndQueryBounds() throws Exception {
        UserEntity member = createUser("member");
        UserEntity outsider = createUser("outsider");
        UserEntity revoked = createUser("revoked");
        ProjectEntity projectA = createProject("Project A", "UTC");
        ProjectEntity projectB = createProject("Project B", "UTC");
        addMember(projectA.getId(), member.getId(), MemberRole.MANAGER);
        ProjectMemberEntity revokedLink = addMember(projectA.getId(), revoked.getId(), MemberRole.MEMBER);
        addMember(projectB.getId(), outsider.getId(), MemberRole.MANAGER);
        SprintEntity sprintA = createSprint(projectA.getId(), "Sprint A", SprintStatus.ACTIVE,
                LocalDate.parse("2026-12-10"), LocalDate.parse("2026-12-20"), null);
        SprintEntity sprintB = createSprint(projectB.getId(), "Sprint B", SprintStatus.ACTIVE,
                LocalDate.parse("2026-12-10"), LocalDate.parse("2026-12-20"), null);

        String memberJwt = tokenFor(member);
        String outsiderJwt = tokenFor(outsider);
        String revokedJwt = tokenFor(revoked);

        // 401 unauthenticated
        assertThat(get("/api/v1/projects/" + projectA.getId() + "/analytics/workload", null).statusCode())
                .isEqualTo(401);

        // 403 outsider on all 3 endpoints
        assertThat(get("/api/v1/projects/" + projectA.getId() + "/analytics/burndown?sprintId=" + sprintA.getId(), outsiderJwt).statusCode())
                .isEqualTo(403);
        assertThat(get("/api/v1/projects/" + projectA.getId() + "/analytics/velocity", outsiderJwt).statusCode())
                .isEqualTo(403);
        assertThat(get("/api/v1/projects/" + projectA.getId() + "/analytics/workload", outsiderJwt).statusCode())
                .isEqualTo(403);

        // Revoked member works before removal and is immediately denied after removal
        assertThat(get("/api/v1/projects/" + projectA.getId() + "/analytics/workload", revokedJwt).statusCode())
                .isEqualTo(200);
        memberRepository.delete(revokedLink);
        memberRepository.flush();
        assertThat(get("/api/v1/projects/" + projectA.getId() + "/analytics/workload", revokedJwt).statusCode())
                .isEqualTo(403);

        // Foreign sprint denied
        assertThat(get("/api/v1/projects/" + projectA.getId() + "/analytics/burndown?sprintId=" + sprintB.getId(), memberJwt).statusCode())
                .isEqualTo(404);

        // Validation errors (400): 91-day range, reversed, future, limit=0, limit=13, invalid zones
        assertThat(get("/api/v1/projects/" + projectA.getId() + "/analytics/burndown?sprintId=" + sprintA.getId()
                + "&from=2026-09-21&to=2026-12-20", memberJwt).statusCode()).isEqualTo(400);
        assertThat(get("/api/v1/projects/" + projectA.getId() + "/analytics/burndown?sprintId=" + sprintA.getId()
                + "&from=2026-12-20&to=2026-12-19", memberJwt).statusCode()).isEqualTo(400);
        assertThat(get("/api/v1/projects/" + projectA.getId() + "/analytics/burndown?sprintId=" + sprintA.getId()
                + "&from=2026-12-19&to=2026-12-21", memberJwt).statusCode()).isEqualTo(400);
        assertThat(get("/api/v1/projects/" + projectA.getId() + "/analytics/burndown?sprintId=" + sprintA.getId()
                + "&zone=Mars/Olympus", memberJwt).statusCode()).isEqualTo(400);
        assertThat(get("/api/v1/projects/" + projectA.getId() + "/analytics/burndown?sprintId=" + sprintA.getId()
                + "&zone=GMT+7", memberJwt).statusCode()).isEqualTo(400);
        assertThat(get("/api/v1/projects/" + projectA.getId() + "/analytics/velocity?limit=0", memberJwt).statusCode())
                .isEqualTo(400);
        assertThat(get("/api/v1/projects/" + projectA.getId() + "/analytics/velocity?limit=13", memberJwt).statusCode())
                .isEqualTo(400);
        // Missing or malformed query parameters must return 400 (never 500).
        assertThat(get("/api/v1/projects/" + projectA.getId() + "/analytics/burndown", memberJwt).statusCode())
                .isEqualTo(400);
        assertThat(get("/api/v1/projects/" + projectA.getId() + "/analytics/burndown?sprintId=abc", memberJwt).statusCode())
                .isEqualTo(400);
        assertThat(get("/api/v1/projects/" + projectA.getId() + "/analytics/burndown?sprintId=" + sprintA.getId()
                + "&from=not-a-date", memberJwt).statusCode()).isEqualTo(400);
        assertThat(get("/api/v1/projects/" + projectA.getId() + "/analytics/velocity?limit=abc", memberJwt).statusCode())
                .isEqualTo(400);
    }

    @Test
    void returnsExactBurndownVelocityWorkloadAndExecutesBoundedSqlCountFor90Days() throws Exception {
        UserEntity manager = createUser("pm");
        UserEntity dev = createUser("dev");
        ProjectEntity project = createProject("Full Analytics Project", "UTC");
        addMember(project.getId(), manager.getId(), MemberRole.MANAGER);
        addMember(project.getId(), dev.getId(), MemberRole.MEMBER);
        String jwt = tokenFor(manager);

        // Set collection epoch to 2026-12-17T00:00:00Z for deterministic partial/complete coverage assertions.
        jdbc.update("UPDATE public.project_analytics_history_epoch SET started_at = ? WHERE id = 1",
                Timestamp.from(Instant.parse("2026-12-17T00:00:00Z")));

        SprintEntity active = createSprint(project.getId(), "Sprint Active", SprintStatus.ACTIVE,
                LocalDate.parse("2026-12-16"), LocalDate.parse("2026-12-20"), null);

        // Seed realistic history rows for active sprint (including accepted, legacy, self-attested, reopen, deleted)
        insertHistory(project.getId(), 5001L, 0L, active.getId(), "TODO", null, false, "2026-12-17T09:00:00Z");
        insertHistory(project.getId(), 5002L, 0L, active.getId(), "DONE", "LEGACY_UNVERIFIED", false, "2026-12-17T09:00:00Z");
        insertHistory(project.getId(), 5003L, 0L, active.getId(), "DONE", "SELF_ATTESTED", false, "2026-12-17T09:00:00Z");
        insertHistory(project.getId(), 5001L, 1L, active.getId(), "DONE", "INDEPENDENT_ACCEPTED", false, "2026-12-18T10:00:00Z");
        insertHistory(project.getId(), 5001L, 2L, active.getId(), "IN_PROGRESS", null, false, "2026-12-19T10:00:00Z");
        insertHistory(project.getId(), 5004L, 0L, active.getId(), "TODO", null, false, "2026-12-18T08:00:00Z");
        insertHistory(project.getId(), 5004L, 1L, active.getId(), "TODO", null, true, "2026-12-19T08:00:00Z");

        // Burndown across Dec 16..19 (Dec 16 precedes epoch -> null / PARTIAL)
        HttpResponse<String> burndownRes = get(
                "/api/v1/projects/" + project.getId() + "/analytics/burndown?sprintId=" + active.getId()
                        + "&from=2026-12-16&to=2026-12-19&zone=UTC",
                jwt);
        assertThat(burndownRes.statusCode()).isEqualTo(200);
        JsonNode bd = MAPPER.readTree(burndownRes.body()).path("data");
        assertThat(bd.path("unit").asText()).isEqualTo("TASK_COUNT");
        assertThat(bd.path("coverage").path("status").asText()).isEqualTo("PARTIAL");
        JsonNode days = bd.path("days");
        assertThat(days).hasSize(4);
        assertThat(days.get(0).path("scopeTasks").isNull()).isTrue();
        assertThat(days.get(1).path("scopeTasks").asInt()).isEqualTo(3);
        assertThat(days.get(1).path("acceptedDoneTasks").asInt()).isEqualTo(0);
        assertThat(days.get(1).path("legacyDoneTasks").asInt()).isEqualTo(1);
        assertThat(days.get(1).path("selfAttestedDoneTasks").asInt()).isEqualTo(1);
        assertThat(days.get(1).path("remainingTasks").asInt()).isEqualTo(3);
        assertThat(days.get(2).path("scopeTasks").asInt()).isEqualTo(4);
        assertThat(days.get(2).path("acceptedDoneTasks").asInt()).isEqualTo(1);
        assertThat(days.get(2).path("remainingTasks").asInt()).isEqualTo(3);
        assertThat(days.get(3).path("scopeTasks").asInt()).isEqualTo(3); // 5004 deleted
        assertThat(days.get(3).path("acceptedDoneTasks").asInt()).isEqualTo(0); // 5001 reopened

        // 90-day range query count must stay bounded (no per-day SELECT / N+1)
        SQL_COUNT.set(0);
        HttpResponse<String> ninetyRes = get(
                "/api/v1/projects/" + project.getId() + "/analytics/burndown?sprintId=" + active.getId()
                        + "&from=2026-09-22&to=2026-12-20&zone=UTC",
                jwt);
        int executedQueries = SQL_COUNT.get();
        assertThat(ninetyRes.statusCode()).isEqualTo(200);
        assertThat(MAPPER.readTree(ninetyRes.body()).path("data").path("days")).hasSize(90);
        assertThat(executedQueries).isLessThanOrEqualTo(12);

        // Velocity: 1 legacy closed sprint without snapshot + 1 closed sprint with immutable snapshot + correction
        SprintEntity legacyClosed = createSprint(project.getId(), "Legacy Closed", SprintStatus.COMPLETED,
                LocalDate.parse("2026-11-01"), LocalDate.parse("2026-11-14"), Instant.parse("2026-11-14T18:00:00Z"));
        SprintEntity snapshottedClosed = createSprint(project.getId(), "Snapshotted Closed", SprintStatus.COMPLETED,
                LocalDate.parse("2026-11-15"), LocalDate.parse("2026-11-28"), Instant.parse("2026-11-28T18:00:00Z"));
        snapshotRepository.saveAndFlush(SprintClosureSnapshotEntity.builder()
                .sprintId(snapshottedClosed.getId())
                .projectId(project.getId())
                .sprintName(snapshottedClosed.getName())
                .sprintVersionAtClose(1L)
                .carryoverDestination("BACKLOG")
                .totalTasksAtClose(4)
                .doneTasksRetained(3)
                .carriedOverTotal(1)
                .carriedOverTodo(1)
                .carriedOverInProgress(0)
                .carriedOverReview(0)
                .snapshotPayloadJson("""
                        [
                          {"taskId":101,"status":"DONE","completionEvidenceStatus":"INDEPENDENT_ACCEPTED","closureAction":"RETAINED_DONE"},
                          {"taskId":102,"status":"DONE","completionEvidenceStatus":"LEGACY_UNVERIFIED","closureAction":"RETAINED_DONE"},
                          {"taskId":103,"status":"DONE","completionEvidenceStatus":"SELF_ATTESTED","closureAction":"RETAINED_DONE"},
                          {"taskId":104,"status":"TODO","completionEvidenceStatus":null,"closureAction":"CARRIED_OVER"}
                        ]
                        """)
                .closedByUserId(manager.getId())
                .closedAt(Instant.parse("2026-11-28T18:00:00Z"))
                .requestId(UUID.randomUUID())
                .build());
        correctionRepository.saveAndFlush(SprintClosureCorrectionEntity.builder()
                .projectId(project.getId())
                .sprintId(snapshottedClosed.getId())
                .taskId(101L)
                .correctionType("AUDITED_CORRECTION")
                .reason("Regression found in QA")
                .actorUserId(manager.getId())
                .occurredAt(Instant.parse("2026-11-30T10:00:00Z"))
                .build());

        HttpResponse<String> velRes = get("/api/v1/projects/" + project.getId() + "/analytics/velocity?limit=12", jwt);
        assertThat(velRes.statusCode()).isEqualTo(200);
        JsonNode vel = MAPPER.readTree(velRes.body()).path("data");
        assertThat(vel.path("coverage").path("status").asText()).isEqualTo("PARTIAL");
        assertThat(vel.path("sprints")).hasSize(2);
        assertThat(vel.path("sprints").get(0).path("sprintId").asLong()).isEqualTo(legacyClosed.getId());
        assertThat(vel.path("sprints").get(0).path("coverageStatus").asText()).isEqualTo("MISSING_SNAPSHOT");
        assertThat(vel.path("sprints").get(0).path("acceptedDoneTasks").isNull()).isTrue();
        assertThat(vel.path("sprints").get(1).path("acceptedDoneTasks").asInt()).isEqualTo(1);
        assertThat(vel.path("sprints").get(1).path("legacyDoneTasks").asInt()).isEqualTo(1);
        assertThat(vel.path("sprints").get(1).path("selfAttestedDoneTasks").asInt()).isEqualTo(1);
        assertThat(vel.path("sprints").get(1).path("corrections")).hasSize(1);

        // Malformed closure snapshot element ([null]) must return INVALID_SNAPSHOT with null counts (never COMPLETE zeros).
        SprintEntity malformedClosed = createSprint(project.getId(), "Malformed Snapshot", SprintStatus.COMPLETED,
                LocalDate.parse("2026-11-29"), LocalDate.parse("2026-12-05"), Instant.parse("2026-12-05T18:00:00Z"));
        snapshotRepository.saveAndFlush(SprintClosureSnapshotEntity.builder()
                .sprintId(malformedClosed.getId())
                .projectId(project.getId())
                .sprintName(malformedClosed.getName())
                .sprintVersionAtClose(1L)
                .carryoverDestination("BACKLOG")
                .totalTasksAtClose(7)
                .doneTasksRetained(5)
                .carriedOverTotal(2)
                .carriedOverTodo(1)
                .carriedOverInProgress(1)
                .carriedOverReview(0)
                .snapshotPayloadJson("[null]")
                .closedByUserId(manager.getId())
                .closedAt(Instant.parse("2026-12-05T18:00:00Z"))
                .requestId(UUID.randomUUID())
                .build());
        HttpResponse<String> malformedVelRes = get("/api/v1/projects/" + project.getId() + "/analytics/velocity?limit=12", jwt);
        assertThat(malformedVelRes.statusCode()).isEqualTo(200);
        JsonNode malformedSprint = MAPPER.readTree(malformedVelRes.body()).path("data").path("sprints").get(2);
        assertThat(malformedSprint.path("sprintId").asLong()).isEqualTo(malformedClosed.getId());
        assertThat(malformedSprint.path("coverageStatus").asText()).isEqualTo("INVALID_SNAPSHOT");
        assertThat(malformedSprint.path("acceptedDoneTasks").isNull()).isTrue();
        assertThat(malformedSprint.path("legacyDoneTasks").isNull()).isTrue();
        assertThat(malformedSprint.path("selfAttestedDoneTasks").isNull()).isTrue();

        // Workload: assigned open/overdue + unassigned open/overdue
        taskRepository.saveAndFlush(TaskEntity.builder()
                .projectId(project.getId())
                .sprintId(active.getId())
                .assigneeId(dev.getId())
                .title("Dev Overdue")
                .status(TaskStatus.IN_PROGRESS)
                .dueDate(FIXED_NOW.minus(Duration.ofDays(2)))
                .build());
        taskRepository.saveAndFlush(TaskEntity.builder()
                .projectId(project.getId())
                .sprintId(active.getId())
                .assigneeId(null)
                .title("Unassigned Overdue")
                .status(TaskStatus.TODO)
                .dueDate(FIXED_NOW.minus(Duration.ofDays(1)))
                .build());
        taskRepository.saveAndFlush(TaskEntity.builder()
                .projectId(project.getId())
                .sprintId(active.getId())
                .assigneeId(dev.getId())
                .title("Dev Accepted Done")
                .status(TaskStatus.DONE)
                .completionEvidenceStatus(EvidenceStatus.INDEPENDENT_ACCEPTED)
                .build());

        HttpResponse<String> wlRes = get("/api/v1/projects/" + project.getId() + "/analytics/workload", jwt);
        assertThat(wlRes.statusCode()).isEqualTo(200);
        JsonNode wl = MAPPER.readTree(wlRes.body()).path("data");
        assertThat(wl.path("source").asText()).isEqualTo("CURRENT_TASK_STATE");
        assertThat(wl.path("unassignedOpenTasks").asInt()).isEqualTo(1);
        assertThat(wl.path("unassignedOverdueTasks").asInt()).isEqualTo(1);
        assertThat(wl.path("members")).hasSize(2);
        JsonNode devNode = null;
        for (JsonNode m : wl.path("members")) {
            if (m.path("memberId").asLong() == dev.getId()) {
                devNode = m;
            }
        }
        assertThat(devNode).isNotNull();
        assertThat(devNode.path("openTasks").asInt()).isEqualTo(1);
        assertThat(devNode.path("overdueTasks").asInt()).isEqualTo(1);
    }

    private void insertHistory(long projectId, long taskId, long version, Long sprintId,
                               String status, String evidence, boolean deleted, String occurredAtIso) {
        jdbc.update("""
                INSERT INTO public.task_analytics_history
                (project_id, task_id, task_version, sprint_id, status, evidence_status, deleted, event_kind, occurred_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'WRITE', ?)
                """,
                projectId, taskId, version, sprintId, status, evidence, deleted,
                Timestamp.from(Instant.parse(occurredAtIso)));
    }

    private HttpResponse<String> get(String path, String jwt) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path)).GET();
        if (jwt != null) {
            builder.header("Authorization", "Bearer " + jwt);
        }
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String tokenFor(UserEntity user) throws Exception {
        String body = MAPPER.writeValueAsString(
                java.util.Map.of("email", user.getEmail(), "password", "Pass!12345"));
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/auth/login"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> res = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        return MAPPER.readTree(res.body()).path("data").path("token").asText();
    }

    private UserEntity createUser(String prefix) {
        String email = prefix + "-" + UUID.randomUUID() + "@example.invalid";
        UserEntity user = new UserEntity();
        user.setEmail(email);
        user.setFullName("Test " + prefix);
        user.setPassword(passwordEncoder.encode("Pass!12345"));
        user.setRole(UserRole.USER);
        user.setStatus(UserStatus.AVAILABLE);
        user.setAccountState(AccountLifecycle.ACTIVE);
        user.setEmailVerified(true);
        user.setTokenVersion(0L);
        return userRepository.saveAndFlush(user);
    }

    private ProjectEntity createProject(String name, String timezoneId) {
        return projectRepository.saveAndFlush(ProjectEntity.builder()
                .name(name)
                .timezoneId(timezoneId)
                .build());
    }

    private ProjectMemberEntity addMember(long projectId, long userId, MemberRole role) {
        return memberRepository.saveAndFlush(ProjectMemberEntity.builder()
                .projectId(projectId)
                .userId(userId)
                .role(role)
                .build());
    }

    private SprintEntity createSprint(long projectId, String name, SprintStatus status,
                                      LocalDate start, LocalDate end, Instant completedAt) {
        return sprintRepository.saveAndFlush(SprintEntity.builder()
                .projectId(projectId)
                .name(name)
                .status(status)
                .startDate(start)
                .endDate(end)
                .completedAt(completedAt)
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
    static class AnalyticsApiTestConfig {
        @Bean
        @Primary
        Clock testClock() {
            return Clock.fixed(FIXED_NOW, ZoneId.of("UTC"));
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

        @Bean
        static BeanPostProcessor countingDataSourcePostProcessor() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
                    if (bean instanceof DataSource ds && "dataSource".equals(beanName)) {
                        return Proxy.newProxyInstance(
                                ds.getClass().getClassLoader(),
                                new Class<?>[] { DataSource.class },
                                (proxy, method, args) -> {
                                    Object result = method.invoke(ds, args);
                                    if ("getConnection".equals(method.getName()) && result instanceof Connection conn) {
                                        return Proxy.newProxyInstance(
                                                conn.getClass().getClassLoader(),
                                                new Class<?>[] { Connection.class },
                                                (cp, cm, ca) -> {
                                                    String name = cm.getName();
                                                    if ("prepareStatement".equals(name) || "createStatement".equals(name)) {
                                                        SQL_COUNT.incrementAndGet();
                                                    }
                                                    return cm.invoke(conn, ca);
                                                });
                                    }
                                    return result;
                                });
                    }
                    return bean;
                }
            };
        }
    }
}
