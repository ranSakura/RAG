package io.github.ransakura.rag.document.chunk;

/**
 * 子块是实际参与检索的片段；parentContent 是命中后提供给模型的父块上下文。
 */
public record TextChunk(
        String content,
        String sectionPath,
        Integer pageNo,
        int tokenCount,
        Integer paragraphNo,
        String parentContent
) {

    /** 兼容旧调用方的构造器。 */
    public TextChunk(String content, String sectionPath, Integer pageNo, int tokenCount) {
        this(content, sectionPath, pageNo, tokenCount, null, content);
    }
}
