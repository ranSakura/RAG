package io.github.ransakura.rag.search;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * 启动时主动保证 kb_chunks 索引存在。ES 暂不可用不阻塞应用启动，首次入库/检索时会再次懒初始化。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EsIndexInitializer implements ApplicationRunner {

    private final EsChunkIndexer esChunkIndexer;

    @Override
    public void run(ApplicationArguments args) {
        try {
            esChunkIndexer.ensureIndex();
        } catch (RuntimeException ex) {
            log.warn("Elasticsearch 索引初始化失败，将在首次使用时重试: {}", ex.getMessage());
        }
    }
}
