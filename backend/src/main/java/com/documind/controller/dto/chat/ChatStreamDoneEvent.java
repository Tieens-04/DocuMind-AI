package com.documind.controller.dto.chat;

import com.documind.domain.enums.CacheTier;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.Objects;
import java.util.UUID;

/**
 * Terminal success payload for SSE {@code event: done}, emitted after atomic persistence of
 * {@code chat_sessions}, {@code chat_messages}, and {@code audit_logs}.
 */
@Schema(description = "SSE event: done terminal payload emitted after atomic database persistence")
public record ChatStreamDoneEvent(
    @Schema(description = "Chat session UUID", example = "22222222-2222-2222-2222-222222222222")
    UUID sessionId,
    @Schema(description = "Persisted assistant message UUID", example = "33333333-3333-3333-3333-333333333333")
    UUID messageId,
    @Schema(description = "True when zero chunks met threshold and deterministic refusal was returned", example = "false")
    boolean abstained,
    @Schema(description = "LLM provider or cache indicator", example = "groq")
    String modelProvider,
    @Schema(description = "True when served from L1 Redis or L2 PostgreSQL semantic cache", example = "false")
    boolean cacheHit,
    @Schema(description = "Cache tier serving the stream (NONE, L1, L2)", example = "NONE")
    CacheTier cacheTier,
    @Schema(description = "Aggregated prompt and completion token usage")
    ChatTokenUsageDto tokenUsage,
    @Schema(description = "Total stream duration in milliseconds", example = "412")
    long latencyMs,
    @Schema(description = "Time-to-first-token in milliseconds (null when no token was emitted)", example = "185", nullable = true)
    Long ttftMs
) {

    public ChatStreamDoneEvent {
        cacheTier = cacheTier != null ? cacheTier : CacheTier.NONE;
        tokenUsage = Objects.requireNonNullElse(tokenUsage, ChatTokenUsageDto.of(0, 0));
        latencyMs = Math.max(0L, latencyMs);
        ttftMs = ttftMs != null ? Math.max(0L, ttftMs) : null;
    }

    public ChatStreamDoneEvent(
        UUID sessionId,
        UUID messageId,
        boolean abstained,
        String modelProvider,
        boolean cacheHit,
        CacheTier cacheTier,
        ChatTokenUsageDto tokenUsage,
        long latencyMs
    ) {
        this(sessionId, messageId, abstained, modelProvider, cacheHit, cacheTier, tokenUsage, latencyMs, null);
    }
}
