package com.documind.controller.dto.chat;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.Objects;

/**
 * Payload for SSE {@code event: token}, wrapping each incremental text delta in JSON so leading/trailing
 * spaces, Markdown newlines ({@code \n}), and multi-byte Vietnamese UTF-8 characters are preserved losslessly.
 */
@Schema(description = "SSE event: token payload wrapping a single lossless UTF-8 text delta")
public record ChatStreamTokenEvent(
    @Schema(description = "Incremental Markdown/text chunk delta", example = "Nhân viên chính thức được hưởng 15 ngày nghỉ phép năm.")
    String delta
) {

    public ChatStreamTokenEvent {
        Objects.requireNonNull(delta, "delta must not be null");
    }
}
