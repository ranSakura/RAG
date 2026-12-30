package io.github.ransakura.rag.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "app.elasticsearch")
public class ElasticsearchProperties {

    private String url = "http://127.0.0.1:9200";
    private String index = "kb_chunks";

    /**
     * 中文文本字段的索引分析器。默认使用 analysis-ik 插件（需与 Elasticsearch 版本一致）；
     * 集成测试可在未安装 IK 插件的标准 Elasticsearch 镜像上覆盖为内置分析器（如 cjk）。
     */
    private String indexAnalyzer = "ik_max_word";

    /**
     * 中文文本字段的查询分析器，默认 ik_smart。
     */
    private String searchAnalyzer = "ik_smart";
}
