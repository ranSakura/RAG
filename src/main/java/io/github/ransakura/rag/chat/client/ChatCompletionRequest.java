package io.github.ransakura.rag.chat.client;

import java.util.List;

/**
 * 一次对话生成请求。messages 第一项为 system，其后是历史与当前用户问题。
 * sourceCount 是本次提供给你的检索来源数量（供 Mock/测试实现判断是否存在证据）。
 */
public record ChatCompletionRequest(
        List<ChatTurn> messages,
        int sourceCount
) {
}
