package io.github.ransakura.rag.chat.stream;

import io.github.ransakura.rag.chat.dto.ChatCitation;
import io.github.ransakura.rag.chat.dto.ChatUsage;

import java.util.List;

public interface ChatStreamSink {

    void onDelta(String content);

    void onCitations(List<ChatCitation> citations);

    void onDone(Long assistantMessageId, ChatUsage usage, long latencyMs);

    void onError(int code, String message, String traceId);
}
