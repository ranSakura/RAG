package io.github.ransakura.rag.chat.stream;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.ransakura.rag.chat.dto.ChatCitation;
import io.github.ransakura.rag.chat.dto.ChatUsage;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 把 ChatService 的语义事件编码为 SSE 事件。事件顺序由 ChatService 决定：delta* → citations → done，失败时为 error。
 */
public class SseChatStreamSink implements ChatStreamSink {

    private final SseEmitter emitter;
    private final ObjectMapper objectMapper;

    public SseChatStreamSink(SseEmitter emitter, ObjectMapper objectMapper) {
        this.emitter = emitter;
        this.objectMapper = objectMapper;
    }

    @Override
    public void onDelta(String content) {
        send("delta", Map.of("content", content == null ? "" : content));
    }

    @Override
    public void onCitations(List<ChatCitation> citations) {
        send("citations", Map.of("citations", citations == null ? List.of() : citations));
    }

    @Override
    public void onDone(Long assistantMessageId, ChatUsage usage, long latencyMs) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("assistantMessageId", assistantMessageId);
        data.put("usage", usage);
        data.put("latencyMs", latencyMs);
        send("done", data);
    }

    @Override
    public void onError(int code, String message, String traceId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("code", code);
        data.put("message", message);
        data.put("traceId", traceId == null ? "" : traceId);
        send("error", data);
    }

    private void send(String eventName, Object payload) {
        try {
            String json = objectMapper.writeValueAsString(payload);
            emitter.send(SseEmitter.event().name(eventName).data(json));
        } catch (JsonProcessingException ex) {
            throw new ChatStreamSinkException("SSE 事件序列化失败", ex);
        } catch (IOException | IllegalStateException ex) {
            throw new ChatStreamSinkException("SSE 发送失败", ex);
        }
    }
}
