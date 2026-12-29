package io.github.ransakura.rag.retrieval.dto;

import java.util.List;

public record RetrievalResponse(String query, String mode, long latencyMs, List<RetrievalHit> hits) {
}
