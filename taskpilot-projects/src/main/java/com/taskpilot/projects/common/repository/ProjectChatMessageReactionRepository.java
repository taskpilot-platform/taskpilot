package com.taskpilot.projects.common.repository;

import com.taskpilot.projects.common.entity.ProjectChatMessageReactionEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface ProjectChatMessageReactionRepository extends JpaRepository<ProjectChatMessageReactionEntity, Long> {

    Optional<ProjectChatMessageReactionEntity> findByMessageIdAndUserIdAndEmoji(Long messageId, Long userId, String emoji);

    List<ProjectChatMessageReactionEntity> findByMessageIdOrderByCreatedAtAsc(Long messageId);

    List<ProjectChatMessageReactionEntity> findByMessageIdInOrderByCreatedAtAsc(Collection<Long> messageIds);

    long deleteByProjectId(Long projectId);
}
