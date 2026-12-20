package com.taskpilot.ai.adaptive.proposal;

import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchAuditEventEntity;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchAuditEventRepository;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchAuditEventType;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalEntity;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalRepository;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchProposalStatus;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchScopeEntity;
import com.taskpilot.ai.adaptive.persistence.AdaptiveBatchScopeRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Dedicated REQUIRES_NEW write reconciler for idempotent proposal invalidation.
 * Safely callable from read-only recommendation flows or failing lifecycle mutations
 * without writing inside read-only transactions or rolling back invalidation on 409.
 */
@Slf4j
@Service
public class AdaptiveProposalInvalidationReconciler {

    private final AdaptiveBatchScopeRepository scopeRepository;
    private final AdaptiveBatchProposalRepository proposalRepository;
    private final AdaptiveBatchAuditEventRepository auditEventRepository;
    private final Clock clock;

    @Autowired
    public AdaptiveProposalInvalidationReconciler(
            AdaptiveBatchScopeRepository scopeRepository,
            AdaptiveBatchProposalRepository proposalRepository,
            AdaptiveBatchAuditEventRepository auditEventRepository,
            Optional<Clock> clock) {
        this.scopeRepository = scopeRepository;
        this.proposalRepository = proposalRepository;
        this.auditEventRepository = auditEventRepository;
        this.clock = clock != null ? clock.orElse(Clock.systemUTC()) : Clock.systemUTC();
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean invalidateProposalIfNeeded(String proposalId, String reason, Long actorUserId) {
        if (proposalId == null || proposalId.isBlank()) {
            return false;
        }
        Optional<AdaptiveBatchProposalEntity> peek = proposalRepository.findById(proposalId);
        if (peek.isEmpty() || peek.get().getStatus() == AdaptiveBatchProposalStatus.INVALIDATED) {
            return false;
        }

        // Consistent lock order: scope -> proposal (prevents deadlocks with activate/rollback)
        AdaptiveBatchScopeEntity scope = scopeRepository.findByIdForUpdate(peek.get().getScopeId()).orElse(null);
        AdaptiveBatchProposalEntity proposal = proposalRepository.findByIdForUpdate(proposalId).orElse(null);
        if (scope == null || proposal == null || proposal.getStatus() == AdaptiveBatchProposalStatus.INVALIDATED) {
            return false;
        }

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        String safeReason = truncate(reason == null || reason.isBlank() ? "INVALIDATED" : reason, 128);

        String oldActive = scope.getActiveProposalId();
        Long oldRev = scope.getScopeRevision();
        String newActive = oldActive;
        Long newRev = oldRev;

        if (Objects.equals(oldActive, proposal.getProposalId())) {
            scope.setActiveProposalId(null);
            scope.setScopeRevision(oldRev + 1L);
            scope.setUpdatedAt(now);
            scopeRepository.saveAndFlush(scope);
            newActive = null;
            newRev = scope.getScopeRevision();
        }

        proposal.setStatus(AdaptiveBatchProposalStatus.INVALIDATED);
        proposal.setInvalidatedAt(now);
        proposal.setInvalidationReason(safeReason);
        proposalRepository.saveAndFlush(proposal);

        if (!auditEventRepository.existsByProposalIdAndEventType(proposal.getProposalId(),
                AdaptiveBatchAuditEventType.INVALIDATE)) {
            try {
                auditEventRepository.saveAndFlush(AdaptiveBatchAuditEventEntity.builder()
                        .eventId("ab-evt-" + UUID.randomUUID())
                        .scopeId(scope.getScopeId())
                        .projectId(scope.getProjectId())
                        .managerId(scope.getManagerId())
                        .heuristicMode(scope.getHeuristicMode())
                        .proposalId(proposal.getProposalId())
                        .eventType(AdaptiveBatchAuditEventType.INVALIDATE)
                        .actorUserId(actorUserId)
                        .occurredAt(now)
                        .reason(safeReason)
                        .oldActiveProposalId(oldActive)
                        .newActiveProposalId(newActive)
                        .oldScopeRevision(oldRev)
                        .newScopeRevision(newRev)
                        .build());
            } catch (DataIntegrityViolationException ex) {
                log.debug("[AdaptiveBatch] Concurrent INVALIDATE audit already recorded for proposal={}", proposalId);
            }
        }

        log.info("[AdaptiveBatch] Invalidated proposal {} in scope {} (reason={})",
                proposalId, scope.getScopeId(), safeReason);
        return true;
    }

    private static String truncate(String value, int maxLen) {
        return value.length() > maxLen ? value.substring(0, maxLen) : value;
    }
}

