package io.github.ransakura.rag.config;

import io.github.ransakura.rag.observability.ObservabilityProperties;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ConfigurationDefaultsTest {

    @Test
    void shouldUseCompleteLlmDefaultsInsteadOfLegacyTokenLimit() {
        ChatProperties properties = new ChatProperties();

        assertEquals(4096, properties.getMaxTokens());
        assertEquals(120, properties.getTimeoutSeconds());
    }

    @Test
    void shouldUseSafeRetrievalAndObservabilityDefaults() {
        RetrievalProperties retrieval = new RetrievalProperties();
        ObservabilityProperties observability = new ObservabilityProperties();

        assertEquals(0.5, retrieval.getMinRerankScore(), 1e-9);
        assertEquals(200, observability.getSlowQueryThresholdMs());
        assertEquals(0.0, observability.getLlmPromptCostPerMillion(), 1e-9);
        assertEquals(0.0, observability.getLlmCompletionCostPerMillion(), 1e-9);
    }
}
