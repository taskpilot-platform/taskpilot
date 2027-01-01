package com.taskpilot.app.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalRepository;
import com.taskpilot.ai.entity.RecommendationSnapshotCandidateEntity;
import com.taskpilot.ai.entity.RecommendationSnapshotEntity;
import com.taskpilot.ai.repository.RecommendationSnapshotRepository;
import com.taskpilot.app.TaskPilotApplication;
import com.taskpilot.app.migration.MigrationDatabaseConfiguration;
import com.taskpilot.infrastructure.notification.OneSignalService;
import com.taskpilot.infrastructure.storage.StorageService;
import com.taskpilot.projects.common.entity.ProjectFileEntity;
import com.taskpilot.projects.common.entity.ProjectMemberEntity;
import com.taskpilot.projects.common.entity.TaskEntity;
import com.taskpilot.projects.common.enums.MemberRole;
import com.taskpilot.projects.common.repository.ProjectFileRepository;
import com.taskpilot.projects.common.repository.ProjectMemberRepository;
import com.taskpilot.projects.common.repository.TaskRepository;
import com.taskpilot.projects.tasks.service.TaskWorkflowJournalDispatcher;
import com.taskpilot.users.common.entity.SkillEntity;
import com.taskpilot.users.common.entity.UserEntity;
import com.taskpilot.users.common.entity.UserSkillEntity;
import com.taskpilot.users.common.entity.UserSkillId;
import com.taskpilot.users.common.enums.AccountLifecycle;
import com.taskpilot.users.common.enums.UserRole;
import com.taskpilot.users.common.enums.UserStatus;
import com.taskpilot.users.common.repository.SkillRepository;
import com.taskpilot.users.common.repository.UserRepository;
import com.taskpilot.users.common.repository.UserSkillRepository;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * End-to-end PG17 live-HTTP UAT integration test for P9 Adaptive Batch Learning (C2):
 * - Drives 100% real HTTP endpoints: create task -> auto-assign -> decision -> start -> submit -> independent review -> reopen
 * - Chronology advances strictly via MutableClock (never mutating SQL timestamps)
 * - Scope 1 (Improvement): >=20 TRAIN + >=5 VALIDATION where PM1 overrides baseline toward high-fit specialist -> REVIEWABLE -> APPROVE -> ACTIVATE
 * - Scope 2 (No-Improvement): >=20 TRAIN + >=5 VALIDATION where PM2 accepts baseline #1 -> NO_IMPROVEMENT (approve/activate blocked)
 * - Distractors: different PM, different project, REJECT-only decision, manual assignment, synthetic=true row (SYNTHETIC_EXCLUDED never disabled)
 * - Proves:
 *   1. Frozen old snapshot features stay immutable when candidate live workload & skills later mutate
 *   2. Activation flips ranking ONLY for target scope on the EXACT SAME live candidate-state fixture
 *   3. Explicit assignment confirmation is still required (auto-assign never mutates task assignee)
 *   4. Rollback restores baseline ranking on the exact same live candidate-state fixture
 *   5. Reopening a reviewed task immediately invalidates the active proposal and reverts recommendations to baseline
 */
@Testcontainers
class P9AdaptiveUatPostgresIntegrationTest {

    private static final String TEST_JWT_SECRET = "taskpilot-test-only-p9-uat-live-http-pg17-jwt-key-2026-32b";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final Instant START_TIME = Instant.parse("2026-12-01T08:00:00Z");

    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg17").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("taskpilot")
            .withUsername("test")
            .withPassword("test")
            .withStartupTimeout(Duration.ofSeconds(90));

    private static ConfigurableApplicationContext context;
    private static String baseUrl;
    private static JdbcTemplate jdbc;
    private static TaskRepository taskRepository;
    private static ProjectMemberRepository memberRepository;
    private static ProjectFileRepository projectFileRepository;
    private static RecommendationSnapshotRepository snapshotRepository;
    private static AdaptiveBatchProposalRepository proposalRepository;
    private static TaskWorkflowJournalDispatcher journalDispatcher;
    private static MutableClock uatClock;

    @BeforeAll
    static void startApp() throws Exception {
        try (Connection c = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement s = c.createStatement()) {
            s.execute("DO $$ BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'anon') THEN CREATE ROLE anon NOLOGIN; END IF; END $$;");
            s.execute("DO $$ BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'authenticated') THEN CREATE ROLE authenticated NOLOGIN; END IF; END $$;");
            s.execute("ALTER DEFAULT PRIVILEGES GRANT ALL ON TABLES TO anon, authenticated");
        }

        Flyway flyway = MigrationDatabaseConfiguration.configure(
                Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()))
                .load();
        assertThat(flyway.migrate().migrationsExecuted).isGreaterThanOrEqualTo(12);
        assertThat(flyway.validateWithResult().validationSuccessful).isTrue();

        context = new SpringApplicationBuilder(TaskPilotApplication.class, UatTestConfig.class).run(appArgs());
        int port = ((WebServerApplicationContext) context).getWebServer().getPort();
        baseUrl = "http://127.0.0.1:" + port;

