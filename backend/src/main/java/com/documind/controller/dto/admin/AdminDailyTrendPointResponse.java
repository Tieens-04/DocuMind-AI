package com.documind.controller.dto.admin;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * Single UTC day bucket of FinOps chat volume, cache hit ratio, and LLM token spend.
 */
@Schema(description = "Single UTC day aggregate of queries, cache hit rate, and token usage")
public record AdminDailyTrendPointResponse(
    @Schema(description = "UTC calendar date", example = "2026-12-03")
    LocalDate date,
    @Schema(description = "Successful chat queries on that date", example = "240")
    long successfulQueries,
    @Schema(description = "Cache hits on that date", example = "128")
    long cacheHits,
    @Schema(description = "Cache hit ratio percentage", example = "53.33")
    BigDecimal cacheHitRatioPercent,
    @Schema(description = "Prompt tokens consumed", example = "84000")
    long promptTokens,
    @Schema(description = "Completion tokens generated", example = "19200")
    long completionTokens,
    @Schema(description = "Total tokens consumed", example = "103200")
    long totalTokens
) {
}
