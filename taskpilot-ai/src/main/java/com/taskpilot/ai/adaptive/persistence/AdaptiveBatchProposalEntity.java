package com.taskpilot.ai.adaptive.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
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
@Table(name = "adaptive_batch_proposals")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AdaptiveBatchProposalEntity {

    @Id
    @Column(name = "proposal_id", nullable = false, length = 64)
    private String proposalId;

    @Column(name = "scope_id", nullable = false, length = 64)
    private String scopeId;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(name = "manager_id", nullable = false)
    private Long managerId;

    @Column(name = "heuristic_mode", nullable = false, length = 32)
    private String heuristicMode;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private AdaptiveBatchProposalStatus status;

    @Column(name = "baseline_fit_weight", nullable = false)
    private Double baselineFitWeight;

    @Column(name = "baseline_load_weight", nullable = false)
    private Double baselineLoadWeight;

    @Column(name = "baseline_performance_weight", nullable = false)
    private Double baselinePerformanceWeight;

    @Column(name = "candidate_fit_weight", nullable = false)
    private Double candidateFitWeight;

    @Column(name = "candidate_load_weight", nullable = false)
    private Double candidateLoadWeight;

    @Column(name = "candidate_performance_weight", nullable = false)
    private Double candidatePerformanceWeight;

    @Column(name = "baseline_alpha", nullable = false)
    private Double baselineAlpha;

    @Column(name = "selected_alpha", nullable = false)
    private Double selectedAlpha;

    @Column(name = "l1_distance", nullable = false)
    private Double l1Distance;

    @Column(name = "candidate_differs_from_baseline", nullable = false)
    private Boolean candidateDiffersFromBaseline;

    @Column(name = "baseline_fingerprint", nullable = false, length = 64)
    private String baselineFingerprint;

    @Column(name = "weight_version", nullable = false, unique = true, length = 64)
    private String weightVersion;

    @Column(name = "manifest_version", nullable = false, length = 64)
    private String manifestVersion;

    @Column(name = "scorer_version", nullable = false, length = 64)
    private String scorerVersion;

    @Column(name = "normalization_version", nullable = false, length = 64)
    private String normalizationVersion;

    @Column(name = "algorithm_version", nullable = false, length = 64)
    private String algorithmVersion;

    @Column(name = "evaluation_policy_version", nullable = false, length = 64)
    private String evaluationPolicyVersion;

    @Column(name = "cutoff_at", nullable = false)
    private Instant cutoffAt;

    @Column(name = "evaluation_as_of")
    private Instant evaluationAsOf;

    @Column(name = "train_sample_count", nullable = false)
    private Integer trainSampleCount;

    @Builder.Default
    @Column(name = "validation_sample_count", nullable = false)
    private Integer validationSampleCount = 0;

    @Column(name = "train_manifest_sha256", nullable = false, length = 64)
    private String trainManifestSha256;

    @Column(name = "validation_manifest_sha256", length = 64)
    private String validationManifestSha256;

    @Column(name = "manifest_sha256", nullable = false, length = 64)
    private String manifestSha256;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "train_metrics_json", nullable = false, columnDefinition = "jsonb")
    private Map<String, Object> trainMetricsJson;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "validation_metrics_json", columnDefinition = "jsonb")
    private Map<String, Object> validationMetricsJson;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "exclusions_json", nullable = false, columnDefinition = "jsonb")
    private Map<String, Long> exclusionsJson;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "limitations_json", nullable = false, columnDefinition = "jsonb")
    private List<String> limitationsJson;

    @Column(name = "gate_reason", length = 64)
    private String gateReason;

    @Builder.Default
    @Column(name = "holdout_reused", nullable = false)
    private Boolean holdoutReused = Boolean.FALSE;

    @Builder.Default
    @Column(name = "ever_activated", nullable = false)
    private Boolean everActivated = Boolean.FALSE;

    @Column(name = "created_by_user_id", nullable = false)
    private Long createdByUserId;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "evaluated_by_user_id")
    private Long evaluatedByUserId;

    @Column(name = "evaluated_at")
    private Instant evaluatedAt;

    @Column(name = "approved_by_user_id")
    private Long approvedByUserId;

    @Column(name = "approved_at")
    private Instant approvedAt;

    @Column(name = "approval_reason", length = 500)
    private String approvalReason;

    @Column(name = "activated_by_user_id")
    private Long activatedByUserId;

    @Column(name = "activated_at")
    private Instant activatedAt;

    @Column(name = "invalidated_at")
    private Instant invalidatedAt;

    @Column(name = "invalidation_reason", length = 128)
    private String invalidationReason;

    @Column(name = "idempotency_key", length = 128)
    private String idempotencyKey;

    @Column(name = "request_payload_sha256", length = 64)
    private String requestPayloadSha256;

    @Version
    @Builder.Default
    @Column(name = "version", nullable = false)
    private Long version = 0L;
}

