package com.documind.controller.dto.chat;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Aggregated FinOps token usage reported in SSE {@code event: done} (combining optional query rewrite
 * and streamed answer tokens).
 */
@Schema(description = "Aggregated FinOps token consumption for a chat turn")
public record ChatTokenUsageDto(
    @Schema(description = "Prompt/input token count", example = "640")
    int promptTokens,
    @Schema(description = "Completion/output token count", example = "28")
    int completionTokens,
    @Schema(description = "Sum of promptTokens and completionTokens", example = "668")
    int totalTokens
) {

    public ChatTokenUsageDto {
        promptTokens = Math.max(0, promptTokens);
        completionTokens = Math.max(0, completionTokens);
        totalTokens = Math.addExact(promptTokens, completionTokens);
    }

    public static ChatTokenUsageDto of(int promptTokens, int completionTokens) {
        int safePrompt = Math.max(0, promptTokens);
        int safeCompletion = Math.max(0, completionTokens);
        return new ChatTokenUsageDto(safePrompt, safeCompletion, safePrompt + safeCompletion);
    }
}
