package com.taskpilot.projects.common.repository;

import com.taskpilot.projects.common.entity.TeamChatMessageEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface TeamChatMessageRepository extends JpaRepository<TeamChatMessageEntity, Long> {

    Page<TeamChatMessageEntity> findByRoomIdOrderByIdDesc(Long roomId, Pageable pageable);

    Optional<TeamChatMessageEntity> findByIdAndRoomId(Long id, Long roomId);

    Optional<TeamChatMessageEntity> findFirstByRoomIdOrderByIdDesc(Long roomId);

    List<TeamChatMessageEntity> findByRoomIdAndIdIn(Long roomId, List<Long> ids);

    long countByRoomIdAndIdGreaterThan(Long roomId, Long lastReadMessageId);

    long countByRoomId(Long roomId);

    boolean existsByAttachmentIdAndIdNot(Long attachmentId, Long id);
}
