package io.github.ransakura.rag.chat.client;

public record ChatCompletionResult(
        String content,
        Integer promptTokens,
        Integer completionTokens,
        String model
) {
}
