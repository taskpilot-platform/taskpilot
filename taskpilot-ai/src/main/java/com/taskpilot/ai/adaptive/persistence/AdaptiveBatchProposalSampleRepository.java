package com.taskpilot.ai.adaptive.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface AdaptiveBatchProposalSampleRepository extends JpaRepository<AdaptiveBatchProposalSampleEntity, String> {

    List<AdaptiveBatchProposalSampleEntity> findByProposalIdOrderByPartitionTypeAscDecisionAtAsc(String proposalId);

    List<AdaptiveBatchProposalSampleEntity> findByProposalIdAndPartitionTypeOrderByDecisionAtAscDecisionIdAsc(
            String proposalId, String partitionType);

    boolean existsByProposalIdAndPartitionType(String proposalId, String partitionType);

    @Query("""
            SELECT s FROM AdaptiveBatchProposalSampleEntity s
            JOIN AdaptiveBatchProposalEntity p ON p.proposalId = s.proposalId
            WHERE p.scopeId = :scopeId
              AND s.proposalId <> :proposalId
              AND s.partitionType = 'VALIDATION'
            ORDER BY s.proposalId ASC, s.decisionAt ASC, s.decisionId ASC
            """)
    List<AdaptiveBatchProposalSampleEntity> findOtherScopeValidationSamples(
            @Param("scopeId") String scopeId,
            @Param("proposalId") String proposalId);
}

