package com.taskpilot.ai.adaptive.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.List;
import java.util.Map;

@Entity
@Table(name = "adaptive_batch_proposal_samples")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AdaptiveBatchProposalSampleEntity {

    @Id
    @Column(name = "sample_id", nullable = false, length = 64)
    private String sampleId;

    @Column(name = "proposal_id", nullable = false, length = 64)
    private String proposalId;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(name = "partition_type", nullable = false, length = 16)
    private String partitionType;

    @Column(name = "row_id", nullable = false, length = 64)
    private String rowId;

    @Column(name = "snapshot_id", nullable = false, length = 64)
    private String snapshotId;

    @Column(name = "decision_id", nullable = false, length = 64)
    private String decisionId;

    @Column(name = "task_id", nullable = false)
    private Long taskId;

    @Column(name = "evaluation_id", nullable = false)
    private Long evaluationId;

    @Column(name = "evaluation_version", nullable = false)
    private Integer evaluationVersion;

    @Column(name = "decision_at", nullable = false)
    private Instant decisionAt;

    @Column(name = "reviewed_at", nullable = false)
    private Instant reviewedAt;

    @Column(name = "selected_candidate_id", nullable = false)
    private Long selectedCandidateId;

    @Column(name = "recommended_candidate_id")
    private Long recommendedCandidateId;

    @Column(name = "decision_type", nullable = false, length = 32)
    private String decisionType;

    @Column(name = "source_weight_version", nullable = false, length = 64)
    private String sourceWeightVersion;

    @Column(name = "source_baseline_fingerprint", nullable = false, length = 64)
    private String sourceBaselineFingerprint;

    @Column(name = "source_scoring_model_version", nullable = false, length = 64)
    private String sourceScoringModelVersion;

    @Column(name = "source_normalization_contract", nullable = false, length = 64)
    private String sourceNormalizationContract;

    @Builder.Default
    @Column(name = "has_default_performance", nullable = false)
    private Boolean hasDefaultPerformance = Boolean.FALSE;

    @Column(name = "chosen_quality_rating")
    private Integer chosenQualityRating;

    @Column(name = "chosen_on_time")
    private Boolean chosenOnTime;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "features_json", nullable = false, columnDefinition = "jsonb")
    private List<Map<String, Object>> featuresJson;

    @Column(name = "manifest_digest", nullable = false, length = 64)
    private String manifestDigest;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;
}

