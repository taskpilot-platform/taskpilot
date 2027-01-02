package com.taskpilot.ai.service;

import com.taskpilot.ai.adaptive.scoring.ProjectCandidateScorer;
import com.taskpilot.ai.adaptive.scoring.ResolvedHeuristicContext;
import com.taskpilot.ai.adaptive.scoring.ScopedHeuristicResolver;
import com.taskpilot.ai.assignment.port.out.AiAuditPort;
import com.taskpilot.ai.dto.AutoAssignmentResponse;
import com.taskpilot.ai.dto.CandidateScore;
import com.taskpilot.ai.dto.InternalCandidateRanking;
import com.taskpilot.ai.dto.MetricDataStatus;
import com.taskpilot.ai.dto.RecommendationDifferentiationStatus;
import com.taskpilot.ai.dto.RecommendationRequestSource;
import com.taskpilot.ai.entity.AiLogEntity;
import com.taskpilot.ai.entity.RecommendationSnapshotEntity;
import com.taskpilot.ai.heuristic.HeuristicStrategy;
import com.taskpilot.ai.heuristic.HeuristicNormalization;
import com.taskpilot.contracts.aiquery.port.out.TaskCommandPort;
import com.taskpilot.contracts.assignment.dto.TaskAssignmentContextDto;
import com.taskpilot.contracts.assignment.dto.TaskAssignmentMetrics;
import com.taskpilot.contracts.assignment.port.out.TaskPerformanceReadPort;
import com.taskpilot.ai.heuristic.HeuristicStrategyFactory;
import com.taskpilot.ai.heuristic.HeuristicWeights;
import com.taskpilot.ai.heuristic.NormalizedScores;
import com.taskpilot.contracts.assignment.dto.ProjectMemberDto;
import com.taskpilot.contracts.assignment.dto.UserProfileDto;
import com.taskpilot.contracts.assignment.dto.UserSkillDto;
import com.taskpilot.contracts.assignment.port.out.ProjectMemberPort;
import com.taskpilot.contracts.assignment.port.out.ProjectPort;
import com.taskpilot.contracts.assignment.port.out.UserPort;
import com.taskpilot.contracts.assignment.port.out.UserSkillPort;
import com.taskpilot.infrastructure.exception.BusinessException;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

@Slf4j
@Service
public class AutoAssignmentService {
    public static final long DEFAULT_EXPLANATION_TIMEOUT_MS = 5000L;
    public static final String DEFAULT_FALLBACK_EXPLANATION =
            "Ranking uses declared skills, active tasks in this project, and independently reviewed work. Quality uses a neutral value when no reviewed evidence is available.";

    private final ProjectMemberPort projectMemberPort;
    private final TaskPerformanceReadPort taskPerformanceReadPort;
    private final UserSkillPort userSkillPort;
    private final AiAuditPort aiAuditPort;
    private final UserPort userPort;
    private final ProjectPort projectPort;
    private final HeuristicStrategyFactory heuristicStrategyFactory;
    private final StreamingChatModel explanationModel;
    private final long explanationTimeoutMs;
    private final String explanationModelName;
    private final ProjectCandidateScorer candidateScorer = new ProjectCandidateScorer();
    private RecommendationSnapshotService recommendationSnapshotService;
    private TaskCommandPort taskCommandPort;
    private ScopedHeuristicResolver scopedHeuristicResolver;
    private boolean telemetryEnabled = true;

    @Autowired(required = false)
    void setAdaptiveTelemetryDependencies(
            @Autowired(required = false) RecommendationSnapshotService recommendationSnapshotService,
            @Autowired(required = false) TaskCommandPort taskCommandPort,
            @Value("${ai.adaptive.telemetry-enabled:true}") boolean telemetryEnabled) {
        this.recommendationSnapshotService = recommendationSnapshotService;
        this.taskCommandPort = taskCommandPort;
        this.telemetryEnabled = telemetryEnabled;
    }

