package io.github.ransakura.rag.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "app.chat")
public class ChatProperties {

    private String provider = "mock";
    private String baseUrl = "";
    private String apiKey = "";
    private String model = "";
    private double temperature = 0.2;
    private int maxTokens = 4096;
    private int timeoutSeconds = 120;
    private int historyRounds = 3;
    private int historyMaxTokens = 800;
    private String refusalText = "知识库中没有足够依据";
    private long mockDelayMs = 10;
    private int mockChunkChars = 8;
    private int mockFailureCount = 0;
    private long sseTimeoutMs = 120000;
}
