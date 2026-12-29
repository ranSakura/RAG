package io.github.ransakura.rag.embedding;

import java.util.List;

public interface EmbeddingProvider {

    String name();

    List<float[]> embed(List<String> texts);
}
