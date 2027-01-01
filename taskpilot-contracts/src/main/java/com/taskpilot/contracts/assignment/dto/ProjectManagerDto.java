package com.taskpilot.contracts.assignment.dto;

/** One manager of one project that is not archived. */
public record ProjectManagerDto(Long projectId, String projectName, Long managerId) {
}
