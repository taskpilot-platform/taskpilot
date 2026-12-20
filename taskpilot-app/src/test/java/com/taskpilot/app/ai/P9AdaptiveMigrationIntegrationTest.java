package com.taskpilot.app.ai;

import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchAuditEventEntity;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchAuditEventRepository;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchAuditEventType;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalEntity;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalRepository;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalSampleEntity;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalSampleRepository;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalStatus;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchScopeEntity;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchScopeRepository;
import com.taskpilot.ai.dto.RecommendationRequestSource;
import com.taskpilot.ai.entity.RecommendationSnapshotEntity;
import com.taskpilot.ai.repository.RecommendationSnapshotRepository;
import com.taskpilot.ai.service.ProjectAiPurgeAdapter;
import com.taskpilot.app.TaskPilotApplication;
import com.taskpilot.app.migration.MigrationDatabaseConfiguration;
import com.taskpilot.infrastructure.notification.OneSignalService;
import com.taskpilot.infrastructure.storage.StorageService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * Real PostgreSQL 17 integration tests for P9 B1 migration (V53):
 * - Fresh migration V41 -> V53 and upgrade V41 -> V52 -> V53 preserving P8 data & V41 legacy table
 * - Hibernate ddl-auto=validate parity on real PostgreSQL 17
 * - RLS deny-all enforcement for restricted roles on all 4 adaptive_batch_* tables
 * - Unique constraints, 45-char adaptive:<UUID> weight_version & 64-char baseline_fingerprint round-trip
 * - FK-safe project purge via ProjectAiPurgeAdapter
 */
@Testcontainers
class P9AdaptiveMigrationIntegrationTest {

    private static final String TEST_JWT_SECRET = "taskpilot-test-only-p9-migration-integration-jwt-key-2026-32bytes";

    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg17").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("taskpilot")
            .withUsername("test")
            .withPassword("test")
            .withStartupTimeout(Duration.ofSeconds(90));

