package com.documind.controller.dto.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Size;

/**
 * Optional logout payload for revoking a single refresh token session.
 */
@Schema(description = "Optional logout request targeting a specific refresh token; omits or leaves blank to revoke all sessions")
public record LogoutRequest(
    @Schema(description = "Optional opaque refresh token to revoke; omit to revoke all active refresh sessions", example = "<opaque-refresh-token>", nullable = true)
    @Size(max = 512, message = "Refresh token must not exceed 512 characters")
    String refreshToken
) {
}
