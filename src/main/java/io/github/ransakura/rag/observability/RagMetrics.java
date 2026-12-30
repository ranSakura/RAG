package io.github.ransakura.rag.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 统一封装 RAG 关键指标，保证指标名和标签口径集中在一处。
 * 只使用有限基数标签（mode/surface/outcome/model/type），不把 traceId、query、SQL 文本放进标签。
 */
@Component
@RequiredArgsConstructor
public class RagMetrics {

    private final MeterRegistry meterRegistry;
    private final ObservabilityProperties properties;

    public void recordRetrieval(String mode, boolean rerank, boolean chat, boolean grounded,
                                String outcome, long durationNanos) {
        Timer.builder("rag.retrieval.duration")
                .description("Time spent in retrieval, including audit write")
                .tags("mode", tag(mode),
                        "rerank", Boolean.toString(rerank),
                        "surface", chat ? "chat" : "api",
                        "outcome", tag(outcome))
                .register(meterRegistry)
                .record(Duration.ofNanos(Math.max(0L, durationNanos)));
        if ("success".equals(outcome)) {
            Counter.builder("rag.retrieval.grounding")
                    .description("Retrieval grounding decisions")
                    .tags("mode", tag(mode),
                            "rerank", Boolean.toString(rerank),
                            "grounded", Boolean.toString(grounded))
                    .register(meterRegistry)
                    .increment();
        }
    }

    public void recordChat(boolean stream, String outcome, long durationNanos) {
        Timer.builder("rag.chat.duration")
                .description("Time spent from chat request entry to completion")
                .tags("stream", Boolean.toString(stream), "outcome", tag(outcome))
                .register(meterRegistry)
                .record(Duration.ofNanos(Math.max(0L, durationNanos)));
    }

    public void recordLlmSuccess(String model, Integer promptTokens, Integer completionTokens) {
        String modelTag = tag(model);
        Counter.builder("rag.llm.calls")
                .description("LLM calls by outcome")
                .tags("model", modelTag, "outcome", "success")
                .register(meterRegistry)
                .increment();
        double prompt = promptTokens == null ? 0 : Math.max(0, promptTokens);
        double completion = completionTokens == null ? 0 : Math.max(0, completionTokens);
        if (prompt > 0) {
            Counter.builder("rag.llm.tokens")
                    .description("LLM tokens by type")
                    .tags("model", modelTag, "type", "prompt")
                    .register(meterRegistry)
                    .increment(prompt);
        }
        if (completion > 0) {
            Counter.builder("rag.llm.tokens")
                    .description("LLM tokens by type")
                    .tags("model", modelTag, "type", "completion")
                    .register(meterRegistry)
                    .increment(completion);
        }
        double cost = prompt / 1_000_000d * properties.getLlmPromptCostPerMillion()
                + completion / 1_000_000d * properties.getLlmCompletionCostPerMillion();
        Counter.builder("rag.llm.cost.estimated")
                .description("Estimated LLM cost using configured per-million prices")
                .tags("model", modelTag)
                .register(meterRegistry)
                .increment(cost);
    }

    public void recordLlmFailure(String model) {
        Counter.builder("rag.llm.calls")
                .description("LLM calls by outcome")
                .tags("model", tag(model), "outcome", "failure")
                .register(meterRegistry)
                .increment();
    }

    public void recordRetrievalAuditFailure() {
        Counter.builder("rag.retrieval.audit.failures")
                .description("Retrieval audit rows that could not be written")
                .register(meterRegistry)
                .increment();
    }

    public void recordSlowQuery(String kind) {
        Counter.builder("rag.database.slow_queries")
                .description("SQL statements slower than app.observability.slow-query-threshold-ms")
                .tags("kind", tag(kind))
                .register(meterRegistry)
                .increment();
    }

    private String tag(String value) {
        if (value == null || value.isBlank()) {
            return "unknown";
        }
        String normalized = value.trim();
        return normalized.length() > 80 ? normalized.substring(0, 80) : normalized;
    }
}
