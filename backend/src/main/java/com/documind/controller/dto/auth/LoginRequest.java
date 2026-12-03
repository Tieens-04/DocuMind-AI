package com.documind.controller.dto.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Credentials payload for {@code POST /api/v1/auth/login}.
 */
@Schema(description = "Email and password credentials for obtaining a JWT access and refresh token pair")
public record LoginRequest(
    @Schema(description = "Enterprise user email address", example = "manager.hr@documind.ai", requiredMode = Schema.RequiredMode.REQUIRED)
    @NotBlank(message = "Email is required")
    @Email(message = "Email must be a valid email address")
    @Size(max = 255, message = "Email must not exceed 255 characters")
    String email,
    @Schema(description = "Account password", example = "DocuMind@2026!", format = "password", requiredMode = Schema.RequiredMode.REQUIRED)
    @NotBlank(message = "Password is required")
    @Size(max = 256, message = "Password must not exceed 256 characters")
    String password
) {
}
