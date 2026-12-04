package com.taskpilot.projects.common.repository;

import com.taskpilot.projects.common.entity.TeamChatRoomMemberEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface TeamChatRoomMemberRepository extends JpaRepository<TeamChatRoomMemberEntity, Long> {

    List<TeamChatRoomMemberEntity> findByUserId(Long userId);

    List<TeamChatRoomMemberEntity> findByRoomId(Long roomId);

    List<TeamChatRoomMemberEntity> findByRoomIdIn(List<Long> roomIds);

    Optional<TeamChatRoomMemberEntity> findByRoomIdAndUserId(Long roomId, Long userId);

    boolean existsByRoomIdAndUserId(Long roomId, Long userId);

    void deleteByRoomIdAndUserId(Long roomId, Long userId);
}
