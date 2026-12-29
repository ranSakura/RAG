package io.github.ransakura.rag.chat.dto;

import java.util.List;

public record ChatAskResponse(
        Long userMessageId,
        Long assistantMessageId,
        String answer,
        List<ChatCitation> citations,
        ChatUsage usage,
        long latencyMs,
        String model
) {
}
