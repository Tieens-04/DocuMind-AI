package com.documind.controller.dto.admin;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Per-department FinOps breakdown of successful chat queries, cache hits, and token consumption.
 */
@Schema(description = "Token consumption and cache hit metrics for a single department")
public record AdminDepartmentTokenUsageResponse(
    @Schema(description = "Department UUID (null for unattributed audit logs)", example = "22222222-2222-2222-2222-222222222222", nullable = true)
    UUID departmentId,
    @Schema(description = "Department code", example = "HR", nullable = true)
    String departmentCode,
    @Schema(description = "Department name", example = "Hành chính Nhân sự", nullable = true)
    String departmentName,
    @Schema(description = "Successful chat query count", example = "420")
    long successfulQueries,
    @Schema(description = "Cache hit count", example = "230")
    long cacheHits,
    @Schema(description = "Cache hit ratio percentage", example = "54.76")
    BigDecimal cacheHitRatioPercent,
    @Schema(description = "Prompt tokens consumed", example = "142000")
    long promptTokens,
    @Schema(description = "Completion tokens generated", example = "34500")
    long completionTokens,
    @Schema(description = "Combined token count", example = "176500")
    long totalTokens
) {
}
