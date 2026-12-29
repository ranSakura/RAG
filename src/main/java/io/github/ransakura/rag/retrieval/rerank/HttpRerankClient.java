package io.github.ransakura.rag.retrieval.rerank;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.ransakura.rag.config.RerankProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.util.ArrayList;
import java.util.List;

/**
 * 通用 HTTP Rerank 客户端：POST {baseUrl}/rerank，兼容 Cohere/Jina 风格的 results[{index,relevance_score}]。
 * 仅在 app.rerank.enabled=true 且配置了 baseUrl/model 时由 RetrievalService 调用。
 */
@Slf4j
@Component
public class HttpRerankClient implements RerankClient {

    private final RerankProperties properties;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;

    public HttpRerankClient(RerankProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        if (StringUtils.hasText(properties.getBaseUrl())) {
            SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
            factory.setConnectTimeout(3000);
            factory.setReadTimeout(Math.max(1, properties.getTimeoutSeconds()) * 1000);
            this.restClient = RestClient.builder()
                    .baseUrl(properties.getBaseUrl())
                    .requestFactory(factory)
                    .build();
        } else {
            this.restClient = null;
        }
    }

    @Override
    public List<RerankResult> rerank(String query, List<String> documents, int topN) {
        if (restClient == null || !StringUtils.hasText(properties.getBaseUrl())
                || !StringUtils.hasText(properties.getModel())) {
            throw new RerankException("Rerank 服务未配置");
        }
        if (documents == null || documents.isEmpty()) {
            return List.of();
        }
        try {
            ObjectNode body = objectMapper.createObjectNode();
            body.put("model", properties.getModel());
            body.put("query", query);
            ArrayNode docs = body.putArray("documents");
            documents.forEach(docs::add);
            body.put("top_n", Math.max(1, Math.min(topN, documents.size())));

            byte[] payload = objectMapper.writeValueAsBytes(body);
            String response = restClient.post()
                    .uri("/rerank")
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .headers(headers -> {
                        if (StringUtils.hasText(properties.getApiKey())) {
                            headers.setBearerAuth(properties.getApiKey());
                        }
                    })
                    .body(payload)
                    .retrieve()
                    .body(String.class);
            return parseResults(objectMapper.readTree(response == null ? "{}" : response));
        } catch (RestClientResponseException ex) {
            log.warn("Rerank 调用失败: status={}", ex.getStatusCode());
            throw new RerankException("Rerank 服务返回错误: HTTP " + ex.getStatusCode().value());
        } catch (ResourceAccessException ex) {
            throw new RerankException("Rerank 服务连接失败", ex);
        } catch (JsonProcessingException ex) {
            throw new RerankException("Rerank 请求或响应解析失败", ex);
        }
    }

    private List<RerankResult> parseResults(JsonNode root) {
        JsonNode results = root.path("results");
        if (!results.isArray()) {
            throw new RerankException("Rerank 响应缺少 results");
        }
        List<RerankResult> parsed = new ArrayList<>();
        for (JsonNode item : results) {
            if (!item.hasNonNull("index")) {
                continue;
            }
            JsonNode scoreNode = item.hasNonNull("relevance_score") ? item.get("relevance_score") : item.get("score");
            if (scoreNode == null || !scoreNode.isNumber()) {
                continue;
            }
            parsed.add(new RerankResult(item.get("index").asInt(), scoreNode.asDouble()));
        }
        return parsed;
    }
}
