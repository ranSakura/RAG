package io.github.ransakura.rag.chat.client;

import java.util.function.Consumer;

public interface ChatClient {

    String name();

    /**
     * 流式生成回答。每收到一段增量文本调用一次 onDelta，并在正常结束时返回汇总结果。
     * 调用方通过 control 取消请求；抛出 ModelProviderException 表示模型服务失败。
     */
    ChatCompletionResult stream(ChatCompletionRequest request,
                                ChatStreamControl control,
                                Consumer<String> onDelta);
}
