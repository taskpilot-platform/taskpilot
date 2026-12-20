package com.taskpilot.ai.adaptive.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface AdaptiveBatchAuditEventRepository extends JpaRepository<AdaptiveBatchAuditEventEntity, String> {

    Optional<AdaptiveBatchAuditEventEntity> findByScopeIdAndEventTypeAndActorUserIdAndIdempotencyKey(
            String scopeId,
            AdaptiveBatchAuditEventType eventType,
            Long actorUserId,
            String idempotencyKey);

    boolean existsByProposalIdAndEventType(String proposalId, AdaptiveBatchAuditEventType eventType);

    List<AdaptiveBatchAuditEventEntity> findByScopeIdOrderByOccurredAtDescEventIdDesc(String scopeId);

    List<AdaptiveBatchAuditEventEntity> findByProposalIdOrderByOccurredAtDescEventIdDesc(String proposalId);
}

