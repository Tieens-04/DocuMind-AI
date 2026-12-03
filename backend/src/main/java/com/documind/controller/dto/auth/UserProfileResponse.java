package com.documind.controller.dto.auth;

import com.documind.domain.entity.DepartmentEntity;
import com.documind.domain.entity.UserEntity;
import com.documind.domain.enums.Role;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.UUID;

/**
 * Authenticated enterprise user profile returned by auth endpoints and {@code GET /api/v1/auth/me}.
 */
@Schema(description = "Authenticated enterprise user profile and department RBAC assignment")
public record UserProfileResponse(
    @Schema(description = "User UUID", example = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb")
    UUID id,
    @Schema(description = "User email address", example = "manager.hr@documind.ai")
    String email,
    @Schema(description = "User display name", example = "HR Department Manager")
    String fullName,
    @Schema(description = "Assigned RBAC role", example = "DEPARTMENT_MANAGER")
    Role role,
    @Schema(description = "Assigned department UUID", example = "22222222-2222-2222-2222-222222222222")
    UUID departmentId,
    @Schema(description = "Normalized department code", example = "HR")
    String departmentCode,
    @Schema(description = "Department display name", example = "Hành chính Nhân sự")
    String departmentName,
    @Schema(description = "Whether the account is active", example = "true")
    boolean isActive,
    @Schema(description = "Account creation timestamp (UTC)", example = "2026-12-01T08:00:00Z")
    OffsetDateTime createdAt
) {

    public static UserProfileResponse fromEntity(UserEntity user) {
        Objects.requireNonNull(user, "user must not be null");
        DepartmentEntity dept = user.getDepartment();
        return new UserProfileResponse(
            user.getId(),
            user.getEmail(),
            user.getFullName(),
            user.getRole(),
            user.getDepartmentId(),
            dept != null ? dept.getCode() : null,
            dept != null ? dept.getName() : null,
            user.isActive(),
            user.getCreatedAt()
        );
    }
}
