package com.taskpilot.ai.adaptive.persistence;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface AdaptiveBatchScopeRepository extends JpaRepository<AdaptiveBatchScopeEntity, String> {

    Optional<AdaptiveBatchScopeEntity> findByProjectIdAndManagerIdAndHeuristicMode(
            Long projectId, Long managerId, String heuristicMode);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT s FROM AdaptiveBatchScopeEntity s
            WHERE s.projectId = :projectId
              AND s.managerId = :managerId
              AND s.heuristicMode = :mode
            """)
    Optional<AdaptiveBatchScopeEntity> findForUpdate(
            @Param("projectId") Long projectId,
            @Param("managerId") Long managerId,
            @Param("mode") String mode);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM AdaptiveBatchScopeEntity s WHERE s.scopeId = :scopeId")
    Optional<AdaptiveBatchScopeEntity> findByIdForUpdate(@Param("scopeId") String scopeId);
}