    @Autowired(required = false)
    void setScopedHeuristicResolver(@Autowired(required = false) ScopedHeuristicResolver scopedHeuristicResolver) {
        this.scopedHeuristicResolver = scopedHeuristicResolver;
    }

    public void setTelemetryEnabled(boolean telemetryEnabled) {
        this.telemetryEnabled = telemetryEnabled;
    }

    @Autowired
    public AutoAssignmentService(
            ProjectMemberPort projectMemberPort,
            TaskPerformanceReadPort taskPerformanceReadPort,
            UserSkillPort userSkillPort,
            AiAuditPort aiAuditPort,
            UserPort userPort,
            ProjectPort projectPort,
            HeuristicStrategyFactory heuristicStrategyFactory,
            @Qualifier("geminiFlashModel") StreamingChatModel explanationModel,
            @Value("${ai.assignment.explanation-timeout-ms:5000}") long explanationTimeoutMs,
            @Value("${ai.gemini.model-name:gemini-3.5-flash}") String explanationModelName) {
        this.projectMemberPort = projectMemberPort;
        this.taskPerformanceReadPort = taskPerformanceReadPort;
        this.userSkillPort = userSkillPort;
        this.aiAuditPort = aiAuditPort;
        this.userPort = userPort;
        this.projectPort = projectPort;
        this.heuristicStrategyFactory = heuristicStrategyFactory;
        this.explanationModel = explanationModel;
        this.explanationTimeoutMs = explanationTimeoutMs;
        this.explanationModelName = (explanationModelName != null && !explanationModelName.isBlank())
                ? explanationModelName : "gemini-3.5-flash";
    }

    public AutoAssignmentService(
            ProjectMemberPort projectMemberPort,
            TaskPerformanceReadPort taskPerformanceReadPort,
            UserSkillPort userSkillPort,
            AiAuditPort aiAuditPort,
            UserPort userPort,
            ProjectPort projectPort,
            HeuristicStrategyFactory heuristicStrategyFactory,
            StreamingChatModel explanationModel) {
        this(projectMemberPort, taskPerformanceReadPort, userSkillPort, aiAuditPort, userPort, projectPort,
                heuristicStrategyFactory, explanationModel, DEFAULT_EXPLANATION_TIMEOUT_MS, "gemini-3.5-flash");
    }

    public AutoAssignmentService(
            ProjectMemberPort projectMemberPort,
            TaskPerformanceReadPort taskPerformanceReadPort,
            UserSkillPort userSkillPort,
            AiAuditPort aiAuditPort,
            UserPort userPort,
            ProjectPort projectPort,
            HeuristicStrategyFactory heuristicStrategyFactory,
            StreamingChatModel explanationModel,
            long explanationTimeoutMs) {
        this(projectMemberPort, taskPerformanceReadPort, userSkillPort, aiAuditPort, userPort, projectPort,
                heuristicStrategyFactory, explanationModel, explanationTimeoutMs, "gemini-3.5-flash");
    }

    public AutoAssignmentResponse recommend(Long projectId, List<String> requiredSkills,
            int taskDifficulty, Long requestingUserId) {
        return recommend(projectId, null, requiredSkills, taskDifficulty, requestingUserId);
    }

    public AutoAssignmentResponse recommend(Long projectId, Long taskId, List<String> requiredSkills,
            int taskDifficulty, Long requestingUserId) {
        AutoAssignmentResponse base = recommendCandidates(
                projectId, taskId, requiredSkills, taskDifficulty, requestingUserId,
                Set.of(), Set.of(), RecommendationRequestSource.REST_AUTO_ASSIGN);
        if (base.candidates().isEmpty()) {
            return base;
        }
        String explanation = taskId == null
                ? generateExplanation(base.candidates().stream().limit(3).toList(), base.requiredSkills(), taskDifficulty)
                : taskExplanation(base);
        saveAutoAssignLog(requestingUserId, projectId, base.requiredSkills(), base.candidates(), explanation,
                taskId == null ? explanationModelName : base.scoringModelVersion());
        return base.toBuilder().aiExplanation(explanation).build();
    }

