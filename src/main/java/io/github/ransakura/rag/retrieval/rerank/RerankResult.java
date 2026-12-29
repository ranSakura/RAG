package io.github.ransakura.rag.retrieval.rerank;

/**
 * Rerank 返回的候选下标与相关性分数；下标对应输入 documents 列表。
 */
public record RerankResult(int index, double score) {
}
