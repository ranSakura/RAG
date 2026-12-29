package io.github.ransakura.rag.retrieval.service;

import io.github.ransakura.rag.retrieval.dto.RetrievalResponse;

/**
 * 检索内部结果，额外记录供 Chat 判断“是否有足够依据”的指标；不直接暴露给 HTTP 响应。
 */
public record RetrievalOutcome(RetrievalResponse response,
                               boolean grounded,
                               double topVectorScore,
                               int bm25HitCount) {
}
