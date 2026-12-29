package io.github.ransakura.rag.chat.stream;

/**
 * SSE 发送失败（通常是客户端已断开）。调用方据此取消上游模型请求，不再继续产出事件。
 */
public class ChatStreamSinkException extends RuntimeException {

    public ChatStreamSinkException(String message, Throwable cause) {
        super(message, cause);
    }
}
