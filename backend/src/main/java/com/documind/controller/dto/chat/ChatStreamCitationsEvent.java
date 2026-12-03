package com.documind.controller.dto.chat;

import com.documind.controller.dto.CitationDto;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/**
 * Payload for SSE {@code event: citations}, emitted immediately after RBAC-filtered vector retrieval
 * (target {@code < 500ms}) before LLM token generation begins.
 */
@Schema(description = "SSE event: citations payload emitted after RBAC-filtered hybrid retrieval and before token streaming")
public record ChatStreamCitationsEvent(
    @Schema(description = "Verified citations supporting the forthcoming streamed answer")
    List<CitationDto> citations,
    @Schema(description = "Standalone rewritten query on multi-turn follow-ups (null on Turn 1)", nullable = true)
    String rewrittenQuery
) {

    public ChatStreamCitationsEvent {
        citations = citations != null ? List.copyOf(citations) : List.of();
    }
}
