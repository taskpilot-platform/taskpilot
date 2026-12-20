package com.taskpilot.app.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchAuditEventRepository;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchAuditEventType;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalRepository;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalStatus;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalService;
import com.taskpilot.ai.dto.MetricDataStatus;
import com.taskpilot.ai.dto.RecommendationDecisionSource;
import com.taskpilot.ai.dto.RecommendationDecisionType;
import com.taskpilot.ai.dto.RecommendationRequestSource;
import com.taskpilot.ai.entity.AdaptiveReviewedOutcomeEntity;
import com.taskpilot.ai.entity.RecommendationDecisionEventEntity;
import com.taskpilot.ai.entity.RecommendationSnapshotCandidateEntity;
import com.taskpilot.ai.entity.RecommendationSnapshotEntity;
import com.taskpilot.ai.heuristic.BaselineHeuristicSnapshot;
import com.taskpilot.ai.heuristic.BaselineHeuristicSnapshotReader;
import com.taskpilot.ai.heuristic.NormalizedScores;
import com.taskpilot.ai.repository.AdaptiveReviewedOutcomeRepository;
import com.taskpilot.ai.repository.RecommendationDecisionEventRepository;
import com.taskpilot.ai.repository.RecommendationSnapshotRepository;
import com.taskpilot.app.TaskPilotApplication;
import com.taskpilot.app.migration.MigrationDatabaseConfiguration;
import com.taskpilot.infrastructure.notification.OneSignalService;
import com.taskpilot.infrastructure.storage.StorageService;
import com.taskpilot.projects.common.entity.ProjectEntity;
import com.taskpilot.projects.common.entity.ProjectMemberEntity;
import com.taskpilot.projects.common.enums.HeuristicMode;
import com.taskpilot.projects.common.enums.MemberRole;
import com.taskpilot.projects.common.enums.ProjectStatus;
import com.taskpilot.projects.common.repository.ProjectMemberRepository;
import com.taskpilot.projects.common.repository.ProjectRepository;
import com.taskpilot.users.common.entity.UserEntity;
import com.taskpilot.users.common.enums.AccountLifecycle;
import com.taskpilot.users.common.enums.UserRole;
import com.taskpilot.users.common.enums.UserStatus;
import com.taskpilot.users.common.repository.UserRepository;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Real PostgreSQL 17 + Spring Boot HTTP integration suite for P9 B2 lifecycle contracts:
 * - Auth 401/403 (member & PM rejected from global admin P9 endpoints)
 * - Scoped AdaptiveApiExceptionHandler (data.errorCode/params in existing ApiResponse envelope)
 *   without breaking global validation or BusinessException responses
 * - Feature flag OFF default (GET works, mutations -> 409 ADAPTIVE_DISABLED)
 * - Generate/Evaluate/Approve/Activate/Rollback state machine, idempotency, stale version/revision 409s
 * - Real 2-thread PostgreSQL concurrent activation race (strictly 1 winner, 1 409, 1 ACTIVATE audit)
 * - Rollback to previous valid proposal, invalid target 409 preserving active pointer, rollback to baseline
 */
@Testcontainers
class P9AdaptiveLifecyclePostgresIntegrationTest {

    private static final String TEST_JWT_SECRET = "taskpilot-test-only-p9-lifecycle-pg17-jwt-key-2026-32bytes";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final Instant CUTOFF = Instant.parse("2026-12-10T00:00:00Z");
    private static final Instant EVAL_AS_OF = Instant.parse("2026-12-14T00:00:00Z");
    private static final AtomicLong SEQ = new AtomicLong(10_000L);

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
    private static AdaptiveProposalService proposalService;
    private static BaselineHeuristicSnapshotReader baselineReader;
    private static AdaptiveBatchAuditEventRepository auditRepo;
    private static AdaptiveBatchProposalRepository proposalRepo;
    private static RecommendationSnapshotRepository snapshotRepo;
    private static RecommendationDecisionEventRepository decisionRepo;
    private static AdaptiveReviewedOutcomeRepository outcomeRepo;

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

        context = new SpringApplicationBuilder(TaskPilotApplication.class, FakeP9Config.class).run(appArgs());
        int port = ((WebServerApplicationContext) context).getWebServer().getPort();
        baseUrl = "http://127.0.0.1:" + port;

