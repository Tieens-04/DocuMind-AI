package com.documind.infrastructure.ai;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Timing and token-accounting parameters for the {@code loadtest} profile LLM simulator.
 */
@ConfigurationProperties(prefix = "documind.ai.loadtest")
public record LoadTestAiProperties(
    @DefaultValue("250") long ttftDelayMs,
    @DefaultValue("550") long streamDurationMs,
    @DefaultValue("8") int chunkCount,
    @DefaultValue("50") long rewriteDelayMs,
    @DefaultValue("420") int promptTokens,
    @DefaultValue("96") int completionTokens
) {

    @ConstructorBinding
    public LoadTestAiProperties {
        ttftDelayMs = Math.max(0L, ttftDelayMs);
        streamDurationMs = Math.max(0L, streamDurationMs);
        chunkCount = Math.max(1, chunkCount);
        rewriteDelayMs = Math.max(0L, rewriteDelayMs);
        promptTokens = Math.max(0, promptTokens);
        completionTokens = Math.max(0, completionTokens);
    }
}
