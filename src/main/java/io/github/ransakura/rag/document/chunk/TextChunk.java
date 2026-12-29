package io.github.ransakura.rag.document.chunk;

public record TextChunk(String content, String sectionPath, Integer pageNo, int tokenCount) {
}
