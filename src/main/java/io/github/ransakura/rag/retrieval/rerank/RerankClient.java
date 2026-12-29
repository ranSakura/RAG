package io.github.ransakura.rag.retrieval.rerank;

import java.util.List;

public interface RerankClient {

    List<RerankResult> rerank(String query, List<String> documents, int topN);
}
