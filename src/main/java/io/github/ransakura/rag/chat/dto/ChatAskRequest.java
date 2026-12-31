package io.github.ransakura.rag.chat.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record ChatAskRequest(
        @NotBlank(message = "问题不能为空")
        @Size(max = 2000, message = "问题不能超过 2000 个字符")
        String question,

        @Min(value = 1, message = "topK 必须大于等于 1")
        @Max(value = 20, message = "topK 不能超过 20")
        Integer topK,

        @Pattern(regexp = "(?i)VECTOR|HYBRID|HYBRID_RERANK",
                message = "mode 仅支持 VECTOR、HYBRID、HYBRID_RERANK")
        String mode,

        Boolean rerank
) {

    /** 默认问答入口：不指定策略时沿用服务端默认检索配置。 */
    public ChatAskRequest(String question, Integer topK) {
        this(question, topK, null, null);
    }
}
