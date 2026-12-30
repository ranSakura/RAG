package io.github.ransakura.rag.observability;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 可观测性相关配置。成本单价只是估算口径，默认 0，避免把某一供应商的临时价格写死。
 */
@Data
@ConfigurationProperties(prefix = "app.observability")
public class ObservabilityProperties {

    private long slowQueryThresholdMs = 200;
    private double llmPromptCostPerMillion = 0.0;
    private double llmCompletionCostPerMillion = 0.0;
}
