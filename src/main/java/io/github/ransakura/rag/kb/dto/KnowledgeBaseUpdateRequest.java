package io.github.ransakura.rag.kb.dto;

import io.github.ransakura.rag.kb.enums.Visibility;
import jakarta.validation.constraints.Size;

public record KnowledgeBaseUpdateRequest(
        @Size(max = 64, message = "知识库名称不能超过 64 个字符")
        String name,

        @Size(max = 512, message = "知识库描述不能超过 512 个字符")
        String description,

        Visibility visibility
) {
}
