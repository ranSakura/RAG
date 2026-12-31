package io.github.ransakura.rag.search;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.ransakura.rag.common.error.BizException;
import io.github.ransakura.rag.common.error.ErrorCode;
import io.github.ransakura.rag.config.ElasticsearchProperties;
import io.github.ransakura.rag.config.EmbeddingProperties;
import io.github.ransakura.rag.document.entity.Chunk;
import io.github.ransakura.rag.document.entity.Document;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * 基于 Elasticsearch REST API 的最小索引器：单索引 kb_chunks，文本字段 + dense_vector。
 * 不引入额外向量库，把所有 chunk 写入同一个索引，方便后续 BM25 + kNN 混合检索。
 */
@Slf4j
@Component
public class EsChunkIndexer {

    private static final MediaType NDJSON = MediaType.parseMediaType("application/x-ndjson");

    private final ElasticsearchProperties properties;
    private final EmbeddingProperties embeddingProperties;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;

    public EsChunkIndexer(ElasticsearchProperties properties,
                          EmbeddingProperties embeddingProperties,
                          ObjectMapper objectMapper) {
        this.properties = properties;
        this.embeddingProperties = embeddingProperties;
        this.objectMapper = objectMapper;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3000);
        factory.setReadTimeout(30000);
        this.restClient = RestClient.builder()
                .baseUrl(properties.getUrl())
                .requestFactory(factory)
                .build();
    }

    public void indexChunks(Document document, List<Chunk> chunks, List<float[]> vectors) {
        if (chunks.size() != vectors.size()) {
            throw new BizException(ErrorCode.DOCUMENT_PROCESS_FAILED, "向量数量与 chunk 数量不一致");
        }
        ensureIndex();
        if (chunks.isEmpty()) {
            return;
        }
        StringBuilder bulk = new StringBuilder();
        try {
            for (int i = 0; i < chunks.size(); i++) {
                Chunk chunk = chunks.get(i);
                ObjectNode action = objectMapper.createObjectNode();
                action.putObject("index")
                        .put("_id", chunkBodyId(document.getId(), chunk.getChunkIndex()));
                bulk.append(action).append('\n');
                bulk.append(buildChunkBody(document, chunk, vectors.get(i))).append('\n');
            }
        } catch (JsonProcessingException ex) {
            throw new BizException(ErrorCode.DOCUMENT_PROCESS_FAILED, "序列化 ES 文档失败");
        }
        try {
            String bulkBody = bulk.toString();
            String response = restClient.post()
                    .uri("/{index}/_bulk?refresh=true", properties.getIndex())
                    .contentType(NDJSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(bulkBody.getBytes(StandardCharsets.UTF_8))
                    .retrieve()
                    .body(String.class);
            JsonNode root = objectMapper.readTree(response == null ? "{}" : response);
            if (root.path("errors").asBoolean(false)) {
                log.error("ES 批量索引部分失败: {}", summarizeBulkErrors(root));
                throw new BizException(ErrorCode.DOCUMENT_PROCESS_FAILED, "Elasticsearch 批量索引存在失败项");
            }
        } catch (RestClientResponseException ex) {
            log.error("ES 批量索引返回错误: status={}, body={}", ex.getStatusCode(), ex.getResponseBodyAsString());
            throw new BizException(ErrorCode.DOCUMENT_PROCESS_FAILED, "Elasticsearch 批量索引失败");
        } catch (ResourceAccessException ex) {
            throw new BizException(ErrorCode.DOCUMENT_PROCESS_FAILED, "Elasticsearch 连接失败");
        } catch (JsonProcessingException ex) {
            throw new BizException(ErrorCode.DOCUMENT_PROCESS_FAILED, "Elasticsearch 返回无法解析");
        }
    }

    private String summarizeBulkErrors(JsonNode root) {
        JsonNode items = root.path("items");
        if (!items.isArray()) {
            return "无 items 详情";
        }
        StringBuilder details = new StringBuilder();
        int shown = 0;
        for (JsonNode item : items) {
            JsonNode action = item.path("index");
            JsonNode error = action.path("error");
            if (error.isMissingNode() || error.isNull()) {
                continue;
            }
            if (shown > 0) {
                details.append("; ");
            }
            details.append("id=").append(action.path("_id").asText())
                    .append(", type=").append(error.path("type").asText())
                    .append(", reason=").append(error.path("reason").asText());
            shown++;
            if (shown >= 3) {
                break;
            }
        }
        return shown == 0 ? "errors=true 但未找到 index.error" : details.toString();
    }

    public void deleteByDocument(Long documentId) {
        if (!indexExists()) {
            return;
        }
        try {
            String body = objectMapper.writeValueAsString(
                    Map.of("query", Map.of("term", Map.of("documentId", documentId))));
            restClient.post()
                    .uri("/{index}/_delete_by_query?refresh=true&conflicts=proceed", properties.getIndex())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .toBodilessEntity();
        } catch (RestClientResponseException ex) {
            log.error("ES 删除文档 chunk 失败: status={}, body={}", ex.getStatusCode(), ex.getResponseBodyAsString());
            throw new BizException(ErrorCode.DOCUMENT_PROCESS_FAILED, "Elasticsearch 删除索引数据失败");
        } catch (ResourceAccessException ex) {
            throw new BizException(ErrorCode.DOCUMENT_PROCESS_FAILED, "Elasticsearch 连接失败");
        } catch (JsonProcessingException ex) {
            throw new BizException(ErrorCode.DOCUMENT_PROCESS_FAILED, "构造 ES 删除请求失败");
        }
    }

    /**
     * 幂等创建索引；供启动初始化和首次写入调用。
     */
    public void ensureIndex() {
        if (indexExists()) {
            return;
        }
        synchronized (this) {
            if (indexExists()) {
                return;
            }
            try {
                restClient.put()
                        .uri("/{index}", properties.getIndex())
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(buildMapping())
                        .retrieve()
                        .toBodilessEntity();
                log.info("已创建 Elasticsearch 索引: {}", properties.getIndex());
            } catch (RestClientResponseException ex) {
                log.error("创建 ES 索引失败: status={}, body={}", ex.getStatusCode(), ex.getResponseBodyAsString());
                throw new BizException(ErrorCode.DOCUMENT_PROCESS_FAILED, "创建 Elasticsearch 索引失败");
            } catch (ResourceAccessException ex) {
                throw new BizException(ErrorCode.DOCUMENT_PROCESS_FAILED, "Elasticsearch 连接失败");
            }
        }
    }

    private boolean indexExists() {
        try {
            ResponseEntity<Void> response = restClient.head()
                    .uri("/{index}", properties.getIndex())
                    .retrieve()
                    .toBodilessEntity();
            return response.getStatusCode().is2xxSuccessful();
        } catch (RestClientResponseException ex) {
            if (ex.getStatusCode().value() == 404) {
                return false;
            }
            log.error("查询 ES 索引失败: status={}", ex.getStatusCode());
            throw new BizException(ErrorCode.DOCUMENT_PROCESS_FAILED, "Elasticsearch 索引检查失败");
        } catch (ResourceAccessException ex) {
            throw new BizException(ErrorCode.DOCUMENT_PROCESS_FAILED, "Elasticsearch 连接失败");
        }
    }

    private String buildMapping() {
        ObjectNode root = objectMapper.createObjectNode();
        ObjectNode mappings = root.putObject("mappings");
        mappings.put("dynamic", false);
        ObjectNode propertiesNode = mappings.putObject("properties");
        propertiesNode.putObject("chunkId").put("type", "long");
        propertiesNode.putObject("kbId").put("type", "long");
        propertiesNode.putObject("documentId").put("type", "long");
        propertiesNode.putObject("chunkIndex").put("type", "integer");
        // Defaults require the analysis-ik plugin (version must match the Elasticsearch cluster):
        // index with fine-grained tokens for recall; search with coarse-grained tokens for precision.
        // app.elasticsearch.index-analyzer / search-analyzer can override them (e.g. cjk in ITs
        // where the stock Elasticsearch image has no IK plugin installed).
        String indexAnalyzer = properties.getIndexAnalyzer();
        String searchAnalyzer = properties.getSearchAnalyzer();
        propertiesNode.putObject("documentName").put("type", "text")
                .put("analyzer", indexAnalyzer).put("search_analyzer", searchAnalyzer);
        propertiesNode.putObject("content").put("type", "text")
                .put("analyzer", indexAnalyzer).put("search_analyzer", searchAnalyzer);
        propertiesNode.putObject("contentEmbedding")
                .put("type", "dense_vector")
                .put("dims", embeddingProperties.getDimensions())
                .put("index", true)
                .put("similarity", "cosine");
        propertiesNode.putObject("parentContent").put("type", "text").put("index", false);
        propertiesNode.putObject("paragraphNo").put("type", "integer");
        propertiesNode.putObject("sectionPath").put("type", "keyword");
        propertiesNode.putObject("pageNo").put("type", "integer");
        propertiesNode.putObject("tokenCount").put("type", "integer");
        try {
            return objectMapper.writeValueAsString(root);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("构建 ES 映射失败", ex);
        }
    }

    private String buildChunkBody(Document document, Chunk chunk, float[] vector) throws JsonProcessingException {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("chunkId", chunk.getId());
        body.put("kbId", chunk.getKbId());
        body.put("documentId", chunk.getDocumentId());
        body.put("chunkIndex", chunk.getChunkIndex());
        body.put("documentName", document.getFileName());
        body.put("content", chunk.getContent());
        body.put("parentContent", chunk.getParentContent());
        body.put("paragraphNo", chunk.getParagraphNo());
        ArrayNode embedding = body.putArray("contentEmbedding");
        for (float value : vector) {
            embedding.add(value);
        }
        body.put("sectionPath", chunk.getSectionPath());
        body.put("pageNo", chunk.getPageNo());
        body.put("tokenCount", chunk.getTokenCount());
        return objectMapper.writeValueAsString(body);
    }

    private String chunkBodyId(Long documentId, Integer chunkIndex) {
        return documentId + ":" + chunkIndex;
    }
}
