package com.documind.controller.dto.admin;

import com.documind.domain.enums.Role;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.UUID;

/**
 * Request payload for provisioning a new enterprise user account.
 */
@Schema(description = "Payload for provisioning a new enterprise user assigned to a department and RBAC role")
public record CreateUserRequest(
    @Schema(description = "Unique corporate email address", example = "analyst.hr@documind.ai", requiredMode = Schema.RequiredMode.REQUIRED)
    @NotBlank(message = "Email must not be blank")
    @Email(message = "Email must be a valid email address")
    @Size(max = 255, message = "Email must not exceed 255 characters")
    String email,

    @Schema(description = "User full name", example = "HR Policy Analyst", requiredMode = Schema.RequiredMode.REQUIRED)
    @NotBlank(message = "Full name must not be blank")
    @Size(max = 150, message = "Full name must not exceed 150 characters")
    String fullName,

    @Schema(description = "Initial password (8..72 characters)", example = "TempPass#2026!", format = "password", requiredMode = Schema.RequiredMode.REQUIRED)
    @NotBlank(message = "Password must not be blank")
    @Size(min = 8, max = 72, message = "Password must be between 8 and 72 characters (max 72 UTF-8 bytes)")
    String password,

    @Schema(description = "Assigned RBAC role", example = "STANDARD_EMPLOYEE", requiredMode = Schema.RequiredMode.REQUIRED)
    @NotNull(message = "Role must not be null")
    Role role,

    @Schema(description = "Home department UUID", example = "22222222-2222-2222-2222-222222222222", requiredMode = Schema.RequiredMode.REQUIRED)
    @NotNull(message = "Department ID must not be null")
    UUID departmentId,

    @Schema(description = "Initial account activation state (defaults to true when omitted)", example = "true", nullable = true)
    Boolean isActive
) {
    public CreateUserRequest {
        email = email != null ? email.trim() : null;
    }

    @Override
    public String toString() {
        return "CreateUserRequest[email=" + email
            + ", fullName=" + fullName
            + ", password=[REDACTED]"
            + ", role=" + role
            + ", departmentId=" + departmentId
            + ", isActive=" + isActive + "]";
    }
}
