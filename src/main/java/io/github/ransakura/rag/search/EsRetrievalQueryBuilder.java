package io.github.ransakura.rag.search;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 构造 kb_chunks 的 BM25 / kNN 查询。权限过滤下推到 ES：kbId 精确匹配 + 仅 READY 文档 ID 集合。
 */
@Component
@RequiredArgsConstructor
public class EsRetrievalQueryBuilder {

    private static final List<String> SOURCE_FIELDS = List.of(
            "chunkId", "kbId", "documentId", "chunkIndex", "documentName", "content",
            "parentContent", "paragraphNo", "sectionPath", "pageNo", "tokenCount");

    private final ObjectMapper objectMapper;

    public ObjectNode buildBm25Query(long kbId, List<Long> readyDocumentIds, String query, int size) {
        ObjectNode root = baseRoot(size);
        ArrayNode filters = buildFilters(kbId, readyDocumentIds);

        ObjectNode bool = root.putObject("query").putObject("bool");
        ArrayNode must = bool.putArray("must");
        ObjectNode match = must.addObject().putObject("match");
        match.putObject("content").put("query", query);
        bool.set("filter", filters);
        return root;
    }

    public ObjectNode buildKnnQuery(long kbId, List<Long> readyDocumentIds, float[] queryVector,
                                    int size, int numCandidates) {
        ObjectNode root = baseRoot(size);

        ObjectNode knn = root.putObject("knn");
        knn.put("field", "contentEmbedding");
        ArrayNode vector = knn.putArray("query_vector");
        for (float value : queryVector) {
            vector.add(value);
        }
        knn.put("k", size);
        knn.put("num_candidates", numCandidates);

        ObjectNode filter = objectMapper.createObjectNode();
        filter.putObject("bool").set("filter", buildFilters(kbId, readyDocumentIds));
        knn.set("filter", filter);
        return root;
    }

    private ObjectNode baseRoot(int size) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("size", size);
        root.put("track_total_hits", false);
        ArrayNode source = root.putArray("_source");
        SOURCE_FIELDS.forEach(source::add);
        return root;
    }

    private ArrayNode buildFilters(long kbId, List<Long> readyDocumentIds) {
        ArrayNode filters = objectMapper.createArrayNode();
        filters.addObject().putObject("term").put("kbId", kbId);
        ArrayNode ids = filters.addObject().putObject("terms").putArray("documentId");
        readyDocumentIds.forEach(ids::add);
        return filters;
    }
}
