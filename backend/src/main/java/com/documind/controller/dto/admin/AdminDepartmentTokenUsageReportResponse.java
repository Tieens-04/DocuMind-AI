package com.documind.controller.dto.admin;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * FinOps report grouping chat token consumption and cache hit metrics by audit department.
 */
@Schema(description = "Per-department FinOps token consumption and cache hit report")
public record AdminDepartmentTokenUsageReportResponse(
    @Schema(description = "Inclusive UTC window start", example = "2026-12-01T00:00:00Z")
    OffsetDateTime from,
    @Schema(description = "Exclusive UTC window end", example = "2026-12-08T00:00:00Z")
    OffsetDateTime to,
    @Schema(description = "Department-level usage breakdown items")
    List<AdminDepartmentTokenUsageResponse> items
) {

    public AdminDepartmentTokenUsageReportResponse {
        items = items != null ? List.copyOf(items) : List.of();
    }
}
