package com.documind.controller.dto.chat;

import com.documind.domain.entity.ChatSessionEntity;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.UUID;

/**
 * API representation of a user-owned multi-turn chat session.
 */
@Schema(description = "User-owned multi-turn chat session summary")
public record ChatSessionResponse(
    @Schema(description = "Chat session UUID", example = "22222222-2222-2222-2222-222222222222")
    UUID id,
    @Schema(description = "Session display title", example = "Chính sách nghỉ phép năm")
    String title,
    @Schema(description = "Creation timestamp (UTC)", example = "2026-12-03T12:00:00Z")
    OffsetDateTime createdAt,
    @Schema(description = "Last activity timestamp (UTC)", example = "2026-12-03T12:05:00Z")
    OffsetDateTime updatedAt
) {

    public static ChatSessionResponse from(ChatSessionEntity entity) {
        Objects.requireNonNull(entity, "entity must not be null");
        return new ChatSessionResponse(
            entity.getId(),
            entity.getTitle(),
            entity.getCreatedAt(),
            entity.getUpdatedAt()
        );
    }
}
