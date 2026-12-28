package com.taskpilot.users.admin.service;

import com.taskpilot.contracts.ai.model.AiModelCatalogPort;
import com.taskpilot.infrastructure.exception.BusinessException;
import com.taskpilot.users.admin.dto.SystemSettingUpdateRequest;
import com.taskpilot.users.common.entity.SystemSettingEntity;
import com.taskpilot.users.common.repository.SystemSettingRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AdminSettingsServiceValidationTest {

    @Mock private SystemSettingRepository repository;
    @Mock private AiModelCatalogPort modelCatalogPort;

    @Test
    void rejectsInvalidAiModelPriorityWith400WithoutSaving() {
        AdminSettingsService service = new AdminSettingsService(repository, modelCatalogPort);
        Map<String, Object> badPayload = Map.of("models", List.of(Map.of("provider", "GROQ", "model", "llama-3.3-70b-versatile")));
        when(modelCatalogPort.validateModelPriority(badPayload))
                .thenReturn(List.of("Retired model at #1: GROQ:llama-3.3-70b-versatile"));

        SystemSettingUpdateRequest req = new SystemSettingUpdateRequest("ai.model_priority", badPayload, "desc");

        assertThatThrownBy(() -> service.updateSetting(req))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("Retired model");
        verify(repository, never()).save(any());
    }

    @Test
    void acceptsValidEmptyModelPriorityReset() {
        AdminSettingsService service = new AdminSettingsService(repository, modelCatalogPort);
        Map<String, Object> resetPayload = Map.of("models", List.of());
        when(modelCatalogPort.validateModelPriority(resetPayload)).thenReturn(List.of());
        when(repository.findById("ai.model_priority")).thenReturn(Optional.empty());
        when(repository.save(any(SystemSettingEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        var res = service.updateSetting(new SystemSettingUpdateRequest("ai.model_priority", resetPayload, "reset"));

        assertThat(res.keyName()).isEqualTo("ai.model_priority");
        assertThat(res.valueJson()).isEqualTo(resetPayload);
        verify(repository).save(any(SystemSettingEntity.class));
    }

    @Test
    void doesNotInvokeModelValidatorForUnrelatedSettings() {
        AdminSettingsService service = new AdminSettingsService(repository, modelCatalogPort);
        Map<String, Object> weights = Map.of("BALANCED", Map.of("w_fit", 0.23, "w_load", 0.65, "w_perf", 0.12));
        when(repository.findById("heuristic.weights")).thenReturn(Optional.empty());
        when(repository.save(any(SystemSettingEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        service.updateSetting(new SystemSettingUpdateRequest("heuristic.weights", weights, "weights"));

        verify(modelCatalogPort, never()).validateModelPriority(any());
    }
}
