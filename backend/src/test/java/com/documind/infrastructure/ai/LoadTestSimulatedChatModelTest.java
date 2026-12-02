package com.documind.infrastructure.ai;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class LoadTestSimulatedChatModelTest {

    @Test
    void normalizesLoadTestAiPropertiesWithoutNegativeValues() {
        LoadTestAiProperties configured = new LoadTestAiProperties(250L, 550L, 8, 50L, 420, 96);
        assertThat(configured.ttftDelayMs()).isEqualTo(250L);
        assertThat(configured.streamDurationMs()).isEqualTo(550L);
        assertThat(configured.chunkCount()).isEqualTo(8);
        assertThat(configured.rewriteDelayMs()).isEqualTo(50L);
        assertThat(configured.promptTokens()).isEqualTo(420);
        assertThat(configured.completionTokens()).isEqualTo(96);

        LoadTestAiProperties clamped = new LoadTestAiProperties(-10L, -5L, 0, -1L, -3, -7);
        assertThat(clamped.ttftDelayMs()).isZero();
        assertThat(clamped.streamDurationMs()).isZero();
        assertThat(clamped.chunkCount()).isEqualTo(1);
        assertThat(clamped.rewriteDelayMs()).isZero();
        assertThat(clamped.promptTokens()).isZero();
        assertThat(clamped.completionTokens()).isZero();
    }

    @Test
    void streamsNonBlockingChunksWithExpectedTtftDurationAndFinalUsage() {
        LoadTestAiProperties props = new LoadTestAiProperties(120L, 180L, 4, 25L, 300, 80);
        LoadTestSimulatedChatModel model = new LoadTestSimulatedChatModel(props);

        long startedNanos = System.nanoTime();
        List<ChatResponse> chunks = model.stream(new Prompt(List.of(
            new SystemMessage("Context"),
            new UserMessage("Chính sách nghỉ phép năm?")
        ))).collectList().block();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);

        assertThat(chunks).hasSize(4);
        assertThat(elapsedMs).isGreaterThanOrEqualTo(240L);
        assertThat(chunks.get(0).getMetadata().getUsage().getTotalTokens()).isZero();

        ChatResponse last = chunks.getLast();
        assertThat(last.getMetadata().getUsage().getPromptTokens()).isEqualTo(300);
        assertThat(last.getMetadata().getUsage().getCompletionTokens()).isEqualTo(80);
        assertThat(last.getMetadata().getUsage().getTotalTokens()).isEqualTo(380);

        String combined = chunks.stream()
            .map(c -> c.getResult().getOutput().getText())
            .reduce("", String::concat);
        assertThat(combined).doesNotContain("Không tìm thấy thông tin trong tài liệu nội bộ");
    }

    @Test
    void handlesZeroDelayAndSingleChunkStreamPlusRewriteCall() {
        LoadTestSimulatedChatModel model = new LoadTestSimulatedChatModel(
            new LoadTestAiProperties(0L, 0L, 1, 0L, 100, 25)
        );

        List<ChatResponse> singleChunk = model.stream(new Prompt("Q?")).collectList().block();
        assertThat(singleChunk).hasSize(1);
        assertThat(singleChunk.getFirst().getMetadata().getUsage().getTotalTokens()).isEqualTo(125);

        ChatResponse rewriteResponse = model.call(new Prompt(List.of(
            new SystemMessage("Rewrite"),
            new UserMessage("Còn chế độ bảo hiểm thì sao?"),
            new AssistantMessage("ignored")
        )));
        assertThat(rewriteResponse.getResult().getOutput().getText()).isEqualTo("Còn chế độ bảo hiểm thì sao?");
        assertThat(rewriteResponse.getMetadata().getUsage().getPromptTokens()).isEqualTo(100);
        assertThat(rewriteResponse.getMetadata().getUsage().getCompletionTokens()).isEqualTo(25);

        ChatResponse nullPromptCall = model.call((Prompt) null);
        assertThat(nullPromptCall.getResult().getOutput().getText()).isNotBlank();

        LoadTestSimulatedChatModel delayedCallModel = new LoadTestSimulatedChatModel(
            new LoadTestAiProperties(0L, 0L, 1, 15L, 10, 5)
        );
        assertThat(delayedCallModel.call(new Prompt(List.of(new UserMessage("  "))))
            .getResult().getOutput().getText()).isNotBlank();
    }
}
