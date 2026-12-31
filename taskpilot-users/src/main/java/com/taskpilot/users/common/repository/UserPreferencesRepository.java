package com.taskpilot.users.common.repository;

import com.taskpilot.users.common.entity.UserPreferencesEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface UserPreferencesRepository extends JpaRepository<UserPreferencesEntity, Long> {

    @Modifying
    @Query(value = "INSERT INTO public.user_preferences (user_id) VALUES (:userId) ON CONFLICT (user_id) DO NOTHING",
            nativeQuery = true)
    void insertDefaultIfAbsent(@Param("userId") Long userId);
}
