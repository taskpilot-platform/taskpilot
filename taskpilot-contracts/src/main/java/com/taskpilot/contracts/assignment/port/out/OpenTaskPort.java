package com.taskpilot.contracts.assignment.port.out;

import com.taskpilot.contracts.assignment.dto.OpenTaskDto;

import java.util.List;

public interface OpenTaskPort {

    /** Newest first. Only tasks that name at least one required skill, because ranking needs one. */
    List<OpenTaskDto> findUnassignedOpenTasks(Long projectId, int limit);
}
