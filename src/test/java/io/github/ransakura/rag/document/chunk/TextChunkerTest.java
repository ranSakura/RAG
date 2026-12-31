package io.github.ransakura.rag.document.chunk;

import io.github.ransakura.rag.config.ChunkingProperties;
import io.github.ransakura.rag.document.parse.ParsedBlock;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TextChunkerTest {

    @Test
    void shouldCreateOverlappingChunksWhenTextHasNoBoundary() {
        TextChunker chunker = chunker(10, 3);

        List<TextChunk> chunks = chunker.chunk(List.of(new ParsedBlock("0123456789abcdef", null, null)));

        assertEquals(2, chunks.size());
        assertEquals("0123456789", chunks.get(0).content());
        assertEquals("789abcdef", chunks.get(1).content());
        assertTrue(chunks.get(1).content().startsWith("789"));
    }

    @Test
    void shouldPreferSentenceBoundaryAtEndOfChunk() {
        TextChunker chunker = chunker(8, 2);

        List<TextChunk> chunks = chunker.chunk(List.of(new ParsedBlock("第一句话。第二句话。第三句话。", null, null)));

        assertTrue(chunks.size() >= 2);
        assertEquals("第一句话。", chunks.get(0).content());
    }

    @Test
    void shouldKeepSectionPathAndPageNo() {
        TextChunker chunker = chunker(100, 10);

        List<TextChunk> chunks = chunker.chunk(List.of(
                new ParsedBlock("第一章内容。", "第一章 > 第一节", 2)));

        assertEquals(1, chunks.size());
        assertEquals("第一章 > 第一节", chunks.get(0).sectionPath());
        assertEquals(2, chunks.get(0).pageNo());
        assertEquals(6, chunks.get(0).tokenCount());
    }

    @Test
    void shouldGroupChildrenAcrossBlocksIntoSharedParent() {
        TextChunker chunker = chunker(10, 0, 30);

        List<TextChunk> chunks = chunker.chunk(List.of(
                new ParsedBlock("0123456789", "第二章", 1),
                new ParsedBlock("abcdefghij", "第三章", 2)));

        assertEquals(2, chunks.size());
        assertEquals("0123456789", chunks.get(0).content());
        assertEquals("abcdefghij", chunks.get(1).content());
        assertEquals("0123456789\n\nabcdefghij", chunks.get(0).parentContent());
        assertEquals(chunks.get(0).parentContent(), chunks.get(1).parentContent());
        assertEquals(1, chunks.get(0).pageNo());
        assertEquals(2, chunks.get(1).pageNo());
        assertEquals(1, chunks.get(0).paragraphNo());
        assertEquals(2, chunks.get(1).paragraphNo());
    }

    @Test
    void shouldEstimateTokensForChineseAndEnglish() {
        TextChunker chunker = chunker(100, 10);

        assertEquals(4, chunker.estimateTokens("你好世界"));
        assertEquals(1, chunker.estimateTokens("abcd"));
        assertEquals(1, chunker.estimateTokens("ab cd"));
        assertEquals(0, chunker.estimateTokens(""));
    }

    private TextChunker chunker(int size, int overlap) {
        ChunkingProperties properties = new ChunkingProperties();
        properties.setSize(size);
        properties.setOverlap(overlap);
        return new TextChunker(properties);
    }

    private TextChunker chunker(int size, int overlap, int parentSize) {
        ChunkingProperties properties = new ChunkingProperties();
        properties.setSize(size);
        properties.setOverlap(overlap);
        properties.setParentSize(parentSize);
        return new TextChunker(properties);
    }
}
