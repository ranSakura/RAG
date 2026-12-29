package io.github.ransakura.rag.embedding;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.ransakura.rag.config.EmbeddingProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * OpenAI 兼容的 Embedding Provider。baseUrl 应包含版本前缀，例如 https://api.openai.com/v1。
 */
@Component
@RequiredArgsConstructor
public class OpenAiEmbeddingProvider implements EmbeddingProvider {

    private final EmbeddingProperties properties;

    @Override
    public String name() {
        return "openai";
    }

    @Override
    public List<float[]> embed(List<String> texts) {
        if (properties.getBaseUrl() == null || properties.getBaseUrl().isBlank()) {
            throw new ModelProviderException("未配置 OPENAI_BASE_URL", false);
        }
        if (properties.getApiKey() == null || properties.getApiKey().isBlank()) {
            throw new ModelProviderException("未配置 OPENAI_API_KEY", false);
        }
        if (properties.getModel() == null || properties.getModel().isBlank()) {
            throw new ModelProviderException("未配置 EMBEDDING_MODEL", false);
        }
        String baseUrl = properties.getBaseUrl().trim();
        while (baseUrl.endsWith("/")) {
            baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
        }
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        int timeoutMillis = Math.max(1, properties.getTimeoutSeconds()) * 1000;
        factory.setConnectTimeout(timeoutMillis);
        factory.setReadTimeout(timeoutMillis);
        RestClient client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
        try {
            JsonNode response = client.post()
                    .uri("/embeddings")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + properties.getApiKey())
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(Map.of("model", properties.getModel(), "input", texts))
                    .retrieve()
                    .body(JsonNode.class);
            if (response == null || !response.has("data") || !response.get("data").isArray()) {
                throw new ModelProviderException("Embedding 服务返回格式异常", false);
            }
            List<float[]> vectors = new ArrayList<>(texts.size());
            for (JsonNode item : response.get("data")) {
                JsonNode embedding = item.get("embedding");
                if (embedding == null || !embedding.isArray()) {
                    throw new ModelProviderException("Embedding 服务缺少 embedding 字段", false);
                }
                float[] vector = new float[embedding.size()];
                for (int i = 0; i < embedding.size(); i++) {
                    vector[i] = (float) embedding.get(i).asDouble();
                }
                vectors.add(vector);
            }
            if (vectors.size() != texts.size()) {
                throw new ModelProviderException("Embedding 返回数量与输入不一致", false);
            }
            return vectors;
        } catch (RestClientResponseException ex) {
            int status = ex.getStatusCode().value();
            boolean retryable = status == 408 || status == 429 || status >= 500;
            throw new ModelProviderException("Embedding 服务 HTTP " + status + ": " + ex.getStatusText(),
                    ex, retryable);
        } catch (ResourceAccessException ex) {
            throw new ModelProviderException("Embedding 服务网络异常: " + ex.getMessage(), ex, true);
        }
    }
}
