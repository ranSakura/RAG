package io.github.ransakura.rag.chat.service;

import io.github.ransakura.rag.chat.dto.ChatCitation;
import io.github.ransakura.rag.retrieval.dto.RetrievalHit;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CitationParserTest {

    @Test
    void shouldKeepOnlyExistingReferencesInFirstAppearanceOrder() {
        List<RetrievalHit> hits = List.of(
                hit(1, "10:0", 10L, "手册", "第二章", 2),
                hit(2, "20:1", 20L, "报告", null, null));
        String answer = "先看第二处[2]，再看第一处[1]，重复[2]，越界[9]，格式错误[abc]。";

        List<ChatCitation> citations = CitationParser.parse(answer, hits);

        assertEquals(2, citations.size());
        assertEquals(2, citations.get(0).refNo());
        assertEquals("20:1", citations.get(0).chunkId());
        assertEquals("报告", citations.get(0).documentName());
        assertEquals(1, citations.get(1).refNo());
        assertEquals(10L, citations.get(1).documentId());
        assertEquals("第二章", citations.get(1).sectionPath());
    }

    @Test
    void shouldReturnEmptyWhenAnswerHasNoReferenceOrHitsAreEmpty() {
        assertTrue(CitationParser.parse("没有任何引用", List.of(hit(1, "10:0", 10L, "A", null, null))).isEmpty());
        assertTrue(CitationParser.parse("有引用[1]", List.of()).isEmpty());
        assertTrue(CitationParser.parse(null, List.of(hit(1, "10:0", 10L, "A", null, null))).isEmpty());
    }

    private RetrievalHit hit(int refNo, String chunkId, Long documentId, String documentName,
                             String sectionPath, Integer pageNo) {
        return new RetrievalHit(refNo, chunkId, documentId, documentName, 0, sectionPath, pageNo, "内容", 0.9);
    }
}
