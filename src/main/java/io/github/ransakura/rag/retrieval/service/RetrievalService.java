package io.github.ransakura.rag.retrieval.service;

import io.github.ransakura.rag.common.error.BizException;
import io.github.ransakura.rag.common.error.ErrorCode;
import io.github.ransakura.rag.common.trace.TraceContext;
import io.github.ransakura.rag.config.RerankProperties;
import io.github.ransakura.rag.config.RetrievalProperties;
import io.github.ransakura.rag.document.mapper.DocumentMapper;
import io.github.ransakura.rag.embedding.EmbeddingService;
import io.github.ransakura.rag.embedding.ModelProviderException;
import io.github.ransakura.rag.kb.service.KnowledgeBaseService;
import io.github.ransakura.rag.observability.RagMetrics;
import io.github.ransakura.rag.retrieval.dto.RetrievalHit;
import io.github.ransakura.rag.retrieval.dto.RetrievalRequest;
import io.github.ransakura.rag.retrieval.dto.RetrievalResponse;
import io.github.ransakura.rag.retrieval.entity.RetrievalLog;
import io.github.ransakura.rag.retrieval.enums.RetrievalMode;
import io.github.ransakura.rag.retrieval.mapper.RetrievalLogMapper;
import io.github.ransakura.rag.retrieval.rerank.RerankClient;
import io.github.ransakura.rag.retrieval.rerank.RerankException;
import io.github.ransakura.rag.retrieval.rerank.RerankResult;
import io.github.ransakura.rag.search.EsChunkHit;
import io.github.ransakura.rag.search.EsChunkSearcher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 检索主流程：权限校验 → 读取 READY 文档 → 生成查询向量 → BM25/kNN 召回 → RRF → 可选 Rerank。
 * 返回原始命中与“是否有足够依据”的内部标记，问答场景据此决定是否调用 LLM。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RetrievalService {

    private final KnowledgeBaseService knowledgeBaseService;
    private final DocumentMapper documentMapper;
    private final EmbeddingService embeddingService;
    private final EsChunkSearcher esChunkSearcher;
    private final RetrievalProperties retrievalProperties;
    private final RerankProperties rerankProperties;
    private final RerankClient rerankClient;
    private final RetrievalLogMapper retrievalLogMapper;
    private final RagMetrics ragMetrics;

    public RetrievalResponse retrieve(Long kbId, Long userId, RetrievalRequest request) {
        return doRetrieve(kbId, userId, request, null, false).response();
    }

    public RetrievalOutcome retrieveForChat(Long kbId, Long userId, String question, int topK) {
        return retrieveForChat(kbId, userId, null, question, topK);
    }

    public RetrievalOutcome retrieveForChat(Long kbId, Long userId, Long sessionId, String question, int topK) {
        RetrievalRequest request = new RetrievalRequest(question, topK, RetrievalMode.HYBRID, null);
        return doRetrieve(kbId, userId, request, sessionId, true);
    }

    /** 问答入口可显式选择向量/混合检索以及是否重排，用于前端切换和评测对比。 */
    public RetrievalOutcome retrieveForChat(Long kbId, Long userId, Long sessionId, String question, int topK,
                                           RetrievalMode mode, Boolean rerank) {
        RetrievalRequest request = new RetrievalRequest(question, topK, mode, rerank);
        return doRetrieve(kbId, userId, request, sessionId, true);
    }

    private RetrievalOutcome doRetrieve(Long kbId, Long userId, RetrievalRequest request,
                                        Long sessionId, boolean forChat) {
        long startedAt = System.nanoTime();
        String query = request == null || request.query() == null ? "" : request.query().trim();
        if (query.isEmpty()) {
            throw new BizException(ErrorCode.PARAM_ERROR, "query 不能为空");
        }
        if (query.length() > 2000) {
            throw new BizException(ErrorCode.PARAM_ERROR, "query 不能超过 2000 个字符");
        }
        int maxTopK = Math.max(1, Math.min(20, retrievalProperties.getMaxTopK()));
        int topK = request.topK() == null ? retrievalProperties.getDefaultTopK() : request.topK();
        if (topK < 1 || topK > maxTopK) {
            throw new BizException(ErrorCode.PARAM_ERROR, "topK 必须在 1 到 " + maxTopK + " 之间");
        }
        RetrievalMode mode = request.mode() == null ? RetrievalMode.HYBRID : request.mode();
        boolean rerankConfigured = rerankProperties.isEnabled();
        boolean rerank = request.rerank() == null ? rerankConfigured : request.rerank();
        if (rerank && !rerankConfigured) {
            throw new BizException(ErrorCode.MODEL_PROVIDER_ERROR, "Rerank 服务未启用");
        }

        long metricStartedAt = System.nanoTime();
        String metricOutcome = "error";
        boolean groundedResult = false;
        try {
            knowledgeBaseService.requireReadableForRetrieval(kbId, userId);
            List<Long> readyIds = selectReadyDocumentIds(kbId);
            if (readyIds.isEmpty()) {
                RetrievalResponse response = new RetrievalResponse(query, mode.name(), elapsedMillis(startedAt),
                        false, List.of());
                writeRetrievalLog(kbId, userId, sessionId, query, mode, rerank, topK, 0, response.latencyMs());
                metricOutcome = "success";
                return new RetrievalOutcome(response, false, 0.0, 0);
            }

            float[] queryVector = embedQuery(query);
            int candidateSize = Math.max(topK, Math.max(1, retrievalProperties.getCandidateSize()));
            List<EsChunkHit> vectorHits = List.of();
            List<EsChunkHit> bm25Hits = List.of();
            List<RetrievalCandidate> candidates;

            if (mode == RetrievalMode.VECTOR) {
                vectorHits = esChunkSearcher.searchKnn(kbId, readyIds, queryVector, candidateSize);
                candidates = vectorHits.stream()
                        .sorted(Comparator.comparingDouble(EsChunkHit::score).reversed())
                        .map(hit -> new RetrievalCandidate(hit, hit.score()))
                        .collect(Collectors.toCollection(ArrayList::new));
            } else {
                bm25Hits = esChunkSearcher.searchBm25(kbId, readyIds, query, candidateSize);
                vectorHits = esChunkSearcher.searchKnn(kbId, readyIds, queryVector, candidateSize);
                candidates = RrfFusion.fuse(vectorHits, bm25Hits,
                        retrievalProperties.getRrfK(), candidateSize);
            }

            double topVectorScore = vectorHits.stream().mapToDouble(EsChunkHit::score).max().orElse(0.0);
            boolean hasRerank = rerank && !candidates.isEmpty();
            boolean isGrounded;
            if (hasRerank) {
                candidates = applyRerank(query, candidates, topK);
                double topRerankScore = candidates.stream().mapToDouble(RetrievalCandidate::score).max().orElse(0.0);
                isGrounded = topRerankScore >= retrievalProperties.getMinRerankScore();
            } else {
                // 无 Rerank 时沿用：VECTOR 看向量阈值，HYBRID 看 BM25 是否命中或向量阈值。
                isGrounded = !candidates.isEmpty() && grounded(mode, bm25Hits, topVectorScore);
            }

            List<RetrievalHit> hits = new ArrayList<>();
            int limit = Math.min(topK, candidates.size());
            for (int i = 0; i < limit; i++) {
                RetrievalCandidate candidate = candidates.get(i);
                hits.add(toRetrievalHit(i + 1, candidate.hit(), candidate.score()));
            }
            RetrievalResponse response = new RetrievalResponse(query, mode.name(), elapsedMillis(startedAt),
                    isGrounded, hits);
            writeRetrievalLog(kbId, userId, sessionId, query, mode, rerank, topK, hits.size(), response.latencyMs());
            log.info("检索完成 kbId={}, userId={}, mode={}, rerank={}, grounded={}, hits={}, topVectorScore={}, latencyMs={}",
                    kbId, userId, mode, hasRerank, isGrounded, hits.size(), topVectorScore, response.latencyMs());
            metricOutcome = "success";
            groundedResult = isGrounded;
            return new RetrievalOutcome(response, isGrounded, topVectorScore, bm25Hits.size());
        } finally {
            ragMetrics.recordRetrieval(mode.name(), rerank, forChat, groundedResult, metricOutcome,
                    System.nanoTime() - metricStartedAt);
        }
    }

    private void writeRetrievalLog(Long kbId, Long userId, Long sessionId, String queryText,
                                   RetrievalMode mode, boolean rerank, int topK, int hitCount, long latencyMs) {
        try {
            RetrievalLog entry = new RetrievalLog();
            entry.setTraceId(TraceContext.currentTraceId());
            entry.setKbId(kbId);
            entry.setUserId(userId);
            entry.setSessionId(sessionId);
            entry.setQueryText(queryText);
            entry.setMode(mode.name());
            entry.setRerank(rerank);
            entry.setTopK(topK);
            entry.setLatencyMs((int) Math.min(Integer.MAX_VALUE, Math.max(0L, latencyMs)));
            entry.setHitCount(hitCount);
            retrievalLogMapper.insert(entry);
        } catch (RuntimeException ex) {
            ragMetrics.recordRetrievalAuditFailure();
            log.warn("写入检索审计日志失败: kbId={}, userId={}, traceId={}", kbId, userId,
                    TraceContext.currentTraceId(), ex);
        }
    }

    private boolean grounded(RetrievalMode mode, List<EsChunkHit> bm25Hits, double topVectorScore) {
        if (mode == RetrievalMode.VECTOR) {
            return topVectorScore >= retrievalProperties.getMinVectorScore();
        }
        return !bm25Hits.isEmpty() || topVectorScore >= retrievalProperties.getMinVectorScore();
    }

    private List<Long> selectReadyDocumentIds(Long kbId) {
        List<Long> ids = documentMapper.selectReadyDocumentIds(kbId);
        return ids == null ? List.of() : ids;
    }

    private float[] embedQuery(String query) {
        try {
            List<float[]> vectors = embeddingService.embedAll(List.of(query));
            if (vectors == null || vectors.isEmpty()) {
                throw new BizException(ErrorCode.MODEL_PROVIDER_ERROR, "查询向量生成失败");
            }
            return vectors.get(0);
        } catch (ModelProviderException ex) {
            log.warn("查询向量生成失败: {}", ex.getMessage());
            throw new BizException(ErrorCode.MODEL_PROVIDER_ERROR, "查询向量生成失败");
        }
    }

    private List<RetrievalCandidate> applyRerank(String query, List<RetrievalCandidate> candidates, int topK) {
        List<String> documents = candidates.stream().map(candidate -> candidate.hit().content()).toList();
        List<RerankResult> results;
        try {
            results = rerankClient.rerank(query, documents, Math.min(topK, documents.size()));
        } catch (RerankException ex) {
            log.warn("Rerank 调用失败: {}", ex.getMessage());
            throw new BizException(ErrorCode.MODEL_PROVIDER_ERROR, "Rerank 服务调用失败");
        }
        if (results == null || results.isEmpty()) {
            throw new BizException(ErrorCode.MODEL_PROVIDER_ERROR, "Rerank 服务未返回有效结果");
        }
        List<RetrievalCandidate> reranked = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        for (RerankResult result : results) {
            if (result == null || result.index() < 0 || result.index() >= candidates.size()
                    || !seen.add(result.index())) {
                continue;
            }
            RetrievalCandidate original = candidates.get(result.index());
            reranked.add(new RetrievalCandidate(original.hit(), result.score()));
        }
        if (reranked.isEmpty()) {
            throw new BizException(ErrorCode.MODEL_PROVIDER_ERROR, "Rerank 服务未返回有效结果");
        }
        reranked.sort(Comparator.comparingDouble(RetrievalCandidate::score).reversed());
        int limit = Math.min(topK, reranked.size());
        return new ArrayList<>(reranked.subList(0, limit));
    }

    private RetrievalHit toRetrievalHit(int refNo, EsChunkHit hit, double score) {
        String chunkId = hit.documentId() + ":" + hit.chunkIndex();
        return new RetrievalHit(refNo, chunkId, hit.documentId(), hit.documentName(),
                hit.chunkIndex(), hit.sectionPath(), hit.pageNo(), hit.content(),
                hit.parentContent() == null ? hit.content() : hit.parentContent(),
                hit.paragraphNo(), score);
    }

    private long elapsedMillis(long startedAt) {
        return Math.max(0L, (System.nanoTime() - startedAt) / 1_000_000L);
    }
}
