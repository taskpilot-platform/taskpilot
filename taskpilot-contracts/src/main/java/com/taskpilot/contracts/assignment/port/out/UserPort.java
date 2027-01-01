package com.taskpilot.contracts.assignment.port.out;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

import com.taskpilot.contracts.assignment.dto.UserProfileDto;

public interface UserPort {

    Optional<UserProfileDto> findById(Long userId);

    /** Profiles of the given users in no particular order; unknown ids are left out. */
    default List<UserProfileDto> findAllByIds(Collection<Long> userIds) {
        return userIds.stream().map(this::findById).flatMap(Optional::stream).toList();
    }
}
