package io.github.ransakura.rag.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 主流程集成测试：应用启动/Flyway/ES 索引 → 注册登录 → 建库 → 上传 Markdown → 轮询 READY
 * → VECTOR/HYBRID 检索 → 非流式与 SSE 问答 → 重索引 → 删除。
 *
 * <p>测试类内按 {@link Order} 顺序执行并共享知识库/文档；每个测试类启动独立的容器环境。</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IntegrationFlowIT extends IntegrationTestBase {

    private static final String USER_A = "it_flow_user_a";
    private static final String USER_B = "it_flow_user_b";

    private String tokenA;
    private String tokenB;
    private long kbId;
    private long refundDocId;
    private long refundTaskId;
    private long onboardingDocId;
    private long onboardingTaskId;
    private long sessionId;

    @DynamicPropertySource
    static void testProperties(DynamicPropertyRegistry registry) {
        registerBaseProperties(registry, Map.of());
    }

    @BeforeAll
    void setUp() {
        tokenA = registerAndLogin(USER_A);
        tokenB = registerAndLogin(USER_B);
        kbId = createKnowledgeBase(tokenA, "集成测试知识库", "PRIVATE");
    }

    // ------------------------------------------------------------------ 场景 1：启动 + Flyway + ES 索引

    @Test
    @Order(1)
    void applicationStartsWithFlywayMigrationsAndElasticsearchIndex() throws Exception {
        ResponseEntity<JsonNode> health = restTemplate.getForEntity(baseUrl() + "/actuator/health", JsonNode.class);
        assertEquals(200, health.getStatusCode().value());
        assertEquals("UP", health.getBody().path("status").asText(), () -> "健康检查未通过: " + health.getBody());

        // Flyway 已依次执行 V1、V2 两个迁移脚本
        List<String> versions = jdbcTemplate.queryForList(
                "SELECT version FROM flyway_schema_history WHERE success = 1 ORDER BY installed_rank", String.class);
        assertEquals(List.of("1", "2"), versions, "Flyway 迁移记录应与 V1/V2 脚本一致");

        // 启动时 EsIndexInitializer 已创建测试索引；集成测试用内置 cjk 分词器替代 IK 插件
        HttpResponse<String> mappingResponse = es(HttpMethod.GET,
                "/" + TestEnvironment.ELASTICSEARCH_INDEX + "/_mapping", null);
        assertEquals(200, mappingResponse.statusCode(), () -> "ES _mapping 失败: " + mappingResponse.body());
        JsonNode properties = objectMapper.readTree(mappingResponse.body())
                .path(TestEnvironment.ELASTICSEARCH_INDEX).path("mappings").path("properties");
        assertEquals("cjk", properties.path("content").path("analyzer").asText(), "集成测试索引 content 应使用 cjk analyzer");
        // ES 在 search_analyzer 与 analyzer 相同且未显式保留时，_mapping 可能只返回 analyzer；
        // 没有 search_analyzer 字段时检索沿用 analyzer，因此这里做等价断言，避免把 ES 的归一化当成缺陷。
        String contentSearchAnalyzer = properties.path("content").path("search_analyzer").asText("");
        if (contentSearchAnalyzer.isEmpty()) {
            contentSearchAnalyzer = properties.path("content").path("analyzer").asText();
        }
        assertEquals("cjk", contentSearchAnalyzer);
        assertEquals("text", properties.path("content").path("type").asText());
        assertEquals("cjk", properties.path("documentName").path("analyzer").asText());
        assertEquals("dense_vector", properties.path("contentEmbedding").path("type").asText());
        assertEquals(1024, properties.path("contentEmbedding").path("dims").asInt());
        assertEquals("cosine", properties.path("contentEmbedding").path("similarity").asText());
        assertEquals("long", properties.path("documentId").path("type").asText());
    }

    // ------------------------------------------------------------------ 场景 2：认证、知识库与权限

    @Test
    @Order(2)
    void authKnowledgeBaseAndOwnershipAreEnforced() {
        JsonNode me = ok(exchange(HttpMethod.GET, "/api/v1/auth/me", null, tokenA));
        assertEquals(USER_A, me.path("username").asText());
        assertTrue(me.path("id").asLong() > 0);

        // 重复注册 → 4090；密码错误 → 4010；均保持 HTTP 200 + 业务错误码
        expectError(exchange(HttpMethod.POST, "/api/v1/auth/register",
                body("username", USER_A, "password", TEST_PASSWORD), null), 4090, "用户名已存在");
        expectError(exchange(HttpMethod.POST, "/api/v1/auth/login",
                body("username", USER_A, "password", "WrongPassw0rd!999"), null), 4010, "用户名或密码错误");

        JsonNode kb = ok(exchange(HttpMethod.GET, "/api/v1/knowledge-bases/" + kbId, null, tokenA));
        assertEquals("集成测试知识库", kb.path("name").asText());
        assertEquals("PRIVATE", kb.path("visibility").asText());
        assertTrue(kb.path("ownerId").asLong() > 0);

        JsonNode listA = ok(exchange(HttpMethod.GET, "/api/v1/knowledge-bases?page=1&size=50", null, tokenA));
        assertTrue(containsId(listA.path("records"), kbId), "所有者应能在知识库列表中看到自己的私有知识库");

        // 用户 B：私有知识库不可见（GET → 4040，列表不出现），检索被拒绝（4030）
        expectError(exchange(HttpMethod.GET, "/api/v1/knowledge-bases/" + kbId, null, tokenB), 4040, "知识库不存在");
        JsonNode listB = ok(exchange(HttpMethod.GET, "/api/v1/knowledge-bases?page=1&size=50", null, tokenB));
        assertFalse(containsId(listB.path("records"), kbId), "其他用户列表不应出现私有知识库");
        expectError(retrieve(tokenB, kbId, "退款", null, null, null), 4030, "无权限访问该知识库");
    }

    // ------------------------------------------------------------------ 场景 3：上传 → 异步入库 → READY

    @Test
    @Order(3)
    void uploadedMarkdownBecomesReadyWithChunksInMysqlAndElasticsearch() throws Exception {
        JsonNode refundUpload = uploadDocument(tokenA, kbId, "refund.md", REFUND_DOC);
        refundDocId = refundUpload.path("documentId").asLong();
        refundTaskId = refundUpload.path("taskId").asLong();
        assertEquals("refund.md", refundUpload.path("fileName").asText());
        assertEquals("PENDING", refundUpload.path("status").asText());
        assertTrue(refundDocId > 0 && refundTaskId > 0);

        JsonNode onboardingUpload = uploadDocument(tokenA, kbId, "onboarding.md", ONBOARDING_DOC);
        onboardingDocId = onboardingUpload.path("documentId").asLong();
        onboardingTaskId = onboardingUpload.path("taskId").asLong();
        assertTrue(onboardingDocId > 0 && onboardingTaskId > 0);
        assertNotEquals(refundDocId, onboardingDocId);

        JsonNode refundDoc = awaitDocument(tokenA, refundDocId, "READY");
        assertEquals(1, refundDoc.path("chunkCount").asInt());
        assertTrue(isNullOrMissing(refundDoc.path("errorMessage")), () -> "READY 文档 errorMessage 应为空: " + refundDoc);
        assertTrue(refundDoc.path("indexedAt").isTextual(), "READY 文档应有 indexedAt");
        assertEquals("refund.md", refundDoc.path("fileName").asText());

        JsonNode onboardingDoc = awaitDocument(tokenA, onboardingDocId, "READY");
        assertEquals(1, onboardingDoc.path("chunkCount").asInt());
        assertTrue(isNullOrMissing(onboardingDoc.path("errorMessage")));

        // MySQL：文档、任务、切片状态
        assertEquals(1L, count("SELECT COUNT(*) FROM kb_document WHERE id = ? AND kb_id = ? AND status = 'READY'"
                + " AND chunk_count = 1 AND indexed_at IS NOT NULL AND error_message IS NULL", refundDocId, kbId));
        assertEquals(1L, count("SELECT COUNT(*) FROM kb_ingest_task WHERE id = ? AND document_id = ?"
                + " AND status = 'SUCCESS' AND attempt = 1", refundTaskId, refundDocId));
        assertEquals(1L, count("SELECT COUNT(*) FROM kb_ingest_task WHERE document_id = ?", refundDocId));
        assertEquals(1L, count("SELECT COUNT(*) FROM kb_chunk WHERE document_id = ? AND kb_id = ?", refundDocId, kbId));
        assertEquals(1L, count("SELECT COUNT(*) FROM kb_chunk WHERE document_id = ? AND kb_id = ?", onboardingDocId, kbId));

        // 切片 API：顺序、编号与内容
        JsonNode chunks = ok(exchange(HttpMethod.GET,
                "/api/v1/documents/" + refundDocId + "/chunks?page=1&size=20", null, tokenA));
        assertEquals(1L, chunks.path("total").asLong());
        assertEquals(1, chunks.path("records").size());
        JsonNode chunk = chunks.path("records").get(0);
        assertEquals(0, chunk.path("chunkIndex").asInt());
        assertEquals("退款政策", chunk.path("sectionPath").asText(), "Markdown 标题应记录为 sectionPath");
        String chunkText = chunk.path("content").asText();
        assertTrue(chunkText.contains("7 天内可申请无理由退款"), () -> "切片内容应包含正文: " + chunkText);
        assertTrue(chunkText.contains("3 个工作日内原路退回"), () -> "切片内容应包含完整正文: " + chunkText);

        // Elasticsearch：两条文档各一个切片，且向量维度为 1024
        assertEquals(2L, esCountForKb(kbId));
        JsonNode refundHits = esSearch("{\"query\":{\"term\":{\"documentId\":" + refundDocId + "}}}");
        assertEquals(1, refundHits.path("hits").path("total").path("value").asInt());
        JsonNode hit = refundHits.path("hits").path("hits").get(0);
        assertEquals(refundDocId + ":0", hit.path("_id").asText(), "ES 文档 _id 应为 documentId:chunkIndex");
        JsonNode source = hit.path("_source");
        assertEquals("refund.md", source.path("documentName").asText());
        assertEquals(kbId, source.path("kbId").asLong());
        assertEquals(refundDocId, source.path("documentId").asLong());
        assertEquals(0, source.path("chunkIndex").asInt());
        assertTrue(source.path("content").asText().contains("退款"), "_source.content 应为切片正文");
        assertEquals(1024, source.path("contentEmbedding").size(), "contentEmbedding 应为 1024 维向量");
        assertTrue(source.path("content").isTextual(), "_source.content 应为文本");

        // 本地存储：文件已落盘且内容完整
        String refundKey = jdbcTemplate.queryForObject(
                "SELECT storage_key FROM kb_document WHERE id = ?", String.class, refundDocId);
        Path refundFile = storagePath(refundKey);
        assertTrue(Files.isRegularFile(refundFile), "上传文件应保存到 app.storage-dir: " + refundFile);
        String stored = Files.readString(refundFile, StandardCharsets.UTF_8);
        assertTrue(stored.contains("退款政策") && stored.contains("3 个工作日内原路退回"), () -> "存储文件内容不完整: " + stored);
        String onboardingKey = jdbcTemplate.queryForObject(
                "SELECT storage_key FROM kb_document WHERE id = ?", String.class, onboardingDocId);
        assertTrue(Files.isRegularFile(storagePath(onboardingKey)));
        assertEquals(2L, storageFileCount(), "两篇文档应对应两个存储文件");
    }

    // ------------------------------------------------------------------ 场景 4：VECTOR / HYBRID 检索

    @Test
    @Order(4)
    void vectorAndHybridRetrievalReturnRelevantResults() {
        // VECTOR：mock 向量是伪随机的，但 kNN 仍应返回全部候选；分数与 refNo 有效
        JsonNode vector = ok(retrieve(tokenA, kbId, "退款", "VECTOR", null, null));
        assertEquals("VECTOR", vector.path("mode").asText());
        assertEquals("退款", vector.path("query").asText());
        JsonNode vectorHits = vector.path("hits");
        assertEquals(2, vectorHits.size(), () -> "VECTOR 应返回 2 个候选切片: " + vector);
        for (int i = 0; i < vectorHits.size(); i++) {
            JsonNode hit = vectorHits.get(i);
            assertEquals(i + 1, hit.path("refNo").asInt(), "refNo 应从 1 连续递增");
            long documentId = hit.path("documentId").asLong();
            assertTrue(documentId == refundDocId || documentId == onboardingDocId,
                    () -> "VECTOR 命中不应包含无关文档: " + hit);
            assertEquals(documentId + ":" + hit.path("chunkIndex").asInt(), hit.path("chunkId").asText());
            assertTrue(hit.path("score").asDouble() > 0.0, "命中分数应大于 0");
            assertFalse(hit.path("content").asText().isBlank(), "命中应携带切片内容");
            assertEquals(documentId == refundDocId ? "refund.md" : "onboarding.md", hit.path("documentName").asText());
        }

        // HYBRID：关键词命中 BM25，与本系统 RRF 融合后相关文档应排第一
        JsonNode hybrid = ok(retrieve(tokenA, kbId, "退款", "HYBRID", null, null));
        assertEquals("HYBRID", hybrid.path("mode").asText());
        JsonNode hybridHits = hybrid.path("hits");
        assertEquals(2, hybridHits.size());
        JsonNode top = hybridHits.get(0);
        assertEquals(1, top.path("refNo").asInt());
        assertEquals(refundDocId, top.path("documentId").asLong(), () -> "HYBRID 检索“退款”应命中退款文档: " + hybrid);
        assertEquals("refund.md", top.path("documentName").asText());
        assertEquals(refundDocId + ":0", top.path("chunkId").asText());
        assertEquals("退款政策", top.path("sectionPath").asText(), "切片应保留 Markdown 标题路径");
        assertTrue(top.path("content").asText().contains("退款"));
        assertTrue(top.path("score").asDouble() > 0.0);

        // 另一个关键词应命中另一篇文档
        JsonNode onboardingHybrid = ok(retrieve(tokenA, kbId, "入职", "HYBRID", null, null));
        assertEquals(onboardingDocId, onboardingHybrid.path("hits").get(0).path("documentId").asLong(),
                () -> "HYBRID 检索“入职”应命中入职文档: " + onboardingHybrid);

        // 不传 mode 时默认 HYBRID
        JsonNode defaultMode = ok(retrieve(tokenA, kbId, "退款", null, null, null));
        assertEquals("HYBRID", defaultMode.path("mode").asText());
        assertEquals(refundDocId, defaultMode.path("hits").get(0).path("documentId").asLong());

        // topK 限制生效
        JsonNode topK1 = ok(retrieve(tokenA, kbId, "退款", "HYBRID", 1, null));
        assertEquals(1, topK1.path("hits").size());
        assertEquals(refundDocId, topK1.path("hits").get(0).path("documentId").asLong());

        // 无关 query：向量候选仍返回，但 BM25 无命中；排序不做强断言
        JsonNode unrelated = ok(retrieve(tokenA, kbId, "今天天气怎么样", "HYBRID", null, null));
        assertTrue(unrelated.path("hits").size() >= 1, "HYBRID 无 BM25 命中时应回退到向量候选");

        // 未启用 rerank 时显式请求 rerank 应返回明确业务错误，而不是静默忽略
        expectError(retrieve(tokenA, kbId, "退款", "HYBRID", null, true), 6003, "Rerank");
    }

    // ------------------------------------------------------------------ 场景 5：非流式 Mock LLM 问答

    @Test
    @Order(5)
    void nonStreamingChatAnswersWithMockLlmAndPersistsMessages() throws Exception {
        ResponseEntity<JsonNode> created = exchange(HttpMethod.POST,
                "/api/v1/knowledge-bases/" + kbId + "/chat-sessions", body("title", "退款咨询"), tokenA);
        JsonNode session = ok(created);
        sessionId = session.path("id").asLong();
        assertTrue(sessionId > 0);
        assertEquals("退款咨询", session.path("title").asText());
        assertEquals(kbId, session.path("kbId").asLong());

        JsonNode sessions = ok(exchange(HttpMethod.GET,
                "/api/v1/knowledge-bases/" + kbId + "/chat-sessions?page=1&size=50", null, tokenA));
        assertTrue(containsId(sessions.path("records"), sessionId), "会话列表应包含新建会话");

        JsonNode answer = askNonStream(tokenA, sessionId, "退款多久能到账？");
        assertEquals(MOCK_ANSWER, answer.path("answer").asText(), "Mock LLM 应给出带 [1] 引用的固定回答");
        assertEquals(MOCK_CHAT_MODEL, answer.path("model").asText());
        assertTrue(answer.path("latencyMs").asLong() >= 0);
        assertTrue(answer.path("usage").path("promptTokens").asInt() > 0, "promptTokens 应大于 0");
        assertTrue(answer.path("usage").path("completionTokens").asInt() > 0, "completionTokens 应大于 0");

        long userMessageId = answer.path("userMessageId").asLong();
        long assistantMessageId = answer.path("assistantMessageId").asLong();
        assertTrue(userMessageId > 0 && assistantMessageId > userMessageId);

        JsonNode citations = answer.path("citations");
        assertEquals(1, citations.size(), "回答应携带 1 条引用");
        JsonNode citation = citations.get(0);
        assertEquals(1, citation.path("refNo").asInt());
        assertEquals(refundDocId, citation.path("documentId").asLong());
        assertEquals(refundDocId + ":0", citation.path("chunkId").asText());
        assertEquals("refund.md", citation.path("documentName").asText());
        assertEquals("退款政策", citation.path("sectionPath").asText());

        // 消息列表按时间顺序持久化：USER → ASSISTANT
        JsonNode records = chatMessages(tokenA, sessionId);
        assertEquals(2, records.size());
        assertEquals("USER", records.get(0).path("role").asText());
        assertEquals("退款多久能到账？", records.get(0).path("content").asText());
        assertEquals("ASSISTANT", records.get(1).path("role").asText());
        assertEquals(MOCK_ANSWER, records.get(1).path("content").asText());
        assertEquals(MOCK_CHAT_MODEL, records.get(1).path("model").asText());
        assertEquals(1, records.get(1).path("citations").size());
        assertEquals(refundDocId, records.get(1).path("citations").get(0).path("documentId").asLong());
        assertTrue(records.get(1).path("promptTokens").asInt() > 0);

        // 数据库中的 citations JSON 与 promptTokens 等元数据
        String storedCitations = jdbcTemplate.queryForObject(
                "SELECT citations FROM kb_chat_message WHERE id = ?", String.class, assistantMessageId);
        JsonNode stored = objectMapper.readTree(storedCitations);
        assertEquals(1, stored.size());
        assertEquals(1, stored.get(0).path("refNo").asInt());
        assertEquals(refundDocId, stored.get(0).path("documentId").asLong());
        assertEquals("refund.md", stored.get(0).path("documentName").asText());
        assertEquals(MOCK_CHAT_MODEL, jdbcTemplate.queryForObject(
                "SELECT model FROM kb_chat_message WHERE id = ?", String.class, assistantMessageId));
        assertEquals("ASSISTANT", jdbcTemplate.queryForObject(
                "SELECT role FROM kb_chat_message WHERE id = ?", String.class, assistantMessageId));
    }

    // ------------------------------------------------------------------ 场景 6：无依据时拒答

    @Test
    @Order(6)
    void unrelatedQuestionIsRefusedWithoutCitations() throws Exception {
        JsonNode refusal = askNonStream(tokenA, sessionId, "今天天气怎么样？");
        assertEquals(REFUSAL_TEXT, refusal.path("answer").asText(), "无依据问题应返回固定拒答文案");
        assertTrue(refusal.path("citations").isArray());
        assertEquals(0, refusal.path("citations").size(), "拒答不应携带引用");
        assertTrue(isNullOrMissing(refusal.path("model")), () -> "拒答不应记录模型名: " + refusal.path("model"));
        assertEquals(0, refusal.path("usage").path("promptTokens").asInt());
        assertEquals(0, refusal.path("usage").path("completionTokens").asInt());

        long userMessageId = refusal.path("userMessageId").asLong();
        long assistantMessageId = refusal.path("assistantMessageId").asLong();
        assertTrue(userMessageId > 0 && assistantMessageId > userMessageId);

        JsonNode records = chatMessages(tokenA, sessionId);
        assertEquals(4, records.size(), "会话应累计 4 条消息（2 轮问答）");
        assertEquals("今天天气怎么样？", records.get(2).path("content").asText());
        assertEquals("ASSISTANT", records.get(3).path("role").asText());
        assertEquals(REFUSAL_TEXT, records.get(3).path("content").asText());
        assertTrue(isNullOrMissing(records.get(3).path("model")));
        assertEquals(0, records.get(3).path("citations").size());

        // 拒答消息同样落库：citations=[]、model=NULL、token=0
        String storedCitations = jdbcTemplate.queryForObject(
                "SELECT citations FROM kb_chat_message WHERE id = ?", String.class, assistantMessageId);
        assertEquals("[]", storedCitations, "拒答持久化的 citations 应为空数组 JSON");
        assertTrue(jdbcTemplate.queryForObject(
                "SELECT model FROM kb_chat_message WHERE id = ?", String.class, assistantMessageId) == null,
                "拒答消息 model 应为 NULL");
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT prompt_tokens FROM kb_chat_message WHERE id = ?", Integer.class, assistantMessageId));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT completion_tokens FROM kb_chat_message WHERE id = ?", Integer.class, assistantMessageId));
    }

    // ------------------------------------------------------------------ 场景 7：SSE 问答（success 路径）

    @Test
    @Order(7)
    void sseChatEmitsDeltasThenCitationsThenDone() throws Exception {
        SseResult sse = askSse(tokenA, sessionId, "退款多久能到账？");
        assertEquals(200, sse.status(), () -> "SSE 请求应返回 HTTP 200，事件: " + sse.events());
        assertTrue(sse.header("Content-Type").contains("text/event-stream"),
                () -> "Content-Type 应为 text/event-stream，实际: " + sse.header("Content-Type"));
        assertTrue(sse.header("Cache-Control").contains("no-cache"),
                () -> "Cache-Control 应包含 no-cache，实际: " + sse.header("Cache-Control"));
        assertEquals("no", sse.header("X-Accel-Buffering"));

        List<SseEvent> events = sse.events();
        assertTrue(events.size() >= 3, () -> "SSE 至少应有 delta* + citations + done 事件: " + events);
        List<String> names = sse.eventNames();
        assertEquals("done", names.get(names.size() - 1), () -> "最后一个事件应为 done: " + names);
        assertEquals("citations", names.get(names.size() - 2), () -> "倒数第二个事件应为 citations: " + names);
        for (int i = 0; i < names.size() - 2; i++) {
            assertEquals("delta", names.get(i), () -> "citations 之前只应有 delta 事件: " + names);
        }

        StringBuilder deltas = new StringBuilder();
        for (int i = 0; i < events.size() - 2; i++) {
            String deltaData = events.get(i).data();
            JsonNode delta = objectMapper.readTree(deltaData);
            assertTrue(delta.path("content").isTextual(), () -> "delta 事件应包含 content 字段: " + deltaData);
            deltas.append(delta.path("content").asText());
        }
        assertEquals(MOCK_ANSWER, deltas.toString(), "所有 delta 拼接后应等于完整 Mock 回答");

        JsonNode citationsPayload = objectMapper.readTree(events.get(events.size() - 2).data());
        assertEquals(1, citationsPayload.path("citations").size(), "SSE 应推送 1 条引用");
        JsonNode citation = citationsPayload.path("citations").get(0);
        assertEquals(1, citation.path("refNo").asInt());
        assertEquals(refundDocId, citation.path("documentId").asLong());
        assertEquals("refund.md", citation.path("documentName").asText());

        JsonNode donePayload = objectMapper.readTree(events.get(events.size() - 1).data());
        long assistantMessageId = donePayload.path("assistantMessageId").asLong();
        assertTrue(assistantMessageId > 0);
        assertTrue(donePayload.path("usage").path("promptTokens").asInt() > 0);
        assertTrue(donePayload.path("usage").path("completionTokens").asInt() > 0);
        assertTrue(donePayload.path("latencyMs").asLong() >= 0);

        // SSE 完成后消息应已落库，且与推送内容一致
        assertEquals(MOCK_ANSWER, jdbcTemplate.queryForObject(
                "SELECT content FROM kb_chat_message WHERE id = ?", String.class, assistantMessageId));
        assertEquals(MOCK_CHAT_MODEL, jdbcTemplate.queryForObject(
                "SELECT model FROM kb_chat_message WHERE id = ?", String.class, assistantMessageId));
        String storedCitations = jdbcTemplate.queryForObject(
                "SELECT citations FROM kb_chat_message WHERE id = ?", String.class, assistantMessageId);
        JsonNode stored = objectMapper.readTree(storedCitations);
        assertEquals(1, stored.size());
        assertEquals(refundDocId, stored.get(0).path("documentId").asLong());

        long userMessageId = jdbcTemplate.queryForObject(
                "SELECT id FROM kb_chat_message WHERE session_id = ? AND role = 'USER' ORDER BY id DESC LIMIT 1",
                Long.class, sessionId);
        assertTrue(userMessageId < assistantMessageId, "用户消息应早于助手消息落库");
        JsonNode records = chatMessages(tokenA, sessionId);
        assertEquals(6, records.size(), "会话应累计 6 条消息（3 轮问答）");
        assertEquals(MOCK_ANSWER, records.get(5).path("content").asText());
    }

    // ------------------------------------------------------------------ 场景 8：SSE 拒答路径

    @Test
    @Order(8)
    void sseRefusalStillEmitsCitationsAndDone() throws Exception {
        SseResult sse = askSse(tokenA, sessionId, "今天天气怎么样？");
        assertEquals(200, sse.status());
        List<SseEvent> events = sse.events();
        List<String> names = sse.eventNames();
        assertEquals(List.of("delta", "citations", "done"), names,
                () -> "拒答路径事件顺序应为 delta → citations → done: " + names);

        JsonNode delta = objectMapper.readTree(events.get(0).data());
        assertEquals(REFUSAL_TEXT, delta.path("content").asText(), "拒答 SSE 应推送固定拒答文案");

        JsonNode citationsPayload = objectMapper.readTree(events.get(1).data());
        assertTrue(citationsPayload.path("citations").isArray());
        assertEquals(0, citationsPayload.path("citations").size(), "拒答 SSE 的 citations 应为空数组");

        JsonNode donePayload = objectMapper.readTree(events.get(2).data());
        long assistantMessageId = donePayload.path("assistantMessageId").asLong();
        assertTrue(assistantMessageId > 0);
        assertEquals(0, donePayload.path("usage").path("promptTokens").asInt());
        assertEquals(0, donePayload.path("usage").path("completionTokens").asInt());

        assertEquals(REFUSAL_TEXT, jdbcTemplate.queryForObject(
                "SELECT content FROM kb_chat_message WHERE id = ?", String.class, assistantMessageId));
        assertEquals("[]", jdbcTemplate.queryForObject(
                "SELECT citations FROM kb_chat_message WHERE id = ?", String.class, assistantMessageId));
        assertTrue(jdbcTemplate.queryForObject(
                "SELECT model FROM kb_chat_message WHERE id = ?", String.class, assistantMessageId) == null);
        assertEquals(8, chatMessages(tokenA, sessionId).size(), "会话应累计 8 条消息（4 轮问答）");
    }

    // ------------------------------------------------------------------ 场景 9：重索引

    @Test
    @Order(9)
    void reindexRebuildsChunksAndElasticsearchDocuments() throws Exception {
        long oldChunkId = jdbcTemplate.queryForObject(
                "SELECT id FROM kb_chunk WHERE document_id = ?", Long.class, onboardingDocId);
        assertEquals(1L, count("SELECT COUNT(*) FROM kb_ingest_task WHERE document_id = ?", onboardingDocId));

        JsonNode reindex = ok(exchange(HttpMethod.POST, "/api/v1/documents/" + onboardingDocId + "/reindex", null, tokenA));
        assertEquals(onboardingDocId, reindex.path("documentId").asLong());
        long newTaskId = reindex.path("taskId").asLong();
        assertNotEquals(onboardingTaskId, newTaskId, "重索引应创建新的入库任务");
        assertEquals("PENDING", reindex.path("status").asText());
        assertEquals("onboarding.md", reindex.path("fileName").asText());

        JsonNode ready = awaitDocument(tokenA, onboardingDocId, "READY");
        assertEquals(1, ready.path("chunkCount").asInt());
        assertTrue(isNullOrMissing(ready.path("errorMessage")), () -> "重索引后 errorMessage 应为空: " + ready);
        assertTrue(ready.path("indexedAt").isTextual());

        // 切片被重建（新行 id 变化），旧切片不残留
        long newChunkId = jdbcTemplate.queryForObject(
                "SELECT id FROM kb_chunk WHERE document_id = ?", Long.class, onboardingDocId);
        assertNotEquals(oldChunkId, newChunkId, "重索引后应重建 kb_chunk 行");
        assertEquals(1L, count("SELECT COUNT(*) FROM kb_chunk WHERE document_id = ?", onboardingDocId));
        assertEquals(2L, count("SELECT COUNT(*) FROM kb_ingest_task WHERE document_id = ?", onboardingDocId),
                "旧任务保留 + 新任务各 1 条");
        assertEquals(1L, count("SELECT COUNT(*) FROM kb_ingest_task WHERE id = ? AND status = 'SUCCESS' AND attempt = 1",
                newTaskId));
        assertEquals(1L, count("SELECT COUNT(*) FROM kb_document WHERE id = ? AND status = 'READY' AND chunk_count = 1",
                onboardingDocId));

        // ES 中旧切片已被删除/替换，没有重复文档
        assertEquals(2L, esCountForKb(kbId));
        assertEquals(1L, esTermCount("documentId", onboardingDocId));
        assertEquals(1L, esTermCount("documentId", refundDocId));

        // 重建后检索仍然命中
        JsonNode hybrid = ok(retrieve(tokenA, kbId, "入职", "HYBRID", null, null));
        assertEquals(onboardingDocId, hybrid.path("hits").get(0).path("documentId").asLong());
        assertTrue(hybrid.path("hits").get(0).path("content").asText().contains("工牌"));
    }

    // ------------------------------------------------------------------ 场景 10：删除文档

    @Test
    @Order(10)
    void deletingDocumentCleansMysqlElasticsearchAndStorage() throws Exception {
        JsonNode upload = uploadDocument(tokenA, kbId, "delete-me.md", DELETE_DOC);
        long deleteDocId = upload.path("documentId").asLong();
        assertTrue(deleteDocId > 0);
        String storageKey = jdbcTemplate.queryForObject(
                "SELECT storage_key FROM kb_document WHERE id = ?", String.class, deleteDocId);
        Path storedFile = storagePath(storageKey);

        awaitDocument(tokenA, deleteDocId, "READY");
        assertEquals(3L, esCountForKb(kbId), "删除前应有 3 个切片");
        assertEquals(3L, storageFileCount(), "删除前应有 3 个存储文件");
        assertTrue(Files.isRegularFile(storedFile));

        JsonNode deleted = ok(exchange(HttpMethod.DELETE, "/api/v1/documents/" + deleteDocId, null, tokenA));
        assertTrue(isNullOrMissing(deleted), () -> "删除接口 data 应为空: " + deleted);

        // MySQL：文档软删除、切片与任务清理
        assertEquals("DELETED", jdbcTemplate.queryForObject(
                "SELECT status FROM kb_document WHERE id = ?", String.class, deleteDocId));
        assertEquals(0L, count("SELECT COUNT(*) FROM kb_chunk WHERE document_id = ?", deleteDocId));
        assertEquals(0L, count("SELECT COUNT(*) FROM kb_ingest_task WHERE document_id = ?", deleteDocId));
        assertFalse(Files.exists(storedFile), "删除文档后应清理本地存储文件: " + storedFile);
        assertEquals(2L, storageFileCount());

        // ES：文档切片被删除，其他文档不受影响
        assertEquals(2L, esCountForKb(kbId));
        assertEquals(0L, esTermCount("documentId", deleteDocId));
        assertEquals(1L, esTermCount("documentId", refundDocId));
        assertEquals(1L, esTermCount("documentId", onboardingDocId));

        // 已删除文档不可再访问、重建或重复删除
        expectError(exchange(HttpMethod.GET, "/api/v1/documents/" + deleteDocId, null, tokenA), 4040, "文档不存在");
        expectError(exchange(HttpMethod.GET, "/api/v1/documents/" + deleteDocId + "/chunks?page=1&size=20", null, tokenA),
                4040, "文档不存在");
        expectError(exchange(HttpMethod.POST, "/api/v1/documents/" + deleteDocId + "/reindex", null, tokenA),
                4040, "文档不存在");
        expectError(exchange(HttpMethod.DELETE, "/api/v1/documents/" + deleteDocId, null, tokenA), 4040, "文档不存在");

        // 文档列表不再包含已删除文档；检索也不会返回它
        JsonNode docs = ok(exchange(HttpMethod.GET,
                "/api/v1/knowledge-bases/" + kbId + "/documents?page=1&size=50", null, tokenA));
        assertFalse(containsId(docs.path("records"), deleteDocId), "文档列表不应包含已删除文档");
        assertTrue(containsId(docs.path("records"), refundDocId));
        assertTrue(containsId(docs.path("records"), onboardingDocId));

        JsonNode hybrid = ok(retrieve(tokenA, kbId, "蓝鲸计划", "HYBRID", null, null));
        for (JsonNode hit : hybrid.path("hits")) {
            assertNotEquals(deleteDocId, hit.path("documentId").asLong(), "检索不应返回已删除文档的切片");
        }
    }

    private static boolean containsId(JsonNode records, long id) {
        if (records == null || !records.isArray()) {
            return false;
        }
        for (JsonNode record : records) {
            if (record.path("id").asLong() == id) {
                return true;
            }
        }
        return false;
    }
}
