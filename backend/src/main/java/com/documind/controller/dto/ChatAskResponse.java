package com.documind.controller.dto;

import com.documind.domain.enums.CacheTier;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;
import java.util.UUID;

/**
 * Grounded answer payload returned by {@code POST /api/v1/chat/ask}, including session/message identity,
 * optional standalone rewritten query, citations, abstention flag, provider identifier, cache telemetry,
 * and token/latency telemetry.
 */
@Schema(description = "Synchronous grounded RAG answer with citations, abstention flag, cache tier, and token telemetry")
public record ChatAskResponse(
    @Schema(description = "Chat session UUID owning this turn", example = "22222222-2222-2222-2222-222222222222")
    UUID sessionId,
    @Schema(description = "Persisted assistant message UUID", example = "33333333-3333-3333-3333-333333333333")
    UUID messageId,
    @Schema(description = "Standalone contextualized query used on multi-turn follow-ups (null on Turn 1)", nullable = true)
    String rewrittenQuery,
    @Schema(description = "Grounded answer text or deterministic safe refusal message when abstained=true", example = "Theo vn-hr-handbook-2026.pdf (trang 4), nhân viên chính thức được hưởng 15 ngày nghỉ phép năm có lương.")
    String answer,
    @Schema(description = "True when zero chunks passed the similarity threshold and LLM speculation was prevented", example = "false")
    boolean abstained,
    @Schema(description = "Verified source citations supporting the answer")
    List<CitationDto> citations,
    @Schema(description = "LLM provider identifier or 'none'/'cache' for short-circuited responses", example = "groq")
    String modelProvider,
    @Schema(description = "True when served from L1 Redis or L2 PostgreSQL semantic cache", example = "false")
    boolean cacheHit,
    @Schema(description = "Cache tier serving the response (NONE, L1, L2)", example = "NONE")
    CacheTier cacheTier,
    @Schema(description = "Prompt tokens consumed (0 on cache hit or deterministic refusal)", example = "640")
    int promptTokens,
    @Schema(description = "Completion tokens generated (0 on cache hit or deterministic refusal)", example = "32")
    int completionTokens,
    @Schema(description = "End-to-end request latency in milliseconds", example = "420")
    long latencyMs
) {

    public ChatAskResponse {
        citations = citations != null ? List.copyOf(citations) : List.of();
        cacheTier = cacheTier != null ? cacheTier : CacheTier.NONE;
        cacheHit = cacheTier != CacheTier.NONE;
    }

    public ChatAskResponse(
        UUID sessionId,
        UUID messageId,
        String rewrittenQuery,
        String answer,
        boolean abstained,
        List<CitationDto> citations,
        String modelProvider,
        int promptTokens,
        int completionTokens,
        long latencyMs
    ) {
        this(
            sessionId,
            messageId,
            rewrittenQuery,
            answer,
            abstained,
            citations,
            modelProvider,
            false,
            CacheTier.NONE,
            promptTokens,
            completionTokens,
            latencyMs
        );
    }

    public ChatAskResponse(
        String answer,
        boolean abstained,
        List<CitationDto> citations,
        String modelProvider,
        int promptTokens,
        int completionTokens,
        long latencyMs
    ) {
        this(
            null,
            null,
            null,
            answer,
            abstained,
            citations,
            modelProvider,
            false,
            CacheTier.NONE,
            promptTokens,
            completionTokens,
            latencyMs
        );
    }
}
