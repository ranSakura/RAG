package io.github.ransakura.rag.embedding;

import io.github.ransakura.rag.config.EmbeddingProperties;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EmbeddingServiceTest {

    @Test
    void shouldRetryRetryableFailureAndReturnDeterministicVectors() {
        EmbeddingProperties properties = properties(1);
        MockEmbeddingProvider provider = new MockEmbeddingProvider(properties);
        EmbeddingService service = new EmbeddingService(properties, List.of(provider));

        List<float[]> first = service.embedAll(List.of("alpha", "beta", "gamma"));
        List<float[]> second = service.embedAll(List.of("alpha", "beta", "gamma"));

        assertEquals(3, first.size());
        assertEquals(4, first.get(0).length);
        assertArrayEquals(first.get(0), second.get(0));
        assertArrayEquals(first.get(2), second.get(2));
    }

    @Test
    void shouldFailAfterRetryBudgetExhausted() {
        EmbeddingProperties properties = properties(3);
        properties.setMaxRetries(1);
        MockEmbeddingProvider provider = new MockEmbeddingProvider(properties);
        EmbeddingService service = new EmbeddingService(properties, List.of(provider));

        ModelProviderException ex = assertThrows(ModelProviderException.class,
                () -> service.embedAll(List.of("alpha")));

        assertTrue(ex.isRetryable());
    }

    @Test
    void shouldUseMockProviderByDefault() {
        EmbeddingProperties properties = properties(0);
        EmbeddingService service = new EmbeddingService(properties, List.of(new MockEmbeddingProvider(properties)));

        List<float[]> vectors = service.embedAll(List.of("hello"));

        assertEquals(1, vectors.size());
        assertEquals(4, vectors.get(0).length);
    }

    private EmbeddingProperties properties(int failureCount) {
        EmbeddingProperties properties = new EmbeddingProperties();
        properties.setProvider("mock");
        properties.setDimensions(4);
        properties.setBatchSize(2);
        properties.setMaxRetries(2);
        properties.setRetryBackoffMs(0);
        properties.setMockFailureCount(failureCount);
        return properties;
    }
}