        jdbc = context.getBean(JdbcTemplate.class);
        taskRepository = context.getBean(TaskRepository.class);
        memberRepository = context.getBean(ProjectMemberRepository.class);
        projectFileRepository = context.getBean(ProjectFileRepository.class);
        snapshotRepository = context.getBean(RecommendationSnapshotRepository.class);
        proposalRepository = context.getBean(AdaptiveBatchProposalRepository.class);
        journalDispatcher = context.getBean(TaskWorkflowJournalDispatcher.class);
        uatClock = context.getBean(MutableClock.class);
    }

    @AfterAll
    static void stopApp() {
        if (context != null) {
            context.close();
        }
    }

    record UserFixture(long id, String email, String jwt) {
    }

    record CompletedTaskSample(long taskId, String snapshotId, String decisionId) {
    }

    @Test
    void fullLiveHttpUat_improvementAndNoImprovement_distractors_immutability_sameStateCompare_rollback_reopen() throws Exception {
        uatClock.setInstant(START_TIME);

        UserFixture admin = createUser(UserRole.ADMIN, "UAT Admin");
        UserFixture pm1 = createUser(UserRole.USER, "UAT PM Improvement");
        UserFixture pm1Reviewer = createUser(UserRole.USER, "UAT Independent Reviewer 1");
        UserFixture pmDistractor = createUser(UserRole.USER, "UAT Distractor PM");
        UserFixture candFit = createUser(UserRole.USER, "Specialist High Fit");
        UserFixture candLight = createUser(UserRole.USER, "Generalist Low Load");

        UserFixture pm2 = createUser(UserRole.USER, "UAT PM NoImprovement");
        UserFixture pm2Reviewer = createUser(UserRole.USER, "UAT Independent Reviewer 2");
        UserFixture candFit2 = createUser(UserRole.USER, "Scope2 High Fit");
        UserFixture candLight2 = createUser(UserRole.USER, "Scope2 Low Load");

        ensureSkill(candFit.id(), "Java", 5);
        ensureSkill(candLight.id(), "Java", 2);
        ensureSkill(candFit2.id(), "Java", 5);
        ensureSkill(candLight2.id(), "Java", 2);

        long proj1 = createProject(pm1.jwt(), "UAT Improvement Project");
        addMember(proj1, pm1Reviewer.id(), MemberRole.MANAGER);
        addMember(proj1, pmDistractor.id(), MemberRole.MANAGER);
        addMember(proj1, candFit.id(), MemberRole.MEMBER);
        addMember(proj1, candLight.id(), MemberRole.MEMBER);

        long proj2 = createProject(pm2.jwt(), "UAT NoImprovement Project");
        addMember(proj2, pm2Reviewer.id(), MemberRole.MANAGER);
        addMember(proj2, candFit2.id(), MemberRole.MEMBER);
        addMember(proj2, candLight2.id(), MemberRole.MEMBER);

        // Give candFit & candFit2 steady active workload (3 active tasks -> normLoad=0.375)
        // Against V41 baseline BALANCED (0.23/0.65/0.12), candLight (fit=0.40, load=0.0) ranks #1;
        // within bounded P9 L1<=0.30 shift (0.38/0.50/0.12), candFit (fit=1.0, load=0.375) cleanly flips to #1.
        for (int i = 0; i < 3; i++) {
            JsonNode bg1 = createTask(pm1.jwt(), proj1, candFit.id(), List.of("Java"), "2026-12-30");
            startTask(pm1.jwt(), bg1.path("id").asLong(), bg1.path("version").asLong());
            JsonNode bg2 = createTask(pm2.jwt(), proj2, candFit2.id(), List.of("Java"), "2026-12-30");
            startTask(pm2.jwt(), bg2.path("id").asLong(), bg2.path("version").asLong());
        }

        // ---- 1. Before threshold (<20 TRAIN): generate proposal must fail with INSUFFICIENT_TRAIN_DATA ----
        List<CompletedTaskSample> scope1Train = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            uatClock.advance(Duration.ofHours(1));
            scope1Train.add(runFullTaskCycle(proj1, pm1, pm1Reviewer, candFit, List.of("Java"), "OVERRIDE", 3));
        }
        journalDispatcher.replayDueEntries();

        HttpResponse<String> insufficientResp = send("POST", "/api/v1/admin/ai/adaptive/proposals",
                Map.of("projectId", proj1, "managerId", pm1.id(), "mode", "BALANCED",
                        "cutoffAt", uatClock.instant().plusSeconds(60).toString(),
                        "idempotencyKey", UUID.randomUUID().toString()),
                admin.jwt(), Map.of());
        assertThat(insufficientResp.statusCode()).as(insufficientResp.body()).isEqualTo(409);
        assertThat(MAPPER.readTree(insufficientResp.body()).path("data").path("errorCode").asText())
                .isEqualTo("INSUFFICIENT_TRAIN_DATA");

        // ---- 2. Complete remaining 15 TRAIN samples for Scope 1 (total 20 TRAIN) + 20 TRAIN for Scope 2 ----
        for (int i = 5; i < 20; i++) {
            uatClock.advance(Duration.ofHours(1));
            scope1Train.add(runFullTaskCycle(proj1, pm1, pm1Reviewer, candFit, List.of("Java"), "OVERRIDE", 3));
        }
        for (int i = 0; i < 20; i++) {
            uatClock.advance(Duration.ofHours(1));
            runFullTaskCycle(proj2, pm2, pm2Reviewer, candLight2, List.of("Java"), "ACCEPT", 4);
        }

        // ---- 3. Add distractors in proj1 BEFORE cutoff (must NOT enter Scope 1 training!) ----
        // 3a. Different PM in same project
        uatClock.advance(Duration.ofHours(1));
        runFullTaskCycle(proj1, pmDistractor, pm1Reviewer, candLight, List.of("Java"), "ACCEPT", 4);

        // 3b. REJECT-only decision (no assignment)
        uatClock.advance(Duration.ofHours(1));
        JsonNode rejectTask = createTask(pm1.jwt(), proj1, null, List.of("Java"), "2026-12-30");
        HttpResponse<String> rejectRec = send("POST", "/api/v1/ai/auto-assign",
                Map.of("projectId", proj1, "taskId", rejectTask.path("id").asLong(), "requiredSkills", List.of("Java"), "taskDifficulty", 5),
                pm1.jwt(), Map.of());
        assertThat(rejectRec.statusCode()).isEqualTo(200);
        String rejectSnapId = MAPPER.readTree(rejectRec.body()).path("data").path("snapshotId").asText();
        HttpResponse<String> rejectDec = send("POST", "/api/v1/ai/recommendations/" + rejectSnapId + "/decisions",
                Map.of("decisionType", "REJECT", "taskId", rejectTask.path("id").asLong(),
                        "expectedTaskVersion", rejectTask.path("version").asLong(), "reason", "Not suitable"),
                pm1.jwt(), Map.of("Idempotency-Key", UUID.randomUUID().toString()));
        assertThat(rejectDec.statusCode()).as(rejectDec.body()).isEqualTo(200);

        // 3c. Manual assignment + independent review (no recommendation snapshot)
        uatClock.advance(Duration.ofHours(1));
        JsonNode manualTask = createTask(pm1.jwt(), proj1, candFit.id(), List.of("Java"), "2026-12-30");
        startTask(pm1.jwt(), manualTask.path("id").asLong(), manualTask.path("version").asLong());
        long manualVer = taskRepository.findById(manualTask.path("id").asLong()).orElseThrow().effectiveVersion();
        ProjectFileEntity manualProof = createEvidenceFile(proj1, candFit.id());
        HttpResponse<String> manualSub = send("POST", "/api/v1/tasks/" + manualTask.path("id").asLong() + "/workflow/submit",
                Map.of("expectedTaskVersion", manualVer, "requestId", UUID.randomUUID().toString(),
                        "summary", "Manual assignment proof", "evidenceProjectFileIds", List.of(manualProof.getId())),
                candFit.jwt(), Map.of());
        assertThat(manualSub.statusCode()).isEqualTo(200);
        HttpResponse<String> manualRev = send("POST", "/api/v1/tasks/" + manualTask.path("id").asLong() + "/workflow/review",
                Map.of("submissionId", MAPPER.readTree(manualSub.body()).path("data").path("submissionId").asLong(),
                        "expectedTaskVersion", MAPPER.readTree(manualSub.body()).path("data").path("taskVersion").asLong(),
                        "requestId", UUID.randomUUID().toString(), "decision", "ACCEPT",
                        "qualityRating", 4, "feedback", "Good manual work", "evidenceSummary", "Verified"),
                pm1Reviewer.jwt(), Map.of());
        assertThat(manualRev.statusCode()).isEqualTo(200);

        // 3d. Synthetic=true distractor (proves SYNTHETIC_EXCLUDED is strictly active and never bypassed)
        uatClock.advance(Duration.ofHours(1));
        CompletedTaskSample syntheticSample = runFullTaskCycle(proj1, pm1, pm1Reviewer, candLight, List.of("Java"), "ACCEPT", 5);
        journalDispatcher.replayDueEntries();
        jdbc.update("UPDATE recommendation_snapshots SET synthetic = true WHERE snapshot_id = ?", syntheticSample.snapshotId());
        jdbc.update("UPDATE recommendation_decision_events SET synthetic = true WHERE decision_id = ?", syntheticSample.decisionId());
        jdbc.update("UPDATE adaptive_reviewed_outcomes SET synthetic = true WHERE decision_id = ?", syntheticSample.decisionId());

        // Freeze cutoff strictly after all TRAIN + distractor reviews
        uatClock.advance(Duration.ofMinutes(10));
        Instant cutoffAt = uatClock.instant();

        // ---- 4. Generate frozen proposals at cutoffAt (still WAITING_VALIDATION) ----
        HttpResponse<String> gen1 = send("POST", "/api/v1/admin/ai/adaptive/proposals",
                Map.of("projectId", proj1, "managerId", pm1.id(), "mode", "BALANCED",
                        "cutoffAt", cutoffAt.toString(), "idempotencyKey", UUID.randomUUID().toString()),
                admin.jwt(), Map.of());
        assertThat(gen1.statusCode()).as(gen1.body()).isEqualTo(200);
        JsonNode p1Data = MAPPER.readTree(gen1.body()).path("data");
        String proposal1Id = p1Data.path("proposalId").asText();
        assertThat(p1Data.path("status").asText()).isEqualTo("WAITING_VALIDATION");
        assertThat(p1Data.path("trainSampleCount").asInt()).isEqualTo(20);
        assertThat(p1Data.path("exclusions").path("SYNTHETIC_EXCLUDED").asInt()).isGreaterThanOrEqualTo(1);
        String frozenTrainSha = p1Data.path("trainManifestSha256").asText();

        HttpResponse<String> gen2 = send("POST", "/api/v1/admin/ai/adaptive/proposals",
                Map.of("projectId", proj2, "managerId", pm2.id(), "mode", "BALANCED",
                        "cutoffAt", cutoffAt.toString(), "idempotencyKey", UUID.randomUUID().toString()),
                admin.jwt(), Map.of());
        assertThat(gen2.statusCode()).as(gen2.body()).isEqualTo(200);
        JsonNode p2Data = MAPPER.readTree(gen2.body()).path("data");
        String proposal2Id = p2Data.path("proposalId").asText();
        assertThat(p2Data.path("trainSampleCount").asInt()).isEqualTo(20);

        // ---- 5. Generate 5 VALIDATION samples strictly AFTER cutoffAt for both scopes ----
        List<CompletedTaskSample> scope1Val = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            uatClock.advance(Duration.ofHours(1));
            scope1Val.add(runFullTaskCycle(proj1, pm1, pm1Reviewer, candFit, List.of("Java"), "OVERRIDE", 3));
        }
        for (int i = 0; i < 5; i++) {
            uatClock.advance(Duration.ofHours(1));
            runFullTaskCycle(proj2, pm2, pm2Reviewer, candLight2, List.of("Java"), "ACCEPT", 4);
        }
        journalDispatcher.replayDueEntries();
        uatClock.advance(Duration.ofMinutes(10));
        Instant evalAsOf = uatClock.instant();

        // ---- 5b. The admin directory finds the scope by name and suggests the split the trainer would use ----
        long archivedProject = createProject(pm2.jwt(), "UAT Archived Project");
        assertThat(send("POST", "/api/v1/projects/" + archivedProject + "/archive", null, pm2.jwt(), Map.of()).statusCode())
                .isEqualTo(200);
        JsonNode pm1Row = scopeRow(admin, "uat%20pm%20improvement", proj1, pm1.id());
        assertThat(pm1Row.path("sampleCount").asInt()).isEqualTo(25);
        assertThat(pm1Row.path("status").asText()).isEqualTo("IN_REVIEW");
        assertThat(pm1Row.path("proposalId").asText()).isEqualTo(proposal1Id);
        JsonNode neverDecided = scopeRow(admin, "", proj2, pm2Reviewer.id());
        assertThat(neverDecided.path("sampleCount").asInt()).isZero();
        assertThat(neverDecided.path("status").asText()).isEqualTo("INSUFFICIENT");
        assertThat(neverDecided.path("lastDecisionAt").isNull()).isTrue();
        assertThat(get(admin, "/scopes?projectId=" + archivedProject).path("totalElements").asInt()).isZero();
        JsonNode split = get(admin, "/scopes/" + proj1 + "/" + pm1.id()).path("split");
        assertThat(split.path("trainCount").asInt()).isEqualTo(20);
        assertThat(split.path("holdoutCount").asInt()).isEqualTo(5);
        assertThat(Instant.parse(split.path("cutoffAt").asText())).isAfterOrEqualTo(cutoffAt).isBefore(evalAsOf);
        for (String path : List.of("/scopes", "/scopes/projects", "/scopes/" + proj1 + "/" + pm1.id(),
                "/proposals/" + proposal1Id + "/preview")) {
            assertThat(send("GET", "/api/v1/admin/ai/adaptive" + path, null, pm1.jwt(), Map.of()).statusCode())
                    .as(path).isEqualTo(403);
        }

        // ---- 6. Evaluate Scope 1 -> REVIEWABLE with real holdout Top-1/MRR improvement ----
        HttpResponse<String> eval1 = send("POST", "/api/v1/admin/ai/adaptive/proposals/" + proposal1Id + "/evaluate",
                Map.of("evaluationAsOf", evalAsOf.toString(), "expectedVersion", p1Data.path("version").asLong(),
                        "idempotencyKey", UUID.randomUUID().toString()),
                admin.jwt(), Map.of());
        assertThat(eval1.statusCode()).as(eval1.body()).isEqualTo(200);
        JsonNode eval1Data = MAPPER.readTree(eval1.body()).path("data");
        assertThat(eval1Data.path("status").asText()).isEqualTo("REVIEWABLE");
        assertThat(eval1Data.path("validationSampleCount").asInt()).isEqualTo(5);
        assertThat(eval1Data.path("validationMetrics").path("candidateTop1Accuracy").asDouble())
                .isGreaterThan(eval1Data.path("validationMetrics").path("baselineTop1Accuracy").asDouble());
        assertThat(eval1Data.path("validationMetrics").path("candidateMrr").asDouble())
                .isGreaterThan(eval1Data.path("validationMetrics").path("baselineMrr").asDouble());

        // ---- 7. Evaluate Scope 2 -> NO_IMPROVEMENT, approve/activate strictly blocked ----
        HttpResponse<String> eval2 = send("POST", "/api/v1/admin/ai/adaptive/proposals/" + proposal2Id + "/evaluate",
                Map.of("evaluationAsOf", evalAsOf.toString(), "expectedVersion", p2Data.path("version").asLong(),
                        "idempotencyKey", UUID.randomUUID().toString()),
                admin.jwt(), Map.of());
        assertThat(eval2.statusCode()).as(eval2.body()).isEqualTo(200);
        JsonNode eval2Data = MAPPER.readTree(eval2.body()).path("data");
        assertThat(eval2Data.path("status").asText()).isEqualTo("NO_IMPROVEMENT");
        assertThat(eval2Data.path("validationSampleCount").asInt()).isEqualTo(5);

        HttpResponse<String> blockedApprove2 = send("POST", "/api/v1/admin/ai/adaptive/proposals/" + proposal2Id + "/approve",
                Map.of("expectedVersion", eval2Data.path("version").asLong(),
                        "idempotencyKey", UUID.randomUUID().toString(), "reason", "Should be rejected"),
                admin.jwt(), Map.of());
        assertThat(blockedApprove2.statusCode()).isEqualTo(409);
        assertThat(MAPPER.readTree(blockedApprove2.body()).path("data").path("errorCode").asText())
                .isEqualTo("INVALID_STATE_TRANSITION");

        // ---- 8. Prove frozen old features remain immutable even after live workload & skill changes ----
        String firstTrainSnapId = scope1Train.get(0).snapshotId();
        RecommendationSnapshotEntity beforeMutationSnap = snapshotRepository.findByIdWithCandidates(firstTrainSnapId).orElseThrow();
        RecommendationSnapshotCandidateEntity origFitRow = beforeMutationSnap.getCandidates().stream()
                .filter(c -> c.getCandidateId().equals(candFit.id())).findFirst().orElseThrow();
        double origFitValue = origFitRow.getRankingRawFit();
        int origLoadValue = origFitRow.getStoredWorkloadValue();

        // Mutate candFit live skill temporarily (and restore before same-state compare)
        ensureSkill(candFit.id(), "Java", 1);
        JsonNode extraBg = createTask(pm1.jwt(), proj1, candFit.id(), List.of("Java"), "2026-12-30");
        startTask(pm1.jwt(), extraBg.path("id").asLong(), extraBg.path("version").asLong());

        RecommendationSnapshotEntity afterMutationSnap = snapshotRepository.findByIdWithCandidates(firstTrainSnapId).orElseThrow();
        RecommendationSnapshotCandidateEntity afterFitRow = afterMutationSnap.getCandidates().stream()
                .filter(c -> c.getCandidateId().equals(candFit.id())).findFirst().orElseThrow();
        assertThat(afterFitRow.getRankingRawFit()).isEqualTo(origFitValue);
        assertThat(afterFitRow.getStoredWorkloadValue()).isEqualTo(origLoadValue);
        assertThat(proposalRepository.findById(proposal1Id).orElseThrow().getTrainManifestSha256())
                .isEqualTo(frozenTrainSha);

        // Restore candFit live skill and workload (remove temporary extraBg) for exact same-state before/after activation fixture
        ensureSkill(candFit.id(), "Java", 5);
        long extraVer = taskRepository.findById(extraBg.path("id").asLong()).orElseThrow().effectiveVersion();
        HttpResponse<String> delExtra = send("DELETE",
                "/api/v1/tasks/" + extraBg.path("id").asLong() + "?expectedTaskVersion=" + extraVer,
                null, pm1.jwt(), Map.of("Idempotency-Key", UUID.randomUUID().toString()));
        assertThat(delExtra.statusCode()).as(delExtra.body()).isIn(200, 204);

        // ---- 9. Exact same live candidate-state fixture BEFORE activation ----
        JsonNode compareTask = createTask(pm1.jwt(), proj1, null, List.of("Java"), "2026-12-30");
        long compareTaskId = compareTask.path("id").asLong();

        HttpResponse<String> beforeActRec = send("POST", "/api/v1/ai/auto-assign",
                Map.of("projectId", proj1, "taskId", compareTaskId, "requiredSkills", List.of("Java"), "taskDifficulty", 5),
                pm1.jwt(), Map.of());
        assertThat(beforeActRec.statusCode()).isEqualTo(200);
        JsonNode beforeActData = MAPPER.readTree(beforeActRec.body()).path("data");
        assertThat(beforeActData.path("weightSource").asText()).isEqualTo("BASELINE");
        assertThat(beforeActData.path("weightVersion").asText()).isEqualTo("baseline-v1");
        assertThat(beforeActData.path("candidates").get(0).path("candidateId").asLong()).isEqualTo(candLight.id());
        // Auto-assign must NEVER auto-assign without explicit confirmation
        assertThat(taskRepository.findById(compareTaskId).orElseThrow().getAssigneeId()).isNull();

        // ---- 9b. The preview shows the flip before anybody approves it, and leaves no trace ----
        assertThat(get(admin, "/proposals/" + proposal1Id + "/preview").path("task").isNull())
                .as("no open task names its required skills yet").isTrue();
        jdbc.update("INSERT INTO task_required_skills (task_id, skill_id) SELECT ?, id FROM skills WHERE name = 'Java'",
                compareTaskId);
        String traces = "SELECT (SELECT count(*) FROM recommendation_snapshots) + (SELECT count(*) FROM ai_logs)";
        Long tracesBefore = jdbc.queryForObject(traces, Long.class);
        JsonNode preview = get(admin, "/proposals/" + proposal1Id + "/preview");
        assertThat(preview.path("task").path("taskId").asLong()).isEqualTo(compareTaskId);
        assertThat(userIds(preview.path("baseline"), "userId")).isEqualTo(userIds(beforeActData.path("candidates"), "candidateId"));
        assertThat(preview.path("learned").get(0).path("userId").asLong()).isEqualTo(candFit.id());
        assertThat(jdbc.queryForObject(traces, Long.class)).isEqualTo(tracesBefore);

        // ---- 10. Explicit Approve (does NOT auto-activate) -> Explicit Activate ----
        HttpResponse<String> approve1 = send("POST", "/api/v1/admin/ai/adaptive/proposals/" + proposal1Id + "/approve",
                Map.of("expectedVersion", eval1Data.path("version").asLong(),
                        "idempotencyKey", UUID.randomUUID().toString(),
                        "reason", "Verified holdout Top-1 and MRR improvement"),
                admin.jwt(), Map.of());
        assertThat(approve1.statusCode()).as(approve1.body()).isEqualTo(200);
        JsonNode approved1Data = MAPPER.readTree(approve1.body()).path("data");
        assertThat(approved1Data.path("status").asText()).isEqualTo("APPROVED");
        assertThat(approved1Data.path("activeInScope").asBoolean()).isFalse();

        // Still baseline after APPROVE (not auto-activated!)
        HttpResponse<String> afterApproveRec = send("POST", "/api/v1/ai/auto-assign",
                Map.of("projectId", proj1, "taskId", compareTaskId, "requiredSkills", List.of("Java"), "taskDifficulty", 5),
                pm1.jwt(), Map.of());
        assertThat(MAPPER.readTree(afterApproveRec.body()).path("data").path("weightSource").asText()).isEqualTo("BASELINE");

        // Now explicitly ACTIVATE
        HttpResponse<String> activate1 = send("POST", "/api/v1/admin/ai/adaptive/proposals/" + proposal1Id + "/activate",
                Map.of("expectedVersion", approved1Data.path("version").asLong(),
                        "expectedScopeRevision", approved1Data.path("scopeRevision").asLong(),
                        "idempotencyKey", UUID.randomUUID().toString()),
                admin.jwt(), Map.of());
        assertThat(activate1.statusCode()).as(activate1.body()).isEqualTo(200);
        JsonNode active1Data = MAPPER.readTree(activate1.body()).path("data");
        assertThat(active1Data.path("status").asText()).isEqualTo("ACTIVE");
        assertThat(active1Data.path("activeInScope").asBoolean()).isTrue();
        long activeScopeRev = active1Data.path("scopeRevision").asLong();

        // ---- 11. Exact same live candidate-state fixture AFTER activation -> ranking flips ONLY for Scope 1 ----
        HttpResponse<String> afterActRec = send("POST", "/api/v1/ai/auto-assign",
                Map.of("projectId", proj1, "taskId", compareTaskId, "requiredSkills", List.of("Java"), "taskDifficulty", 5),
                pm1.jwt(), Map.of());
        assertThat(afterActRec.statusCode()).isEqualTo(200);
        JsonNode afterActData = MAPPER.readTree(afterActRec.body()).path("data");
        assertThat(afterActData.path("weightSource").asText()).isEqualTo("ADAPTIVE");
        assertThat(afterActData.path("weightVersion").asText()).isEqualTo("adaptive:" + proposal1Id);
        assertThat(afterActData.path("candidates").get(0).path("candidateId").asLong()).isEqualTo(candFit.id());
        // Confirm button still required: task remains unassigned!
        assertThat(taskRepository.findById(compareTaskId).orElseThrow().getAssigneeId()).isNull();

        assertThat(userIds(afterActData.path("candidates"), "candidateId")).isEqualTo(userIds(preview.path("learned"), "userId"));
        assertThat(scopeRow(admin, "", proj1, pm1.id()).path("status").asText()).isEqualTo("ACTIVE");

        // Other PM in same project stays BASELINE!
        HttpResponse<String> otherPmRec = send("POST", "/api/v1/ai/auto-assign",
                Map.of("projectId", proj1, "taskId", compareTaskId, "requiredSkills", List.of("Java"), "taskDifficulty", 5),
                pmDistractor.jwt(), Map.of());
        assertThat(MAPPER.readTree(otherPmRec.body()).path("data").path("weightSource").asText()).isEqualTo("BASELINE");
        assertThat(MAPPER.readTree(otherPmRec.body()).path("data").path("candidates").get(0).path("candidateId").asLong())
                .isEqualTo(candLight.id());

        // ---- 12. Rollback to baseline restores exact baseline ranking ----
        HttpResponse<String> rollbackResp = send("POST", "/api/v1/admin/ai/adaptive/scopes/rollback",
                Map.of("projectId", proj1, "managerId", pm1.id(), "mode", "BALANCED",
                        "expectedScopeRevision", activeScopeRev,
                        "idempotencyKey", UUID.randomUUID().toString(),
                        "reason", "Rollback to baseline for verification"),
                admin.jwt(), Map.of());
        assertThat(rollbackResp.statusCode()).as(rollbackResp.body()).isEqualTo(200);
        long postRollbackRev = MAPPER.readTree(rollbackResp.body()).path("data").path("scope").path("scopeRevision").asLong();
        assertThat(scopeRow(admin, "", proj1, pm1.id()).path("status").asText()).isEqualTo("READY");

        HttpResponse<String> afterRollbackRec = send("POST", "/api/v1/ai/auto-assign",
                Map.of("projectId", proj1, "taskId", compareTaskId, "requiredSkills", List.of("Java"), "taskDifficulty", 5),
                pm1.jwt(), Map.of());
        assertThat(MAPPER.readTree(afterRollbackRec.body()).path("data").path("weightSource").asText()).isEqualTo("BASELINE");
        assertThat(MAPPER.readTree(afterRollbackRec.body()).path("data").path("candidates").get(0).path("candidateId").asLong())
                .isEqualTo(candLight.id());

        // ---- 13. Re-activate proposal via rollback-to-target, then REOPEN a reviewed task -> immediate invalidation ----
        HttpResponse<String> reactivateResp = send("POST", "/api/v1/admin/ai/adaptive/scopes/rollback",
                Map.of("projectId", proj1, "managerId", pm1.id(), "mode", "BALANCED",
                        "targetProposalId", proposal1Id,
                        "expectedScopeRevision", postRollbackRev,
                        "idempotencyKey", UUID.randomUUID().toString(),
                        "reason", "Restore prior validated adaptive weights"),
                admin.jwt(), Map.of());
        assertThat(reactivateResp.statusCode()).as(reactivateResp.body()).isEqualTo(200);

        // Confirm adaptive is active again
        HttpResponse<String> activeAgainRec = send("POST", "/api/v1/ai/auto-assign",
                Map.of("projectId", proj1, "taskId", compareTaskId, "requiredSkills", List.of("Java"), "taskDifficulty", 5),
                pm1.jwt(), Map.of());
        assertThat(MAPPER.readTree(activeAgainRec.body()).path("data").path("weightSource").asText()).isEqualTo("ADAPTIVE");

        // Reopen one VALIDATION reviewed task via real workflow reopen HTTP API
        long valTaskToReopen = scope1Val.get(0).taskId();
        long reopenTaskVer = taskRepository.findById(valTaskToReopen).orElseThrow().effectiveVersion();
        HttpResponse<String> reopenResp = send("POST", "/api/v1/tasks/" + valTaskToReopen + "/workflow/reopen",
                Map.of("expectedTaskVersion", reopenTaskVer,
                        "requestId", UUID.randomUUID().toString(),
                        "reason", "Found regression during UAT"),
                pm1Reviewer.jwt(), Map.of());
        assertThat(reopenResp.statusCode()).as(reopenResp.body()).isEqualTo(200);

        // Immediately on next recommendation (even BEFORE journal replay!), resolver falls back to BASELINE!
        HttpResponse<String> postReopenRec = send("POST", "/api/v1/ai/auto-assign",
                Map.of("projectId", proj1, "taskId", compareTaskId, "requiredSkills", List.of("Java"), "taskDifficulty", 5),
                pm1.jwt(), Map.of());
        assertThat(MAPPER.readTree(postReopenRec.body()).path("data").path("weightSource").asText()).isEqualTo("BASELINE");
        assertThat(MAPPER.readTree(postReopenRec.body()).path("data").path("candidates").get(0).path("candidateId").asLong())
                .isEqualTo(candLight.id());

        // Admin proposal detail reflects INVALIDATED status & reason
        HttpResponse<String> detailAfterReopen = send("GET", "/api/v1/admin/ai/adaptive/proposals/" + proposal1Id,
                null, admin.jwt(), Map.of());
        assertThat(detailAfterReopen.statusCode()).isEqualTo(200);
        assertThat(MAPPER.readTree(detailAfterReopen.body()).path("data").path("status").asText())
                .isEqualTo("INVALIDATED");
    }

    private CompletedTaskSample runFullTaskCycle(
            long projectId,
            UserFixture manager,
            UserFixture independentReviewer,
            UserFixture chosenCandidate,
            List<String> requiredSkills,
            String decisionType,
            int qualityRating) throws Exception {
        JsonNode task = createTask(manager.jwt(), projectId, null, requiredSkills, "2026-12-30");
        long taskId = task.path("id").asLong();
        long taskVersion = task.path("version").asLong();

        HttpResponse<String> recResp = send("POST", "/api/v1/ai/auto-assign",
                Map.of("projectId", projectId, "taskId", taskId, "requiredSkills", requiredSkills, "taskDifficulty", 5),
                manager.jwt(), Map.of());
        assertThat(recResp.statusCode()).as(recResp.body()).isEqualTo(200);
        JsonNode recData = MAPPER.readTree(recResp.body()).path("data");
        String snapshotId = recData.path("snapshotId").asText();

        HttpResponse<String> decResp = send("POST", "/api/v1/ai/recommendations/" + snapshotId + "/decisions",
                Map.of("decisionType", decisionType,
                        "selectedCandidateId", chosenCandidate.id(),
                        "taskId", taskId,
                        "expectedTaskVersion", taskVersion),
                manager.jwt(), Map.of("Idempotency-Key", UUID.randomUUID().toString()));
        assertThat(decResp.statusCode()).as(decResp.body()).isEqualTo(200);
        String decisionId = MAPPER.readTree(decResp.body()).path("data").path("decisionId").asText();

        TaskEntity assigned = taskRepository.findById(taskId).orElseThrow();
        startTask(manager.jwt(), taskId, assigned.effectiveVersion());
        long inProgVer = taskRepository.findById(taskId).orElseThrow().effectiveVersion();
        ProjectFileEntity proof = createEvidenceFile(projectId, chosenCandidate.id());

        HttpResponse<String> subResp = send("POST", "/api/v1/tasks/" + taskId + "/workflow/submit",
                Map.of("expectedTaskVersion", inProgVer,
                        "requestId", UUID.randomUUID().toString(),
                        "summary", "Completed deliverable",
                        "evidenceProjectFileIds", List.of(proof.getId())),
                chosenCandidate.jwt(), Map.of());
        assertThat(subResp.statusCode()).as(subResp.body()).isEqualTo(200);
        long subId = MAPPER.readTree(subResp.body()).path("data").path("submissionId").asLong();
        long revVer = MAPPER.readTree(subResp.body()).path("data").path("taskVersion").asLong();

        HttpResponse<String> revResp = send("POST", "/api/v1/tasks/" + taskId + "/workflow/review",
                Map.of("submissionId", subId,
                        "expectedTaskVersion", revVer,
                        "requestId", UUID.randomUUID().toString(),
                        "decision", "ACCEPT",
                        "qualityRating", qualityRating,
                        "feedback", "Independent UAT review accepted",
                        "evidenceSummary", "Verified deliverable proof"),
                independentReviewer.jwt(), Map.of());
        assertThat(revResp.statusCode()).as(revResp.body()).isEqualTo(200);
        return new CompletedTaskSample(taskId, snapshotId, decisionId);
    }

    private UserFixture createUser(UserRole role, String fullName) throws Exception {
        String email = "p9-uat-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
        UserEntity user = new UserEntity();
        user.setEmail(email);
        user.setFullName(fullName);
        user.setRole(role);
        user.setStatus(UserStatus.AVAILABLE);
        user.setAccountState(AccountLifecycle.ACTIVE);
        user.setPassword(context.getBean(PasswordEncoder.class).encode("Pass!12345"));
        user.setEmailVerified(true);
        user = context.getBean(UserRepository.class).saveAndFlush(user);

        HttpResponse<String> login = send("POST", "/api/v1/auth/login",
                Map.of("email", email, "password", "Pass!12345"), null, Map.of());
        assertThat(login.statusCode()).as(login.body()).isEqualTo(200);
        String jwt = MAPPER.readTree(login.body()).path("data").path("token").asText();
        return new UserFixture(user.getId(), email, jwt);
    }

    private long createProject(String jwt, String name) throws Exception {
        HttpResponse<String> resp = send("POST", "/api/v1/projects",
                Map.of("name", name, "timezoneId", "UTC"), jwt, Map.of());
        assertThat(resp.statusCode()).as(resp.body()).isEqualTo(201);
        return MAPPER.readTree(resp.body()).path("data").path("id").asLong();
    }

    private void addMember(long projectId, long userId, MemberRole role) {
        memberRepository.saveAndFlush(ProjectMemberEntity.builder()
                .projectId(projectId).userId(userId).role(role).build());
    }

    private void ensureSkill(long userId, String skillName, int proficiency) {
        SkillRepository skillRepo = context.getBean(SkillRepository.class);
        SkillEntity skill = skillRepo.findByName(skillName).orElseGet(() -> {
            SkillEntity s = new SkillEntity();
            s.setName(skillName);
            s.setDescription("UAT fixture skill");
            s.setIsActive(true);
            return skillRepo.saveAndFlush(s);
        });
        UserEntity user = context.getBean(UserRepository.class).findById(userId).orElseThrow();
        UserSkillRepository userSkillRepo = context.getBean(UserSkillRepository.class);
        UserSkillId id = new UserSkillId(userId, skill.getId());
        UserSkillEntity entity = userSkillRepo.findById(id)
                .orElseGet(() -> UserSkillEntity.builder().id(id).user(user).skill(skill).build());
        entity.setLevel(proficiency);
        userSkillRepo.saveAndFlush(entity);
    }

    private JsonNode createTask(String jwt, long projectId, Long assigneeId, List<String> skills, String dueDate) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("projectId", projectId);
        body.put("title", "UAT Task " + UUID.randomUUID().toString().substring(0, 6));
        body.put("description", "P9 UAT task");
        body.put("difficultyLevel", 5);
        body.put("requestId", UUID.randomUUID().toString());
        if (assigneeId != null) body.put("assigneeId", assigneeId);
        if (skills != null) body.put("requiredSkills", skills);
        if (dueDate != null) body.put("dueDate", dueDate);
        HttpResponse<String> created = send("POST", "/api/v1/tasks", body, jwt, Map.of());
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        return MAPPER.readTree(created.body()).path("data");
    }

    private void startTask(String jwt, long taskId, long expectedVersion) throws Exception {
        HttpResponse<String> started = send("PATCH", "/api/v1/tasks/" + taskId,
                Map.of("expectedTaskVersion", expectedVersion,
                        "requestId", UUID.randomUUID().toString(),
                        "status", "IN_PROGRESS"),
                jwt, Map.of());
        assertThat(started.statusCode()).as(started.body()).isEqualTo(200);
    }

    private ProjectFileEntity createEvidenceFile(long projectId, long uploaderId) {
        return projectFileRepository.saveAndFlush(ProjectFileEntity.builder()
                .projectId(projectId)
                .uploaderId(uploaderId)
                .fileName("uat-" + UUID.randomUUID() + ".pdf")
                .originalName("uat-proof.pdf")
                .fileSize(1024L)
                .contentType("application/pdf")
                .storageKey("projects/" + projectId + "/files/" + UUID.randomUUID() + ".pdf")
                .storageBucket("documents")
                .build());
    }

    private static JsonNode get(UserFixture admin, String path) throws Exception {
        HttpResponse<String> response = send("GET", "/api/v1/admin/ai/adaptive" + path, null, admin.jwt(), Map.of());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return MAPPER.readTree(response.body()).path("data");
    }

    private static JsonNode scopeRow(UserFixture admin, String search, long projectId, long managerId) throws Exception {
        for (JsonNode row : get(admin, "/scopes?size=50&projectId=" + projectId + "&q=" + search).path("items")) {
            if (row.path("managerId").asLong() == managerId) {
                return row;
            }
        }
        throw new AssertionError("No scope row for manager " + managerId + " in project " + projectId);
    }

    private static List<Long> userIds(JsonNode rows, String field) {
        List<Long> ids = new ArrayList<>();
        rows.forEach(row -> ids.add(row.path(field).asLong()));
        return ids;
    }

    private static HttpResponse<String> send(String method, String path, Object body, String jwt, Map<String, String> headers)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json");
        if (jwt != null && !jwt.isBlank()) {
            builder.header("Authorization", "Bearer " + jwt);
        }
        headers.forEach(builder::header);
        if (body == null && ("GET".equals(method) || "DELETE".equals(method))) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.ofString(""));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)));
        }
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String[] appArgs() {
        return new String[]{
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
                "--ai.adaptive.learning-enabled=true",
                "--ai.gemini.api-key=local-dummy-p9-uat",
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
    static class UatTestConfig {
        @Bean
        @Primary
        MutableClock uatClock() {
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

        void advance(Duration delta) {
            this.instant = this.instant.plus(delta);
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
