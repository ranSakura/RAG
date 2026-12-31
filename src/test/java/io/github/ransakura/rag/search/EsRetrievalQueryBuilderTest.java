package io.github.ransakura.rag.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EsRetrievalQueryBuilderTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final EsRetrievalQueryBuilder builder = new EsRetrievalQueryBuilder(objectMapper);

    @Test
    void shouldBuildBm25QueryWithKbAndReadyDocumentFilters() {
        ObjectNode query = builder.buildBm25Query(7L, List.of(1L, 2L), "秒杀系统", 5);

        assertEquals(5, query.path("size").asInt());
        assertFalse(query.path("track_total_hits").asBoolean(true));
        JsonNode bool = query.path("query").path("bool");
        assertEquals("秒杀系统",
                bool.path("must").get(0).path("match").path("content").path("query").asText());
        JsonNode filters = bool.path("filter");
        assertEquals(7L, filters.get(0).path("term").path("kbId").asLong());
        JsonNode ids = filters.get(1).path("terms").path("documentId");
        assertEquals(2, ids.size());
        assertEquals(1L, ids.get(0).asLong());
        assertEquals(2L, ids.get(1).asLong());
        assertTrue(query.path("_source").isArray());
        assertEquals(11, query.path("_source").size());
        assertTrue(query.path("_source").toString().contains("parentContent"));
        assertTrue(query.path("_source").toString().contains("paragraphNo"));
    }

    @Test
    void shouldBuildKnnQueryWithVectorAndFilters() {
        ObjectNode query = builder.buildKnnQuery(7L, List.of(1L, 2L), new float[]{0.1f, 0.2f}, 3, 20);

        JsonNode knn = query.path("knn");
        assertEquals("contentEmbedding", knn.path("field").asText());
        assertEquals(3, knn.path("k").asInt());
        assertEquals(20, knn.path("num_candidates").asInt());
        assertEquals(2, knn.path("query_vector").size());
        assertEquals(0.1, knn.path("query_vector").get(0).asDouble(), 1e-6);
        JsonNode filters = knn.path("filter").path("bool").path("filter");
        assertEquals(7L, filters.get(0).path("term").path("kbId").asLong());
        assertEquals(2, filters.get(1).path("terms").path("documentId").size());
    }
}
