package io.github.ransakura.rag.search;

/**
 * ES chunk 命中结果。id 是索引文档 _id（documentId:chunkIndex）。
 * content 是用于检索与引用的子块，parentContent 是返回给模型的父块上下文。
 */
public record EsChunkHit(String id,
                         Long chunkId,
                         Long kbId,
                         Long documentId,
                         Integer chunkIndex,
                         String documentName,
                         String content,
                         String parentContent,
                         Integer paragraphNo,
                         String sectionPath,
                         Integer pageNo,
                         double score) {

    /** 兼容旧调用方（旧索引无父子字段）。 */
    public EsChunkHit(String id, Long chunkId, Long kbId, Long documentId, Integer chunkIndex,
                      String documentName, String content, String sectionPath, Integer pageNo, double score) {
        this(id, chunkId, kbId, documentId, chunkIndex, documentName, content, content, null, sectionPath, pageNo, score);
    }
}
