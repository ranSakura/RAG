package io.github.ransakura.rag.observability;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class RagMetricsTest {

    private SimpleMeterRegistry registry;
    private ObservabilityProperties properties;
    private RagMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        properties = new ObservabilityProperties();
        metrics = new RagMetrics(registry, properties);
    }

    @Test
    void shouldRecordRetrievalTimerAndGroundingDecision() {
        metrics.recordRetrieval("HYBRID", true, true, true, "success", 2_000_000L);

        assertEquals(1L, registry.get("rag.retrieval.duration")
                .tags("mode", "HYBRID", "rerank", "true", "surface", "chat", "outcome", "success")
                .timer().count());
        assertEquals(1.0, registry.get("rag.retrieval.grounding")
                .tags("mode", "HYBRID", "rerank", "true", "grounded", "true")
                .counter().count());
    }

    @Test
    void shouldNotCreateGroundingCounterForFailedRetrieval() {
        metrics.recordRetrieval("VECTOR", false, false, true, "error", 1_000_000L);

        assertNull(registry.find("rag.retrieval.grounding").counter());
        assertEquals(1L, registry.get("rag.retrieval.duration")
                .tags("mode", "VECTOR", "rerank", "false", "surface", "api", "outcome", "error")
                .timer().count());
    }

    @Test
    void shouldRecordChatOutcome() {
        metrics.recordChat(true, "cancelled", 500_000L);

        assertEquals(1L, registry.get("rag.chat.duration")
                .tags("stream", "true", "outcome", "cancelled")
                .timer().count());
    }

    @Test
    void shouldRecordLlmTokensAndEstimatedCost() {
        properties.setLlmPromptCostPerMillion(2.0);
        properties.setLlmCompletionCostPerMillion(4.0);

        metrics.recordLlmSuccess("deepseek-flash", 1_000, 500);
        metrics.recordLlmSuccess("deepseek-flash", null, null);
        metrics.recordLlmFailure("deepseek-flash");

        assertEquals(2.0, registry.get("rag.llm.calls")
                .tags("model", "deepseek-flash", "outcome", "success").counter().count());
        assertEquals(1.0, registry.get("rag.llm.calls")
                .tags("model", "deepseek-flash", "outcome", "failure").counter().count());
        assertEquals(1_000.0, registry.get("rag.llm.tokens")
                .tags("model", "deepseek-flash", "type", "prompt").counter().count());
        assertEquals(500.0, registry.get("rag.llm.tokens")
                .tags("model", "deepseek-flash", "type", "completion").counter().count());
        assertEquals(0.004, registry.get("rag.llm.cost.estimated")
                .tag("model", "deepseek-flash").counter().count(), 1e-9);
    }

    @Test
    void shouldRecordOperationalFailureCounters() {
        metrics.recordRetrievalAuditFailure();
        metrics.recordSlowQuery("query");
        metrics.recordSlowQuery("update");

        assertEquals(1.0, registry.get("rag.retrieval.audit.failures").counter().count());
        assertEquals(1.0, registry.get("rag.database.slow_queries").tag("kind", "query").counter().count());
        assertEquals(1.0, registry.get("rag.database.slow_queries").tag("kind", "update").counter().count());
    }
}
