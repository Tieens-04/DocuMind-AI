package com.documind.controller.dto.admin;

import com.documind.domain.enums.Role;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Size;

import java.util.UUID;

/**
 * Partial update payload for modifying user identity, role, department assignment, or activation state.
 */
@Schema(description = "Partial update payload for user profile, RBAC role, department, or activation state")
public record UpdateUserRequest(
    @Schema(description = "Updated email address", example = "lead.hr@documind.ai", nullable = true)
    @Email(message = "Email must be a valid email address")
    @Size(max = 255, message = "Email must not exceed 255 characters")
    String email,

    @Schema(description = "Updated full name", example = "HR Operations Lead", nullable = true)
    @Size(max = 150, message = "Full name must not exceed 150 characters")
    String fullName,

    @Schema(description = "Updated RBAC role (triggers immediate JWT revocation)", example = "DEPARTMENT_MANAGER", nullable = true)
    Role role,

    @Schema(description = "Updated home department UUID (triggers immediate JWT revocation)", nullable = true)
    UUID departmentId,

    @Schema(description = "Updated account activation state (false immediately revokes sessions)", example = "true", nullable = true)
    Boolean isActive
) {
    public UpdateUserRequest {
        email = email != null ? email.trim() : null;
    }
}
