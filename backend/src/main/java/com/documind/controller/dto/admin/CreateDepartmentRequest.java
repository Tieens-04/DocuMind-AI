package com.documind.controller.dto.admin;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Request payload for creating a new enterprise department.
 */
@Schema(description = "Payload for creating a new enterprise department")
public record CreateDepartmentRequest(
    @Schema(description = "Unique department code (2..32 chars, trimmed and uppercased)", example = "LEGAL", requiredMode = Schema.RequiredMode.REQUIRED)
    @NotBlank(message = "Department code must not be blank")
    @Size(min = 2, max = 32, message = "Department code must be between 2 and 32 characters")
    String code,

    @Schema(description = "Department display name", example = "Pháp chế & Tuân thủ", requiredMode = Schema.RequiredMode.REQUIRED)
    @NotBlank(message = "Department name must not be blank")
    @Size(max = 120, message = "Department name must not exceed 120 characters")
    String name,

    @Schema(description = "Optional department description", example = "Legal review and compliance policies", nullable = true)
    @Size(max = 2000, message = "Department description must not exceed 2000 characters")
    String description
) {
    public CreateDepartmentRequest {
        code = code != null ? code.trim() : null;
    }
}
