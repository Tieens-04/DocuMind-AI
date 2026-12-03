package com.documind.controller.dto.auth;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Access and rotated refresh token bundle returned by {@code /login} and {@code /refresh}.
 */
@Schema(description = "JWT access token, rotated opaque refresh token, expiry metadata, and authenticated user profile")
public record AuthTokenResponse(
    @Schema(description = "Short-lived stateless JWT access token for Authorization: Bearer header", example = "<jwt-access-token>")
    String accessToken,
    @Schema(description = "Long-lived opaque refresh token used once for rotation", example = "<opaque-refresh-token>")
    String refreshToken,
    @Schema(description = "Token scheme identifier", example = "Bearer")
    String tokenType,
    @Schema(description = "Access token lifetime in seconds", example = "900")
    long expiresIn,
    @Schema(description = "Refresh token lifetime in seconds", example = "604800")
    long refreshExpiresIn,
    @Schema(description = "Authenticated enterprise user profile")
    UserProfileResponse user
) {
}
