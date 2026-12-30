package com.taskpilot.contracts.aiquery.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Map;

public record SmartQueryResponseDto(
    Map<String, Object> results,      // key -> data (List hoặc single object)
    Map<String, String> errors,       // key -> error message nếu step bị lỗi
    Map<String, Coverage> coverage,   // key -> đã đọc dự án nào, khớp bao nhiêu dòng, còn thiếu gì
    List<ChainStatus> chainStatuses,  // Trạng thái của từng chain chạy song song
    long totalDurationMs              // Tổng thời gian thực thi
) {
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public record Coverage(
        int returned,           // Số dòng trả về
        int totalMatched,       // Tổng số dòng khớp bộ lọc
        Integer nextOffset,     // offset để đọc tiếp, null nếu đã hết
        List<Long> projectIds,  // Các dự án thật sự đã đọc
        List<String> notes      // Phần dữ liệu không đọc được hoặc không đọc
    ) {}

    public record ChainStatus(
        int chainIndex,
        int totalSteps,
        int completedSteps,
        long durationMs
    ) {}
}
