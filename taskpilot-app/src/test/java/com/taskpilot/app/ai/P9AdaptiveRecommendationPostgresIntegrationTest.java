package com.taskpilot.app.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchAuditEventRepository;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchAuditEventType;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalRepository;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalStatus;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalDtos.ActivateProposalRequest;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalDtos.ApproveProposalRequest;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalDtos.EvaluateProposalRequest;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalDtos.GenerateProposalRequest;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalDtos.ProposalDetailDto;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalDtos.RollbackScopeRequest;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalLifecycleService;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalService;
import com.taskpilot.ai.adaptive.scoring.ResolvedHeuristicContext;
import com.taskpilot.ai.adaptive.scoring.ScopedHeuristicResolver;
import com.taskpilot.ai.dto.AutoAssignmentResponse;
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
import com.taskpilot.ai.tools.ToolExecutionContext;
import com.taskpilot.ai.tools.domain.AhpAssignmentAiTools;
import com.taskpilot.app.TaskPilotApplication;
import com.taskpilot.app.migration.MigrationDatabaseConfiguration;
import com.taskpilot.contracts.user.dto.CurrentActor;
import com.taskpilot.infrastructure.notification.OneSignalService;
import com.taskpilot.infrastructure.storage.StorageService;
import com.taskpilot.projects.common.entity.ProjectEntity;
import com.taskpilot.projects.common.entity.ProjectMemberEntity;
import com.taskpilot.projects.common.entity.TaskEntity;
import com.taskpilot.projects.common.entity.TaskEvaluationInvalidationEntity;
import com.taskpilot.projects.common.enums.HeuristicMode;
import com.taskpilot.projects.common.enums.MemberRole;
import com.taskpilot.projects.common.enums.ProjectStatus;
import com.taskpilot.projects.common.enums.TaskStatus;
import com.taskpilot.projects.common.repository.ProjectMemberRepository;
import com.taskpilot.projects.common.repository.ProjectRepository;
import com.taskpilot.projects.common.repository.TaskEvaluationInvalidationRepository;
import com.taskpilot.projects.common.repository.TaskRepository;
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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Real PostgreSQL 17 + Spring Boot runtime integration tests for P9 B3:
 * - Active scope A changes ranking on both REST /auto-assign and AI tool recommendTaskAssignmentCandidates
 * - Scope isolation: projectB, managerB, URGENT, TRAINING remain on baseline
 * - Immediate fallback to baseline when:
 *   1. baseline setting changes on another SQL connection (bypasses 60s TTL cache)
 *   2. a TRAIN or VALIDATION evaluation is invalidated in task_evaluation_invalidations (even before journal replay!)
 *   3. project is archived, PM role is revoked, or PM account is deactivated (HTTP auth still rejects deactivated caller!)
 * - Rollback restores baseline ranking; turning feature flag OFF immediately reverts to baseline
 */
@Testcontainers
class P9AdaptiveRecommendationPostgresIntegrationTest {

    private static final String TEST_JWT_SECRET = "taskpilot-test-only-p9-runtime-pg17-jwt-key-2026-32bytes";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final Instant CUTOFF = Instant.parse("2026-12-10T00:00:00Z");
    private static final Instant EVAL_AS_OF = Instant.parse("2026-12-14T00:00:00Z");
    private static final AtomicLong SEQ = new AtomicLong(50_000L);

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
    private static AdaptiveProposalLifecycleService lifecycleService;
    private static ScopedHeuristicResolver resolver;
    private static BaselineHeuristicSnapshotReader baselineReader;
    private static AhpAssignmentAiTools aiTools;
    private static RecommendationSnapshotRepository snapshotRepo;
    private static RecommendationDecisionEventRepository decisionRepo;
    private static AdaptiveReviewedOutcomeRepository outcomeRepo;
    private static AdaptiveBatchProposalRepository proposalRepo;
    private static AdaptiveBatchAuditEventRepository auditRepo;
    private static TaskEvaluationInvalidationRepository invalidationRepo;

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

        context = new SpringApplicationBuilder(TaskPilotApplication.class, FakeRuntimeConfig.class).run(appArgs());
        int port = ((WebServerApplicationContext) context).getWebServer().getPort();
        baseUrl = "http://127.0.0.1:" + port;

