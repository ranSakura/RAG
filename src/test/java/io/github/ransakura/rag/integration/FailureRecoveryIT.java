package io.github.ransakura.rag.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.http.HttpMethod;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.fasterxml.jackson.databind.JsonNode;

import io.github.ransakura.rag.config.RabbitIngestConfig;
import io.github.ransakura.rag.ingest.mq.IngestMessage;

/**
 * 失败恢复与幂等集成测试：
 * <ol>
 *   <li>Embedding 首次调用失败 → 文档进入 FAILED（错误信息落库、无切片/无 ES 文档、保留原文件）→ 通过 reindex 恢复为 READY；</li>
 *   <li>同一入库任务被重复投递（真实 RabbitMQ 队列）→ 消费端通过任务状态 CAS 幂等忽略，不重复建切片/不重复写 ES。</li>
 * </ol>
 *
 * <p>与 {@link IntegrationFlowIT} 使用独立容器环境，因为本类需要
 * {@code app.embedding.mock-failure-count=1} 且关闭重试（{@code max-retries=0}），
 * 让第一次 Embedding 调用确定性失败；恢复后 mock 的失败计数已消耗，第二次调用成功。</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class FailureRecoveryIT extends IntegrationTestBase {

    private static final String USER = "it_failure_user";

    private String token;
    private long kbId;

    @DynamicPropertySource
    static void failureProperties(DynamicPropertyRegistry registry) {
        Map<String, String> overrides = new LinkedHashMap<>();
        // 关闭重试并让第一次 Embedding 调用失败：仅用于验证失败落库与 reindex 恢复路径
        overrides.put("app.embedding.max-retries", "0");
        overrides.put("app.embedding.retry-backoff-ms", "0");
        overrides.put("app.embedding.mock-failure-count", "1");
        registerBaseProperties(registry, overrides);
    }

    @BeforeAll
    void setUp() {
        token = registerAndLogin(USER);
        kbId = createKnowledgeBase(token, "失败恢复测试知识库", "PRIVATE");
    }

    // ------------------------------------------------------------------ 场景 1：失败 → FAILED → reindex → READY

    @Test
    @Order(1)
    void failedIngestIsPersistedAndRecoveredByReindex() throws Exception {
        JsonNode upload = uploadDocument(token, kbId, "refund.md", REFUND_DOC);
        long documentId = upload.path("documentId").asLong();
        long taskId = upload.path("taskId").asLong();
        assertTrue(documentId > 0 && taskId > 0);

        // 入库失败：文档与任务均为 FAILED，错误信息落库
        JsonNode failed = awaitDocument(token, documentId, "FAILED");
        String errorMessage = failed.path("errorMessage").asText();
        assertTrue(errorMessage.contains("文档入库失败"), () -> "errorMessage 应包含统一失败前缀: " + errorMessage);
        assertTrue(errorMessage.contains("Mock embedding"), () -> "errorMessage 应保留底层异常信息: " + errorMessage);
        assertEquals(0, failed.path("chunkCount").asInt());
        assertEquals(1, failed.path("retryCount").asInt(), "失败后 retryCount 应等于本次入库 attempt");
        assertTrue(isNullOrMissing(failed.path("indexedAt")), "失败文档不应有 indexedAt");

        assertEquals(1L, count("SELECT COUNT(*) FROM kb_document WHERE id = ? AND status = 'FAILED'"
                + " AND chunk_count = 0 AND error_message IS NOT NULL AND indexed_at IS NULL", documentId));
        assertEquals(1L, count("SELECT COUNT(*) FROM kb_ingest_task WHERE id = ? AND document_id = ?"
                + " AND status = 'FAILED' AND attempt = 1", taskId, documentId));
        assertEquals(1L, count("SELECT COUNT(*) FROM kb_ingest_task WHERE document_id = ?", documentId));
        assertEquals(0L, count("SELECT COUNT(*) FROM kb_chunk WHERE document_id = ?", documentId));
        assertEquals(0L, esCountForKb(kbId), "失败任务不应在 ES 留下切片");
        assertEquals(1L, storageFileCount(), "失败后应保留原始文件，供重建索引使用");

        // 重建索引：失败计数已消耗，第二次 Embedding 成功 → READY
        JsonNode reindex = ok(exchange(HttpMethod.POST,
                "/api/v1/documents/" + documentId + "/reindex", null, token));
        assertEquals(documentId, reindex.path("documentId").asLong());
        long newTaskId = reindex.path("taskId").asLong();
        assertNotEquals(taskId, newTaskId, "重建索引应创建新的入库任务");
        assertEquals("PENDING", reindex.path("status").asText());
        assertEquals("refund.md", reindex.path("fileName").asText());

        JsonNode ready = awaitDocument(token, documentId, "READY");
        assertEquals(1, ready.path("chunkCount").asInt());
        assertTrue(isNullOrMissing(ready.path("errorMessage")), () -> "恢复后 errorMessage 应被清空: " + ready);
        assertTrue(ready.path("indexedAt").isTextual(), "恢复后应写入 indexedAt");

        // 旧失败任务保留，新任务成功；切片/ES 各 1 条
        assertEquals(2L, count("SELECT COUNT(*) FROM kb_ingest_task WHERE document_id = ?", documentId));
        assertEquals(1L, count("SELECT COUNT(*) FROM kb_ingest_task WHERE id = ? AND status = 'SUCCESS' AND attempt = 1",
                newTaskId));
        assertEquals(1L, count("SELECT COUNT(*) FROM kb_ingest_task WHERE id = ? AND status = 'FAILED'", taskId));
        assertEquals(1L, count("SELECT COUNT(*) FROM kb_chunk WHERE document_id = ?", documentId));
        assertEquals(1L, count("SELECT COUNT(*) FROM kb_document WHERE id = ? AND status = 'READY'"
                + " AND chunk_count = 1 AND error_message IS NULL", documentId));
        assertEquals(1L, esCountForKb(kbId));
        assertEquals(1L, esTermCount("documentId", documentId));

        // 恢复后可正常检索
        JsonNode hybrid = ok(retrieve(token, kbId, "退款", "HYBRID", null, null));
        assertEquals(1, hybrid.path("hits").size());
        assertEquals(documentId, hybrid.path("hits").get(0).path("documentId").asLong());
        assertEquals("refund.md", hybrid.path("hits").get(0).path("documentName").asText());
        assertTrue(hybrid.path("hits").get(0).path("content").asText().contains("退款"));
        assertEquals("退款政策", hybrid.path("hits").get(0).path("sectionPath").asText());
    }

    // ------------------------------------------------------------------ 场景 2：重复入库消息幂等

    @Test
    @Order(2)
    void duplicateIngestMessageIsIdempotentlyIgnored() throws Exception {
        JsonNode upload = uploadDocument(token, kbId, "onboarding.md", ONBOARDING_DOC);
        long documentId = upload.path("documentId").asLong();
        long taskId = upload.path("taskId").asLong();
        awaitDocument(token, documentId, "READY");

        long chunkIdBefore = jdbcTemplate.queryForObject(
                "SELECT id FROM kb_chunk WHERE document_id = ?", Long.class, documentId);
        String chunkContentBefore = jdbcTemplate.queryForObject(
                "SELECT content FROM kb_chunk WHERE document_id = ?", String.class, documentId);
        assertEquals(1L, count("SELECT COUNT(*) FROM kb_ingest_task WHERE document_id = ?", documentId));
        assertEquals(1L, count("SELECT COUNT(*) FROM kb_ingest_task WHERE id = ? AND status = 'SUCCESS' AND attempt = 1",
                taskId));
        assertEquals(2L, esCountForKb(kbId), "refund + onboarding 共 2 个切片");
        assertEquals(2L, storageFileCount());

        // 暂停消费者 → 投递重复的入库消息（同 taskId，attempt=1）→ 消息停留在队列中
        assertTrue(listenerRegistry.isRunning(), "Rabbit 监听容器应处于运行状态");
        listenerRegistry.stop();
        try {
            assertFalse(listenerRegistry.isRunning(), "Rabbit 监听容器应已停止");
            IngestMessage duplicate = new IngestMessage(taskId, documentId, kbId, 1, "it-duplicate-" + System.nanoTime());
            CorrelationData correlation = new CorrelationData("it-duplicate-" + System.nanoTime());
            rabbitTemplate.convertAndSend(RabbitIngestConfig.INGEST_EXCHANGE, RabbitIngestConfig.INGEST_ROUTING_KEY,
                    duplicate, correlation);
            CorrelationData.Confirm confirm = correlation.getFuture().get(10, TimeUnit.SECONDS);
            assertTrue(confirm.isAck(), "重复的入库消息应被 RabbitMQ 确认接收");
            awaitQueueCount(RabbitIngestConfig.INGEST_QUEUE, 1, Duration.ofSeconds(10));
        } finally {
            listenerRegistry.start();
        }

        // 消费者重新启动后消费掉重复消息；处理逻辑因任务已非 PENDING 而直接返回
        awaitQueueCount(RabbitIngestConfig.INGEST_QUEUE, 0, Duration.ofSeconds(20));
        sleep(1500);

        // 幂等断言：文档/任务/切片/ES 均未被重复处理
        assertEquals(1L, count("SELECT COUNT(*) FROM kb_ingest_task WHERE document_id = ?", documentId),
                "重复消息不应创建新的入库任务");
        assertEquals(1L, count("SELECT COUNT(*) FROM kb_ingest_task WHERE id = ? AND status = 'SUCCESS' AND attempt = 1",
                taskId), "重复消息不应把任务 attempt 从 1 推进");
        assertEquals(1L, count("SELECT COUNT(*) FROM kb_chunk WHERE document_id = ?", documentId),
                "重复消息不应插入重复切片");
        assertEquals(chunkIdBefore, jdbcTemplate.queryForObject(
                "SELECT id FROM kb_chunk WHERE document_id = ?", Long.class, documentId),
                "重复消息不应删除/重建已有切片");
        assertEquals(chunkContentBefore, jdbcTemplate.queryForObject(
                "SELECT content FROM kb_chunk WHERE document_id = ?", String.class, documentId));

        JsonNode doc = getDocument(token, documentId);
        assertEquals("READY", doc.path("status").asText());
        assertEquals(1, doc.path("chunkCount").asInt());
        assertTrue(isNullOrMissing(doc.path("errorMessage")));
        assertEquals(2L, esCountForKb(kbId), "ES 中不应出现重复切片");
        assertEquals(1L, esTermCount("documentId", documentId));
        assertEquals(2L, storageFileCount(), "重复消息不应影响已存储文件");
    }
}
