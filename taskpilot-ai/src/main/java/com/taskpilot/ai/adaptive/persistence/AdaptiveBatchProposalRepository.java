package com.taskpilot.ai.adaptive.persistence;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface AdaptiveBatchProposalRepository extends JpaRepository<AdaptiveBatchProposalEntity, String> {

    Optional<AdaptiveBatchProposalEntity> findByCreatedByUserIdAndIdempotencyKey(
            Long createdByUserId, String idempotencyKey);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM AdaptiveBatchProposalEntity p WHERE p.proposalId = :proposalId")
    Optional<AdaptiveBatchProposalEntity> findByIdForUpdate(@Param("proposalId") String proposalId);

    @Query("""
            SELECT p FROM AdaptiveBatchProposalEntity p
            WHERE (:projectId IS NULL OR p.projectId = :projectId)
              AND (:managerId IS NULL OR p.managerId = :managerId)
              AND (:mode IS NULL OR p.heuristicMode = :mode)
            ORDER BY p.createdAt DESC, p.proposalId DESC
            """)
    Page<AdaptiveBatchProposalEntity> findScopedProposals(
            @Param("projectId") Long projectId,
            @Param("managerId") Long managerId,
            @Param("mode") String mode,
            Pageable pageable);

    boolean existsByScopeIdAndValidationManifestSha256AndProposalIdNot(
            String scopeId, String validationManifestSha256, String proposalId);
}

