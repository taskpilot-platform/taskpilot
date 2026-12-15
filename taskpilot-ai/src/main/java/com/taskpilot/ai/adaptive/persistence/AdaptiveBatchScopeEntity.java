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

import java.time.Instant;

@Entity
@Table(name = "adaptive_batch_scopes")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AdaptiveBatchScopeEntity {

    @Id
    @Column(name = "scope_id", nullable = false, length = 64)
    private String scopeId;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(name = "manager_id", nullable = false)
    private Long managerId;

    @Column(name = "heuristic_mode", nullable = false, length = 32)
    private String heuristicMode;

    @Column(name = "active_proposal_id", length = 64)
    private String activeProposalId;

    @Builder.Default
    @Column(name = "scope_revision", nullable = false)
    private Long scopeRevision = 0L;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;
}

