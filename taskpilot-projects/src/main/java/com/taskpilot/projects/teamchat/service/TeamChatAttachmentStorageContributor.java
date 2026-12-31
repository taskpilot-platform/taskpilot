package com.taskpilot.projects.teamchat.service;

import com.taskpilot.contracts.storage.ProjectStorageInventoryContributor;
import com.taskpilot.contracts.storage.StorageObjectLocator;
import com.taskpilot.projects.common.entity.TeamChatAttachmentEntity;
import com.taskpilot.projects.common.repository.TeamChatAttachmentRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@RequiredArgsConstructor
public class TeamChatAttachmentStorageContributor implements ProjectStorageInventoryContributor {

    private final TeamChatAttachmentRepository attachmentRepository;

    @Override
    public String sourceType() {
        return "TEAM_CHAT_ATTACHMENT";
    }

    @Override
    public List<StorageObjectLocator> listProjectOwnedObjects(long projectId) {
        List<TeamChatAttachmentEntity> attachments = attachmentRepository.findByProjectId(projectId);
        return attachments.stream()
                .map(a -> StorageObjectLocator.of(a.getStorageBucket(), a.getStorageKey()))
                .toList();
    }
}
