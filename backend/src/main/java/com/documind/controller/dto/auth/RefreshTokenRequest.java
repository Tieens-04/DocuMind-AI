package com.documind.controller.dto.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Refresh token payload for {@code POST /api/v1/auth/refresh}.
 */
@Schema(description = "Opaque refresh token submitted to rotate the active session token pair")
public record RefreshTokenRequest(
    @Schema(description = "Previously issued opaque refresh token", example = "<opaque-refresh-token>", requiredMode = Schema.RequiredMode.REQUIRED)
    @NotBlank(message = "Refresh token is required")
    @Size(max = 512, message = "Refresh token must not exceed 512 characters")
    String refreshToken
) {
}
