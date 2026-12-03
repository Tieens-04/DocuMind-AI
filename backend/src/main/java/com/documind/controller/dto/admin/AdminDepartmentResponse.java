package com.documind.controller.dto.admin;

import com.documind.domain.entity.DepartmentEntity;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.UUID;

/**
 * Administrative representation of a department and its semantic-cache version.
 */
@Schema(description = "Enterprise department metadata and monotonic RAG cache version")
public record AdminDepartmentResponse(
    @Schema(description = "Department UUID", example = "22222222-2222-2222-2222-222222222222")
    UUID id,
    @Schema(description = "Unique normalized uppercase department code", example = "HR")
    String code,
    @Schema(description = "Department display name", example = "Hành chính Nhân sự")
    String name,
    @Schema(description = "Optional department description", example = "Phòng Hành chính Nhân sự", nullable = true)
    String description,
    @Schema(description = "Authoritative monotonic cache invalidation version", example = "1")
    long cacheVersion,
    @Schema(description = "Creation timestamp (UTC)", example = "2026-12-01T08:00:00Z")
    OffsetDateTime createdAt,
    @Schema(description = "Last update timestamp (UTC)", example = "2026-12-03T10:00:00Z")
    OffsetDateTime updatedAt
) {

    public static AdminDepartmentResponse fromEntity(DepartmentEntity entity) {
        Objects.requireNonNull(entity, "entity must not be null");
        return new AdminDepartmentResponse(
            entity.getId(),
            entity.getCode(),
            entity.getName(),
            entity.getDescription(),
            entity.getCacheVersion() != null ? entity.getCacheVersion() : 1L,
            entity.getCreatedAt(),
            entity.getUpdatedAt()
        );
    }
}
