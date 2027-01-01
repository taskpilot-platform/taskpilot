package com.taskpilot.ai.repository;

import com.taskpilot.ai.adaptive.scope.ScopeSamples;
import com.taskpilot.ai.entity.AdaptiveReviewedOutcomeEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Meta;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface AdaptiveReviewedOutcomeRepository extends JpaRepository<AdaptiveReviewedOutcomeEntity, String> {

    boolean existsBySourceEventId(UUID sourceEventId);

    Optional<AdaptiveReviewedOutcomeEntity> findByEvaluationIdAndEvaluationVersion(
            Long evaluationId, Integer evaluationVersion);

    List<AdaptiveReviewedOutcomeEntity> findByTaskIdOrderByEvaluationVersionDesc(Long taskId);

    @Meta(comment = "AdaptiveReviewedOutcomeRepository.findScopedOutcomes")
    @Query("""
            SELECT o FROM AdaptiveReviewedOutcomeEntity o
            JOIN RecommendationDecisionEventEntity d ON d.decisionId = o.decisionId
            JOIN RecommendationSnapshotEntity s ON s.snapshotId = d.snapshotId
            WHERE (:projectId IS NULL OR o.projectId = :projectId)
              AND (:managerId IS NULL OR d.decidedByUserId = :managerId)
              AND s.heuristicMode = :mode
            ORDER BY o.taskId ASC, o.evaluationId ASC, o.evaluationVersion ASC, o.outcomeId ASC
            """)
    List<AdaptiveReviewedOutcomeEntity> findScopedOutcomes(
            @Param("projectId") Long projectId,
            @Param("managerId") Long managerId,
            @Param("mode") String mode,
            Pageable pageable);

    @Meta(comment = "AdaptiveReviewedOutcomeRepository.findUnlinkedOutcomes")
    @Query("""
            SELECT o FROM AdaptiveReviewedOutcomeEntity o
            WHERE (:projectId IS NULL OR o.projectId = :projectId)
              AND o.decisionId IS NULL
            ORDER BY o.taskId ASC, o.evaluationId ASC, o.evaluationVersion ASC, o.outcomeId ASC
            """)
    List<AdaptiveReviewedOutcomeEntity> findUnlinkedOutcomes(
            @Param("projectId") Long projectId,
            Pageable pageable);

    /**
     * Counts, per project and manager, the decisions the trainer accepts today. Mirrors AdaptiveDatasetService and
     * AdaptiveTrainingDatasetBuilder; snapshots without a stored fingerprint are compared by their weights.
     */
    @Meta(comment = "AdaptiveReviewedOutcomeRepository.countUsableSamples")
    @Query("""
            SELECT new com.taskpilot.ai.adaptive.scope.ScopeSamples(o.projectId, d.decidedByUserId, COUNT(DISTINCT o.taskId))
            FROM AdaptiveReviewedOutcomeEntity o
            JOIN RecommendationDecisionEventEntity d ON d.decisionId = o.decisionId
            JOIN RecommendationSnapshotEntity s ON s.snapshotId = d.snapshotId
            WHERE o.synthetic = false AND o.invalidated = false AND o.evidenceStatus = 'INDEPENDENT_ACCEPTED'
              AND d.synthetic = false AND d.projectId = o.projectId AND d.selectedCandidateId = o.assigneeId
              AND (d.taskId IS NULL OR d.taskId = o.taskId)
              AND (d.assignmentVersion IS NULL OR d.assignmentVersion = o.assignmentVersion)
              AND d.decisionSource = com.taskpilot.ai.dto.RecommendationDecisionSource.USER
              AND d.decisionType IN (com.taskpilot.ai.dto.RecommendationDecisionType.ACCEPTED,
                                     com.taskpilot.ai.dto.RecommendationDecisionType.OVERRIDDEN)
              AND s.synthetic = false AND s.projectId = o.projectId AND s.heuristicMode = :mode
              AND s.presentationContractVersion = :contractVersion AND s.scoringModelVersion = :scoringVersion
              AND s.normalizationContract = :normalization AND s.weightVersion = :weightVersion
              AND s.candidateCount > 1
              AND (s.baselineFingerprint = :fingerprint
                   OR (s.baselineFingerprint IS NULL AND s.fitWeight = :fitWeight AND s.loadWeight = :loadWeight
                       AND s.performanceWeight = :performanceWeight))
            GROUP BY o.projectId, d.decidedByUserId
            """)
    List<ScopeSamples> countUsableSamples(
            @Param("mode") String mode,
            @Param("contractVersion") String contractVersion,
            @Param("scoringVersion") String scoringVersion,
            @Param("normalization") String normalization,
            @Param("weightVersion") String weightVersion,
            @Param("fingerprint") String fingerprint,
            @Param("fitWeight") Double fitWeight,
            @Param("loadWeight") Double loadWeight,
            @Param("performanceWeight") Double performanceWeight);
}