    /** Keep the task's description and ordered card based on the same snapshot. */
    private static String taskExplanation(AutoAssignmentResponse result) {
        if ("INSUFFICIENT_TO_DIFFERENTIATE".equals(result.differentiationStatus())) {
            return "Các ứng viên dẫn đầu đang bằng điểm. Hãy xem kỹ năng, tải việc và kết quả đánh giá trước khi chọn.";
        }
        CandidateScore first = result.candidates().getFirst();
        String fit = first.getPresentationFitValue() == null ? "Công việc chưa có yêu cầu kỹ năng"
                : "Kỹ năng khai báo khớp " + Math.round(first.getPresentationFitValue() * 100) + "%";
        return first.getFullName() + " đứng đầu bảng gợi ý, đang phụ trách " + first.getStoredWorkloadValue()
                + " việc trong dự án này. " + fit + ".";
    }

    public AutoAssignmentResponse recommendCandidates(Long projectId, List<String> requiredSkills,
            int taskDifficulty, Long requestingUserId) {
        return recommendCandidates(projectId, requiredSkills, taskDifficulty, requestingUserId, Set.of(), Set.of());
    }

    public AutoAssignmentResponse recommendCandidates(Long projectId, List<String> requiredSkills,
            int taskDifficulty, Long requestingUserId, Set<Long> includeUserIds, Set<Long> excludeUserIds) {
        return recommendCandidates(projectId, null, requiredSkills, taskDifficulty, requestingUserId,
                includeUserIds, excludeUserIds, RecommendationRequestSource.AI_TOOL_RECOMMEND);
    }

