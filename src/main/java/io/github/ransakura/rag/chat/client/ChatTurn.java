package io.github.ransakura.rag.chat.client;

public record ChatTurn(
        String role,
        String content
) {
}
