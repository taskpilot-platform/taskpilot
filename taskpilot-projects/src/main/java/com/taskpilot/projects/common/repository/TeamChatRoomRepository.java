package com.taskpilot.projects.common.repository;

import com.taskpilot.projects.common.entity.TeamChatRoomEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface TeamChatRoomRepository extends JpaRepository<TeamChatRoomEntity, Long> {

    List<TeamChatRoomEntity> findByIdInOrderByUpdatedAtDesc(List<Long> ids);

    Optional<TeamChatRoomEntity> findFirstByProjectIdAndTypeOrderByIdAsc(Long projectId, String type);
}
