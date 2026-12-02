package com.documind.infrastructure.ai;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Non-blocking reactive {@link ChatModel} used under the {@code loadtest} profile to simulate
 * realistic LLM TTFT + streaming latency without calling external Groq/Gemini Free Tier APIs.
 */
public class LoadTestSimulatedChatModel implements ChatModel {

    private static final List<String> GROUNDED_CHUNKS = List.of(
        "Theo tài liệu nội bộ được cung cấp, ",
        "chính sách và quy trình vận hành ",
        "đã quy định rõ ràng phạm vi áp dụng, ",
        "trách nhiệm phê duyệt theo từng cấp, ",
        "thời hạn xử lý tiêu chuẩn, ",
        "yêu cầu kiểm soát quyền truy cập ",
        "và cơ chế lưu trữ đối soát định kỳ ",
        "nhằm đảm bảo tuân thủ toàn hệ thống."
    );

    private final LoadTestAiProperties properties;

    public LoadTestSimulatedChatModel(LoadTestAiProperties properties) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        if (properties.rewriteDelayMs() > 0L) {
            try {
                Thread.sleep(properties.rewriteDelayMs());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
        String reply = extractLastUserMessage(prompt);
        return new ChatResponse(
            List.of(new Generation(new AssistantMessage(reply))),
            buildUsageMetadata()
        );
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        int totalChunks = properties.chunkCount();
        long ttftDelayMs = properties.ttftDelayMs();
        long interChunkDelayMs = totalChunks > 1
            ? properties.streamDurationMs() / (totalChunks - 1)
            : 0L;

        return Flux.range(0, totalChunks)
            .concatMap(index -> {
                long delayMs = index == 0 ? ttftDelayMs : interChunkDelayMs;
                ChatResponse chunk = buildChunkResponse(index, totalChunks);
                return delayMs > 0L
                    ? Mono.delay(Duration.ofMillis(delayMs)).thenReturn(chunk)
                    : Mono.just(chunk);
            });
    }

    private ChatResponse buildChunkResponse(int index, int totalChunks) {
        String text = GROUNDED_CHUNKS.get(index % GROUNDED_CHUNKS.size());
        List<Generation> generations = List.of(new Generation(new AssistantMessage(text)));
        if (index == totalChunks - 1) {
            return new ChatResponse(generations, buildUsageMetadata());
        }
        return new ChatResponse(generations);
    }

    private ChatResponseMetadata buildUsageMetadata() {
        int promptTokens = properties.promptTokens();
        int completionTokens = properties.completionTokens();
        return ChatResponseMetadata.builder()
            .usage(new DefaultUsage(promptTokens, completionTokens, promptTokens + completionTokens))
            .build();
    }

    private static String extractLastUserMessage(Prompt prompt) {
        if (prompt == null) {
            return "Tổng hợp quy định nội bộ.";
        }
        return prompt.getInstructions().stream()
            .filter(msg -> msg.getMessageType() == MessageType.USER)
            .map(Message::getText)
            .filter(text -> text != null && !text.isBlank())
            .reduce((first, second) -> second)
            .orElse("Tổng hợp quy định nội bộ.");
    }
}
