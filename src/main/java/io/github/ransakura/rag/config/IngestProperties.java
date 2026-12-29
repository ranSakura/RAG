package io.github.ransakura.rag.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "app.ingest")
public class IngestProperties {

    private int publishTimeoutSeconds = 5;
    private long publishRetryDelaySeconds = 60;
    private long processingTimeoutSeconds = 600;
    private long recoveryIntervalMs = 60000;
    private int recoveryBatchSize = 50;
}
