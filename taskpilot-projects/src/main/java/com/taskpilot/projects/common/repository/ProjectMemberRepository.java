package com.taskpilot.projects.common.repository;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Meta;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.taskpilot.projects.common.entity.ProjectMemberEntity;
import com.taskpilot.projects.common.entity.ProjectMemberId;
import com.taskpilot.projects.common.enums.MemberRole;

public interface ProjectMemberRepository extends JpaRepository<ProjectMemberEntity, ProjectMemberId> {

        @Meta(comment = "ProjectMemberRepository.findProjectsByUserId")
        @Query("SELECT pm FROM ProjectMemberEntity pm WHERE pm.userId = :userId")
        Page<ProjectMemberEntity> findProjectsByUserId(@Param("userId") Long userId, Pageable pageable);

        @Meta(comment = "ProjectMemberRepository.findProjectsByUserIdAndKeyword")
        @Query("SELECT pm FROM ProjectMemberEntity pm WHERE pm.userId = :userId "
                        + "AND (:keyword IS NULL OR LOWER(pm.project.name) LIKE LOWER(CONCAT('%', :keyword, '%')) "
                        + "OR LOWER(pm.project.description) LIKE LOWER(CONCAT('%', :keyword, '%')))")
        Page<ProjectMemberEntity> findProjectsByUserIdAndKeyword(
                        @Param("userId") Long userId,
                        @Param("keyword") String keyword,
                        Pageable pageable);

        @Meta(comment = "ProjectMemberRepository.findMembers")
        @Query("SELECT pm FROM ProjectMemberEntity pm WHERE pm.projectId = :projectId")
        List<ProjectMemberEntity> findMembers(@Param("projectId") Long projectId);

        @Meta(comment = "ProjectMemberRepository.findManagerialProjectIdsByUserId")
        @Query("SELECT pm.projectId FROM ProjectMemberEntity pm "
                        + "WHERE pm.userId = :userId AND pm.role = :role ORDER BY pm.projectId ASC")
        List<Long> findManagerialProjectIdsByUserIdAndRole(
                        @Param("userId") Long userId,
                        @Param("role") MemberRole role);

        default List<Long> findManagerialProjectIdsByUserId(Long userId) {
                return findManagerialProjectIdsByUserIdAndRole(userId, MemberRole.MANAGER);
        }

        @Meta(comment = "ProjectMemberRepository.findProjectIdsByUserId")
        @Query("SELECT pm.projectId FROM ProjectMemberEntity pm WHERE pm.userId = :userId ORDER BY pm.projectId ASC")
        List<Long> findProjectIdsByUserId(@Param("userId") Long userId);

        @Meta(comment = "ProjectMemberRepository.findDistinctUserIdsByProjectIdIn")
        @Query("SELECT DISTINCT pm.userId FROM ProjectMemberEntity pm WHERE pm.projectId IN :projectIds ORDER BY pm.userId ASC")
        List<Long> findDistinctUserIdsByProjectIdIn(@Param("projectIds") java.util.Collection<Long> projectIds);

        List<ProjectMemberEntity> findByProjectIdIn(java.util.Collection<Long> projectIds);

        List<ProjectMemberEntity> findByUserId(Long userId);

        List<ProjectMemberEntity> findByProjectIdAndRole(Long projectId, MemberRole role);

        Optional<ProjectMemberEntity> findByProjectIdAndUserId(Long projectId, Long userId);

        boolean existsByProjectIdAndUserId(Long projectId, Long userId);

        @Meta(comment = "ProjectMemberRepository.findMemberIdsAmong")
        @Query("SELECT pm.userId FROM ProjectMemberEntity pm "
                        + "WHERE pm.projectId = :projectId AND pm.userId IN :userIds")
        Set<Long> findMemberIdsAmong(@Param("projectId") Long projectId, @Param("userIds") java.util.Collection<Long> userIds);

        @Meta(comment = "ProjectMemberRepository.countMembers")
        @Query("SELECT COUNT(pm) FROM ProjectMemberEntity pm WHERE pm.projectId = :projectId")
        long countMembers(@Param("projectId") Long projectId);

        @Meta(comment = "ProjectMemberRepository.findUpcomingProjects")
        @Query("SELECT pm.project FROM ProjectMemberEntity pm "
                        + "WHERE pm.userId = :userId "
                        + "AND pm.project.endDate IS NOT NULL "
                        + "AND pm.project.endDate BETWEEN :fromDate AND :toDate "
                        + "ORDER BY pm.project.endDate ASC")
        List<com.taskpilot.projects.common.entity.ProjectEntity> findUpcomingProjects(
                        @Param("userId") Long userId,
                        @Param("fromDate") java.time.LocalDate fromDate,
                        @Param("toDate") java.time.LocalDate toDate,
                        Pageable pageable);

        @Meta(comment = "ProjectMemberRepository.deleteByProjectId")
        @Modifying
        @Query("DELETE FROM ProjectMemberEntity pm WHERE pm.projectId = :projectId")
        void deleteByProjectId(@Param("projectId") Long projectId);

        @Meta(comment = "ProjectMemberRepository.findMembersByRoleOutsideStatus")
        @Query("SELECT new com.taskpilot.contracts.assignment.dto.ProjectManagerDto(p.id, p.name, pm.userId) "
                        + "FROM ProjectMemberEntity pm JOIN pm.project p "
                        + "WHERE pm.role = :role AND (p.status IS NULL OR p.status <> :excludedStatus)")
        List<com.taskpilot.contracts.assignment.dto.ProjectManagerDto> findMembersByRoleOutsideStatus(
                        @Param("role") MemberRole role,
                        @Param("excludedStatus") com.taskpilot.projects.common.enums.ProjectStatus excludedStatus);
}
