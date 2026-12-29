package com.taskpilot.users.common.repository;

import com.taskpilot.users.common.entity.UserEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Meta;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface UserRepository extends JpaRepository<UserEntity, Long> {
    Optional<UserEntity> findByEmail(String email);

    boolean existsByEmail(String email);

    boolean existsByEmailIgnoreCase(String email);

    @Meta(comment = "UserRepository.findByIdForUpdate")
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT u FROM UserEntity u WHERE u.id = :id")
    Optional<UserEntity> findByIdForUpdate(@Param("id") Long id);

    @Meta(comment = "UserRepository.findAllByIdForShare")
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("SELECT u FROM UserEntity u WHERE u.id IN :ids ORDER BY u.id")
    List<UserEntity> findAllByIdForShare(@Param("ids") Collection<Long> ids);

    @Meta(comment = "UserRepository.findByKeyword")
    @Query("SELECT u FROM UserEntity u WHERE " +
            "(:keyword IS NULL OR LOWER(u.email) LIKE LOWER(CONCAT('%', :keyword, '%')) " +
            "OR LOWER(u.fullName) LIKE LOWER(CONCAT('%', :keyword, '%')))")
    Page<UserEntity> findByKeyword(@Param("keyword") String keyword, Pageable pageable);
}
