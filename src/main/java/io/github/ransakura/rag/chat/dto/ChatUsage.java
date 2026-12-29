package io.github.ransakura.rag.chat.dto;

public record ChatUsage(
        Integer promptTokens,
        Integer completionTokens
) {

    public static ChatUsage zero() {
        return new ChatUsage(0, 0);
    }
}
