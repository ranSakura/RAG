package io.github.ransakura.rag.retrieval.dto;

/**
 * 检索结果。chunkId 对外统一为 documentId:chunkIndex；refNo 从 1 开始，可直接用于回答引用。
 * content 是命中的子块，parentContent 是提供给模型或引用定位的父块上下文。
 */
public record RetrievalHit(
        int refNo,
        String chunkId,
        Long documentId,
        String documentName,
        Integer chunkIndex,
        String sectionPath,
        Integer pageNo,
        String content,
        String parentContent,
        Integer paragraphNo,
        double score
) {

    /** 兼容旧调用方（无父子切片时父块即自身内容）。 */
    public RetrievalHit(int refNo, String chunkId, Long documentId, String documentName, Integer chunkIndex,
                        String sectionPath, Integer pageNo, String content, double score) {
        this(refNo, chunkId, documentId, documentName, chunkIndex, sectionPath, pageNo, content, content, null, score);
    }
}
