package io.github.ransakura.rag.embedding;

import io.github.ransakura.rag.config.EmbeddingProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 分批调用 Embedding Provider，并在网络/限流/5xx 等可重试错误上做有限重试。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EmbeddingService {

    private final EmbeddingProperties properties;
    private final List<EmbeddingProvider> providers;

    public List<float[]> embedAll(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        EmbeddingProvider provider = resolveProvider();
        int batchSize = Math.max(1, properties.getBatchSize());
        List<float[]> vectors = new ArrayList<>(texts.size());
        for (int from = 0; from < texts.size(); from += batchSize) {
            List<String> batch = texts.subList(from, Math.min(from + batchSize, texts.size()));
            List<float[]> batchVectors = embedWithRetry(provider, batch);
            validate(batchVectors, batch.size());
            vectors.addAll(batchVectors);
        }
        return vectors;
    }

    private EmbeddingProvider resolveProvider() {
        String configured = properties.getProvider() == null ? "" : properties.getProvider().trim();
        Map<String, EmbeddingProvider> byName = providers.stream()
                .collect(Collectors.toMap(EmbeddingProvider::name, Function.identity()));
        EmbeddingProvider provider = byName.get(configured);
        if (provider == null) {
            throw new ModelProviderException("不支持的 embedding provider: " + configured, false);
        }
        return provider;
    }

    private List<float[]> embedWithRetry(EmbeddingProvider provider, List<String> batch) {
        int maxRetries = Math.max(0, properties.getMaxRetries());
        int attempt = 0;
        while (true) {
            try {
                return provider.embed(batch);
            } catch (ModelProviderException ex) {
                if (!ex.isRetryable() || attempt >= maxRetries) {
                    throw ex;
                }
                attempt++;
                log.warn("Embedding 调用失败，将重试（{}/{}）：{}", attempt, maxRetries, ex.getMessage());
                sleep(properties.getRetryBackoffMs() * attempt);
            } catch (RuntimeException ex) {
                if (attempt >= maxRetries) {
                    throw new ModelProviderException("Embedding 调用异常: " + ex.getMessage(), ex, true);
                }
                attempt++;
                log.warn("Embedding 调用异常，将重试（{}/{}）：{}", attempt, maxRetries, ex.getMessage());
                sleep(properties.getRetryBackoffMs() * attempt);
            }
        }
    }

    private void validate(List<float[]> vectors, int expectedCount) {
        if (vectors == null || vectors.size() != expectedCount) {
            throw new ModelProviderException("Embedding 返回数量与输入不一致", false);
        }
        int dimensions = properties.getDimensions();
        if (dimensions <= 0) {
            throw new ModelProviderException("embedding.dimensions 必须大于 0", false);
        }
        for (float[] vector : vectors) {
            if (vector == null || vector.length != dimensions) {
                throw new ModelProviderException(
                        "Embedding 维度不匹配，期望 " + dimensions + "，实际 " + (vector == null ? 0 : vector.length),
                        false);
            }
        }
    }

    private void sleep(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ModelProviderException("Embedding 重试等待被中断", ex, true);
        }
    }
}
