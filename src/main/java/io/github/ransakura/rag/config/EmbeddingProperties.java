package io.github.ransakura.rag.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "app.embedding")
public class EmbeddingProperties {

    private String provider = "mock";
    private String baseUrl = "";
    private String apiKey = "";
    private String model = "";
    private int dimensions = 1024;
    private int batchSize = 16;
    private int maxRetries = 2;
    private long retryBackoffMs = 300;
    private int timeoutSeconds = 30;
    private int mockFailureCount = 0;
}