        jdbc = context.getBean(JdbcTemplate.class);
        proposalService = context.getBean(AdaptiveProposalService.class);
        lifecycleService = context.getBean(AdaptiveProposalLifecycleService.class);
        resolver = context.getBean(ScopedHeuristicResolver.class);
        baselineReader = context.getBean(BaselineHeuristicSnapshotReader.class);
        aiTools = context.getBean(AhpAssignmentAiTools.class);
        snapshotRepo = context.getBean(RecommendationSnapshotRepository.class);
        decisionRepo = context.getBean(RecommendationDecisionEventRepository.class);
        outcomeRepo = context.getBean(AdaptiveReviewedOutcomeRepository.class);
        proposalRepo = context.getBean(AdaptiveBatchProposalRepository.class);
        auditRepo = context.getBean(AdaptiveBatchAuditEventRepository.class);
        invalidationRepo = context.getBean(TaskEvaluationInvalidationRepository.class);
    }

    @AfterAll
    static void stopApp() {
        if (context != null) {
            context.close();
        }
    }

    @BeforeEach
    void resetSettings() {
        setBalancedWeights(0.30, 0.50, 0.20);
        jdbc.update("""
                INSERT INTO public.system_settings (key_name, value_json, description)
                VALUES ('heuristic.normalization', '{"BALANCED":{"fit":"BENCHMARK_BENEFIT","load":"BENCHMARK_BENEFIT","perf":"BENCHMARK_BENEFIT"},"URGENT":{"fit":"BENCHMARK_BENEFIT","load":"BENCHMARK_BENEFIT","perf":"BENCHMARK_BENEFIT"},"TRAINING":{"fit":"BENCHMARK_BENEFIT","load":"BENCHMARK_BENEFIT","perf":"BENCHMARK_BENEFIT"}}'::jsonb, 'P9 runtime norm')
                ON CONFLICT (key_name) DO UPDATE SET value_json = EXCLUDED.value_json
                """);
    }

    @Test
    void activeScopeChangesRankingOnRestAndAiToolWhileIsolatingOtherScopesAndRestoringOnRollback() throws Exception {
        proposalService.setLearningEnabled(true);
        try {
            UserFixture admin = createUser(UserRole.ADMIN, "Admin P9");
            UserFixture pmA = createUser(UserRole.USER, "Manager A");
            UserFixture pmB = createUser(UserRole.USER, "Manager B");
            UserFixture highFitCand = createUser(UserRole.USER, "HighFit Dev");
            UserFixture lowLoadCand = createUser(UserRole.USER, "LowLoad Dev");

            // Skills for Java: highFitCand level 5 (fit=1.0), lowLoadCand level 1 (fit=0.68)
            // Active tasks in projectA: highFitCand has 5 active tasks (load norm = 0.5), lowLoadCand has 0 (load norm = 0.0)
            // Under baseline (0.30, 0.50, 0.20), perf=0.5:
            //   highFitCand: 0.30*1.0 - 0.50*0.5 + 0.20*0.5 = 0.15
            //   lowLoadCand: 0.30*0.68 - 0.50*0.0 + 0.20*0.5 = 0.304 -> lowLoadCand wins!
            // Under adaptive (fit-heavy, e.g., wFit=0.64, wLoad=0.16, wPerf=0.20):
            //   highFitCand: 0.64*1.0 - 0.16*0.5 + 0.20*0.5 = 0.66
            //   lowLoadCand: 0.64*0.68 - 0.16*0.0 + 0.20*0.5 = 0.5352 -> highFitCand wins!
            ensureSkill(highFitCand.id(), "Java", 5);
            ensureSkill(lowLoadCand.id(), "Java", 1);

            long projectA = createProject(HeuristicMode.BALANCED, pmA.id(), pmB.id(), highFitCand.id(), lowLoadCand.id());
            long projectB = createProject(HeuristicMode.BALANCED, pmA.id(), null, highFitCand.id(), lowLoadCand.id());
            long projectUrgent = createProject(HeuristicMode.URGENT, pmA.id(), null, highFitCand.id(), lowLoadCand.id());

            // Give highFitCand 5 active tasks in each project
            createActiveTasks(projectA, highFitCand.id(), 5);
            createActiveTasks(projectB, highFitCand.id(), 5);
            createActiveTasks(projectUrgent, highFitCand.id(), 5);
            TaskEntity targetTaskA = createUnassignedTask(projectA, "Java");

            // BEFORE activation: REST /auto-assign ranks lowLoadCand #1 with BASELINE
            JsonNode beforeRec = callAutoAssign(pmA.jwt(), projectA, targetTaskA.getId(), List.of("Java"));
            assertThat(beforeRec.path("weightSource").asText()).isEqualTo("BASELINE");
            assertThat(beforeRec.path("weightVersion").asText()).isEqualTo("baseline-v1");
            assertThat(beforeRec.path("candidates").get(0).path("candidateId").asLong()).isEqualTo(lowLoadCand.id());

            // Train, evaluate, approve, and activate proposal for (projectA, pmA, BALANCED)
            BaselineHeuristicSnapshot baseline = baselineReader.read("BALANCED");
            seedSamplesAndTrackEvalIds(projectA, pmA.id(), highFitCand.id(), lowLoadCand.id(), baseline, 20, 6);
            ProposalDetailDto activeProp = generateEvaluateApproveActivate(admin.id(), projectA, pmA.id());

            // AFTER activation: REST /auto-assign for (projectA, pmA) ranks highFitCand #1 with ADAPTIVE!
            JsonNode afterRec = callAutoAssign(pmA.jwt(), projectA, targetTaskA.getId(), List.of("Java"));
            assertThat(afterRec.path("weightSource").asText()).isEqualTo("ADAPTIVE");
            assertThat(afterRec.path("weightVersion").asText()).isEqualTo(activeProp.weightVersion());
            assertThat(afterRec.path("candidates").get(0).path("candidateId").asLong()).isEqualTo(highFitCand.id());

            // Verify persisted snapshot matches adaptive weightVersion and baselineFingerprint atomically
            String afterSnapId = afterRec.path("snapshotId").asText();
            RecommendationSnapshotEntity afterSnap = snapshotRepo.findById(afterSnapId).orElseThrow();
            assertThat(afterSnap.getWeightVersion()).isEqualTo(activeProp.weightVersion());
            assertThat(afterSnap.getBaselineFingerprint()).isEqualTo(baseline.baselineFingerprint());
            assertThat(afterSnap.getFitWeight()).isEqualTo(activeProp.candidateWeights().fitWeight());

            // AI tool uses the EXACT same ScopedHeuristicResolver decision!
            ToolExecutionContext.set(new ToolExecutionContext.Context(
                    pmA.id(), 1L, "recommend", List.of(), new CurrentActor(pmA.id(), "USER", pmA.email(), 1L)));
            try {
                AutoAssignmentResponse toolResp = aiTools.recommendTaskAssignmentCandidates(
                        String.valueOf(targetTaskA.getId()), "Java", "5", null, null, null, null, null);
                assertThat(toolResp.weightSource()).isEqualTo("ADAPTIVE");
                assertThat(toolResp.weightVersion()).isEqualTo(activeProp.weightVersion());
                assertThat(toolResp.candidates().get(0).getUserId()).isEqualTo(highFitCand.id());
            } finally {
                ToolExecutionContext.clear();
            }

            // SCOPE ISOLATION:
            // 1. Different manager pmB in SAME projectA stays on BASELINE!
            JsonNode pmBRec = callAutoAssign(pmB.jwt(), projectA, targetTaskA.getId(), List.of("Java"));
            assertThat(pmBRec.path("weightSource").asText()).isEqualTo("BASELINE");
            assertThat(pmBRec.path("candidates").get(0).path("candidateId").asLong()).isEqualTo(lowLoadCand.id());

            // 2. Same manager pmA in DIFFERENT projectB stays on BASELINE!
            JsonNode projBRec = callAutoAssign(pmA.jwt(), projectB, null, List.of("Java"));
            assertThat(projBRec.path("weightSource").asText()).isEqualTo("BASELINE");
            assertThat(projBRec.path("candidates").get(0).path("candidateId").asLong()).isEqualTo(lowLoadCand.id());

            // 3. URGENT project stays on BASELINE!
            JsonNode urgentRec = callAutoAssign(pmA.jwt(), projectUrgent, null, List.of("Java"));
            assertThat(urgentRec.path("weightSource").asText()).isEqualTo("BASELINE");
            assertThat(urgentRec.path("heuristicMode").asText()).isEqualTo("URGENT");

            // 4. Feature flag OFF immediately falls back to baseline while preserving DB proposal!
            proposalService.setLearningEnabled(false);
            JsonNode flagOffRec = callAutoAssign(pmA.jwt(), projectA, targetTaskA.getId(), List.of("Java"));
            assertThat(flagOffRec.path("weightSource").asText()).isEqualTo("BASELINE");
            assertThat(flagOffRec.path("candidates").get(0).path("candidateId").asLong()).isEqualTo(lowLoadCand.id());

            // Re-enable flag -> proposal is still ACTIVE and effective immediately!
            proposalService.setLearningEnabled(true);
            JsonNode reEnabledRec = callAutoAssign(pmA.jwt(), projectA, targetTaskA.getId(), List.of("Java"));
            assertThat(reEnabledRec.path("weightSource").asText()).isEqualTo("ADAPTIVE");
            assertThat(reEnabledRec.path("candidates").get(0).path("candidateId").asLong()).isEqualTo(highFitCand.id());

            // 5. Rollback to baseline immediately restores baseline ranking!
            lifecycleService.rollbackScope(admin.id(), new RollbackScopeRequest(
                    projectA, pmA.id(), "BALANCED", null, 1L, "rb-rt-" + UUID.randomUUID(), "Rollback test"));
            JsonNode rolledBackRec = callAutoAssign(pmA.jwt(), projectA, targetTaskA.getId(), List.of("Java"));
            assertThat(rolledBackRec.path("weightSource").asText()).isEqualTo("BASELINE");
            assertThat(rolledBackRec.path("candidates").get(0).path("candidateId").asLong()).isEqualTo(lowLoadCand.id());
        } finally {
            proposalService.setLearningEnabled(false);
        }
    }

    @Test
    void authoritativeInvalidationOnBaselineChangeReopenAndPmEligibilityDropsImmediatelyToBaseline() throws Exception {
        proposalService.setLearningEnabled(true);
        try {
            UserFixture admin = createUser(UserRole.ADMIN, "Admin Inv");
            UserFixture pm1 = createUser(UserRole.USER, "PM Drift");
            UserFixture pm2 = createUser(UserRole.USER, "PM Reopen");
            UserFixture pm3 = createUser(UserRole.USER, "PM Eligibility");
            UserFixture candA = createUser(UserRole.USER, "Cand A");
            UserFixture candB = createUser(UserRole.USER, "Cand B");
            ensureSkill(candA.id(), "Java", 5);
            ensureSkill(candB.id(), "Java", 1);

            long projDrift = createProject(HeuristicMode.BALANCED, pm1.id(), null, candA.id(), candB.id());
            long projReopen = createProject(HeuristicMode.BALANCED, pm2.id(), null, candA.id(), candB.id());
            long projElig = createProject(HeuristicMode.BALANCED, pm3.id(), null, candA.id(), candB.id());
            createActiveTasks(projDrift, candA.id(), 5);
            createActiveTasks(projReopen, candA.id(), 5);
            createActiveTasks(projElig, candA.id(), 5);

            BaselineHeuristicSnapshot baseline = baselineReader.read("BALANCED");
            seedSamplesAndTrackEvalIds(projDrift, pm1.id(), candA.id(), candB.id(), baseline, 20, 6);
            List<Long> reopenEvalIds = seedSamplesAndTrackEvalIds(projReopen, pm2.id(), candA.id(), candB.id(), baseline, 20, 6);
            seedSamplesAndTrackEvalIds(projElig, pm3.id(), candA.id(), candB.id(), baseline, 20, 6);

            ProposalDetailDto propDrift = generateEvaluateApproveActivate(admin.id(), projDrift, pm1.id());
            ProposalDetailDto propReopen = generateEvaluateApproveActivate(admin.id(), projReopen, pm2.id());
            ProposalDetailDto propElig = generateEvaluateApproveActivate(admin.id(), projElig, pm3.id());

            // 1. VALIDATION evidence invalidated directly in task_evaluation_invalidations (WITHOUT replaying AI journal!)
            //    -> next resolve IMMEDIATELY falls back to baseline and marks proposal INVALIDATED with 1 audit event!
            Long valEvalId = reopenEvalIds.get(reopenEvalIds.size() - 1);
            // Insert real task/submission/review/evaluation backing rows for FK integrity on task_evaluation_invalidations
            jdbc.update("""
                    INSERT INTO public.tasks (id, project_id, title, status, difficulty_level, created_at, updated_at, version, assignment_version)
                    VALUES (?, ?, 'Reopen Target Task', 'DONE', 5, NOW(), NOW(), 1, 1)
                    ON CONFLICT (id) DO NOTHING
                    """, valEvalId, projReopen);
            jdbc.update("""
                    INSERT INTO public.task_submissions (id, task_id, project_id, cycle_no, assignment_version, submitter_id, summary, submitted_at, due_commitment_revision, criteria_revision, project_timezone_id, status)
                    VALUES (?, ?, ?, 1, 1, ?, 'Work done', NOW(), 1, 1, 'UTC', 'ACCEPTED')
                    ON CONFLICT (id) DO NOTHING
                    """, valEvalId, valEvalId, projReopen, candA.id());
            jdbc.update("""
                    INSERT INTO public.task_reviews (id, task_id, project_id, submission_id, reviewer_id, decision, quality_rating, rubric_version, feedback, evidence_summary, self_attested, reviewed_at)
                    VALUES (?, ?, ?, ?, ?, 'ACCEPT', 5, 'quality-v1', 'Good', 'Proof', false, NOW())
                    ON CONFLICT (id) DO NOTHING
                    """, valEvalId, valEvalId, projReopen, valEvalId, pm2.id());
            jdbc.update("""
                    INSERT INTO public.task_evaluations (id, task_id, project_id, submission_id, review_id, assignee_id, reviewer_id, assignment_version, quality_rating, evidence_status, rubric_version, accepted_submitted_at, reviewed_at, original_completed_at, on_time, timeliness_status, evaluation_version, invalidated, evidence_revision, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, 1, 5, 'INDEPENDENT_ACCEPTED', 'quality-v1', NOW(), NOW(), NOW(), true, 'ON_TIME', 1, false, 1, NOW())
                    ON CONFLICT (id) DO NOTHING
                    """, valEvalId, valEvalId, projReopen, valEvalId, valEvalId, candA.id(), pm2.id());

            invalidationRepo.saveAndFlush(TaskEvaluationInvalidationEntity.builder()
                    .evaluationId(valEvalId)
                    .evaluationVersion(1)
                    .taskId(valEvalId)
                    .projectId(projReopen)
                    .reason("REOPENED")
                    .actorUserId(pm2.id())
                    .occurredAt(Instant.now())
                    .evidenceRevision(2L)
                    .build());

            ResolvedHeuristicContext afterReopen = resolver.resolve(projReopen, pm2.id(), "BALANCED");
            assertThat(afterReopen.isAdaptive()).isFalse();
            assertThat(afterReopen.fallbackReason()).isEqualTo(ResolvedHeuristicContext.FallbackReason.EVIDENCE_INVALIDATED);
            assertThat(proposalRepo.findById(propReopen.proposalId()).orElseThrow().getStatus())
                    .isEqualTo(AdaptiveBatchProposalStatus.INVALIDATED);
            long invAudits = auditRepo.findByProposalIdOrderByOccurredAtDescEventIdDesc(propReopen.proposalId()).stream()
                    .filter(e -> e.getEventType() == AdaptiveBatchAuditEventType.INVALIDATE).count();
            assertThat(invAudits).isEqualTo(1L);

            // 2. Composite PM eligibility: archived project, revoked PM role, deactivated user account
            assertThat(resolver.resolve(projElig, pm3.id(), "BALANCED").isAdaptive()).isTrue();

            ProjectRepository projectRepo = context.getBean(ProjectRepository.class);
            ProjectEntity pe = projectRepo.findById(projElig).orElseThrow();
            pe.setStatus(ProjectStatus.ARCHIVED);
            projectRepo.saveAndFlush(pe);
            ResolvedHeuristicContext archivedCtx = resolver.resolve(projElig, pm3.id(), "BALANCED");
            assertThat(archivedCtx.isAdaptive()).isFalse();
            assertThat(archivedCtx.fallbackReason()).isEqualTo(ResolvedHeuristicContext.FallbackReason.PROJECT_ARCHIVED);

            // Restore project active, demote PM -> MEMBER
            pe.setStatus(ProjectStatus.ACTIVE);
            projectRepo.saveAndFlush(pe);
            ProjectMemberRepository memberRepo = context.getBean(ProjectMemberRepository.class);
            ProjectMemberEntity pmMember = memberRepo.findByProjectIdAndUserId(projElig, pm3.id()).orElseThrow();
            pmMember.setRole(MemberRole.MEMBER);
            memberRepo.saveAndFlush(pmMember);
            ResolvedHeuristicContext demotedCtx = resolver.resolve(projElig, pm3.id(), "BALANCED");
            assertThat(demotedCtx.isAdaptive()).isFalse();
            assertThat(demotedCtx.fallbackReason()).isEqualTo(ResolvedHeuristicContext.FallbackReason.MANAGER_INELIGIBLE);

            // Restore MANAGER role, deactivate user account -> HTTP auth still rejects 401/403 AND resolver falls back!
            pmMember.setRole(MemberRole.MANAGER);
            memberRepo.saveAndFlush(pmMember);
            UserRepository userRepo = context.getBean(UserRepository.class);
            UserEntity pm3User = userRepo.findById(pm3.id()).orElseThrow();
            pm3User.setAccountState(AccountLifecycle.SELF_DEACTIVATED);
            userRepo.saveAndFlush(pm3User);

            ResolvedHeuristicContext deactivatedCtx = resolver.resolve(projElig, pm3.id(), "BALANCED");
            assertThat(deactivatedCtx.isAdaptive()).isFalse();
            assertThat(deactivatedCtx.fallbackReason()).isEqualTo(ResolvedHeuristicContext.FallbackReason.MANAGER_INELIGIBLE);

            HttpResponse<String> httpDeactivated = send("POST", "/api/v1/ai/auto-assign", Map.of(
                    "projectId", projElig, "requiredSkills", List.of("Java"), "taskDifficulty", 5), pm3.jwt());
            assertThat(httpDeactivated.statusCode()).isIn(401, 403);

            // 3. Baseline setting updated on a SEPARATE JDBC connection (immediately, NO 60s sleep!)
            //    -> next resolve immediately sees new weights + fingerprint and invalidates active proposal!
            assertThat(resolver.resolve(projDrift, pm1.id(), "BALANCED").isAdaptive()).isTrue();
            try (Connection separateConn = DriverManager.getConnection(
                    postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
                 Statement stmt = separateConn.createStatement()) {
                stmt.execute("""
                        UPDATE public.system_settings
                        SET value_json = '{"BALANCED":{"fit":0.25,"load":0.55,"perf":0.20},"URGENT":{"fit":0.25,"load":0.60,"perf":0.15},"TRAINING":{"fit":0.70,"load":0.15,"perf":0.15}}'::jsonb
                        WHERE key_name = 'heuristic.weights'
                        """);
            }

            ResolvedHeuristicContext afterDrift = resolver.resolve(projDrift, pm1.id(), "BALANCED");
            assertThat(afterDrift.isAdaptive()).isFalse();
            assertThat(afterDrift.fallbackReason()).isEqualTo(ResolvedHeuristicContext.FallbackReason.BASELINE_FINGERPRINT_MISMATCH);
            assertThat(afterDrift.weights().fitWeight()).isEqualTo(0.25);
            assertThat(afterDrift.weights().loadWeight()).isEqualTo(0.55);
            assertThat(proposalRepo.findById(propDrift.proposalId()).orElseThrow().getStatus())
                    .isEqualTo(AdaptiveBatchProposalStatus.INVALIDATED);
            assertThat(proposalRepo.findById(propElig.proposalId())).isPresent();
        } finally {
            proposalService.setLearningEnabled(false);
        }
    }

    private ProposalDetailDto generateEvaluateApproveActivate(long adminId, long projectId, long managerId) {
        ProposalDetailDto gen = proposalService.generateProposal(adminId, new GenerateProposalRequest(
                projectId, managerId, "BALANCED", CUTOFF, "rt-gen-" + UUID.randomUUID(), null));
        ProposalDetailDto eval = lifecycleService.evaluateProposal(adminId, gen.proposalId(),
                new EvaluateProposalRequest(EVAL_AS_OF, gen.version(), "rt-eval-" + UUID.randomUUID()));
        assertThat(eval.status()).isEqualTo(AdaptiveBatchProposalStatus.REVIEWABLE);
        ProposalDetailDto app = lifecycleService.approveProposal(adminId, eval.proposalId(),
                new ApproveProposalRequest(eval.version(), "rt-app-" + UUID.randomUUID(), "Approved for runtime test"));
        return lifecycleService.activateProposal(adminId, app.proposalId(),
                new ActivateProposalRequest(app.version(), app.scopeRevision(), "rt-act-" + UUID.randomUUID()));
    }

    private List<Long> seedSamplesAndTrackEvalIds(
            long projectId, long managerId, long highFitCandId, long lowLoadCandId,
            BaselineHeuristicSnapshot baseline, int trainCount, int valCount) {
        List<Long> evalIds = new ArrayList<>();
        for (int i = 0; i < trainCount; i++) {
            Instant decAt = CUTOFF.minusSeconds(3600L * (trainCount - i + 1));
            evalIds.add(persistSample(projectId, managerId, highFitCandId, lowLoadCandId, baseline, decAt, decAt.plusSeconds(300)));
        }
        for (int i = 0; i < valCount; i++) {
            Instant decAt = CUTOFF.plusSeconds(3600L * (i + 1));
            evalIds.add(persistSample(projectId, managerId, highFitCandId, lowLoadCandId, baseline, decAt, decAt.plusSeconds(300)));
        }
        return evalIds;
    }

    private long persistSample(
            long projectId, long managerId, long highFitCandId, long lowLoadCandId,
            BaselineHeuristicSnapshot baseline, Instant decisionAt, Instant reviewedAt) {
        long seq = SEQ.incrementAndGet();
        String snapId = "snap-rt-" + seq;
        String decId = "dec-rt-" + seq;

        RecommendationSnapshotEntity snap = RecommendationSnapshotEntity.builder()
                .snapshotId(snapId).requestedByUserId(managerId).projectId(projectId).taskId(seq)
                .taskVersion(1L).assignmentVersion(0L).createdAt(decisionAt.minusSeconds(10))
                .heuristicMode("BALANCED").presentationContractVersion("allowlisted-view-v3")
                .scoringModelVersion(NormalizedScores.PROJECT_RANKING_VERSION)
                .differentiationStatus("DIFFERENTIATED").requiredSkills("java")
                .recommendedCandidateId(lowLoadCandId).candidateCount(2)
                .requestSource(RecommendationRequestSource.REST_AUTO_ASSIGN)
                .fitWeight(baseline.weights().fitWeight()).loadWeight(baseline.weights().loadWeight())
                .performanceWeight(baseline.weights().performanceWeight())
                .normalizationContract(RecommendationSnapshotEntity.DEFAULT_NORMALIZATION_CONTRACT)
                .weightVersion("baseline-v1").baselineFingerprint(baseline.baselineFingerprint())
                .synthetic(false).candidates(new ArrayList<>()).build();

        snap.addCandidate(RecommendationSnapshotCandidateEntity.builder()
                .candidateId(lowLoadCandId).rank(1).rankingKey(304_000_000L).fullPrecisionScore(0.304)
                .rankingRawFit(0.68).presentationFitValue(0.68).fitStatus(MetricDataStatus.MEASURED).fitSource("DECLARED_PROFILE")
                .storedWorkloadValue(0).workloadStatus(MetricDataStatus.MEASURED).workloadUnit("ACTIVE_TASK_COUNT")
                .workloadScope("PROJECT").workloadMeasuredAt(decisionAt)
                .derivedPerformanceInput(0.50).performanceStatus(MetricDataStatus.DEFAULT)
                .memberStatus("AVAILABLE").selectedAsRecommendation(true).build());
        snap.addCandidate(RecommendationSnapshotCandidateEntity.builder()
                .candidateId(highFitCandId).rank(2).rankingKey(150_000_000L).fullPrecisionScore(0.15)
                .rankingRawFit(1.00).presentationFitValue(1.00).fitStatus(MetricDataStatus.MEASURED).fitSource("DECLARED_PROFILE")
                .storedWorkloadValue(5).workloadStatus(MetricDataStatus.MEASURED).workloadUnit("ACTIVE_TASK_COUNT")
                .workloadScope("PROJECT").workloadMeasuredAt(decisionAt)
                .derivedPerformanceInput(0.50).performanceStatus(MetricDataStatus.DEFAULT)
                .memberStatus("AVAILABLE").selectedAsRecommendation(false).build());
        snapshotRepo.saveAndFlush(snap);

        decisionRepo.saveAndFlush(RecommendationDecisionEventEntity.builder()
                .decisionId(decId).snapshotId(snapId).projectId(projectId).taskId(seq)
                .decidedByUserId(managerId).decisionSource(RecommendationDecisionSource.USER)
                .decisionType(RecommendationDecisionType.OVERRIDDEN)
                .recommendedCandidateId(lowLoadCandId).selectedCandidateId(highFitCandId)
                .createdAt(decisionAt).taskVersion(1L).assignmentVersion(1L).synthetic(false).build());

        outcomeRepo.saveAndFlush(AdaptiveReviewedOutcomeEntity.builder()
                .outcomeId("out-rt-" + seq).sourceEventId(UUID.randomUUID())
                .projectId(projectId).taskId(seq).submissionId(seq).evaluationId(seq).evaluationVersion(1)
                .assignmentVersion(1L).assigneeId(highFitCandId).reviewerId(managerId)
                .decisionId(decId).snapshotId(snapId).evidenceStatus("INDEPENDENT_ACCEPTED")
                .qualityRating(5).rubricVersion("quality-v1").acceptedSubmittedAt(reviewedAt.minusSeconds(60))
                .reviewedAt(reviewedAt).onTime(true).timelinessStatus("ON_TIME").evidenceRevision(1L)
                .invalidated(false).synthetic(false).projectedAt(reviewedAt).build());
        return seq;
    }

    private JsonNode callAutoAssign(String jwt, long projectId, Long taskId, List<String> skills) throws Exception {
        Map<String, Object> body = taskId != null
                ? Map.of("projectId", projectId, "taskId", taskId, "requiredSkills", skills, "taskDifficulty", 5)
                : Map.of("projectId", projectId, "requiredSkills", skills, "taskDifficulty", 5);
        HttpResponse<String> resp = send("POST", "/api/v1/ai/auto-assign", body, jwt);
        assertThat(resp.statusCode()).as(resp.body()).isEqualTo(200);
        return MAPPER.readTree(resp.body()).path("data");
    }

    private void setBalancedWeights(double fit, double load, double perf) {
        String json = String.format(java.util.Locale.ROOT,
                "{\"BALANCED\":{\"fit\":%.4f,\"load\":%.4f,\"perf\":%.4f},\"URGENT\":{\"fit\":0.25,\"load\":0.60,\"perf\":0.15},\"TRAINING\":{\"fit\":0.70,\"load\":0.15,\"perf\":0.15}}",
                fit, load, perf);
        jdbc.update("""
                INSERT INTO public.system_settings (key_name, value_json, description)
                VALUES ('heuristic.weights', ?::jsonb, 'P9 runtime weights')
                ON CONFLICT (key_name) DO UPDATE SET value_json = EXCLUDED.value_json
                """, json);
    }

    record UserFixture(long id, String email, String jwt) {
    }

    private UserFixture createUser(UserRole role, String fullName) throws Exception {
        String email = "p9-rt-" + UUID.randomUUID() + "@example.com";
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
                Map.of("email", email, "password", "Pass!12345"), null);
        assertThat(login.statusCode()).as(login.body()).isEqualTo(200);
        String jwt = MAPPER.readTree(login.body()).path("data").path("token").asText();
        return new UserFixture(user.getId(), email, jwt);
    }

    private long createProject(HeuristicMode mode, long pm1, Long pm2, long cand1, long cand2) {
        ProjectEntity project = context.getBean(ProjectRepository.class).saveAndFlush(ProjectEntity.builder()
                .name("P9 RT " + UUID.randomUUID())
                .status(ProjectStatus.ACTIVE)
                .heuristicMode(mode)
                .timezoneId("UTC")
                .build());
        ProjectMemberRepository memberRepo = context.getBean(ProjectMemberRepository.class);
        memberRepo.saveAndFlush(ProjectMemberEntity.builder().projectId(project.getId()).userId(pm1).role(MemberRole.MANAGER).build());
        if (pm2 != null) {
            memberRepo.saveAndFlush(ProjectMemberEntity.builder().projectId(project.getId()).userId(pm2).role(MemberRole.MANAGER).build());
        }
        memberRepo.saveAndFlush(ProjectMemberEntity.builder().projectId(project.getId()).userId(cand1).role(MemberRole.MEMBER).build());
        memberRepo.saveAndFlush(ProjectMemberEntity.builder().projectId(project.getId()).userId(cand2).role(MemberRole.MEMBER).build());
        return project.getId();
    }

    private void createActiveTasks(long projectId, long assigneeId, int count) {
        TaskRepository taskRepo = context.getBean(TaskRepository.class);
        for (int i = 0; i < count; i++) {
            taskRepo.saveAndFlush(TaskEntity.builder()
                    .projectId(projectId)
                    .title("Active Workload Task " + i)
                    .assigneeId(assigneeId)
                    .status(TaskStatus.IN_PROGRESS)
                    .difficultyLevel(5)
                    .build());
        }
    }

    private TaskEntity createUnassignedTask(long projectId, String skills) {
        return context.getBean(TaskRepository.class).saveAndFlush(TaskEntity.builder()
                .projectId(projectId)
                .title("Target Assignment Task")
                .status(TaskStatus.TODO)
                .difficultyLevel(5)
                .build());
    }

    private void ensureSkill(long userId, String skillName, int level) {
        SkillRepository skillRepo = context.getBean(SkillRepository.class);
        SkillEntity skill = skillRepo.findByName(skillName).orElseGet(() -> {
            SkillEntity s = new SkillEntity();
            s.setName(skillName);
            s.setDescription("P9 skill");
            s.setIsActive(true);
            return skillRepo.saveAndFlush(s);
        });
        UserEntity user = context.getBean(UserRepository.class).findById(userId).orElseThrow();
        context.getBean(UserSkillRepository.class).saveAndFlush(UserSkillEntity.builder()
                .id(new UserSkillId(userId, skill.getId()))
                .user(user).skill(skill).level(level).build());
    }

    private HttpResponse<String> send(String method, String path, Object body, String jwt) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + path))
                .header("Content-Type", "application/json");
        if (jwt != null) {
            builder.header("Authorization", "Bearer " + jwt);
        }
        builder.method(method, body != null
                ? HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body))
                : HttpRequest.BodyPublishers.noBody());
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
    static class FakeRuntimeConfig {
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
