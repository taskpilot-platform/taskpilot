package com.taskpilot.projects.common.repository;

import com.taskpilot.projects.common.entity.TeamChatMessageReactionEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface TeamChatMessageReactionRepository extends JpaRepository<TeamChatMessageReactionEntity, Long> {

    List<TeamChatMessageReactionEntity> findByMessageIdInOrderByCreatedAtAsc(List<Long> messageIds);

    List<TeamChatMessageReactionEntity> findByMessageIdOrderByCreatedAtAsc(Long messageId);

    Optional<TeamChatMessageReactionEntity> findByMessageIdAndUserIdAndEmoji(Long messageId, Long userId, String emoji);
}
