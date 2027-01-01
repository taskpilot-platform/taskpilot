package com.taskpilot.ai.adaptive.scope;

import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalRepository;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalStatus;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchScopeEntity;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchScopeRepository;
import com.taskpilot.ai.adaptive.proposal.AdaptiveApiException;
import com.taskpilot.ai.adaptive.proposal.AdaptiveProposalService;
import com.taskpilot.ai.adaptive.scope.AdaptiveScopeDtos.ProjectOptionDto;
import com.taskpilot.ai.adaptive.scope.AdaptiveScopeDtos.ScopeDetailDto;
import com.taskpilot.ai.adaptive.scope.AdaptiveScopeDtos.ScopePageDto;
import com.taskpilot.ai.adaptive.scope.AdaptiveScopeDtos.ScopeRowDto;
import com.taskpilot.ai.adaptive.scope.AdaptiveScopeDtos.ScopeStatus;
import com.taskpilot.ai.adaptive.scope.AdaptiveScopeDtos.SplitDto;
import com.taskpilot.ai.adaptive.scoring.AdaptiveScope;
import com.taskpilot.ai.adaptive.training.AdaptiveTrainingDataset;
import com.taskpilot.ai.adaptive.training.AdaptiveTrainingDatasetBuilder;
import com.taskpilot.ai.adaptive.training.AdaptiveTrainingSample;
import com.taskpilot.ai.entity.RecommendationSnapshotEntity;
import com.taskpilot.ai.heuristic.BaselineHeuristicSnapshot;
import com.taskpilot.ai.heuristic.BaselineHeuristicSnapshotReader;
import com.taskpilot.ai.heuristic.HeuristicConfigParser;
import com.taskpilot.ai.heuristic.HeuristicWeights;
import com.taskpilot.ai.heuristic.NormalizedScores;
import com.taskpilot.ai.repository.AdaptiveReviewedOutcomeRepository;
import com.taskpilot.ai.repository.RecommendationDecisionEventRepository;
import com.taskpilot.ai.service.AdaptiveDatasetService;
import com.taskpilot.contracts.assignment.dto.ProjectManagerDto;
import com.taskpilot.contracts.assignment.dto.UserProfileDto;
import com.taskpilot.contracts.assignment.port.out.ProjectMemberPort;
import com.taskpilot.contracts.assignment.port.out.UserPort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Finds adaptive scopes by project and manager name, so an admin never needs an id or a timestamp.
 *
 * <p>Read-only. Rows are filtered in memory: there is one row per manager of an unarchived project and every source
 * is one aggregate query, so this stays cheap up to a few thousand managers. Only one page leaves the server.</p>
 */
@Service
public class AdaptiveScopeDirectoryService {

    static final int MAX_PAGE_SIZE = 50;
    static final int MAX_PROJECT_OPTIONS = 20;
    static final String ALL = "ALL";

