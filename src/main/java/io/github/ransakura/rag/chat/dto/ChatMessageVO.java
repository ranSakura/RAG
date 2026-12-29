package io.github.ransakura.rag.chat.dto;

import io.github.ransakura.rag.common.util.TimeUtils;

import java.time.OffsetDateTime;
import java.util.List;

public record ChatMessageVO(
        Long id,
        String role,
        String content,
        List<ChatCitation> citations,
        Integer promptTokens,
        Integer completionTokens,
        String model,
        Integer latencyMs,
        OffsetDateTime createdAt
) {

    public static ChatMessageVO of(io.github.ransakura.rag.chat.entity.ChatMessage message,
                                   List<ChatCitation> citations) {
        return new ChatMessageVO(
                message.getId(),
                message.getRole(),
                message.getContent(),
                citations == null ? List.of() : citations,
                message.getPromptTokens(),
                message.getCompletionTokens(),
                message.getModel(),
                message.getLatencyMs(),
                TimeUtils.toOffset(message.getCreatedAt())
        );
    }
}