    public AutoAssignmentResponse recommendCandidates(
            Long projectId,
            Long taskId,
            List<String> requiredSkills,
            int taskDifficulty,
            Long requestingUserId,
            Set<Long> includeUserIds,
            Set<Long> excludeUserIds,
            RecommendationRequestSource requestSource) {
        // The ranking exposes every member's skills, workload and review scores: managers only.
        if (requestingUserId == null || !projectMemberPort.isProjectManager(projectId, requestingUserId)) {
            throw new BusinessException(HttpStatus.FORBIDDEN.value(),
                    "error.project.manager_required", "Only Project Manager can perform this action");
        }
        Long capturedTaskVersion = null;
        Long capturedAssignmentVersion = null;
        if (taskId != null && taskCommandPort != null) {
            TaskAssignmentContextDto taskCtx = taskCommandPort.getTaskAssignmentContext(taskId, requestingUserId)
                    .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND.value(), "Task not found: " + taskId));
            if (taskCtx.deleted()) {
                throw new BusinessException(HttpStatus.NOT_FOUND.value(), "Task not found: " + taskId);
            }
            if (!Objects.equals(taskCtx.projectId(), projectId)) {
                throw new BusinessException(HttpStatus.BAD_REQUEST.value(),
                        "Task " + taskId + " does not belong to project " + projectId);
            }
            capturedTaskVersion = taskCtx.taskVersion();
            capturedAssignmentVersion = taskCtx.assignmentVersion();
        }
        List<String> skills = normalizeSkills(requiredSkills);
        String mode = resolveHeuristicMode(projectId);
        ResolvedHeuristicContext resolvedContext = resolveHeuristicContext(projectId, requestingUserId, mode);
        HeuristicStrategy strategy = resolvedContext.strategy();
        validateNormalization(strategy, mode);

        List<RankedCandidate> ranked = rankMembers(projectId, skills, includeUserIds, excludeUserIds, strategy.weights());
        boolean hasRequirements = !skills.isEmpty();
        List<CandidateScore> candidates = toViews(ranked, hasRequirements);
        String differentiation = ranked.isEmpty() ? null
                : ranked.size() > 1 && Double.compare(ranked.get(0).score(), ranked.get(1).score()) == 0
                        ? "INSUFFICIENT_TO_DIFFERENTIATE" : "DIFFERENTIATED";

        String snapshotId = null;
        if (telemetryEnabled && recommendationSnapshotService != null) {
            RecommendationDifferentiationStatus diffStatus = ranked.isEmpty()
                    ? RecommendationDifferentiationStatus.UNOBSERVED
                    : RecommendationDifferentiationStatus.valueOf(differentiation);
            List<InternalCandidateRanking> internalRankings = ranked.stream()
                    .map(r -> toInternalRanking(r, mode, hasRequirements))
                    .toList();
            String weightVersion = resolvedContext.weightVersion();
            String baselineFingerprint = resolvedContext.baselineFingerprint();
            String rosterRevision = projectMemberPort.computeProjectRosterRevision(projectId);
            RecommendationRequestSource effectiveSource = requestSource != null
                    ? requestSource
                    : (taskId != null ? RecommendationRequestSource.AI_TOOL_TASK_RECOMMENDATION
                    : RecommendationRequestSource.AI_TOOL_RECOMMEND);
            RecommendationSnapshotEntity savedSnapshot = recommendationSnapshotService.createSnapshot(
                    requestingUserId,
                    projectId,
                    taskId,
                    capturedTaskVersion,
                    capturedAssignmentVersion,
                    skills,
                    mode,
                    strategy,
                    weightVersion,
                    baselineFingerprint,
                    rosterRevision,
                    diffStatus,
                    internalRankings,
                    effectiveSource);
            snapshotId = savedSnapshot.getSnapshotId();
        }

        return AutoAssignmentResponse.builder()
                .projectId(projectId).requiredSkills(skills).candidates(List.copyOf(candidates))
                .heuristicMode(mode).presentationContractVersion("allowlisted-view-v3")
                .scoringModelVersion(NormalizedScores.PROJECT_RANKING_VERSION).differentiationStatus(differentiation)
                .snapshotId(snapshotId).taskId(taskId)
                .taskVersion(snapshotId == null ? null : capturedTaskVersion)
                .weightSource(resolvedContext.source().name())
                .weightVersion(resolvedContext.weightVersion())
                .aiExplanation(ranked.isEmpty() ? "No eligible members are currently available for assignment." : null)
                .build();
    }

    private InternalCandidateRanking toInternalRanking(RankedCandidate ranked, String mode, boolean hasRequirements) {
        var metrics = ranked.metrics();
        var performance = metrics.performance();
        var workload = metrics.workload();
        return InternalCandidateRanking.builder()
                .userId(ranked.user().id())
                .fullName(ranked.user().fullName())
                .rankingRawFit(ranked.fit())
                .presentationFitValue(hasRequirements ? ranked.fit() : null)
                .fitStatus(hasRequirements ? MetricDataStatus.MEASURED : MetricDataStatus.MISSING_REQUIREMENTS)
                .fitSource(hasRequirements ? "DECLARED_PROFILE" : null)
                .storedWorkloadValue((int) workload.activeTaskCount())
                .workloadStatus(MetricDataStatus.MEASURED)
                .workloadUnit(workload.unit())
                .workloadScope(workload.scope())
                .workloadMeasuredAt(metrics.asOf())
                .workloadRevision(workload.revision())
                .derivedPerformanceInput(performance.score())
                .performanceStatus(performance.status() == TaskAssignmentMetrics.DataStatus.MEASURED
                        ? MetricDataStatus.MEASURED
                        : MetricDataStatus.DEFAULT)
                .performanceVersion(performance.version())
                .performanceRubricVersion(performance.rubricVersion())
                .performanceSampleCount(performance.eligibleTaskCount())
                .performanceWindowLimit(performance.windowLimit())
                .observedQualityMean(performance.observedQualityMean())
                .evidenceWeight(performance.evidenceWeight())
                .performanceEvidenceRevision(performance.evidenceRevision())
                .performanceMeasuredAt(metrics.asOf())
                .fullPrecisionScore(ranked.score())
                .rankingKey(Math.round(ranked.score() * 1_000_000_000.0))
                .memberStatus(ranked.user().status() != null ? ranked.user().status() : "AVAILABLE")
                .heuristicMode(mode)
                .build();
    }

    private static void validateNormalization(HeuristicStrategy strategy, String mode) {
        var config = strategy.normalization();
        if (config.fit() != HeuristicNormalization.BENCHMARK_BENEFIT
                || config.load() != HeuristicNormalization.BENCHMARK_BENEFIT
                || config.performance() != HeuristicNormalization.BENCHMARK_BENEFIT) {
            throw new BusinessException(HttpStatus.CONFLICT.value(),
                    "Legacy normalization for " + mode + " requires review before "
                            + NormalizedScores.PROJECT_RANKING_VERSION);
        }
    }

    private ResolvedHeuristicContext resolveHeuristicContext(Long projectId, Long requestingUserId, String mode) {
        if (scopedHeuristicResolver != null && projectId != null && requestingUserId != null) {
            return scopedHeuristicResolver.resolve(projectId, requestingUserId, mode);
        }
        HeuristicStrategy strategy = heuristicStrategyFactory.resolve(mode);
        String weightVersion = heuristicStrategyFactory.resolveWeightVersion(mode);
        return ResolvedHeuristicContext.baseline(
                null,
                strategy,
                (weightVersion == null || weightVersion.isBlank()) ? "baseline-v1" : weightVersion,
                null,
                null,
                ResolvedHeuristicContext.FallbackReason.NONE);
    }

    /**
     * Ranks the current members of a project under the given weights and has no side effect: no snapshot, no AI call,
     * no audit row and no assignment. The caller decides who may see the result.
     */
    public List<CandidateScore> previewRanking(Long projectId, List<String> requiredSkills, HeuristicWeights weights) {
        List<String> skills = normalizeSkills(requiredSkills);
        return toViews(rankMembers(projectId, skills, null, null, weights), !skills.isEmpty());
    }

    private static List<String> normalizeSkills(List<String> requiredSkills) {
        return requiredSkills == null ? List.of() : requiredSkills.stream()
                .filter(Objects::nonNull).map(String::trim).filter(skill -> !skill.isEmpty())
                .map(skill -> skill.toLowerCase(Locale.ROOT)).distinct().toList();
    }

    private List<RankedCandidate> rankMembers(Long projectId, List<String> skills, Set<Long> includeUserIds,
            Set<Long> excludeUserIds, HeuristicWeights weights) {
        Set<Long> included = includeUserIds == null ? Set.of() : includeUserIds;
        Set<Long> excluded = excludeUserIds == null ? Set.of() : excludeUserIds;
        Set<Long> candidateIds = projectMemberPort.findProjectMembers(projectId).stream()
                .map(ProjectMemberDto::userId)
                .filter(id -> included.isEmpty() || included.contains(id))
                .filter(id -> !excluded.contains(id))
                .collect(Collectors.toSet());
        Map<Long, TaskAssignmentMetrics> metrics = taskPerformanceReadPort.readProjectMetrics(projectId, candidateIds);

        return metrics.values().stream()
                .flatMap(metric -> userPort.findById(metric.userId()).stream()
                        .filter(user -> user.activeAccount() && !isUnavailable(user.status()))
                        .map(user -> scoreCandidate(user, metric, skills, weights)))
                .sorted(Comparator.comparingDouble(RankedCandidate::score).reversed()
                        .thenComparing(candidate -> candidate.user().id()))
                .toList();
    }

    private List<CandidateScore> toViews(List<RankedCandidate> ranked, boolean hasRequirements) {
        List<CandidateScore> candidates = new ArrayList<>(ranked.size());
        for (int i = 0; i < ranked.size(); i++) {
            candidates.add(toView(ranked.get(i), i + 1, hasRequirements));
        }
        return candidates;
    }

    private RankedCandidate scoreCandidate(UserProfileDto user, TaskAssignmentMetrics metrics,
            List<String> requiredSkills, HeuristicWeights weights) {
        double fit = requiredSkills.isEmpty() ? 0.5
                : calculateFitScore(userSkillPort.findByUserIdWithSkill(user.id()), requiredSkills);
        double score = candidateScorer.score(fit, metrics.workload().activeTaskCount(),
                metrics.performance().score(), weights);
        return new RankedCandidate(user, metrics, fit, score);
    }

    private CandidateScore toView(RankedCandidate candidate, int rank, boolean hasRequirements) {
        var metrics = candidate.metrics();
        var performance = metrics.performance();
        return CandidateScore.builder()
                .userId(candidate.user().id()).fullName(candidate.user().fullName())
                .rank(rank).totalScore(candidate.score()).memberStatus(candidate.user().status())
                .presentationFitValue(hasRequirements ? candidate.fit() : null)
                .fitStatus(hasRequirements ? "MEASURED" : "MISSING_REQUIREMENTS")
                .fitSource(hasRequirements ? "DECLARED_PROFILE" : null)
                .storedWorkloadValue(metrics.workload().activeTaskCount()).workloadStatus("MEASURED")
                .workloadUnit(metrics.workload().unit()).workloadScope(metrics.workload().scope())
                .workloadMeasuredAt(metrics.asOf().toString())
                .performanceStatus(performance.status().name())
                .performanceSampleCount(performance.eligibleTaskCount())
                .performanceWindowLimit(performance.windowLimit()).observedQualityMean(performance.observedQualityMean())
                .evidenceWeight(performance.evidenceWeight())
                .build();
    }

    private double calculateFitScore(List<UserSkillDto> userSkills,
            List<String> requiredSkills) {
        Map<String, Integer> skillLevelMap = userSkills.stream()
                .collect(Collectors.toMap(us -> us.skillName().trim().toLowerCase(Locale.ROOT),
                        UserSkillDto::level, (a, b) -> a));
        int matched = 0;
        int totalLevel = 0;
        for (String required : requiredSkills) {
            String key = required;
            if (skillLevelMap.containsKey(key)) {
                matched++;
                totalLevel += Math.max(0, Math.min(5, skillLevelMap.get(key))); // level 1–5
            }
        }
        if (matched == 0)
            return 0.0;
        double matchRatio = (double) matched / requiredSkills.size();
        double avgLevelNormalized = (double) totalLevel / (matched * 5.0); // 5 is max level
        return (matchRatio * 0.6) + (avgLevelNormalized * 0.4);
    }

    private boolean isUnavailable(String status) {
        if (status == null) {
            return false;
        }
        return "DEACTIVATED".equalsIgnoreCase(status) || "OOO".equalsIgnoreCase(status);
    }

    private String resolveHeuristicMode(Long projectId) {
        return projectPort.findById(projectId)
                .map(config -> config.heuristicMode())
                .filter(mode -> mode != null && !mode.isBlank())
                .map(mode -> mode.toUpperCase(Locale.ROOT))
                .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND.value(),
                        "Project heuristic mode is not configured for project: " + projectId));
    }

    /**
     * Generates a natural language explanation for top candidate recommendations.
     * <p>
     * Timeout & Concurrency Semantics:
     * 1. Bounded Wait: Caller thread blocks on future.get(explanationTimeoutMs, TimeUnit.MILLISECONDS).
     * 2. Timeout Fallback: If timeout expires, future.cancel(true) is called to release the caller,
     *    and DEFAULT_FALLBACK_EXPLANATION is returned immediately.
     * 3. Socket Lifecycle Note: future.cancel(true) terminates the local future awaiting completion;
     *    the underlying LangChain4j HTTP socket connection may persist in the background until its socket-level
     *    read timeout expires.
     * 4. Interruption: If interrupted, thread interrupt status is restored and fallback is returned.
     * 5. Invariant: Heuristic candidate scoring occurs prior to this method and is completely decoupled from
     *    LLM availability.
     */
    private String generateExplanation(List<CandidateScore> top3, List<String> requiredSkills, int taskDifficulty) {
        try {
            StringBuilder candidateInfo = new StringBuilder();
            for (CandidateScore candidate : top3) {
                candidateInfo.append(String.format(Locale.ROOT,
                        "%d. %s | declared skill fit: %s (%s) | active project tasks: %d | quality evidence: %s, %d reviewed tasks, observed mean: %s%n",
                        candidate.getRank(), candidate.getFullName(), candidate.getPresentationFitValue(),
                        candidate.getFitStatus(), candidate.getStoredWorkloadValue(), candidate.getPerformanceStatus(),
                        candidate.getPerformanceSampleCount(), candidate.getObservedQualityMean()));
            }
            String prompt = """
                    Explain the supplied assignment ranking briefly. Use only the supplied metrics and keep rank order.
                    Declared skills are self-reported. DEFAULT quality means no measured quality advantage.
                    Task difficulty is descriptive only. Do not infer capacity, confidence or internal scores.
                    Required skills: %s
                    Task difficulty: %d/10
                    Candidates:
                    %s
                    """.formatted(String.join(", ", requiredSkills), taskDifficulty, candidateInfo);
            CompletableFuture<String> future = new CompletableFuture<>();
            StringBuilder fullResponse = new StringBuilder();
            explanationModel.chat(List.of(SystemMessage.from(
                    "You are a helpful project management assistant analyzing team assignment recommendations."),
                    UserMessage.from(prompt)), new StreamingChatResponseHandler() {
                        @Override
                        public void onPartialResponse(String partial) {
                            fullResponse.append(partial);
                        }

                        @Override
                        public void onCompleteResponse(ChatResponse response) {
                            future.complete(fullResponse.isEmpty() ? DEFAULT_FALLBACK_EXPLANATION : fullResponse.toString());
                        }

                        @Override
                        public void onError(Throwable error) {
                            log.warn("[AutoAssign] LLM reasoning explanation failed: {}",
                                     error != null ? error.getMessage() : "Unknown error");
                            future.complete(DEFAULT_FALLBACK_EXPLANATION);
                        }
                    });
            try {
                return future.get(explanationTimeoutMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException te) {
                future.cancel(true);
                log.warn("[AutoAssign] LLM explanation timed out after {}ms, using deterministic fallback", explanationTimeoutMs);
                return DEFAULT_FALLBACK_EXPLANATION;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                log.warn("[AutoAssign] LLM explanation interrupted, using deterministic fallback: {}", ie.getMessage());
                return DEFAULT_FALLBACK_EXPLANATION;
            } catch (ExecutionException ee) {
                log.warn("[AutoAssign] LLM explanation execution exception, using deterministic fallback: {}", ee.getMessage());
                return DEFAULT_FALLBACK_EXPLANATION;
            }
        } catch (Exception e) {
            log.warn("[AutoAssign] Failed to generate AI explanation, using deterministic fallback: {}", e.getMessage());
            return DEFAULT_FALLBACK_EXPLANATION;
        }
    }

    private void saveAutoAssignLog(Long userId, Long projectId, List<String> requiredSkills,
            List<CandidateScore> candidates, String explanation, String source) {
        try {
            String actualModel = (explanation != null && !explanation.equals(DEFAULT_FALLBACK_EXPLANATION))
                    ? source
                    : source + " (fallback)";
            AiLogEntity log = AiLogEntity.builder().userId(userId).projectId(projectId)
                    .request("Auto-assignment request for skills: " + requiredSkills)
                    .response(explanation).actionTaken("autoAssignCandidates")
                    .toolOutput(candidates).humanFeedback("PENDING").modelUsed(actualModel)
                    .build();
            aiAuditPort.save(log);
        } catch (Exception e) {
            log.error("[AutoAssign] Failed to save audit log: {}", e.getMessage());
        }
    }

    private record RankedCandidate(UserProfileDto user, TaskAssignmentMetrics metrics, double fit, double score) {}
}
