package com.documind.controller.dto;

import com.documind.domain.enums.AccessLevel;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Size;

import java.util.UUID;

/**
 * Partial metadata update payload for {@code PATCH /api/v1/documents/{id}}.
 * {@code departmentId} transfer is strictly restricted to {@code SYSTEM_ADMIN}.
 */
@Schema(description = "Partial metadata update request for renaming, reclassifying accessLevel, or transferring department (SYSTEM_ADMIN only)")
public record UpdateDocumentMetadataRequest(
    @Schema(description = "Updated document display file name", example = "vn-hr-handbook-2026-v2.pdf", nullable = true)
    @Size(max = 255, message = "Document originalName must not exceed 255 characters")
    String originalName,

    @Schema(description = "Updated RBAC access level (PUBLIC, DEPARTMENT, CONFIDENTIAL)", example = "DEPARTMENT", nullable = true)
    AccessLevel accessLevel,

    @Schema(description = "Target department UUID (SYSTEM_ADMIN only)", nullable = true)
    UUID departmentId
) {
}
