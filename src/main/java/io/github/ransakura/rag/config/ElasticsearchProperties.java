package io.github.ransakura.rag.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "app.elasticsearch")
public class ElasticsearchProperties {

    private String url = "http://127.0.0.1:9200";
    private String index = "kb_chunks";
}
