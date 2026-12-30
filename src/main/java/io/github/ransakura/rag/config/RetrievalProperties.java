package io.github.ransakura.rag.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "app.retrieval")
public class RetrievalProperties {

    private int defaultTopK = 5;
    private int maxTopK = 20;
    private int candidateSize = 20;
    private int rrfK = 60;
    private double minVectorScore = 0.75;
    private double minRerankScore = 0.5;
}
