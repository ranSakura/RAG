package io.github.ransakura.rag.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.ransakura.rag.config.ElasticsearchProperties;
import io.github.ransakura.rag.config.EmbeddingProperties;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;

class EsChunkIndexerMappingTest {

    @Test
    void shouldUseIkAnalyzerForChineseTextFields() throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        EsChunkIndexer indexer = new EsChunkIndexer(
                new ElasticsearchProperties(),
                new EmbeddingProperties(),
                objectMapper);

        Method buildMapping = EsChunkIndexer.class.getDeclaredMethod("buildMapping");
        buildMapping.setAccessible(true);
        JsonNode mapping = objectMapper.readTree((String) buildMapping.invoke(indexer));
        JsonNode properties = mapping.path("mappings").path("properties");

        for (String field : new String[]{"documentName", "content"}) {
            JsonNode definition = properties.path(field);
            assertEquals("ik_max_word", definition.path("analyzer").asText(), field + " analyzer");
            assertEquals("ik_smart", definition.path("search_analyzer").asText(), field + " search_analyzer");
        }
    }
}
