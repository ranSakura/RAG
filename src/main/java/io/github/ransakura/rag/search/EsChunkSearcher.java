package io.github.ransakura.rag.search;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.ransakura.rag.common.error.BizException;
import io.github.ransakura.rag.common.error.ErrorCode;
import io.github.ransakura.rag.config.ElasticsearchProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.util.ArrayList;
import java.util.List;

/**
 * 只读检索客户端。BM25 与 kNN 均走 ES _search，返回原始 chunk 命中；融合与阈值判断在应用层做。
 */
@Slf4j
@Component
public class EsChunkSearcher {

    private final ElasticsearchProperties properties;
    private final EsRetrievalQueryBuilder queryBuilder;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;

    public EsChunkSearcher(ElasticsearchProperties properties,
                           EsRetrievalQueryBuilder queryBuilder,
                           ObjectMapper objectMapper) {
        this.properties = properties;
        this.queryBuilder = queryBuilder;
        this.objectMapper = objectMapper;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3000);
        factory.setReadTimeout(10000);
        this.restClient = RestClient.builder()
                .baseUrl(properties.getUrl())
                .requestFactory(factory)
                .build();
    }

    public List<EsChunkHit> searchBm25(long kbId, List<Long> readyDocumentIds, String query, int size) {
        if (readyDocumentIds.isEmpty()) {
            return List.of();
        }
        ObjectNode body = queryBuilder.buildBm25Query(kbId, readyDocumentIds, query, size);
        return execute(body);
    }

    public List<EsChunkHit> searchKnn(long kbId, List<Long> readyDocumentIds, float[] queryVector, int size) {
        if (readyDocumentIds.isEmpty()) {
            return List.of();
        }
        int numCandidates = Math.min(10000, Math.max(100, size * 5));
        ObjectNode body = queryBuilder.buildKnnQuery(kbId, readyDocumentIds, queryVector, size, numCandidates);
        return execute(body);
    }

    private List<EsChunkHit> execute(ObjectNode body) {
        try {
            String response = restClient.post()
                    .uri("/{index}/_search", properties.getIndex())
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(objectMapper.writeValueAsBytes(body))
                    .retrieve()
                    .body(String.class);
            return parseHits(objectMapper.readTree(response == null ? "{}" : response));
        } catch (RestClientResponseException ex) {
            log.warn("Elasticsearch 检索失败: status={}, body={}",
                    ex.getStatusCode(), ex.getResponseBodyAsString());
            throw new BizException(ErrorCode.RETRIEVAL_ERROR, "检索索引查询失败");
        } catch (ResourceAccessException ex) {
            log.warn("Elasticsearch 检索连接失败: {}", ex.getMessage());
            throw new BizException(ErrorCode.RETRIEVAL_ERROR, "检索索引连接失败");
        } catch (JsonProcessingException ex) {
            throw new BizException(ErrorCode.RETRIEVAL_ERROR, "检索请求或响应解析失败");
        }
    }

    private List<EsChunkHit> parseHits(JsonNode root) {
        JsonNode hitsNode = root.path("hits").path("hits");
        if (!hitsNode.isArray()) {
            return List.of();
        }
        List<EsChunkHit> hits = new ArrayList<>();
        for (JsonNode hit : hitsNode) {
            JsonNode source = hit.path("_source");
            Long documentId = longValue(source.get("documentId"));
            Integer chunkIndex = intValue(source.get("chunkIndex"));
            String id = hit.path("_id").asText(null);
            if (id == null || id.isBlank()) {
                id = documentId + ":" + chunkIndex;
            }
            hits.add(new EsChunkHit(
                    id,
                    longValue(source.get("chunkId")),
                    longValue(source.get("kbId")),
                    documentId,
                    chunkIndex,
                    textValue(source.get("documentName")),
                    textValue(source.get("content")),
                    textValue(source.get("parentContent")),
                    intValue(source.get("paragraphNo")),
                    textValue(source.get("sectionPath")),
                    intValue(source.get("pageNo")),
                    hit.path("_score").asDouble(0.0)
            ));
        }
        return hits;
    }

    private Long longValue(JsonNode node) {
        return node == null || node.isNull() ? null : node.asLong();
    }

    private Integer intValue(JsonNode node) {
        return node == null || node.isNull() ? null : node.asInt();
    }

    private String textValue(JsonNode node) {
        return node == null || node.isNull() ? null : node.asText();
    }
}
