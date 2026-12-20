package com.taskpilot.ai.adaptive.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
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
import java.util.Map;

@Entity
@Table(name = "adaptive_batch_audit_events")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AdaptiveBatchAuditEventEntity {

    @Id
    @Column(name = "event_id", nullable = false, length = 64)
    private String eventId;

    @Column(name = "scope_id", nullable = false, length = 64)
    private String scopeId;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(name = "manager_id", nullable = false)
    private Long managerId;

    @Column(name = "heuristic_mode", nullable = false, length = 32)
    private String heuristicMode;

    @Column(name = "proposal_id", length = 64)
    private String proposalId;

    @Enumerated(EnumType.STRING)
    @Column(name = "event_type", nullable = false, length = 32)
    private AdaptiveBatchAuditEventType eventType;

    @Column(name = "actor_user_id")
    private Long actorUserId;

    @Column(name = "occurred_at", nullable = false)
    private Instant occurredAt;

    @Column(name = "reason", length = 500)
    private String reason;

    @Column(name = "old_active_proposal_id", length = 64)
    private String oldActiveProposalId;

    @Column(name = "new_active_proposal_id", length = 64)
    private String newActiveProposalId;

    @Column(name = "old_scope_revision")
    private Long oldScopeRevision;

    @Column(name = "new_scope_revision")
    private Long newScopeRevision;

    @Column(name = "idempotency_key", length = 128)
    private String idempotencyKey;

    @Column(name = "request_payload_sha256", length = 64)
    private String requestPayloadSha256;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "details_json", columnDefinition = "jsonb")
    private Map<String, Object> detailsJson;
}

