package com.taskpilot.users.assignment.adapter.out;

import com.taskpilot.users.common.entity.UserEntity;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.stereotype.Component;

import com.taskpilot.contracts.assignment.dto.UserProfileDto;
import com.taskpilot.contracts.assignment.dto.UserSkillDto;
import com.taskpilot.contracts.assignment.port.out.SystemSettingPort;
import com.taskpilot.contracts.assignment.port.out.UserPort;
import com.taskpilot.contracts.assignment.port.out.UserSkillPort;
import com.taskpilot.users.common.repository.SystemSettingRepository;
import com.taskpilot.users.common.repository.UserRepository;
import com.taskpilot.users.common.repository.UserSkillRepository;

import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class UserAssignmentAdapter implements UserPort, UserSkillPort, SystemSettingPort {

    private final UserRepository userRepository;
    private final UserSkillRepository userSkillRepository;
    private final SystemSettingRepository systemSettingRepository;

    @Override
    public Optional<UserProfileDto> findById(Long userId) {
        return userRepository.findById(userId).map(UserAssignmentAdapter::toProfile);
    }

    @Override
    public List<UserProfileDto> findAllByIds(Collection<Long> userIds) {
        return userRepository.findAllById(userIds).stream().map(UserAssignmentAdapter::toProfile).toList();
    }

    private static UserProfileDto toProfile(UserEntity user) {
        return new UserProfileDto(
                user.getId(),
                user.getFullName(),
                user.getEmail(),
                user.getStatus().name(),
                user.getCurrentWorkload() != null ? user.getCurrentWorkload() : 0,
                user.isActiveAccount() && Boolean.TRUE.equals(user.getEmailVerified()));
    }

    @Override
    public List<UserSkillDto> findByUserIdWithSkill(Long userId) {
        return userSkillRepository.findByIdUserIdWithSkill(userId).stream()
                .map(userSkill -> new UserSkillDto(
                        userSkill.getSkill().getName(),
                        userSkill.getLevel() != null ? userSkill.getLevel() : 0))
                .toList();
    }

    @SuppressWarnings("unchecked")
    @Override
    public Optional<Map<String, Object>> findJsonObjectByKey(String keyName) {
        return systemSettingRepository.findById(keyName)
                .filter(setting -> setting.getValueJson() instanceof Map<?, ?>)
                .map(setting -> (Map<String, Object>) setting.getValueJson());
    }
}
