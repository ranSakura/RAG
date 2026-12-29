package io.github.ransakura.rag.retrieval.service;

import io.github.ransakura.rag.search.EsChunkHit;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 应用层 RRF（Reciprocal Rank Fusion）：score = Σ 1/(k + rank)，rank 从 1 开始。
 * 同一次召回内按 _id 去重，跨两路以同一 _id 合并分数。
 */
public final class RrfFusion {

    private RrfFusion() {
    }

    public static List<RetrievalCandidate> fuse(List<EsChunkHit> vectorHits,
                                                List<EsChunkHit> bm25Hits,
                                                int k,
                                                int limit) {
        int rankConstant = Math.max(1, k);
        int maxResults = Math.max(0, limit);
        Map<String, CandidateScore> merged = new LinkedHashMap<>();
        addRanks(merged, vectorHits, rankConstant);
        addRanks(merged, bm25Hits, rankConstant);

        List<RetrievalCandidate> fused = new ArrayList<>();
        for (CandidateScore candidate : merged.values()) {
            fused.add(new RetrievalCandidate(candidate.hit, candidate.score));
        }
        fused.sort(Comparator.comparingDouble(RetrievalCandidate::score).reversed());
        if (fused.size() > maxResults) {
            return new ArrayList<>(fused.subList(0, maxResults));
        }
        return fused;
    }

    private static void addRanks(Map<String, CandidateScore> merged, List<EsChunkHit> hits, int k) {
        if (hits == null || hits.isEmpty()) {
            return;
        }
        Set<String> seen = new HashSet<>();
        int rank = 0;
        for (EsChunkHit hit : hits) {
            if (hit == null) {
                continue;
            }
            String key = keyOf(hit);
            if (!seen.add(key)) {
                continue;
            }
            rank++;
            CandidateScore candidate = merged.computeIfAbsent(key, ignored -> new CandidateScore(hit));
            candidate.score += 1.0 / (k + rank);
        }
    }

    private static String keyOf(EsChunkHit hit) {
        if (hit.id() != null && !hit.id().isBlank()) {
            return hit.id();
        }
        return hit.documentId() + ":" + hit.chunkIndex();
    }

    private static final class CandidateScore {
        private final EsChunkHit hit;
        private double score;

        private CandidateScore(EsChunkHit hit) {
            this.hit = hit;
        }
    }
}
