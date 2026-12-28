package com.taskpilot.users.admin.service;

import com.taskpilot.contracts.ai.model.AiModelCatalogPort;
import com.taskpilot.infrastructure.exception.BusinessException;
import com.taskpilot.users.admin.dto.SystemSettingResponse;
import com.taskpilot.users.admin.dto.SystemSettingUpdateRequest;
import com.taskpilot.users.common.entity.SystemSettingEntity;
import com.taskpilot.users.common.repository.SystemSettingRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.stream.Collectors;

@Service
public class AdminSettingsService {

    public static final String AI_MODEL_PRIORITY_KEY = "ai.model_priority";

    private final SystemSettingRepository systemSettingRepository;
    private final AiModelCatalogPort aiModelCatalogPort;

    @Autowired
    public AdminSettingsService(
            SystemSettingRepository systemSettingRepository,
            @Autowired(required = false) AiModelCatalogPort aiModelCatalogPort) {
        this.systemSettingRepository = systemSettingRepository;
        this.aiModelCatalogPort = aiModelCatalogPort;
    }

    public AdminSettingsService(SystemSettingRepository systemSettingRepository) {
        this(systemSettingRepository, null);
    }

    public List<SystemSettingResponse> getAllSettings(String keyword) {
        List<SystemSettingEntity> settings;
        if (keyword != null && !keyword.isBlank()) {
            settings = systemSettingRepository.findByKeyword(keyword.trim());
        } else {
            settings = systemSettingRepository.findAll();
        }
        return settings.stream()
                .map(SystemSettingResponse::fromEntity)
                .collect(Collectors.toList());
    }

    @Transactional
    public SystemSettingResponse updateSetting(SystemSettingUpdateRequest request) {
        if (AI_MODEL_PRIORITY_KEY.equals(request.keyName()) && aiModelCatalogPort != null) {
            List<String> errors = aiModelCatalogPort.validateModelPriority(request.valueJson());
            if (!errors.isEmpty()) {
                throw new BusinessException(HttpStatus.BAD_REQUEST.value(),
                        "Invalid ai.model_priority configuration: " + String.join("; ", errors));
            }
        }
        SystemSettingEntity setting = systemSettingRepository.findById(request.keyName())
                .orElseGet(() -> SystemSettingEntity.builder()
                        .keyName(request.keyName())
                        .valueJson(request.valueJson())
                        .description(request.description())
                        .build());

        setting.setValueJson(request.valueJson());
        if (request.description() != null) {
            setting.setDescription(request.description());
        }

        SystemSettingEntity saved = systemSettingRepository.save(setting);
        return SystemSettingResponse.fromEntity(saved);
    }
}
