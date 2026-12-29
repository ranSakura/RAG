package io.github.ransakura.rag.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "app.chunking")
public class ChunkingProperties {

    private int size = 600;
    private int overlap = 80;
}
