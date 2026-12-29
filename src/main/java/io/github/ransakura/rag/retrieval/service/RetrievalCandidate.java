package io.github.ransakura.rag.retrieval.service;

import io.github.ransakura.rag.search.EsChunkHit;

/**
 * 检索流程内部候选：score 可能是 ES 分数、RRF 融合分或 Rerank 分数。
 */
public record RetrievalCandidate(EsChunkHit hit, double score) {
}
