package com.documind.controller.dto;

import com.documind.domain.entity.DocumentEntity;
import com.documind.domain.enums.AccessLevel;
import com.documind.domain.enums.DocumentStatus;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.UUID;

/**
 * API representation of persisted document metadata and ingestion status.
 */
@Schema(description = "Document metadata, SHA-256 fingerprint, RBAC access level, and ingestion lifecycle state")
public record DocumentResponse(
    @Schema(description = "Document UUID", example = "11111111-1111-1111-1111-111111111111")
    UUID id,
    @Schema(description = "Owning department UUID", example = "22222222-2222-2222-2222-222222222222")
    UUID departmentId,
    @Schema(description = "Uploader user UUID", example = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb")
    UUID uploadedBy,
    @Schema(description = "Original uploaded file name", example = "vn-hr-handbook-2026.pdf")
    String originalName,
    @Schema(description = "Normalized file extension", example = "pdf")
    String fileExtension,
    @Schema(description = "Detected MIME type", example = "application/pdf")
    String mimeType,
    @Schema(description = "File size in bytes (max 50MB)", example = "248190")
    long fileSizeBytes,
    @Schema(description = "SHA-256 hex digest scoped per department for deduplication", example = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
    String fileHash,
    @Schema(description = "RBAC visibility level", example = "DEPARTMENT")
    AccessLevel accessLevel,
    @Schema(description = "Asynchronous ingestion status", example = "COMPLETED")
    DocumentStatus status,
    @Schema(description = "Monotonic active document version", example = "1")
    int currentVersion,
    @Schema(description = "Indexed vector chunk count", example = "18")
    int chunkCount,
    @Schema(description = "Sanitized failure message when status=FAILED", nullable = true)
    String errorMessage,
    @Schema(description = "Creation timestamp (UTC)", example = "2026-12-03T12:00:00Z")
    OffsetDateTime createdAt,
    @Schema(description = "Last update timestamp (UTC)", example = "2026-12-03T12:00:08Z")
    OffsetDateTime updatedAt
) {

    public static DocumentResponse from(DocumentEntity entity) {
        Objects.requireNonNull(entity, "entity must not be null");
        return new DocumentResponse(
            entity.getId(),
            entity.getDepartmentId(),
            entity.getUploadedById(),
            entity.getOriginalName(),
            entity.getFileExtension(),
            entity.getMimeType(),
            entity.getFileSizeBytes() != null ? entity.getFileSizeBytes() : 0L,
            entity.getFileHash(),
            entity.getAccessLevel(),
            entity.getStatus(),
            entity.getCurrentVersion() != null ? entity.getCurrentVersion() : 1,
            entity.getChunkCount() != null ? entity.getChunkCount() : 0,
            entity.getErrorMessage(),
            entity.getCreatedAt(),
            entity.getUpdatedAt()
        );
    }
}
