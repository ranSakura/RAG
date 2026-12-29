package io.github.ransakura.rag.chat.client;

/**
 * 对话生成的取消控制。客户端断开或 SSE 超时时由控制器调用 cancel()，
 * 底层 ChatClient 应中止上游 HTTP 请求并停止产出进一步事件。
 */
public interface ChatStreamControl {

    boolean isCancelled();

    void cancel();

    void onCancel(Runnable action);
}
