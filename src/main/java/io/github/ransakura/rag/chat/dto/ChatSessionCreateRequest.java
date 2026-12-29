package io.github.ransakura.rag.chat.dto;

import jakarta.validation.constraints.Size;

/**
 * 创建会话请求；title 为空时由服务端使用默认标题。
 */
public record ChatSessionCreateRequest(
        @Size(max = 255, message = "会话标题不能超过 255 个字符")
        String title
) {
}
