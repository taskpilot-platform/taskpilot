package com.taskpilot.ai.adaptive.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface AdaptiveBatchProposalSampleRepository extends JpaRepository<AdaptiveBatchProposalSampleEntity, String> {

    List<AdaptiveBatchProposalSampleEntity> findByProposalIdOrderByPartitionTypeAscDecisionAtAsc(String proposalId);

    List<AdaptiveBatchProposalSampleEntity> findByProposalIdAndPartitionTypeOrderByDecisionAtAscDecisionIdAsc(
            String proposalId, String partitionType);

    boolean existsByProposalIdAndPartitionType(String proposalId, String partitionType);
}

