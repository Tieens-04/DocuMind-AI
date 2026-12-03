package com.documind.controller.dto;

import com.documind.domain.entity.DocumentEntity;
import com.documind.domain.enums.DocumentStatus;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.UUID;

/**
 * Lightweight polling DTO exposing document ingestion status and indexed chunk count.
 */
@Schema(description = "Lightweight ingestion status polling payload")
public record DocumentStatusResponse(
    @Schema(description = "Document UUID", example = "11111111-1111-1111-1111-111111111111")
    UUID id,
    @Schema(description = "Current ingestion lifecycle state (PENDING, PROCESSING, COMPLETED, FAILED)", example = "COMPLETED")
    DocumentStatus status,
    @Schema(description = "Indexed vector chunk count", example = "18")
    int chunkCount,
    @Schema(description = "Active document version", example = "1")
    int currentVersion,
    @Schema(description = "Sanitized failure reason when status=FAILED", nullable = true)
    String errorMessage,
    @Schema(description = "Last status update timestamp (UTC)", example = "2026-12-03T12:00:08Z")
    OffsetDateTime updatedAt
) {

    public static DocumentStatusResponse from(DocumentEntity entity) {
        Objects.requireNonNull(entity, "entity must not be null");
        return new DocumentStatusResponse(
            entity.getId(),
            entity.getStatus(),
            entity.getChunkCount() != null ? entity.getChunkCount() : 0,
            entity.getCurrentVersion() != null ? entity.getCurrentVersion() : 1,
            entity.getErrorMessage(),
            entity.getUpdatedAt()
        );
    }
}