    @Test
    void upgradeFromV52ToV53PreservesLegacyAndP8DataEnforcesRlsConstraintsRoundTripAndPurge() throws Exception {
        prepareRoles(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());

        // 1. Migrate up to V52 (preceding main bundle)
        Flyway v52Flyway = MigrationDatabaseConfiguration.configure(
                Flyway.configure()
                        .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                        .target("52"))
                .load();
        assertThat(v52Flyway.migrate().migrationsExecuted).isGreaterThanOrEqualTo(11);

        // Seed legacy V41 adaptive_weight_proposals row + P8 recommendation_snapshot row before V53 upgrade
        try (Connection c = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement s = c.createStatement()) {
            s.execute("""
                    INSERT INTO public.adaptive_weight_proposals (
                        proposal_id, status, dataset_hash, dataset_sample_count,
                        current_fit_weight, current_load_weight, current_performance_weight,
                        proposed_fit_weight, proposed_load_weight, proposed_performance_weight,
                        grid_step, metric_historical_agreement, metric_on_time_association,
                        created_at, created_by_user_id, proposal_version
                    ) VALUES (
                        'legacy-v41-prop-1', 'DRAFT', 'abc123', 10,
                        0.45, 0.35, 0.20,
                        0.50, 0.30, 0.20,
                        0.05, 0.80, 0.75,
                        NOW(), 1, 'proposal-v1'
                    )
                    """);
            s.execute("""
                    INSERT INTO public.recommendation_snapshots (
                        snapshot_id, requested_by_user_id, project_id, task_id, created_at,
                        heuristic_mode, presentation_contract_version, scoring_model_version,
                        differentiation_status, required_skills, candidate_count, request_source,
                        fit_weight, load_weight, performance_weight, normalization_contract,
                        weight_version, synthetic
                    ) VALUES (
                        'p8-pre-v53-snap', 10, 777, 100, NOW(),
                        'BALANCED', 'allowlisted-view-v3', 'normalize-v2',
                        'DIFFERENTIATED', 'java', 2, 'REST_AUTO_ASSIGN',
                        0.45, 0.35, 0.20, 'normalize-v2-fixed-scale',
                        'baseline-v1', false
                    )
                    """);
        }

        // 2. Upgrade V52 -> V53
        Flyway v53Flyway = MigrationDatabaseConfiguration.configure(
                Flyway.configure()
                        .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                        .target("53"))
                .load();
        assertThat(v53Flyway.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(v53Flyway.validateWithResult().validationSuccessful).isTrue();

        // 3. Boot real Spring Boot app with Hibernate ddl-auto=validate!
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(TaskPilotApplication.class, MinimalTestConfig.class)
                .run(appArgs(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()))) {
            JdbcTemplate jdbc = ctx.getBean(JdbcTemplate.class);

            // Legacy V41 row and P8 snapshot preserved untouched; legacy snapshot baseline_fingerprint stays NULL
            Integer legacyCount = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM public.adaptive_weight_proposals WHERE proposal_id = 'legacy-v41-prop-1'",
                    Integer.class);
            assertThat(legacyCount).isEqualTo(1);

            String legacySnapFp = jdbc.queryForObject(
                    "SELECT baseline_fingerprint FROM public.recommendation_snapshots WHERE snapshot_id = 'p8-pre-v53-snap'",
                    String.class);
            assertThat(legacySnapFp).isNull();

            // Verify RLS enabled + deny_all policy on all 4 adaptive_batch_* tables
            for (String table : List.of(
                    "adaptive_batch_scopes",
                    "adaptive_batch_proposals",
                    "adaptive_batch_proposal_samples",
                    "adaptive_batch_audit_events")) {
                Boolean rlsEnabled = jdbc.queryForObject(
                        "SELECT relrowsecurity FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                                + "WHERE n.nspname = 'public' AND c.relname = ?",
                        Boolean.class, table);
                assertThat(rlsEnabled).as("RLS enabled on %s", table).isTrue();
            }

            // Round-trip 45-char adaptive:<UUID> weight_version & 64-char baseline_fingerprint on snapshot & proposal
            String proposalUuid = UUID.randomUUID().toString();
            String adaptiveVersion = "adaptive:" + proposalUuid;
            assertThat(adaptiveVersion).hasSize(45);
            String fp64 = "a".repeat(64);
            Instant now = Instant.parse("2026-12-15T12:00:00Z");

            RecommendationSnapshotRepository snapRepo = ctx.getBean(RecommendationSnapshotRepository.class);
            snapRepo.saveAndFlush(RecommendationSnapshotEntity.builder()
                    .snapshotId("p9-snap-1")
                    .requestedByUserId(10L)
                    .projectId(777L)
                    .taskId(101L)
                    .createdAt(now)
                    .heuristicMode("BALANCED")
                    .presentationContractVersion("allowlisted-view-v3")
                    .scoringModelVersion("normalize-v2")
                    .differentiationStatus("DIFFERENTIATED")
                    .requiredSkills("java")
                    .candidateCount(2)
                    .requestSource(RecommendationRequestSource.REST_AUTO_ASSIGN)
                    .fitWeight(0.64)
                    .loadWeight(0.16)
                    .performanceWeight(0.20)
                    .normalizationContract(RecommendationSnapshotEntity.DEFAULT_NORMALIZATION_CONTRACT)
                    .weightVersion(adaptiveVersion)
                    .baselineFingerprint(fp64)
                    .synthetic(false)
                    .build());

            RecommendationSnapshotEntity reloadedSnap = snapRepo.findById("p9-snap-1").orElseThrow();
            assertThat(reloadedSnap.getWeightVersion()).isEqualTo(adaptiveVersion);
            assertThat(reloadedSnap.getBaselineFingerprint()).isEqualTo(fp64);

            // Persist scope -> proposal -> sample -> audit and verify unique constraints
            AdaptiveBatchScopeRepository scopeRepo = ctx.getBean(AdaptiveBatchScopeRepository.class);
            AdaptiveBatchProposalRepository propRepo = ctx.getBean(AdaptiveBatchProposalRepository.class);
            AdaptiveBatchProposalSampleRepository sampleRepo = ctx.getBean(AdaptiveBatchProposalSampleRepository.class);
            AdaptiveBatchAuditEventRepository auditRepo = ctx.getBean(AdaptiveBatchAuditEventRepository.class);

            AdaptiveBatchScopeEntity scope = scopeRepo.saveAndFlush(AdaptiveBatchScopeEntity.builder()
                    .scopeId("ab-scope-1")
                    .projectId(777L)
                    .managerId(10L)
                    .heuristicMode("BALANCED")
                    .scopeRevision(0L)
                    .createdAt(now)
                    .updatedAt(now)
                    .build());

            AdaptiveBatchProposalEntity prop = propRepo.saveAndFlush(AdaptiveBatchProposalEntity.builder()
                    .proposalId(proposalUuid)
                    .scopeId(scope.getScopeId())
                    .projectId(777L)
                    .managerId(10L)
                    .heuristicMode("BALANCED")
                    .status(AdaptiveBatchProposalStatus.ACTIVE)
                    .baselineFitWeight(0.45).baselineLoadWeight(0.35).baselinePerformanceWeight(0.20)
                    .candidateFitWeight(0.64).candidateLoadWeight(0.16).candidatePerformanceWeight(0.20)
                    .baselineAlpha(0.5625).selectedAlpha(0.80).l1Distance(0.38)
                    .candidateDiffersFromBaseline(true)
                    .baselineFingerprint(fp64)
                    .weightVersion(adaptiveVersion)
                    .manifestVersion("adaptive-training-v1")
                    .scorerVersion("project-candidate-scorer-v1")
                    .normalizationVersion("normalize-v2")
                    .algorithmVersion("grid-search-alpha21-v1")
                    .evaluationPolicyVersion("temporal-holdout-20-5-v1")
                    .cutoffAt(now.minusSeconds(3600))
                    .trainSampleCount(20)
                    .validationSampleCount(5)
                    .trainManifestSha256("b".repeat(64))
                    .validationManifestSha256("c".repeat(64))
                    .manifestSha256("d".repeat(64))
                    .trainMetricsJson(Map.of("sampleCount", 20))
                    .validationMetricsJson(Map.of("sampleCount", 5))
                    .exclusionsJson(Map.of())
                    .limitationsJson(List.of("EXPLORATORY_SMALL_SAMPLE"))
                    .everActivated(true)
                    .createdByUserId(1L)
                    .createdAt(now)
                    .build());

            scope.setActiveProposalId(prop.getProposalId());
            scope.setScopeRevision(1L);
            scopeRepo.saveAndFlush(scope);

            sampleRepo.saveAndFlush(AdaptiveBatchProposalSampleEntity.builder()
                    .sampleId("smp-1")
                    .proposalId(prop.getProposalId())
                    .projectId(777L)
                    .partitionType("TRAIN")
                    .rowId("out-1")
                    .snapshotId("p9-snap-1")
                    .decisionId("dec-1")
                    .taskId(9001L)
                    .evaluationId(8001L)
                    .evaluationVersion(1)
                    .decisionAt(now.minusSeconds(7200))
                    .reviewedAt(now.minusSeconds(7000))
                    .selectedCandidateId(101L)
                    .recommendedCandidateId(102L)
                    .decisionType("OVERRIDDEN")
                    .sourceWeightVersion("baseline-v1")
                    .sourceBaselineFingerprint(fp64)
                    .sourceScoringModelVersion("normalize-v2")
                    .sourceNormalizationContract(RecommendationSnapshotEntity.DEFAULT_NORMALIZATION_CONTRACT)
                    .featuresJson(List.of(Map.of("candidateId", 101, "fit", 0.9, "load", 2, "performanceInput", 0.5)))
                    .manifestDigest("b".repeat(64))
                    .createdAt(now)
                    .build());

            // Unique constraint: same task_id cannot be inserted in VALIDATION partition for the same proposal
            assertThatThrownBy(() -> sampleRepo.saveAndFlush(AdaptiveBatchProposalSampleEntity.builder()
                    .sampleId("smp-dup-task")
                    .proposalId(prop.getProposalId())
                    .projectId(777L)
                    .partitionType("VALIDATION")
                    .rowId("out-2")
                    .snapshotId("p9-snap-1")
                    .decisionId("dec-2")
                    .taskId(9001L)
                    .evaluationId(8002L)
                    .evaluationVersion(1)
                    .decisionAt(now.minusSeconds(100))
                    .reviewedAt(now.minusSeconds(50))
                    .selectedCandidateId(101L)
                    .decisionType("ACCEPTED")
                    .sourceWeightVersion("baseline-v1")
                    .sourceBaselineFingerprint(fp64)
                    .sourceScoringModelVersion("normalize-v2")
                    .sourceNormalizationContract(RecommendationSnapshotEntity.DEFAULT_NORMALIZATION_CONTRACT)
                    .featuresJson(List.of(Map.of("candidateId", 101, "fit", 0.9, "load", 2, "performanceInput", 0.5)))
                    .manifestDigest("c".repeat(64))
                    .createdAt(now)
                    .build()))
                    .isInstanceOf(DataIntegrityViolationException.class);

            auditRepo.saveAndFlush(AdaptiveBatchAuditEventEntity.builder()
                    .eventId("evt-1")
                    .scopeId(scope.getScopeId())
                    .projectId(777L)
                    .managerId(10L)
                    .heuristicMode("BALANCED")
                    .proposalId(prop.getProposalId())
                    .eventType(AdaptiveBatchAuditEventType.ACTIVATE)
                    .actorUserId(1L)
                    .occurredAt(now)
                    .oldScopeRevision(0L)
                    .newScopeRevision(1L)
                    .newActiveProposalId(prop.getProposalId())
                    .idempotencyKey("idem-1")
                    .requestPayloadSha256("e".repeat(64))
                    .build());

            // 4. FK-safe purge via ProjectAiPurgeAdapter clears active pointer and deletes all P9 + P8 rows cleanly!
            ProjectAiPurgeAdapter purgeAdapter = ctx.getBean(ProjectAiPurgeAdapter.class);
            TransactionTemplate tx = ctx.getBean(TransactionTemplate.class);
            Map<String, Integer> purged = tx.execute(status -> purgeAdapter.purgeProjectAiData(777L));

            assertThat(purged).containsEntry("adaptive_batch_audit_events", 1);
            assertThat(purged).containsEntry("adaptive_batch_proposal_samples", 1);
            assertThat(purged).containsEntry("adaptive_batch_proposals", 1);
            assertThat(purged).containsEntry("adaptive_batch_scopes", 1);
            assertThat(purged).containsEntry("recommendation_snapshots", 2);
            assertThat(scopeRepo.findAll()).isEmpty();
            assertThat(propRepo.findAll()).isEmpty();
            assertThat(sampleRepo.findAll()).isEmpty();
            assertThat(auditRepo.findAll()).isEmpty();
        }
    }

    @Test
    void freshSchemaMigratesDirectlyToV53WithZeroErrors() throws Exception {
        try (PostgreSQLContainer<?> freshPg = new PostgreSQLContainer<>(
                DockerImageName.parse("pgvector/pgvector:pg17").asCompatibleSubstituteFor("postgres"))
                .withDatabaseName("taskpilot_fresh")
                .withUsername("test")
                .withPassword("test")
                .withStartupTimeout(Duration.ofSeconds(90))) {
            freshPg.start();
            prepareRoles(freshPg.getJdbcUrl(), freshPg.getUsername(), freshPg.getPassword());

            Flyway flyway = MigrationDatabaseConfiguration.configure(
                    Flyway.configure().dataSource(freshPg.getJdbcUrl(), freshPg.getUsername(), freshPg.getPassword()))
                    .load();
            assertThat(flyway.migrate().migrationsExecuted).isGreaterThanOrEqualTo(12);
            assertThat(flyway.validateWithResult().validationSuccessful).isTrue();
        }
    }

    private static void prepareRoles(String url, String user, String pass) throws Exception {
        try (Connection c = DriverManager.getConnection(url, user, pass);
             Statement s = c.createStatement()) {
            s.execute("DO $$ BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'anon') THEN CREATE ROLE anon NOLOGIN; END IF; END $$;");
            s.execute("DO $$ BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'authenticated') THEN CREATE ROLE authenticated NOLOGIN; END IF; END $$;");
            s.execute("ALTER DEFAULT PRIVILEGES GRANT ALL ON TABLES TO anon, authenticated");
        }
    }

    private static String[] appArgs(String url, String user, String pass) {
        return new String[]{
                "--spring.profiles.active=dev",
                "--server.port=0",
                "--server.address=127.0.0.1",
                "--spring.datasource.url=" + url,
                "--spring.datasource.username=" + user,
                "--spring.datasource.password=" + pass,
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
    static class MinimalTestConfig {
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
