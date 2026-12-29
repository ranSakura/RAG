package io.github.ransakura.rag.retrieval.service;

import io.github.ransakura.rag.search.EsChunkHit;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RrfFusionTest {

    @Test
    void shouldFuseByRankNotByRawScore() {
        EsChunkHit vectorTop = hit("1:0", 10L, 0, "A", 0.9);
        EsChunkHit vectorSecond = hit("2:0", 20L, 0, "B", 0.8);
        EsChunkHit bm25Top = hit("2:0", 20L, 0, "B", 10.0);
        EsChunkHit bm25Second = hit("3:0", 30L, 0, "C", 9.0);

        List<RetrievalCandidate> fused = RrfFusion.fuse(
                List.of(vectorTop, vectorSecond),
                List.of(bm25Top, bm25Second),
                60,
                3);

        assertEquals(3, fused.size());
        assertEquals("2:0", fused.get(0).hit().id());
        assertEquals(1.0 / 62 + 1.0 / 61, fused.get(0).score(), 1e-9);
        assertEquals("1:0", fused.get(1).hit().id());
        assertEquals(1.0 / 61, fused.get(1).score(), 1e-9);
        assertEquals("3:0", fused.get(2).hit().id());
        assertEquals(1.0 / 62, fused.get(2).score(), 1e-9);
    }

    @Test
    void shouldDeduplicateWithinRankingAndMergeAcrossRankings() {
        EsChunkHit duplicateVector = hit("1:0", 10L, 0, "A", 0.99);
        EsChunkHit bm25 = hit("1:0", 10L, 0, "A", 5.0);

        List<RetrievalCandidate> fused = RrfFusion.fuse(
                List.of(duplicateVector, hit("2:0", 20L, 0, "B", 0.8)),
                List.of(bm25, hit("2:0", 20L, 0, "B", 4.0)),
                60,
                10);

        assertEquals(2, fused.size());
        assertEquals("1:0", fused.get(0).hit().id());
        assertEquals(2.0 / 61, fused.get(0).score(), 1e-9);
        assertEquals("2:0", fused.get(1).hit().id());
        assertEquals(2.0 / 62, fused.get(1).score(), 1e-9);
    }

    @Test
    void shouldRespectLimitAndHandleEmptyInput() {
        EsChunkHit a = hit("1:0", 10L, 0, "A", 0.9);
        EsChunkHit b = hit("2:0", 20L, 0, "B", 0.8);

        assertEquals(1, RrfFusion.fuse(List.of(a, b), List.of(), 60, 1).size());
        assertEquals(0, RrfFusion.fuse(List.of(), List.of(), 60, 5).size());
    }

    private EsChunkHit hit(String id, long documentId, int chunkIndex, String name, double score) {
        return new EsChunkHit(id, 1L, 1L, documentId, chunkIndex, name, "content", null, null, score);
    }
}
