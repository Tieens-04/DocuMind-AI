package com.documind.controller.dto.admin;

import com.documind.domain.entity.DepartmentEntity;
import com.documind.domain.entity.UserEntity;
import com.documind.domain.enums.Role;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.UUID;

/**
 * Administrative representation of a user account and home department (never exposing password hashes).
 */
@Schema(description = "Enterprise user account projection for SYSTEM_ADMIN governance")
public record AdminUserResponse(
    @Schema(description = "User UUID", example = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb")
    UUID id,
    @Schema(description = "User email address", example = "manager.hr@documind.ai")
    String email,
    @Schema(description = "User full name", example = "HR Department Manager")
    String fullName,
    @Schema(description = "Assigned RBAC role", example = "DEPARTMENT_MANAGER")
    Role role,
    @Schema(description = "Assigned department UUID", example = "22222222-2222-2222-2222-222222222222")
    UUID departmentId,
    @Schema(description = "Department code", example = "HR")
    String departmentCode,
    @Schema(description = "Department name", example = "Hành chính Nhân sự")
    String departmentName,
    @Schema(description = "Whether the account is enabled", example = "true")
    boolean isActive,
    @Schema(description = "Creation timestamp (UTC)", example = "2026-12-01T08:00:00Z")
    OffsetDateTime createdAt,
    @Schema(description = "Last update timestamp (UTC)", example = "2026-12-03T10:00:00Z")
    OffsetDateTime updatedAt
) {

    public static AdminUserResponse fromEntity(UserEntity user) {
        Objects.requireNonNull(user, "user must not be null");
        DepartmentEntity department = user.getDepartment();
        return new AdminUserResponse(
            user.getId(),
            user.getEmail(),
            user.getFullName(),
            user.getRole(),
            user.getDepartmentId(),
            department != null ? department.getCode() : null,
            department != null ? department.getName() : null,
            user.isActive(),
            user.getCreatedAt(),
            user.getUpdatedAt()
        );
    }
}
