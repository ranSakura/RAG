package io.github.ransakura.rag.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "app.chunking")
public class ChunkingProperties {

    private int size = 600;
    private int overlap = 80;
    /** 父子切片中父块的目标字符数；检索只命中子块，问答时用父块补上下文。 */
    private int parentSize = 1200;
}
