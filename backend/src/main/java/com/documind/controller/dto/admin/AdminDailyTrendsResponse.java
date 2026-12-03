package com.documind.controller.dto.admin;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * Chronological UTC daily FinOps metrics across the requested time window.
 */
@Schema(description = "Chronological UTC daily FinOps token and cache trends")
public record AdminDailyTrendsResponse(
    @Schema(description = "Inclusive UTC window start", example = "2026-12-01T00:00:00Z")
    OffsetDateTime from,
    @Schema(description = "Exclusive UTC window end", example = "2026-12-08T00:00:00Z")
    OffsetDateTime to,
    @Schema(description = "Daily UTC trend buckets ordered chronologically")
    List<AdminDailyTrendPointResponse> items
) {

    public AdminDailyTrendsResponse {
        items = items != null ? List.copyOf(items) : List.of();
    }
}
