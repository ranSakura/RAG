package io.github.ransakura.rag.search;

/**
 * ES chunk 命中结果。id 是索引文档 _id（documentId:chunkIndex）。
 */
public record EsChunkHit(String id,
                         Long chunkId,
                         Long kbId,
                         Long documentId,
                         Integer chunkIndex,
                         String documentName,
                         String content,
                         String sectionPath,
                         Integer pageNo,
                         double score) {
}
