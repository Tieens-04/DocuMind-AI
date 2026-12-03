package com.documind.controller.dto.admin;

import io.swagger.v3.oas.annotations.media.Schema;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

/**
 * Aggregated FinOps summary of chat query throughput, cache efficiency, and LLM token spend.
 */
@Schema(description = "Aggregated FinOps analytics summary over a [from, to) UTC time window")
public record AdminAnalyticsSummaryResponse(
    @Schema(description = "Inclusive UTC window start", example = "2026-12-01T00:00:00Z")
    OffsetDateTime from,
    @Schema(description = "Exclusive UTC window end", example = "2026-12-08T00:00:00Z")
    OffsetDateTime to,
    @Schema(description = "Count of successful chat queries (HTTP 2xx)", example = "1280")
    long successfulQueries,
    @Schema(description = "Count of queries served from L1 Redis or L2 semantic cache", example = "688")
    long cacheHits,
    @Schema(description = "Cache hit ratio percentage (0..100)", example = "53.75")
    BigDecimal cacheHitRatioPercent,
    @Schema(description = "Total prompt tokens consumed", example = "412500")
    long promptTokens,
    @Schema(description = "Total completion tokens generated", example = "98400")
    long completionTokens,
    @Schema(description = "Total combined tokens", example = "510900")
    long totalTokens,
    @Schema(description = "Average end-to-end latency in milliseconds", example = "385.40")
    BigDecimal averageLatencyMs
) {
}
