package com.documind.controller.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Short-lived inline MinIO presigned GET preview URL response for RBAC-verified document viewing,
 * including optional {@code #page=X} anchor for PDF citations.
 */
@Schema(description = "Short-lived download-gated inline document preview URL with optional PDF page anchor")
public record DocumentPreviewUrlResponse(
    @Schema(description = "Document UUID", example = "11111111-1111-1111-1111-111111111111")
    UUID documentId,
    @Schema(description = "Original document file name", example = "vn-hr-handbook-2026.pdf")
    String originalName,
    @Schema(description = "MIME content type", example = "application/pdf")
    String mimeType,
    @Schema(description = "Normalized lowercase file extension", example = "pdf")
    String fileExtension,
    @Schema(description = "Active document version number", example = "1")
    int currentVersion,
    @Schema(description = "Target 1-based PDF page number when requested", example = "4", nullable = true)
    Integer pageNumber,
    @Schema(description = "Signed inline streaming endpoint URL", example = "/api/v1/documents/11111111-1111-1111-1111-111111111111/content?token=<signed-preview-token>#page=4")
    String previewUrl,
    @Schema(description = "Preview token expiration timestamp (UTC)", example = "2026-12-03T12:15:00Z")
    OffsetDateTime expiresAt
) {
}