    private static final String MODE = AdaptiveScope.PILOT_MODE;
    private static final Comparator<ScopeRowDto> NEWEST_DECISION_FIRST = Comparator
            .comparing(ScopeRowDto::lastDecisionAt, Comparator.nullsLast(Comparator.reverseOrder()))
            .thenComparing(ScopeRowDto::projectName, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(ScopeRowDto::projectId).thenComparing(ScopeRowDto::managerId);

    private final ProjectMemberPort projectMemberPort;
    private final UserPort userPort;
    private final AdaptiveReviewedOutcomeRepository outcomeRepository;
    private final RecommendationDecisionEventRepository decisionRepository;
    private final AdaptiveBatchProposalRepository proposalRepository;
    private final AdaptiveBatchScopeRepository scopeRepository;
    private final AdaptiveTrainingDatasetBuilder datasetBuilder;
    private final BaselineHeuristicSnapshotReader baselineReader;
    private final AdaptiveProposalService proposalService;
    private final Clock clock;

    public AdaptiveScopeDirectoryService(
            ProjectMemberPort projectMemberPort,
            UserPort userPort,
            AdaptiveReviewedOutcomeRepository outcomeRepository,
            RecommendationDecisionEventRepository decisionRepository,
            AdaptiveBatchProposalRepository proposalRepository,
            AdaptiveBatchScopeRepository scopeRepository,
            AdaptiveTrainingDatasetBuilder datasetBuilder,
            BaselineHeuristicSnapshotReader baselineReader,
            AdaptiveProposalService proposalService,
            Optional<Clock> clock) {
        this.projectMemberPort = projectMemberPort;
        this.userPort = userPort;
        this.outcomeRepository = outcomeRepository;
        this.decisionRepository = decisionRepository;
        this.proposalRepository = proposalRepository;
        this.scopeRepository = scopeRepository;
        this.datasetBuilder = datasetBuilder;
        this.baselineReader = baselineReader;
        this.proposalService = proposalService;
        this.clock = clock.orElseGet(Clock::systemUTC);
    }

    @Transactional(readOnly = true)
    public ScopePageDto list(ScopeStatus status, String q, Long projectId, int page, int size) {
        int safeSize = Math.clamp(size, 1, MAX_PAGE_SIZE);
        int safePage = Math.max(0, page);
        List<String> words = words(q);
        List<ScopeRowDto> found = rows().stream()
                .filter(row -> projectId == null || row.projectId() == projectId)
                .filter(row -> matches(words, row.projectName(), row.managerName(), row.managerEmail()))
                .toList();

        Map<String, Long> counts = new LinkedHashMap<>();
        for (ScopeStatus value : ScopeStatus.values()) {
            counts.put(value.name(), found.stream().filter(row -> row.status() == value).count());
        }
        counts.put(ALL, (long) found.size());

        List<ScopeRowDto> selected = found.stream().filter(row -> status == null || row.status() == status).toList();
        return new ScopePageDto(
                proposalService.isLearningEnabled(),
                AdaptiveTrainingDataset.MIN_TRAIN_SAMPLES,
                counts,
                selected.stream().skip((long) safePage * safeSize).limit(safeSize).toList(),
                safePage,
                safeSize,
                selected.size(),
                Math.ceilDiv(selected.size(), safeSize));
    }

    @Transactional(readOnly = true)
    public List<ProjectOptionDto> projects(String q) {
        List<String> words = words(q);
        return projectMemberPort.findManagersOfUnarchivedProjects().stream()
                .filter(manager -> matches(words, manager.projectName()))
                .map(manager -> new ProjectOptionDto(manager.projectId(), manager.projectName()))
                .distinct()
                .sorted(Comparator.comparing(ProjectOptionDto::name, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(ProjectOptionDto::projectId))
                .limit(MAX_PROJECT_OPTIONS)
                .toList();
    }

    @Transactional(readOnly = true)
    public ScopeDetailDto detail(long projectId, long managerId) {
        ScopeRowDto row = rows().stream()
                .filter(r -> r.projectId() == projectId && r.managerId() == managerId)
                .findFirst()
                .orElseThrow(() -> new AdaptiveApiException(HttpStatus.NOT_FOUND.value(), "SCOPE_NOT_FOUND",
                        "User " + managerId + " does not manage an open project " + projectId));
        return new ScopeDetailDto(
                row,
                proposalService.isLearningEnabled(),
                AdaptiveTrainingDataset.MIN_TRAIN_SAMPLES,
                AdaptiveTrainingDataset.MIN_VALIDATION_SAMPLES,
                suggestSplit(AdaptiveScope.balanced(projectId, managerId)));
    }

    /**
     * Keeps the newest decisions for the check: 20 if possible, fewer if that is what it takes to leave 20 for
     * learning. The boundary lies just before the first kept decision, which is the rule the trainer applies.
     */
    private SplitDto suggestSplit(AdaptiveScope scope) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        List<AdaptiveTrainingSample> samples = datasetBuilder.build(scope, now, null).trainSamples();
        int mostForCheck = Math.min(AdaptiveTrainingDataset.MAX_VALIDATION_SAMPLES,
                samples.size() - AdaptiveTrainingDataset.MIN_TRAIN_SAMPLES);
        for (int kept = mostForCheck; kept >= AdaptiveTrainingDataset.MIN_VALIDATION_SAMPLES; kept--) {
            int first = samples.size() - kept;
            Instant cutoff = samples.get(first).decisionAt().minus(1, ChronoUnit.MICROS);
            int train = (int) samples.stream().limit(first)
                    .filter(s -> !s.decisionAt().isAfter(cutoff) && !s.reviewedAt().isAfter(cutoff)).count();
            if (train >= AdaptiveTrainingDataset.MIN_TRAIN_SAMPLES) {
                return new SplitDto(cutoff, train, kept);
            }
        }
        return new SplitDto(now, samples.size(), 0);
    }

    private List<ScopeRowDto> rows() {
        List<ProjectManagerDto> managers = projectMemberPort.findManagersOfUnarchivedProjects();
        Map<Long, UserProfileDto> users = userPort
                .findAllByIds(managers.stream().map(ProjectManagerDto::managerId).collect(Collectors.toSet())).stream()
                .filter(UserProfileDto::activeAccount)
                .collect(Collectors.toMap(UserProfileDto::id, Function.identity()));
        Map<Key, Long> samples = usableSamples().stream()
                .collect(Collectors.toMap(s -> new Key(s.projectId(), s.managerId()), ScopeSamples::samples));
        Map<Key, Instant> lastDecisions = decisionRepository.findLastDecisions().stream()
                .collect(Collectors.toMap(d -> new Key(d.projectId(), d.managerId()), ScopeLastDecision::lastAt));
        Map<Key, ScopeProposal> newestProposals = new HashMap<>();
        proposalRepository.findStatesNewestFirst(MODE)
                .forEach(p -> newestProposals.putIfAbsent(new Key(p.projectId(), p.managerId()), p));
        Map<Key, String> activeProposals = scopeRepository.findAll().stream()
                .filter(s -> MODE.equals(s.getHeuristicMode()) && s.getActiveProposalId() != null)
                .collect(Collectors.toMap(s -> new Key(s.getProjectId(), s.getManagerId()),
                        AdaptiveBatchScopeEntity::getActiveProposalId));

        return managers.stream()
                .filter(manager -> users.containsKey(manager.managerId()))
                .map(manager -> {
                    Key key = new Key(manager.projectId(), manager.managerId());
                    return toRow(manager, users.get(manager.managerId()), samples.getOrDefault(key, 0L).intValue(),
                            newestProposals.get(key), activeProposals.get(key), lastDecisions.get(key));
                })
                .sorted(NEWEST_DECISION_FIRST)
                .toList();
    }

    private static ScopeRowDto toRow(ProjectManagerDto manager, UserProfileDto user, int samples,
            ScopeProposal newest, String activeProposalId, Instant lastDecisionAt) {
        ScopeStatus status;
        ScopeProposal shown = newest;
        if (newest != null && isPending(newest)) {
            status = ScopeStatus.IN_REVIEW;
        } else if (activeProposalId != null) {
            status = ScopeStatus.ACTIVE;
            shown = new ScopeProposal(manager.projectId(), manager.managerId(), activeProposalId,
                    AdaptiveBatchProposalStatus.ACTIVE);
        } else {
            status = switch (newest == null ? null : newest.status()) {
                case NO_IMPROVEMENT -> ScopeStatus.NO_CHANGE;
                case null, default -> samples >= AdaptiveTrainingDataset.MIN_TRAIN_SAMPLES
                        ? ScopeStatus.READY : ScopeStatus.INSUFFICIENT;
            };
            if (status != ScopeStatus.NO_CHANGE) {
                shown = null;
            }
        }
        return new ScopeRowDto(manager.projectId(), manager.projectName(), user.id(), user.fullName(), user.email(),
                samples, status, shown == null ? null : shown.proposalId(), shown == null ? null : shown.status(),
                lastDecisionAt);
    }

    private static boolean isPending(ScopeProposal proposal) {
        return switch (proposal.status()) {
            case WAITING_VALIDATION, REVIEWABLE, APPROVED -> true;
            default -> false;
        };
    }

    private List<ScopeSamples> usableSamples() {
        BaselineHeuristicSnapshot baseline = baselineReader.read(MODE);
        HeuristicWeights weights = baseline.config().weights();
        return outcomeRepository.countUsableSamples(MODE,
                AdaptiveDatasetService.EXPECTED_PRESENTATION_CONTRACT_VERSION,
                NormalizedScores.PROJECT_RANKING_VERSION,
                RecommendationSnapshotEntity.DEFAULT_NORMALIZATION_CONTRACT,
                HeuristicConfigParser.BASELINE_WEIGHT_VERSION,
                baseline.baselineFingerprint(),
                weights.fitWeight(), weights.loadWeight(), weights.performanceWeight());
    }

    private static List<String> words(String text) {
        return Stream.of(plain(text).split("\\s+")).filter(word -> !word.isEmpty()).toList();
    }

    private static boolean matches(List<String> words, String... fields) {
        String text = Stream.of(fields).filter(Objects::nonNull).map(AdaptiveScopeDirectoryService::plain)
                .collect(Collectors.joining(" "));
        return words.stream().allMatch(text::contains);
    }

    /** Lower case without Vietnamese accents, so "ngoc dung" finds "Ngọc Dũng". */
    private static String plain(String text) {
        return text == null ? "" : Normalizer.normalize(text, Normalizer.Form.NFD).replaceAll("\\p{M}+", "")
                .toLowerCase(Locale.ROOT).replace('đ', 'd');
    }

    private record Key(Long projectId, Long managerId) {
    }
}
