package io.github.ransakura.rag.embedding;

import io.github.ransakura.rag.config.EmbeddingProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 本地 Mock Provider：相同文本得到相同向量，并可模拟前 N 次可重试失败。
 */
@Component
@RequiredArgsConstructor
public class MockEmbeddingProvider implements EmbeddingProvider {

    private final EmbeddingProperties properties;
    private final AtomicInteger remainingFailures = new AtomicInteger(-1);

    @Override
    public String name() {
        return "mock";
    }

    @Override
    public List<float[]> embed(List<String> texts) {
        simulateFailure();
        int dimensions = properties.getDimensions();
        if (dimensions <= 0) {
            throw new ModelProviderException("embedding.dimensions 必须大于 0", false);
        }
        List<float[]> result = new ArrayList<>(texts.size());
        for (String text : texts) {
            result.add(vector(text, dimensions));
        }
        return result;
    }

    private void simulateFailure() {
        int configured = Math.max(0, properties.getMockFailureCount());
        remainingFailures.compareAndSet(-1, configured);
        while (true) {
            int current = remainingFailures.get();
            if (current <= 0) {
                return;
            }
            if (remainingFailures.compareAndSet(current, current - 1)) {
                throw new ModelProviderException("Mock embedding 模拟服务暂时不可用", true);
            }
        }
    }

    private float[] vector(String text, int dimensions) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JDK 不支持 SHA-256", ex);
        }
        digest.update("rag-mock-embedding:".getBytes(StandardCharsets.UTF_8));
        digest.update(text.getBytes(StandardCharsets.UTF_8));
        ByteBuffer seedBuffer = ByteBuffer.wrap(digest.digest());
        Random random = new Random(seedBuffer.getLong());
        double[] values = new double[dimensions];
        double norm = 0;
        for (int i = 0; i < dimensions; i++) {
            values[i] = random.nextGaussian();
            norm += values[i] * values[i];
        }
        norm = Math.sqrt(norm);
        if (norm == 0) {
            norm = 1;
        }
        float[] vector = new float[dimensions];
        for (int i = 0; i < dimensions; i++) {
            vector[i] = (float) (values[i] / norm);
        }
        return vector;
    }
}
