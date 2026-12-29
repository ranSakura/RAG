package io.github.ransakura.rag.retrieval.dto;

import io.github.ransakura.rag.retrieval.enums.RetrievalMode;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record RetrievalRequest(
        @NotBlank(message = "query 不能为空")
        @Size(max = 2000, message = "query 不能超过 2000 个字符")
        String query,

        @Min(value = 1, message = "topK 必须大于等于 1")
        @Max(value = 20, message = "topK 不能超过 20")
        Integer topK,

        RetrievalMode mode,

        Boolean rerank
) {
}
