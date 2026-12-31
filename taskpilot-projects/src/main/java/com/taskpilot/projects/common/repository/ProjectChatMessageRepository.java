package com.taskpilot.projects.common.repository;

import com.taskpilot.projects.common.entity.ProjectChatMessageEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Meta;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface ProjectChatMessageRepository extends JpaRepository<ProjectChatMessageEntity, Long> {

    @Meta(comment = "ProjectChatMessageRepository.findByIdAndProjectIdForUpdate")
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT m FROM ProjectChatMessageEntity m WHERE m.id = :id AND m.projectId = :projectId")
    Optional<ProjectChatMessageEntity> findByIdAndProjectIdForUpdate(
            @Param("id") Long id,
            @Param("projectId") Long projectId);

    Page<ProjectChatMessageEntity> findByProjectIdOrderByCreatedAtDesc(Long projectId, Pageable pageable);

    List<ProjectChatMessageEntity> findTop50ByProjectIdOrderByCreatedAtDesc(Long projectId);

    /** Incremental poll: only messages newer than {@code afterId}. Returns a List so no COUNT query is issued. */
    List<ProjectChatMessageEntity> findByProjectIdAndIdGreaterThanOrderByIdAsc(Long projectId, Long afterId, Pageable pageable);

    Page<ProjectChatMessageEntity> findByProjectIdAndContentContainingIgnoreCaseOrderByCreatedAtDesc(Long projectId, String keyword, Pageable pageable);

    Page<ProjectChatMessageEntity> findByProjectIdAndIdLessThanOrderByCreatedAtDesc(Long projectId, Long beforeMessageId, Pageable pageable);

    List<ProjectChatMessageEntity> findByProjectIdAndCreatedAtBetweenOrderByCreatedAtAsc(Long projectId, java.time.Instant from, java.time.Instant to, Pageable pageable);

    Page<ProjectChatMessageEntity> findByProjectIdAndSenderIdOrderByCreatedAtDesc(Long projectId, Long senderId, Pageable pageable);

    long countByProjectId(Long projectId);
}