        jdbc = context.getBean(JdbcTemplate.class);
        proposalService = context.getBean(AdaptiveProposalService.class);
        baselineReader = context.getBean(BaselineHeuristicSnapshotReader.class);
        auditRepo = context.getBean(AdaptiveBatchAuditEventRepository.class);
        proposalRepo = context.getBean(AdaptiveBatchProposalRepository.class);
        snapshotRepo = context.getBean(RecommendationSnapshotRepository.class);
        decisionRepo = context.getBean(RecommendationDecisionEventRepository.class);
        outcomeRepo = context.getBean(AdaptiveReviewedOutcomeRepository.class);
    }

    @AfterAll
    static void stopApp() {
        if (context != null) {
            context.close();
        }
    }

    @BeforeEach
    void resetBaselineSettings() {
        // Default flag is OFF in application.yml; reset baseline setting deterministically
        jdbc.update("""
                INSERT INTO public.system_settings (key_name, value_json, description)
                VALUES ('heuristic.weights', '{"BALANCED":{"fit":0.30,"load":0.50,"perf":0.20},"URGENT":{"fit":0.25,"load":0.60,"perf":0.15},"TRAINING":{"fit":0.70,"load":0.15,"perf":0.15}}'::jsonb, 'P9 test weights')
                ON CONFLICT (key_name) DO UPDATE SET value_json = EXCLUDED.value_json
                """);
        jdbc.update("""
                INSERT INTO public.system_settings (key_name, value_json, description)
                VALUES ('heuristic.normalization', '{"BALANCED":{"fit":"BENCHMARK_BENEFIT","load":"BENCHMARK_BENEFIT","perf":"BENCHMARK_BENEFIT"},"URGENT":{"fit":"BENCHMARK_BENEFIT","load":"BENCHMARK_BENEFIT","perf":"BENCHMARK_BENEFIT"},"TRAINING":{"fit":"BENCHMARK_BENEFIT","load":"BENCHMARK_BENEFIT","perf":"BENCHMARK_BENEFIT"}}'::jsonb, 'P9 test norm')
                ON CONFLICT (key_name) DO UPDATE SET value_json = EXCLUDED.value_json
                """);
    }

    @Test
    void defaultFeatureFlagIsOffEnforcesAuthErrorsAndPreservesGlobalHandlers() throws Exception {
        // Verify default property ai.adaptive.learning-enabled is FALSE on fresh boot
        assertThat(proposalService.isLearningEnabled()).isFalse();

        UserFixture admin = createUser(UserRole.ADMIN);
        UserFixture pm = createUser(UserRole.USER);
        long projectId = createProjectWithManager(pm.id());

        // 401 unauthenticated
        HttpResponse<String> unauth = send("GET", "/api/v1/admin/ai/adaptive/proposals", null, null);
        assertThat(unauth.statusCode()).isEqualTo(401);

        // 403 non-admin PM cannot access admin P9 endpoints
        HttpResponse<String> forbidden = send("GET", "/api/v1/admin/ai/adaptive/proposals", null, pm.jwt());
        assertThat(forbidden.statusCode()).isEqualTo(403);

        // Flag OFF: GET works and reports learningEnabled=false
        HttpResponse<String> listOff = send("GET",
                "/api/v1/admin/ai/adaptive/proposals?projectId=" + projectId + "&managerId=" + pm.id() + "&mode=BALANCED",
                null, admin.jwt());
        assertThat(listOff.statusCode()).isEqualTo(200);
        assertThat(MAPPER.readTree(listOff.body()).path("data").path("learningEnabled").asBoolean()).isFalse();

        // Flag OFF: mutation returns structured 409 ADAPTIVE_DISABLED inside standard ApiResponse envelope
        HttpResponse<String> genOff = send("POST", "/api/v1/admin/ai/adaptive/proposals", Map.of(
                "projectId", projectId,
                "managerId", pm.id(),
                "mode", "BALANCED",
                "cutoffAt", CUTOFF.toString(),
                "idempotencyKey", "off-gen-" + UUID.randomUUID()), admin.jwt());
        assertThat(genOff.statusCode()).isEqualTo(409);
        JsonNode errJson = MAPPER.readTree(genOff.body());
        assertThat(errJson.path("status").asInt()).isEqualTo(409);
        assertThat(errJson.has("timestamp")).isTrue();
        assertThat(errJson.path("data").path("errorCode").asText()).isEqualTo("ADAPTIVE_DISABLED");
        assertThat(errJson.path("data").has("params")).isTrue();

        // Validation error still handled cleanly by GlobalExceptionHandler (400, no envelope breakage)
        HttpResponse<String> invalidReq = send("POST", "/api/v1/admin/ai/adaptive/proposals", Map.of(
                "mode", "BALANCED"), admin.jwt());
        assertThat(invalidReq.statusCode()).isEqualTo(400);
        assertThat(MAPPER.readTree(invalidReq.body()).path("status").asInt()).isEqualTo(400);

        // Existing BusinessException (e.g., invalid mode on dataset-report) still handled by GlobalExceptionHandler
        HttpResponse<String> bizErr = send("GET", "/api/v1/admin/ai/adaptive/dataset-report?mode=BOGUS", null, admin.jwt());
        assertThat(bizErr.statusCode()).isEqualTo(400);
        assertThat(MAPPER.readTree(bizErr.body()).path("status").asInt()).isEqualTo(400);
    }

    @Test
    void fullLifecycleIdempotencyStaleVersionsNoImprovementConcurrentActivationAndRollback() throws Exception {
        proposalService.setLearningEnabled(true);
        try {
            UserFixture admin = createUser(UserRole.ADMIN);
            UserFixture pmImprove = createUser(UserRole.USER);
            UserFixture pmNoImprove = createUser(UserRole.USER);
            UserFixture candHighFit = createUser(UserRole.USER);
            UserFixture candLowLoad = createUser(UserRole.USER);

            long projectA = createProjectWithManager(pmImprove.id());
            long projectB = createProjectWithManager(pmNoImprove.id());

            BaselineHeuristicSnapshot baseline = baselineReader.read("BALANCED");

            // Insufficient data (<20) -> 409 INSUFFICIENT_TRAIN_DATA
            HttpResponse<String> insuf = send("POST", "/api/v1/admin/ai/adaptive/proposals", Map.of(
                    "projectId", projectA, "managerId", pmImprove.id(), "mode", "BALANCED",
                    "cutoffAt", CUTOFF.toString(), "idempotencyKey", "insuf-" + UUID.randomUUID()), admin.jwt());
            assertThat(insuf.statusCode()).isEqualTo(409);
            assertThat(MAPPER.readTree(insuf.body()).path("data").path("errorCode").asText())
                    .isEqualTo("INSUFFICIENT_TRAIN_DATA");

            // Seed 20 TRAIN + 6 VALIDATION for projectA where PM consistently chooses high-fit candHighFit over low-load candLowLoad
            seedReviewedSamples(projectA, pmImprove.id(), candHighFit.id(), candLowLoad.id(), baseline,
                    20, 6, true, true);

            // Seed 20 TRAIN + 6 VALIDATION for projectB where baseline ALREADY wins on validation (NO_IMPROVEMENT)
            seedReviewedSamples(projectB, pmNoImprove.id(), candHighFit.id(), candLowLoad.id(), baseline,
                    20, 6, true, false);

            // Stale expectedBaselineFingerprint -> 409 BASELINE_DRIFT
            HttpResponse<String> driftGen = send("POST", "/api/v1/admin/ai/adaptive/proposals", Map.of(
                    "projectId", projectA, "managerId", pmImprove.id(), "mode", "BALANCED",
                    "cutoffAt", CUTOFF.toString(),
                    "idempotencyKey", "drift-" + UUID.randomUUID(),
                    "expectedBaselineFingerprint", "0".repeat(64)), admin.jwt());
            assertThat(driftGen.statusCode()).isEqualTo(409);
            assertThat(MAPPER.readTree(driftGen.body()).path("data").path("errorCode").asText())
                    .isEqualTo("BASELINE_DRIFT");

            // Generate proposal P1 with idempotency retry & mismatch test
            String genKey1 = "gen-p1-" + UUID.randomUUID();
            HttpResponse<String> gen1 = send("POST", "/api/v1/admin/ai/adaptive/proposals", Map.of(
                    "projectId", projectA, "managerId", pmImprove.id(), "mode", "BALANCED",
                    "cutoffAt", CUTOFF.toString(), "idempotencyKey", genKey1,
                    "expectedBaselineFingerprint", baseline.baselineFingerprint()), admin.jwt());
            assertThat(gen1.statusCode()).as(gen1.body()).isEqualTo(200);
            JsonNode p1 = MAPPER.readTree(gen1.body()).path("data");
            String p1Id = p1.path("proposalId").asText();
            assertThat(p1.path("status").asText()).isEqualTo("WAITING_VALIDATION");
            assertThat(p1.path("weightVersion").asText()).isEqualTo("adaptive:" + p1Id);
            assertThat(p1.path("weightVersion").asText().length()).isLessThanOrEqualTo(64);
            assertThat(p1.path("trainSampleCount").asInt()).isEqualTo(20);

            // Same key + same payload -> idempotent replay returns same proposalId
            HttpResponse<String> gen1Replay = send("POST", "/api/v1/admin/ai/adaptive/proposals", Map.of(
                    "projectId", projectA, "managerId", pmImprove.id(), "mode", "BALANCED",
                    "cutoffAt", CUTOFF.toString(), "idempotencyKey", genKey1,
                    "expectedBaselineFingerprint", baseline.baselineFingerprint()), admin.jwt());
            assertThat(gen1Replay.statusCode()).isEqualTo(200);
            assertThat(MAPPER.readTree(gen1Replay.body()).path("data").path("proposalId").asText()).isEqualTo(p1Id);

            // Same key + different payload -> 409 IDEMPOTENCY_PAYLOAD_MISMATCH
            HttpResponse<String> gen1Mismatch = send("POST", "/api/v1/admin/ai/adaptive/proposals", Map.of(
                    "projectId", projectA, "managerId", pmImprove.id(), "mode", "BALANCED",
                    "cutoffAt", CUTOFF.minusSeconds(60).toString(), "idempotencyKey", genKey1), admin.jwt());
            assertThat(gen1Mismatch.statusCode()).isEqualTo(409);
            assertThat(MAPPER.readTree(gen1Mismatch.body()).path("data").path("errorCode").asText())
                    .isEqualTo("IDEMPOTENCY_PAYLOAD_MISMATCH");

            // Cannot approve or activate while WAITING_VALIDATION
            HttpResponse<String> approveWaiting = send("POST",
                    "/api/v1/admin/ai/adaptive/proposals/" + p1Id + "/approve",
                    Map.of("expectedVersion", p1.path("version").asLong(),
                            "idempotencyKey", "app-wait-" + UUID.randomUUID(),
                            "reason", "Premature"), admin.jwt());
            assertThat(approveWaiting.statusCode()).isEqualTo(409);
            assertThat(MAPPER.readTree(approveWaiting.body()).path("data").path("errorCode").asText())
                    .isEqualTo("INVALID_STATE_TRANSITION");

            // Evaluate P1 -> REVIEWABLE with frozen validation hash
            HttpResponse<String> eval1 = send("POST",
                    "/api/v1/admin/ai/adaptive/proposals/" + p1Id + "/evaluate",
                    Map.of("evaluationAsOf", EVAL_AS_OF.toString(),
                            "expectedVersion", p1.path("version").asLong(),
                            "idempotencyKey", "eval-p1-" + UUID.randomUUID()), admin.jwt());
            assertThat(eval1.statusCode()).as(eval1.body()).isEqualTo(200);
            JsonNode p1Eval = MAPPER.readTree(eval1.body()).path("data");
            assertThat(p1Eval.path("status").asText()).isEqualTo("REVIEWABLE");
            assertThat(p1Eval.path("validationSampleCount").asInt()).isEqualTo(6);
            assertThat(p1Eval.path("validationMetrics").path("top1DeltaCount").asInt()).isGreaterThanOrEqualTo(1);
            assertThat(p1Eval.path("validationManifestSha256").asText()).hasSize(64);

            // Cannot bypass approval: activating REVIEWABLE returns 409 INVALID_STATE_TRANSITION
            HttpResponse<String> bypassApprove = send("POST",
                    "/api/v1/admin/ai/adaptive/proposals/" + p1Id + "/activate",
                    Map.of("expectedVersion", p1Eval.path("version").asLong(),
                            "expectedScopeRevision", 0L,
                            "idempotencyKey", "bypass-" + UUID.randomUUID()), admin.jwt());
            assertThat(bypassApprove.statusCode()).isEqualTo(409);
            assertThat(MAPPER.readTree(bypassApprove.body()).path("data").path("errorCode").asText())
                    .isEqualTo("INVALID_STATE_TRANSITION");

            // Stale version on approve -> 409 STALE_PROPOSAL_VERSION
            HttpResponse<String> staleApprove = send("POST",
                    "/api/v1/admin/ai/adaptive/proposals/" + p1Id + "/approve",
                    Map.of("expectedVersion", 999L,
                            "idempotencyKey", "stale-app-" + UUID.randomUUID(),
                            "reason", "Stale"), admin.jwt());
            assertThat(staleApprove.statusCode()).isEqualTo(409);
            assertThat(MAPPER.readTree(staleApprove.body()).path("data").path("errorCode").asText())
                    .isEqualTo("STALE_PROPOSAL_VERSION");

            // Approve P1 -> APPROVED (must NOT auto-activate!)
            HttpResponse<String> app1 = send("POST",
                    "/api/v1/admin/ai/adaptive/proposals/" + p1Id + "/approve",
                    Map.of("expectedVersion", p1Eval.path("version").asLong(),
                            "idempotencyKey", "app-p1-" + UUID.randomUUID(),
                            "reason", "Verified exploratory holdout improvement"), admin.jwt());
            assertThat(app1.statusCode()).isEqualTo(200);
            JsonNode p1App = MAPPER.readTree(app1.body()).path("data");
            assertThat(p1App.path("status").asText()).isEqualTo("APPROVED");
            assertThat(p1App.path("activeInScope").asBoolean()).isFalse();

            // Generate, evaluate, and approve a SECOND proposal P2 in the same scope to race against P1 on PG17!
            HttpResponse<String> gen2 = send("POST", "/api/v1/admin/ai/adaptive/proposals", Map.of(
                    "projectId", projectA, "managerId", pmImprove.id(), "mode", "BALANCED",
                    "cutoffAt", CUTOFF.toString(), "idempotencyKey", "gen-p2-" + UUID.randomUUID()), admin.jwt());
            assertThat(gen2.statusCode()).isEqualTo(200);
            JsonNode p2 = MAPPER.readTree(gen2.body()).path("data");
            String p2Id = p2.path("proposalId").asText();

            HttpResponse<String> eval2 = send("POST",
                    "/api/v1/admin/ai/adaptive/proposals/" + p2Id + "/evaluate",
                    Map.of("evaluationAsOf", EVAL_AS_OF.toString(),
                            "expectedVersion", p2.path("version").asLong(),
                            "idempotencyKey", "eval-p2-" + UUID.randomUUID()), admin.jwt());
            assertThat(eval2.statusCode()).isEqualTo(200);
            JsonNode p2Eval = MAPPER.readTree(eval2.body()).path("data");
            // Second proposal reusing exact same holdout MUST flag holdoutReused=true!
            assertThat(p2Eval.path("holdoutReused").asBoolean()).isTrue();

            HttpResponse<String> app2 = send("POST",
                    "/api/v1/admin/ai/adaptive/proposals/" + p2Id + "/approve",
                    Map.of("expectedVersion", p2Eval.path("version").asLong(),
                            "idempotencyKey", "app-p2-" + UUID.randomUUID(),
                            "reason", "Second approved proposal for concurrency race"), admin.jwt());
            assertThat(app2.statusCode()).isEqualTo(200);
            JsonNode p2App = MAPPER.readTree(app2.body()).path("data");

            // REAL 2-THREAD CONCURRENT ACTIVATION AT SAME scopeRevision=0 on PostgreSQL 17!
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<HttpResponse<String>> f1 = pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return send("POST", "/api/v1/admin/ai/adaptive/proposals/" + p1Id + "/activate",
                            Map.of("expectedVersion", p1App.path("version").asLong(),
                                    "expectedScopeRevision", 0L,
                                    "idempotencyKey", "race-act-1-" + UUID.randomUUID()), admin.jwt());
                });
                Future<HttpResponse<String>> f2 = pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return send("POST", "/api/v1/admin/ai/adaptive/proposals/" + p2Id + "/activate",
                            Map.of("expectedVersion", p2App.path("version").asLong(),
                                    "expectedScopeRevision", 0L,
                                    "idempotencyKey", "race-act-2-" + UUID.randomUUID()), admin.jwt());
                });
                ready.await();
                start.countDown();

                HttpResponse<String> r1 = f1.get();
                HttpResponse<String> r2 = f2.get();
                List<Integer> codes = List.of(r1.statusCode(), r2.statusCode());
                assertThat(codes).containsExactlyInAnyOrder(200, 409);

                HttpResponse<String> winnerResp = r1.statusCode() == 200 ? r1 : r2;
                HttpResponse<String> loserResp = r1.statusCode() == 409 ? r1 : r2;
                assertThat(MAPPER.readTree(loserResp.body()).path("data").path("errorCode").asText())
                        .isEqualTo("STALE_SCOPE_REVISION");

                String winnerId = MAPPER.readTree(winnerResp.body()).path("data").path("proposalId").asText();
                String loserId = winnerId.equals(p1Id) ? p2Id : p1Id;
                String scopeId = MAPPER.readTree(winnerResp.body()).path("data").path("scopeId").asText();

                long activateAuditCount = auditRepo.findByScopeIdOrderByOccurredAtDescEventIdDesc(scopeId).stream()
                        .filter(e -> e.getEventType() == AdaptiveBatchAuditEventType.ACTIVATE)
                        .count();
                assertThat(activateAuditCount).isEqualTo(1L);

                // Activate the loser cleanly at revision 1 so both proposals have everActivated=true, then test rollback!
                HttpResponse<String> loserDetail = send("GET", "/api/v1/admin/ai/adaptive/proposals/" + loserId, null, admin.jwt());
                long loserVer = MAPPER.readTree(loserDetail.body()).path("data").path("version").asLong();
                HttpResponse<String> actSecond = send("POST",
                        "/api/v1/admin/ai/adaptive/proposals/" + loserId + "/activate",
                        Map.of("expectedVersion", loserVer,
                                "expectedScopeRevision", 1L,
                                "idempotencyKey", "act-second-" + UUID.randomUUID()), admin.jwt());
                assertThat(actSecond.statusCode()).isEqualTo(200);

                // Generate NO_IMPROVEMENT proposal in projectB and verify it CANNOT be approved/activated or rolled back into projectA!
                HttpResponse<String> genB = send("POST", "/api/v1/admin/ai/adaptive/proposals", Map.of(
                        "projectId", projectB, "managerId", pmNoImprove.id(), "mode", "BALANCED",
                        "cutoffAt", CUTOFF.toString(), "idempotencyKey", "gen-b-" + UUID.randomUUID()), admin.jwt());
                assertThat(genB.statusCode()).isEqualTo(200);
                JsonNode pB = MAPPER.readTree(genB.body()).path("data");
                String pBId = pB.path("proposalId").asText();

                HttpResponse<String> evalB = send("POST",
                        "/api/v1/admin/ai/adaptive/proposals/" + pBId + "/evaluate",
                        Map.of("evaluationAsOf", EVAL_AS_OF.toString(),
                                "expectedVersion", pB.path("version").asLong(),
                                "idempotencyKey", "eval-b-" + UUID.randomUUID()), admin.jwt());
                assertThat(evalB.statusCode()).isEqualTo(200);
                JsonNode pBEval = MAPPER.readTree(evalB.body()).path("data");
                assertThat(pBEval.path("status").asText()).isEqualTo("NO_IMPROVEMENT");

                HttpResponse<String> approveNoImp = send("POST",
                        "/api/v1/admin/ai/adaptive/proposals/" + pBId + "/approve",
                        Map.of("expectedVersion", pBEval.path("version").asLong(),
                                "idempotencyKey", "app-b-" + UUID.randomUUID(),
                                "reason", "Should fail"), admin.jwt());
                assertThat(approveNoImp.statusCode()).isEqualTo(409);

                // Invalid rollback target (other scope proposal) -> 409 INVALID_ROLLBACK_TARGET, active unchanged!
                HttpResponse<String> badRollback = send("POST", "/api/v1/admin/ai/adaptive/scopes/rollback", Map.of(
                        "projectId", projectA, "managerId", pmImprove.id(), "mode", "BALANCED",
                        "targetProposalId", pBId,
                        "expectedScopeRevision", 2L,
                        "idempotencyKey", "bad-rb-" + UUID.randomUUID(),
                        "reason", "Wrong scope"), admin.jwt());
                assertThat(badRollback.statusCode()).isEqualTo(409);
                assertThat(MAPPER.readTree(badRollback.body()).path("data").path("errorCode").asText())
                        .isEqualTo("INVALID_ROLLBACK_TARGET");

                // Valid rollback to previous active proposal (winnerId) at revision 2 -> revision 3
                HttpResponse<String> rbPrev = send("POST", "/api/v1/admin/ai/adaptive/scopes/rollback", Map.of(
                        "projectId", projectA, "managerId", pmImprove.id(), "mode", "BALANCED",
                        "targetProposalId", winnerId,
                        "expectedScopeRevision", 2L,
                        "idempotencyKey", "rb-prev-" + UUID.randomUUID(),
                        "reason", "Restore previous valid proposal"), admin.jwt());
                assertThat(rbPrev.statusCode()).as(rbPrev.body()).isEqualTo(200);
                assertThat(MAPPER.readTree(rbPrev.body()).path("data").path("currentActiveProposalId").asText())
                        .isEqualTo(winnerId);

                // Valid rollback to baseline (targetProposalId=null) at revision 3 -> revision 4
                Map<String, Object> rbBaselineBody = new LinkedHashMap<>();
                rbBaselineBody.put("projectId", projectA);
                rbBaselineBody.put("managerId", pmImprove.id());
                rbBaselineBody.put("mode", "BALANCED");
                rbBaselineBody.put("targetProposalId", null);
                rbBaselineBody.put("expectedScopeRevision", 3L);
                rbBaselineBody.put("idempotencyKey", "rb-base-" + UUID.randomUUID());
                rbBaselineBody.put("reason", "Return to baseline");
                HttpResponse<String> rbBase = send("POST", "/api/v1/admin/ai/adaptive/scopes/rollback",
                        rbBaselineBody, admin.jwt());
                assertThat(rbBase.statusCode()).as(rbBase.body()).isEqualTo(200);
                JsonNode rbBaseData = MAPPER.readTree(rbBase.body()).path("data");
                assertThat(rbBaseData.path("rolledBackToBaseline").asBoolean()).isTrue();
                assertThat(rbBaseData.path("currentWeightVersion").asText()).isEqualTo("baseline-v1");
            } finally {
                pool.shutdownNow();
            }
        } finally {
            proposalService.setLearningEnabled(false);
        }
    }

    @Test
    void invalidationDuringEvaluateApproveActivateAndRollbackNeverSelfLocksAndCommits409() throws Exception {
        UserFixture admin = createUser(UserRole.ADMIN);
        UserFixture pm = createUser(UserRole.USER);
        UserFixture candHighFit = createUser(UserRole.USER);
        UserFixture candLowLoad = createUser(UserRole.USER);
        long projectId = createProjectWithManager(pm.id());

        String originalWeightsJson = jdbc.queryForObject(
                "SELECT value_json::text FROM system_settings WHERE key_name = 'heuristic.weights'", String.class);
        String driftedWeightsJson = """
                {"URGENT":{"w_fit":0.47,"w_load":0.06,"w_perf":0.47},"BALANCED":{"w_fit":0.35,"w_load":0.45,"w_perf":0.20},"TRAINING":{"w_fit":0.19,"w_load":0.73,"w_perf":0.08}}
                """.trim();

        BaselineHeuristicSnapshot baseline = baselineReader.read("BALANCED");
        seedReviewedSamples(projectId, pm.id(), candHighFit.id(), candLowLoad.id(), baseline, 20, 5, true, true);

        proposalService.setLearningEnabled(true);
        try {
            // 1. Evaluate after baseline drift -> must NOT self-deadlock on REQUIRES_NEW; returns 409 BASELINE_DRIFT & commits INVALIDATED
            HttpResponse<String> genEval = send("POST", "/api/v1/admin/ai/adaptive/proposals",
                    Map.of("projectId", projectId, "managerId", pm.id(), "mode", "BALANCED",
                            "cutoffAt", CUTOFF.toString(), "idempotencyKey", "selflock-gen-eval"),
                    admin.jwt());
            assertThat(genEval.statusCode()).as(genEval.body()).isEqualTo(200);
            JsonNode pEval = MAPPER.readTree(genEval.body()).path("data");
            String pEvalId = pEval.path("proposalId").asText();

            jdbc.update("UPDATE system_settings SET value_json = CAST(? AS jsonb) WHERE key_name = 'heuristic.weights'", driftedWeightsJson);
            HttpResponse<String> evalDrift = send("POST", "/api/v1/admin/ai/adaptive/proposals/" + pEvalId + "/evaluate",
                    Map.of("evaluationAsOf", EVAL_AS_OF.toString(), "expectedVersion", pEval.path("version").asLong(),
                            "idempotencyKey", "selflock-eval-drift"),
                    admin.jwt());
            assertThat(evalDrift.statusCode()).as(evalDrift.body()).isEqualTo(409);
            assertThat(MAPPER.readTree(evalDrift.body()).path("data").path("errorCode").asText()).isEqualTo("BASELINE_DRIFT");
            assertThat(proposalRepo.findById(pEvalId).orElseThrow().getStatus()).isEqualTo(AdaptiveBatchProposalStatus.INVALIDATED);
            assertThat(auditRepo.existsByProposalIdAndEventType(pEvalId, AdaptiveBatchAuditEventType.INVALIDATE)).isTrue();

            // Restore original baseline for approve / activate / rollback tests
            jdbc.update("UPDATE system_settings SET value_json = CAST(? AS jsonb) WHERE key_name = 'heuristic.weights'", originalWeightsJson);

            // 2. Approve after baseline drift -> returns 409 BASELINE_DRIFT immediately & commits INVALIDATED
            HttpResponse<String> genApp = send("POST", "/api/v1/admin/ai/adaptive/proposals",
                    Map.of("projectId", projectId, "managerId", pm.id(), "mode", "BALANCED",
                            "cutoffAt", CUTOFF.toString(), "idempotencyKey", "selflock-gen-app"),
                    admin.jwt());
            assertThat(genApp.statusCode()).isEqualTo(200);
            JsonNode pAppGen = MAPPER.readTree(genApp.body()).path("data");
            String pAppId = pAppGen.path("proposalId").asText();
            HttpResponse<String> evalApp = send("POST", "/api/v1/admin/ai/adaptive/proposals/" + pAppId + "/evaluate",
                    Map.of("evaluationAsOf", EVAL_AS_OF.toString(), "expectedVersion", pAppGen.path("version").asLong(),
                            "idempotencyKey", "selflock-eval-app"),
                    admin.jwt());
            assertThat(evalApp.statusCode()).isEqualTo(200);
            JsonNode pAppEval = MAPPER.readTree(evalApp.body()).path("data");

            jdbc.update("UPDATE system_settings SET value_json = CAST(? AS jsonb) WHERE key_name = 'heuristic.weights'", driftedWeightsJson);
            HttpResponse<String> appDrift = send("POST", "/api/v1/admin/ai/adaptive/proposals/" + pAppId + "/approve",
                    Map.of("expectedVersion", pAppEval.path("version").asLong(),
                            "idempotencyKey", "selflock-app-drift", "reason", "Should invalidate cleanly"),
                    admin.jwt());
            assertThat(appDrift.statusCode()).as(appDrift.body()).isEqualTo(409);
            assertThat(MAPPER.readTree(appDrift.body()).path("data").path("errorCode").asText()).isEqualTo("BASELINE_DRIFT");
            assertThat(proposalRepo.findById(pAppId).orElseThrow().getStatus()).isEqualTo(AdaptiveBatchProposalStatus.INVALIDATED);

            // Restore original baseline
            jdbc.update("UPDATE system_settings SET value_json = CAST(? AS jsonb) WHERE key_name = 'heuristic.weights'", originalWeightsJson);

            // 3. Activate after baseline drift (holds BOTH scope + proposal FOR UPDATE!) -> returns 409 BASELINE_DRIFT & commits INVALIDATED
            HttpResponse<String> genAct = send("POST", "/api/v1/admin/ai/adaptive/proposals",
                    Map.of("projectId", projectId, "managerId", pm.id(), "mode", "BALANCED",
                            "cutoffAt", CUTOFF.toString(), "idempotencyKey", "selflock-gen-act"),
                    admin.jwt());
            JsonNode pActGen = MAPPER.readTree(genAct.body()).path("data");
            String pActId = pActGen.path("proposalId").asText();
            JsonNode pActEval = MAPPER.readTree(send("POST", "/api/v1/admin/ai/adaptive/proposals/" + pActId + "/evaluate",
                    Map.of("evaluationAsOf", EVAL_AS_OF.toString(), "expectedVersion", pActGen.path("version").asLong(),
                            "idempotencyKey", "selflock-eval-act"),
                    admin.jwt()).body()).path("data");
            JsonNode pActApp = MAPPER.readTree(send("POST", "/api/v1/admin/ai/adaptive/proposals/" + pActId + "/approve",
                    Map.of("expectedVersion", pActEval.path("version").asLong(),
                            "idempotencyKey", "selflock-app-act", "reason", "Approved before drift"),
                    admin.jwt()).body()).path("data");

            jdbc.update("UPDATE system_settings SET value_json = CAST(? AS jsonb) WHERE key_name = 'heuristic.weights'", driftedWeightsJson);
            HttpResponse<String> actDrift = send("POST", "/api/v1/admin/ai/adaptive/proposals/" + pActId + "/activate",
                    Map.of("expectedVersion", pActApp.path("version").asLong(),
                            "expectedScopeRevision", pActApp.path("scopeRevision").asLong(),
                            "idempotencyKey", "selflock-act-drift"),
                    admin.jwt());
            assertThat(actDrift.statusCode()).as(actDrift.body()).isEqualTo(409);
            assertThat(MAPPER.readTree(actDrift.body()).path("data").path("errorCode").asText()).isEqualTo("BASELINE_DRIFT");
            assertThat(proposalRepo.findById(pActId).orElseThrow().getStatus()).isEqualTo(AdaptiveBatchProposalStatus.INVALIDATED);

            // Restore original baseline
            jdbc.update("UPDATE system_settings SET value_json = CAST(? AS jsonb) WHERE key_name = 'heuristic.weights'", originalWeightsJson);

            // 4. Rollback to a previously activated proposal after baseline drift -> returns 409 INVALID_ROLLBACK_TARGET & commits target INVALIDATED
            HttpResponse<String> genRb = send("POST", "/api/v1/admin/ai/adaptive/proposals",
                    Map.of("projectId", projectId, "managerId", pm.id(), "mode", "BALANCED",
                            "cutoffAt", CUTOFF.toString(), "idempotencyKey", "selflock-gen-rb"),
                    admin.jwt());
            JsonNode pRbGen = MAPPER.readTree(genRb.body()).path("data");
            String pRbId = pRbGen.path("proposalId").asText();
            JsonNode pRbEval = MAPPER.readTree(send("POST", "/api/v1/admin/ai/adaptive/proposals/" + pRbId + "/evaluate",
                    Map.of("evaluationAsOf", EVAL_AS_OF.toString(), "expectedVersion", pRbGen.path("version").asLong(),
                            "idempotencyKey", "selflock-eval-rb"),
                    admin.jwt()).body()).path("data");
            JsonNode pRbApp = MAPPER.readTree(send("POST", "/api/v1/admin/ai/adaptive/proposals/" + pRbId + "/approve",
                    Map.of("expectedVersion", pRbEval.path("version").asLong(),
                            "idempotencyKey", "selflock-app-rb", "reason", "Approve for rollback test"),
                    admin.jwt()).body()).path("data");
            JsonNode pRbAct = MAPPER.readTree(send("POST", "/api/v1/admin/ai/adaptive/proposals/" + pRbId + "/activate",
                    Map.of("expectedVersion", pRbApp.path("version").asLong(),
                            "expectedScopeRevision", pRbApp.path("scopeRevision").asLong(),
                            "idempotencyKey", "selflock-act-rb"),
                    admin.jwt()).body()).path("data");
            JsonNode rbBaseline = MAPPER.readTree(send("POST", "/api/v1/admin/ai/adaptive/scopes/rollback",
                    Map.of("projectId", projectId, "managerId", pm.id(), "mode", "BALANCED",
                            "expectedScopeRevision", pRbAct.path("scopeRevision").asLong(),
                            "idempotencyKey", "selflock-rb-to-base", "reason", "Move back to baseline"),
                    admin.jwt()).body()).path("data");
            long revAfterBase = rbBaseline.path("scope").path("scopeRevision").asLong();

            jdbc.update("UPDATE system_settings SET value_json = CAST(? AS jsonb) WHERE key_name = 'heuristic.weights'", driftedWeightsJson);
            HttpResponse<String> rbTargetDrift = send("POST", "/api/v1/admin/ai/adaptive/scopes/rollback",
                    Map.of("projectId", projectId, "managerId", pm.id(), "mode", "BALANCED",
                            "targetProposalId", pRbId,
                            "expectedScopeRevision", revAfterBase,
                            "idempotencyKey", "selflock-rb-target-drift", "reason", "Try rolling back to drifted target"),
                    admin.jwt());
            assertThat(rbTargetDrift.statusCode()).as(rbTargetDrift.body()).isEqualTo(409);
            assertThat(MAPPER.readTree(rbTargetDrift.body()).path("data").path("errorCode").asText())
                    .isEqualTo("INVALID_ROLLBACK_TARGET");
            assertThat(proposalRepo.findById(pRbId).orElseThrow().getStatus()).isEqualTo(AdaptiveBatchProposalStatus.INVALIDATED);
        } finally {
            jdbc.update("UPDATE system_settings SET value_json = CAST(? AS jsonb) WHERE key_name = 'heuristic.weights'", originalWeightsJson);
            proposalService.setLearningEnabled(false);
        }
    }

    @Test
    void holdoutReuseDetectedAcrossDifferentEvaluationTimestampsAndCutoffs() throws Exception {
        UserFixture admin = createUser(UserRole.ADMIN);
        UserFixture pm = createUser(UserRole.USER);
        UserFixture candHighFit = createUser(UserRole.USER);
        UserFixture candLowLoad = createUser(UserRole.USER);
        long projectId = createProjectWithManager(pm.id());

        BaselineHeuristicSnapshot baseline = baselineReader.read("BALANCED");
        seedReviewedSamples(projectId, pm.id(), candHighFit.id(), candLowLoad.id(), baseline, 20, 5, true, true);

        proposalService.setLearningEnabled(true);
        try {
            // Proposal A at CUTOFF evaluated at EVAL_AS_OF
            JsonNode p1Gen = MAPPER.readTree(send("POST", "/api/v1/admin/ai/adaptive/proposals",
                    Map.of("projectId", projectId, "managerId", pm.id(), "mode", "BALANCED",
                            "cutoffAt", CUTOFF.toString(), "idempotencyKey", "reuse-gen-1"),
                    admin.jwt()).body()).path("data");
            JsonNode p1Eval = MAPPER.readTree(send("POST", "/api/v1/admin/ai/adaptive/proposals/" + p1Gen.path("proposalId").asText() + "/evaluate",
                    Map.of("evaluationAsOf", EVAL_AS_OF.toString(),
                            "expectedVersion", p1Gen.path("version").asLong(),
                            "idempotencyKey", "reuse-eval-1"),
                    admin.jwt()).body()).path("data");
            assertThat(p1Eval.path("holdoutReused").asBoolean()).isFalse();

            // Proposal B at DIFFERENT cutoffAt (+60s) AND DIFFERENT evaluationAsOf (+300s), hitting exact same 5 holdout samples!
            JsonNode p2Gen = MAPPER.readTree(send("POST", "/api/v1/admin/ai/adaptive/proposals",
                    Map.of("projectId", projectId, "managerId", pm.id(), "mode", "BALANCED",
                            "cutoffAt", CUTOFF.plusSeconds(60).toString(), "idempotencyKey", "reuse-gen-2"),
                    admin.jwt()).body()).path("data");
            JsonNode p2Eval = MAPPER.readTree(send("POST", "/api/v1/admin/ai/adaptive/proposals/" + p2Gen.path("proposalId").asText() + "/evaluate",
                    Map.of("evaluationAsOf", EVAL_AS_OF.plusSeconds(300).toString(),
                            "expectedVersion", p2Gen.path("version").asLong(),
                            "idempotencyKey", "reuse-eval-2"),
                    admin.jwt()).body()).path("data");

            // Manifest SHA differs because timestamps differ, yet sample-set reuse MUST still be detected!
            assertThat(p2Eval.path("validationManifestSha256").asText())
                    .isNotEqualTo(p1Eval.path("validationManifestSha256").asText());
            assertThat(p2Eval.path("holdoutReused").asBoolean()).isTrue();
            assertThat(p2Eval.path("limitations").toString()).contains("HOLDOUT_REUSED");
        } finally {
            proposalService.setLearningEnabled(false);
        }
    }

    @Test
    void concurrentFirstScopeGenerationRetriesOutsideTheAbortedTransaction() throws Exception {
        concurrentGenerationMustReplayOrSucceed(false);
    }

    @Test
    void concurrentSameGenerationKeyReplaysAfterScopeSerialization() throws Exception {
        concurrentGenerationMustReplayOrSucceed(true);
    }

    private void concurrentGenerationMustReplayOrSucceed(boolean sameKey) throws Exception {
        UserFixture admin = createUser(UserRole.ADMIN);
        UserFixture pm = createUser(UserRole.USER);
        UserFixture fit = createUser(UserRole.USER);
        UserFixture load = createUser(UserRole.USER);
        long project = createProjectWithManager(pm.id());
        seedReviewedSamples(project, pm.id(), fit.id(), load.id(), baselineReader.read("BALANCED"),20,5,true,true);
        proposalService.setLearningEnabled(true);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (Connection blocker = DriverManager.getConnection(postgres.getJdbcUrl(),postgres.getUsername(),postgres.getPassword())) {
            Map<String,Object> first = Map.of("projectId",project,"managerId",pm.id(),"mode","BALANCED",
                    "cutoffAt",CUTOFF.toString(),"idempotencyKey","concurrent-generate-1-"+project);
            if (sameKey) {
                HttpResponse<String> initialized = send("POST","/api/v1/admin/ai/adaptive/proposals",
                        Map.of("projectId",project,"managerId",pm.id(),"mode","BALANCED","cutoffAt",CUTOFF.toString(),
                                "idempotencyKey","initialize-scope-"+project),admin.jwt());
                assertThat(initialized.statusCode()).as(initialized.body()).isEqualTo(200);
            }
            Map<String,Object> second = sameKey ? first : Map.of("projectId",project,"managerId",pm.id(),"mode","BALANCED",
                    "cutoffAt",CUTOFF.toString(),"idempotencyKey","concurrent-generate-2-"+project);
            blocker.setAutoCommit(false);
            try (Statement statement = blocker.createStatement()) {
                statement.execute("LOCK TABLE public."+(sameKey ? "adaptive_batch_proposals" : "adaptive_batch_scopes")+" IN SHARE MODE");
            }
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            var a = pool.submit(() -> { ready.countDown(); start.await(); return send("POST","/api/v1/admin/ai/adaptive/proposals",first,admin.jwt()); });
            var b = pool.submit(() -> { ready.countDown(); start.await(); return send("POST","/api/v1/admin/ai/adaptive/proposals",second,admin.jwt()); });
            assertThat(ready.await(10,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            start.countDown();
            awaitTwoBlockedOrFinished(a,b);
            assertThat(a.isDone()).isFalse();
            assertThat(b.isDone()).isFalse();
            blocker.commit();
            HttpResponse<String> ra = a.get(30,java.util.concurrent.TimeUnit.SECONDS);
            HttpResponse<String> rb = b.get(30,java.util.concurrent.TimeUnit.SECONDS);
            assertThat(ra.statusCode()).as(ra.body()).isEqualTo(200);
            assertThat(rb.statusCode()).as(rb.body()).isEqualTo(200);
            String pa = MAPPER.readTree(ra.body()).path("data").path("proposalId").asText();
            String pb = MAPPER.readTree(rb.body()).path("data").path("proposalId").asText();
            if (sameKey) assertThat(pb).isEqualTo(pa); else assertThat(pb).isNotEqualTo(pa);
        } finally {
            pool.shutdownNow();
            proposalService.setLearningEnabled(false);
        }
    }

    @Test
    void concurrentEvaluationsWaitForScopeLockAndCannotBothClaimFreshHoldout() throws Exception {
        UserFixture admin = createUser(UserRole.ADMIN);
        UserFixture pm = createUser(UserRole.USER);
        UserFixture fit = createUser(UserRole.USER);
        UserFixture load = createUser(UserRole.USER);
        long project = createProjectWithManager(pm.id());
        seedReviewedSamples(project,pm.id(),fit.id(),load.id(),baselineReader.read("BALANCED"),20,5,true,true);
        proposalService.setLearningEnabled(true);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (Connection blocker = DriverManager.getConnection(postgres.getJdbcUrl(),postgres.getUsername(),postgres.getPassword())) {
            JsonNode p1 = MAPPER.readTree(send("POST","/api/v1/admin/ai/adaptive/proposals",
                    Map.of("projectId",project,"managerId",pm.id(),"mode","BALANCED","cutoffAt",CUTOFF.toString(),"idempotencyKey","concurrent-eval-gen1"),admin.jwt()).body()).path("data");
            JsonNode p2 = MAPPER.readTree(send("POST","/api/v1/admin/ai/adaptive/proposals",
                    Map.of("projectId",project,"managerId",pm.id(),"mode","BALANCED","cutoffAt",CUTOFF.plusSeconds(60).toString(),"idempotencyKey","concurrent-eval-gen2"),admin.jwt()).body()).path("data");
            blocker.setAutoCommit(false);
            try (var statement = blocker.prepareStatement("SELECT scope_id FROM public.adaptive_batch_scopes WHERE project_id=? FOR UPDATE")) {
                statement.setLong(1,project);
                statement.executeQuery().close();
            }
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            var a = pool.submit(() -> { ready.countDown(); start.await(); return send("POST","/api/v1/admin/ai/adaptive/proposals/"+p1.path("proposalId").asText()+"/evaluate",
                    Map.of("evaluationAsOf",EVAL_AS_OF.toString(),"expectedVersion",p1.path("version").asLong(),"idempotencyKey","concurrent-eval1"),admin.jwt()); });
            var b = pool.submit(() -> { ready.countDown(); start.await(); return send("POST","/api/v1/admin/ai/adaptive/proposals/"+p2.path("proposalId").asText()+"/evaluate",
                    Map.of("evaluationAsOf",EVAL_AS_OF.plusSeconds(300).toString(),"expectedVersion",p2.path("version").asLong(),"idempotencyKey","concurrent-eval2"),admin.jwt()); });
            assertThat(ready.await(10,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            start.countDown();
            awaitTwoBlockedOrFinished(a,b);
            assertThat(a.isDone()).as("Evaluation must participate in scope serialization").isFalse();
            assertThat(b.isDone()).as("Evaluation must participate in scope serialization").isFalse();
            blocker.commit();
            HttpResponse<String> ra = a.get(30,java.util.concurrent.TimeUnit.SECONDS);
            HttpResponse<String> rb = b.get(30,java.util.concurrent.TimeUnit.SECONDS);
            assertThat(ra.statusCode()).as(ra.body()).isEqualTo(200);
            assertThat(rb.statusCode()).as(rb.body()).isEqualTo(200);
            assertThat(List.of(MAPPER.readTree(ra.body()).path("data").path("holdoutReused").asBoolean(),
                    MAPPER.readTree(rb.body()).path("data").path("holdoutReused").asBoolean())).containsExactlyInAnyOrder(false,true);
        } finally {
            pool.shutdownNow();
            proposalService.setLearningEnabled(false);
        }
    }

    private void awaitTwoBlockedOrFinished(java.util.concurrent.Future<?> a, java.util.concurrent.Future<?> b) throws Exception {
        long deadline = System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime()<deadline) {
            Integer waiting = jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock' AND query LIKE '%adaptive_batch_%'",Integer.class);
            if (a.isDone() || b.isDone() || (waiting != null && waiting>=2)) return;
            Thread.sleep(25);
        }
        throw new AssertionError("Concurrent requests did not reach PostgreSQL lock barrier");
    }

    private void seedReviewedSamples(
            long projectId,
            long managerId,
            long candHighFitId,
            long candLowLoadId,
            BaselineHeuristicSnapshot baseline,
            int trainCount,
            int valCount,
            boolean trainPrefersHighFit,
            boolean valPrefersHighFit) {
        for (int i = 0; i < trainCount; i++) {
            Instant decAt = CUTOFF.minusSeconds(3600L * (trainCount - i + 1));
            Instant revAt = decAt.plusSeconds(600);
            persistSampleRow(projectId, managerId, candHighFitId, candLowLoadId, baseline, decAt, revAt, trainPrefersHighFit);
        }
        for (int i = 0; i < valCount; i++) {
            Instant decAt = CUTOFF.plusSeconds(3600L * (i + 1));
            Instant revAt = decAt.plusSeconds(600);
            persistSampleRow(projectId, managerId, candHighFitId, candLowLoadId, baseline, decAt, revAt, valPrefersHighFit);
        }
    }

    private void persistSampleRow(
            long projectId,
            long managerId,
            long candHighFitId,
            long candLowLoadId,
            BaselineHeuristicSnapshot baseline,
            Instant decisionAt,
            Instant reviewedAt,
            boolean chooseHighFit) {
        long seq = SEQ.incrementAndGet();
        String snapId = "snap-p9-" + seq;
        String decId = "dec-p9-" + seq;
        String outId = "out-p9-" + seq;
        long selectedId = chooseHighFit ? candHighFitId : candLowLoadId;

        RecommendationSnapshotEntity snap = RecommendationSnapshotEntity.builder()
                .snapshotId(snapId)
                .requestedByUserId(managerId)
                .projectId(projectId)
                .taskId(seq)
                .taskVersion(1L)
                .assignmentVersion(0L)
                .createdAt(decisionAt.minusSeconds(10))
                .heuristicMode("BALANCED")
                .presentationContractVersion("allowlisted-view-v3")
                .scoringModelVersion(NormalizedScores.PROJECT_RANKING_VERSION)
                .differentiationStatus("DIFFERENTIATED")
                .requiredSkills("java")
                .recommendedCandidateId(candLowLoadId)
                .candidateCount(2)
                .requestSource(RecommendationRequestSource.REST_AUTO_ASSIGN)
                .fitWeight(baseline.weights().fitWeight())
                .loadWeight(baseline.weights().loadWeight())
                .performanceWeight(baseline.weights().performanceWeight())
                .normalizationContract(RecommendationSnapshotEntity.DEFAULT_NORMALIZATION_CONTRACT)
                .weightVersion("baseline-v1")
                .baselineFingerprint(baseline.baselineFingerprint())
                .synthetic(false)
                .candidates(new ArrayList<>())
                .build();

        // Under baseline (0.30, 0.50, 0.20): candLowLoad (fit=0.50, load=0) beats candHighFit (fit=0.95, load=5)
        snap.addCandidate(RecommendationSnapshotCandidateEntity.builder()
                .candidateId(candLowLoadId).rank(1).rankingKey(250_000_000L).fullPrecisionScore(0.25)
                .rankingRawFit(0.50).presentationFitValue(0.50).fitStatus(MetricDataStatus.MEASURED).fitSource("DECLARED_PROFILE")
                .storedWorkloadValue(0).workloadStatus(MetricDataStatus.MEASURED).workloadUnit("ACTIVE_TASK_COUNT")
                .workloadScope("PROJECT").workloadMeasuredAt(decisionAt)
                .derivedPerformanceInput(0.50).performanceStatus(MetricDataStatus.MEASURED)
                .memberStatus("AVAILABLE").selectedAsRecommendation(true).build());
        snap.addCandidate(RecommendationSnapshotCandidateEntity.builder()
                .candidateId(candHighFitId).rank(2).rankingKey(135_000_000L).fullPrecisionScore(0.135)
                .rankingRawFit(0.95).presentationFitValue(0.95).fitStatus(MetricDataStatus.MEASURED).fitSource("DECLARED_PROFILE")
                .storedWorkloadValue(5).workloadStatus(MetricDataStatus.MEASURED).workloadUnit("ACTIVE_TASK_COUNT")
                .workloadScope("PROJECT").workloadMeasuredAt(decisionAt)
                .derivedPerformanceInput(0.50).performanceStatus(MetricDataStatus.MEASURED)
                .memberStatus("AVAILABLE").selectedAsRecommendation(false).build());
        snapshotRepo.saveAndFlush(snap);

        decisionRepo.saveAndFlush(RecommendationDecisionEventEntity.builder()
                .decisionId(decId)
                .snapshotId(snapId)
                .projectId(projectId)
                .taskId(seq)
                .decidedByUserId(managerId)
                .decisionSource(RecommendationDecisionSource.USER)
                .decisionType(chooseHighFit ? RecommendationDecisionType.OVERRIDDEN : RecommendationDecisionType.ACCEPTED)
                .recommendedCandidateId(candLowLoadId)
                .selectedCandidateId(selectedId)
                .createdAt(decisionAt)
                .taskVersion(1L)
                .assignmentVersion(1L)
                .synthetic(false)
                .build());

        outcomeRepo.saveAndFlush(AdaptiveReviewedOutcomeEntity.builder()
                .outcomeId(outId)
                .sourceEventId(UUID.randomUUID())
                .projectId(projectId)
                .taskId(seq)
                .submissionId(seq)
                .evaluationId(seq)
                .evaluationVersion(1)
                .assignmentVersion(1L)
                .assigneeId(selectedId)
                .reviewerId(managerId)
                .decisionId(decId)
                .snapshotId(snapId)
                .evidenceStatus("INDEPENDENT_ACCEPTED")
                .qualityRating(5)
                .rubricVersion("quality-v1")
                .acceptedSubmittedAt(reviewedAt.minusSeconds(60))
                .reviewedAt(reviewedAt)
                .onTime(true)
                .timelinessStatus("ON_TIME")
                .evidenceRevision(1L)
                .invalidated(false)
                .synthetic(false)
                .projectedAt(reviewedAt)
                .build());
    }

    record UserFixture(long id, String email, String jwt) {
    }

    private UserFixture createUser(UserRole role) throws Exception {
        String email = "p9-lc-" + UUID.randomUUID() + "@example.com";
        UserEntity user = new UserEntity();
        user.setEmail(email);
        user.setFullName("P9 User " + email.substring(0, 8));
        user.setRole(role);
        user.setStatus(UserStatus.AVAILABLE);
        user.setAccountState(AccountLifecycle.ACTIVE);
        user.setPassword(context.getBean(PasswordEncoder.class).encode("Pass!12345"));
        user.setEmailVerified(true);
        user = context.getBean(UserRepository.class).saveAndFlush(user);

        HttpResponse<String> login = send("POST", "/api/v1/auth/login",
                Map.of("email", email, "password", "Pass!12345"), null);
        assertThat(login.statusCode()).as(login.body()).isEqualTo(200);
        String jwt = MAPPER.readTree(login.body()).path("data").path("token").asText();
        return new UserFixture(user.getId(), email, jwt);
    }

    private long createProjectWithManager(long managerId) {
        ProjectEntity project = ProjectEntity.builder()
                .name("P9 Proj " + UUID.randomUUID())
                .description("P9 lifecycle test")
                .status(ProjectStatus.ACTIVE)
                .heuristicMode(HeuristicMode.BALANCED)
                .timezoneId("UTC")
                .build();
        project = context.getBean(ProjectRepository.class).saveAndFlush(project);
        context.getBean(ProjectMemberRepository.class).saveAndFlush(ProjectMemberEntity.builder()
                .projectId(project.getId())
                .userId(managerId)
                .role(MemberRole.MANAGER)
                .build());
        return project.getId();
    }

    private HttpResponse<String> send(String method, String path, Object body, String jwt) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + path))
                .header("Content-Type", "application/json");
        if (jwt != null) {
            builder.header("Authorization", "Bearer " + jwt);
        }
        if (body != null) {
            builder.method(method, HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)));
        } else if ("POST".equals(method)) {
            builder.POST(HttpRequest.BodyPublishers.noBody());
        } else {
            builder.GET();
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
                "--ai.gemini.api-key=local-dummy-p9",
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
    static class FakeP9Config {
        @Bean
        @Primary
        Clock testClock() {
            return Clock.fixed(Instant.parse("2026-12-15T12:00:00Z"), ZoneId.of("UTC"));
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
}
