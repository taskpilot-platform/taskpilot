package com.taskpilot.projects.common.repository;

import com.taskpilot.projects.common.entity.TeamChatAttachmentEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface TeamChatAttachmentRepository extends JpaRepository<TeamChatAttachmentEntity, Long> {

    Optional<TeamChatAttachmentEntity> findByIdAndRoomId(Long id, Long roomId);

    List<TeamChatAttachmentEntity> findByIdIn(Collection<Long> ids);

    @Query("SELECT a FROM TeamChatAttachmentEntity a JOIN TeamChatRoomEntity r ON a.roomId = r.id WHERE r.projectId = :projectId")
    List<TeamChatAttachmentEntity> findByProjectId(@Param("projectId") Long projectId);
}
