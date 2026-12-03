package com.documind.controller.dto.chat;

import com.documind.controller.dto.CitationDto;
import com.documind.domain.entity.ChatMessageEntity;
import com.documind.domain.enums.CacheTier;
import com.documind.domain.enums.MessageRole;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * API representation of a persisted conversation message with RBAC-reverified citation links and telemetry.
 */
@Schema(description = "Persisted conversation message with RBAC-reverified citations and FinOps telemetry")
public record ChatMessageResponse(
    @Schema(description = "Message UUID", example = "33333333-3333-3333-3333-333333333333")
    UUID id,
    @Schema(description = "Owning chat session UUID", example = "22222222-2222-2222-2222-222222222222")
    UUID sessionId,
    @Schema(description = "Message speaker role (USER or ASSISTANT)", example = "ASSISTANT")
    MessageRole role,
    @Schema(description = "Message text content", example = "Full-time employees receive 15 days of paid annual leave per calendar year.")
    String content,
    @Schema(description = "Standalone rewritten query used for multi-turn retrieval", nullable = true)
    String rewrittenQuery,
    @Schema(description = "Citations verified against the caller's current RBAC permissions")
    List<CitationDto> citations,
    @Schema(description = "True when the assistant abstained due to insufficient grounded context", example = "false")
    boolean abstained,
    @Schema(description = "Cache tier that served this answer (NONE, L1, L2)", example = "NONE")
    CacheTier cacheTier,
    @Schema(description = "Prompt tokens consumed", example = "640")
    int promptTokens,
    @Schema(description = "Completion tokens generated", example = "32")
    int completionTokens,
    @Schema(description = "End-to-end latency in milliseconds", example = "412", nullable = true)
    Long latencyMs,
    @Schema(description = "Provider that generated the response", example = "groq", nullable = true)
    String modelProvider,
    @Schema(description = "Creation timestamp (UTC)", example = "2026-12-03T12:01:00Z")
    OffsetDateTime createdAt
) {

    public ChatMessageResponse {
        citations = citations != null ? List.copyOf(citations) : List.of();
        cacheTier = cacheTier != null ? cacheTier : CacheTier.NONE;
    }

    public ChatMessageResponse(
        UUID id,
        UUID sessionId,
        MessageRole role,
        String content,
        String rewrittenQuery,
        List<CitationDto> citations,
        boolean abstained,
        int promptTokens,
        int completionTokens,
        Long latencyMs,
        String modelProvider,
        OffsetDateTime createdAt
    ) {
        this(
            id,
            sessionId,
            role,
            content,
            rewrittenQuery,
            citations,
            abstained,
            CacheTier.NONE,
            promptTokens,
            completionTokens,
            latencyMs,
            modelProvider,
            createdAt
        );
    }

    public static ChatMessageResponse from(ChatMessageEntity entity, List<CitationDto> hydratedCitations) {
        Objects.requireNonNull(entity, "entity must not be null");
        return new ChatMessageResponse(
            entity.getId(),
            entity.getSessionId(),
            entity.getRole(),
            entity.getContent(),
            entity.getRewrittenQuery(),
            hydratedCitations,
            entity.isAbstained(),
            entity.getCacheTier() != null ? entity.getCacheTier() : CacheTier.NONE,
            entity.getPromptTokens() != null ? entity.getPromptTokens() : 0,
            entity.getCompletionTokens() != null ? entity.getCompletionTokens() : 0,
            entity.getLatencyMs(),
            entity.getModelProvider(),
            entity.getCreatedAt()
        );
    }
}
