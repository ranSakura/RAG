package io.github.ransakura.rag.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.amqp.rabbit.core.ChannelCallback;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 集成测试基类：真实 HTTP + 真实 MySQL/RabbitMQ/Elasticsearch，Embedding 与 Chat 强制使用 mock。
 *
 * <p>关键约束：</p>
 * <ul>
 *   <li>{@code app.embedding.provider=mock} 与 {@code app.chat.provider=mock} 在 {@link #registerBaseProperties}
 *       中强制校验，任何覆盖值试图切换为真实 provider 都会直接让测试失败，保证绝不访问外网模型服务；</li>
 *   <li>{@code security.jwt.secret} 使用测试专用假值；</li>
 *   <li>数据库、RabbitMQ、Elasticsearch 使用 Testcontainers 随机端口；ES 索引使用测试专用索引名；</li>
 *   <li>ES 的 IK 分词插件不属于基础镜像，CI 中无法离线获取，因此集成测试通过
 *       {@code app.elasticsearch.index-analyzer/search-analyzer=cjk} 使用 ES 内置的 cjk 分词器；
 *       生产默认仍是 ik_max_word/ik_smart（见 {@code EsChunkIndexerMappingTest}）。</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
abstract class IntegrationTestBase {

    protected static final String MOCK_ANSWER = "根据知识库检索到的资料，相关信息见引用来源。[1]";
    protected static final String REFUSAL_TEXT = "知识库中没有足够依据";
    protected static final String MOCK_CHAT_MODEL = "mock-chat";
    protected static final String MOCK_EMBEDDING_MODEL = "mock-embedding";
    protected static final String TEST_PASSWORD = "ItPassw0rd!123";

    protected static final String REFUND_DOC = "# 退款政策\n\n订单签收后 7 天内可申请无理由退款。退款将在审核通过后 3 个工作日内原路退回。\n";
    protected static final String ONBOARDING_DOC = "# 入职指南\n\n新员工入职第一天需到行政前台领取工牌和办公电脑，并完成账号开通。\n";
    protected static final String DELETE_DOC = "# 临时文档\n\n这是一份用于验证删除流程的临时文档，内容包含唯一关键字：蓝鲸计划。\n";

    @LocalServerPort
    protected int port;

    @Autowired
    protected TestRestTemplate restTemplate;

    @Autowired
    protected JdbcTemplate jdbcTemplate;

    @Autowired
    protected ObjectMapper objectMapper;

    @Autowired
    protected RabbitTemplate rabbitTemplate;

    @Autowired
    protected RabbitListenerEndpointRegistry listenerRegistry;

    @Value("${app.embedding.provider}")
    protected String embeddingProvider;

    @Value("${app.chat.provider}")
    protected String chatProvider;

    @Value("${security.jwt.secret}")
    protected String jwtSecret;

    @Value("${app.embedding.api-key:}")
    protected String embeddingApiKey;

    @Value("${app.chat.api-key:}")
    protected String chatApiKey;

    @Value("${app.storage-dir}")
    protected String storageDir;

    protected final HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    @BeforeEach
    void assertMockProvidersAndIsolatedSecrets() {
        assertEquals("mock", embeddingProvider, "集成测试必须强制使用 mock embedding，禁止调用真实模型服务");
        assertEquals("mock", chatProvider, "集成测试必须强制使用 mock chat，禁止调用真实模型服务");
        assertEquals(TestEnvironment.JWT_SECRET, jwtSecret, "JWT secret 必须来自集成测试覆盖值，而不是 .env 或环境变量");
        assertEquals("", embeddingApiKey, "集成测试上下文不得携带真实 embedding API Key");
        assertEquals("", chatApiKey, "集成测试上下文不得携带真实对话 API Key");
    }

    /**
     * 注册基础动态属性（Testcontainers 地址 + 强制 mock 的 app.* 配置 + 假 JWT secret），
     * 并应用测试类自己的覆盖项。由各集成测试类的 {@code @DynamicPropertySource} 静态方法调用。
     */
    protected static void registerBaseProperties(DynamicPropertyRegistry registry, Map<String, String> overrides) {
        Map<String, String> properties = baseProperties();
        if (overrides != null) {
            properties.putAll(overrides);
        }
        if (!"mock".equals(properties.get("app.embedding.provider"))
                || !"mock".equals(properties.get("app.chat.provider"))) {
            throw new IllegalStateException("集成测试必须保持 app.embedding.provider=mock 且 app.chat.provider=mock");
        }
        if (properties.get("app.embedding.api-key") == null || !properties.get("app.embedding.api-key").isEmpty()
                || properties.get("app.chat.api-key") == null || !properties.get("app.chat.api-key").isEmpty()) {
            throw new IllegalStateException("集成测试上下文不得注入真实的 embedding/chat API Key");
        }
        properties.forEach((key, value) -> registry.add(key, () -> value));
    }

    private static Map<String, String> baseProperties() {
        TestEnvironment environment = TestEnvironment.startFresh();
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("spring.datasource.url", environment.jdbcUrl());
        properties.put("spring.datasource.username", TestEnvironment.DATABASE_USERNAME);
        properties.put("spring.datasource.password", TestEnvironment.DATABASE_PASSWORD);
        properties.put("spring.rabbitmq.host", environment.amqpHost());
        properties.put("spring.rabbitmq.port", String.valueOf(environment.amqpPort()));
        properties.put("spring.rabbitmq.username", environment.amqpUsername());
        properties.put("spring.rabbitmq.password", environment.amqpPassword());
        properties.put("spring.rabbitmq.virtual-host", "/");
        properties.put("spring.elasticsearch.uris", environment.elasticsearchUrl());
        properties.put("management.health.redis.enabled", "false");
        properties.put("management.endpoint.health.show-details", "never");

        properties.put("app.elasticsearch.url", environment.elasticsearchUrl());
        properties.put("app.elasticsearch.index", TestEnvironment.ELASTICSEARCH_INDEX);
        properties.put("app.elasticsearch.index-analyzer", "cjk");
        properties.put("app.elasticsearch.search-analyzer", "cjk");

        properties.put("security.jwt.secret", TestEnvironment.JWT_SECRET);
        properties.put("security.jwt.expire", TestEnvironment.JWT_EXPIRE);
        properties.put("app.storage-dir", environment.storageDir().toString());

        // 强制 mock Embedding / Chat，绝不访问外网；api-key/base-url 清空，防止 .env 中的真实配置泄漏进测试上下文
        properties.put("app.embedding.provider", "mock");
        properties.put("app.embedding.base-url", "");
        properties.put("app.embedding.api-key", "");
        properties.put("app.embedding.model", MOCK_EMBEDDING_MODEL);
        properties.put("app.embedding.dimensions", "1024");
        properties.put("app.embedding.batch-size", "16");
        properties.put("app.embedding.max-retries", "2");
        properties.put("app.embedding.retry-backoff-ms", "300");
        properties.put("app.embedding.mock-failure-count", "0");

        properties.put("app.chat.provider", "mock");
        properties.put("app.chat.base-url", "");
        properties.put("app.chat.api-key", "");
        properties.put("app.chat.model", MOCK_CHAT_MODEL);
        properties.put("app.chat.refusal-text", REFUSAL_TEXT);
        properties.put("app.chat.mock-delay-ms", "1");
        properties.put("app.chat.mock-chunk-chars", "8");
        properties.put("app.chat.mock-failure-count", "0");
        properties.put("app.chat.sse-timeout-ms", "30000");
        properties.put("app.chat.history-rounds", "3");
        properties.put("app.chat.history-max-tokens", "800");

        properties.put("app.chunking.size", "600");
        properties.put("app.chunking.overlap", "80");
        properties.put("app.retrieval.default-top-k", "5");
        properties.put("app.retrieval.max-top-k", "20");
        properties.put("app.retrieval.candidate-size", "20");
        properties.put("app.retrieval.rrf-k", "60");
        // mock embedding 是伪随机向量，向量相似度没有语义；设为 0.99 使“无 BM25 命中”时问答确定性拒答
        properties.put("app.retrieval.min-vector-score", "0.99");
        properties.put("app.rerank.enabled", "false");

        properties.put("app.ingest.publish-timeout-seconds", "5");
        properties.put("app.ingest.publish-retry-delay-seconds", "60");
        properties.put("app.ingest.processing-timeout-seconds", "600");
        // 测试期间关闭定时恢复扫描干扰，避免慢机器上把 PROCESSING 任务误重置
        properties.put("app.ingest.recovery-interval-ms", "3600000");
        properties.put("app.ingest.recovery-batch-size", "50");
        return properties;
    }

    protected String baseUrl() {
        return "http://127.0.0.1:" + port;
    }

    // ------------------------------------------------------------------ HTTP API 辅助方法

    protected ResponseEntity<JsonNode> exchange(HttpMethod method, String path, Object requestBody, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) {
            headers.setBearerAuth(token);
        }
        HttpEntity<Object> entity = new HttpEntity<>(requestBody, headers);
        return restTemplate.exchange(baseUrl() + path, method, entity, JsonNode.class);
    }

    protected static JsonNode ok(ResponseEntity<JsonNode> response) {
        assertEquals(200, response.getStatusCode().value(), () -> "HTTP 状态码应为 200，响应: " + response.getBody());
        JsonNode body = response.getBody();
        assertNotNull(body, "响应体不应为空");
        assertEquals(0, body.path("code").asInt(), () -> "期望业务 code=0，实际响应: " + body);
        return body.path("data");
    }

    protected static void expectError(ResponseEntity<JsonNode> response, int expectedCode, String expectedMessagePart) {
        assertEquals(200, response.getStatusCode().value(), () -> "业务错误应返回 HTTP 200，响应: " + response.getBody());
        JsonNode body = response.getBody();
        assertNotNull(body, "响应体不应为空");
        assertEquals(expectedCode, body.path("code").asInt(), () -> "期望业务 code=" + expectedCode + "，实际响应: " + body);
        if (expectedMessagePart != null) {
            String message = body.path("message").asText();
            assertTrue(message.contains(expectedMessagePart),
                    () -> "期望错误消息包含 [" + expectedMessagePart + "]，实际: " + message);
        }
    }

    protected static boolean isNullOrMissing(JsonNode node) {
        return node == null || node.isNull() || node.isMissingNode();
    }

    protected static Map<String, Object> body(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            map.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
        }
        return map;
    }

    protected String registerAndLogin(String username) {
        JsonNode user = ok(exchange(HttpMethod.POST, "/api/v1/auth/register",
                body("username", username, "password", TEST_PASSWORD), null));
        assertEquals(username, user.path("username").asText());
        assertTrue(user.path("id").asLong() > 0, "注册应返回用户 id");
        return login(username);
    }

    protected String login(String username) {
        JsonNode data = ok(exchange(HttpMethod.POST, "/api/v1/auth/login",
                body("username", username, "password", TEST_PASSWORD), null));
        String token = data.path("token").asText();
        assertFalse(token.isBlank(), "登录响应应包含 token");
        return token;
    }

    protected long createKnowledgeBase(String token, String name, String visibility) {
        Map<String, Object> request = body("name", name, "description", "集成测试知识库");
        if (visibility != null) {
            request.put("visibility", visibility);
        }
        JsonNode data = ok(exchange(HttpMethod.POST, "/api/v1/knowledge-bases", request, token));
        long id = data.path("id").asLong();
        assertTrue(id > 0, "创建知识库应返回 id");
        return id;
    }

    protected ResponseEntity<JsonNode> upload(String token, long kbId, String fileName, String content) {
        ByteArrayResource resource = new ByteArrayResource(content.getBytes(StandardCharsets.UTF_8)) {
            @Override
            public String getFilename() {
                return fileName;
            }
        };
        MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        form.add("file", resource);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        headers.setBearerAuth(token);
        return restTemplate.exchange(baseUrl() + "/api/v1/knowledge-bases/" + kbId + "/documents",
                HttpMethod.POST, new HttpEntity<>(form, headers), JsonNode.class);
    }

    /** 上传并返回 DocumentUploadResponse 的 data 节点，同时校验 HTTP 200 + code=0。 */
    protected JsonNode uploadDocument(String token, long kbId, String fileName, String content) {
        return ok(upload(token, kbId, fileName, content));
    }

    protected JsonNode getDocument(String token, long documentId) {
        return ok(exchange(HttpMethod.GET, "/api/v1/documents/" + documentId, null, token));
    }

    protected JsonNode awaitDocument(String token, long documentId, String expectedStatus) {
        return awaitDocument(token, documentId, expectedStatus, Duration.ofSeconds(60));
    }

    /**
     * 轮询文档状态直到达到期望值。期望 READY 时若文档进入 FAILED 会立刻失败并带上 errorMessage，
     * 避免把入库失败误报成超时。
     */
    protected JsonNode awaitDocument(String token, long documentId, String expectedStatus, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        JsonNode last = null;
        while (System.nanoTime() < deadline) {
            last = getDocument(token, documentId);
            String status = last.path("status").asText();
            if (expectedStatus.equals(status)) {
                return last;
            }
            if ("FAILED".equals(status) && !"FAILED".equals(expectedStatus)) {
                throw new AssertionError("文档入库失败: documentId=" + documentId
                        + ", status=" + status + ", errorMessage=" + last.path("errorMessage").asText());
            }
            sleep(300);
        }
        throw new AssertionError("等待文档状态 " + expectedStatus + " 超时(" + timeout.toSeconds() + "s)，documentId="
                + documentId + "，最后响应: " + last);
    }

    protected ResponseEntity<JsonNode> retrieve(String token, long kbId, String query, String mode, Integer topK, Boolean rerank) {
        ObjectNode request = objectMapper.createObjectNode();
        request.put("query", query);
        if (mode != null) {
            request.put("mode", mode);
        }
        if (topK != null) {
            request.put("topK", topK);
        }
        if (rerank != null) {
            request.put("rerank", rerank);
        }
        return exchange(HttpMethod.POST, "/api/v1/knowledge-bases/" + kbId + "/retrieval", request, token);
    }

    protected long createChatSession(String token, long kbId, String title) {
        JsonNode data = ok(exchange(HttpMethod.POST, "/api/v1/knowledge-bases/" + kbId + "/chat-sessions",
                body("title", title), token));
        long id = data.path("id").asLong();
        assertTrue(id > 0, "创建会话应返回 id");
        return id;
    }

    protected JsonNode askNonStream(String token, long sessionId, String question) {
        return ok(exchange(HttpMethod.POST, "/api/v1/chat-sessions/" + sessionId + "/messages?stream=false",
                body("question", question), token));
    }

    protected JsonNode chatMessages(String token, long sessionId) {
        return ok(exchange(HttpMethod.GET, "/api/v1/chat-sessions/" + sessionId + "/messages?page=1&size=50", null, token))
                .path("records");
    }

    /**
     * 通过真实 HTTP 调用 SSE 问答（不传 stream 参数，走 SseEmitter 分支）。
     * 使用 Java 原生 HttpClient（HTTP/1.1），避免测试客户端对 text/event-stream 的额外封装。
     */
    protected SseResult askSse(String token, long sessionId, String question) throws Exception {
        String payload = objectMapper.writeValueAsString(body("question", question));
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl() + "/api/v1/chat-sessions/" + sessionId + "/messages"))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new SseResult(response.statusCode(), response.headers(), parseSse(response.body()));
    }

    protected static List<SseEvent> parseSse(String body) {
        List<SseEvent> events = new ArrayList<>();
        if (body == null || body.isBlank()) {
            return events;
        }
        String eventName = null;
        StringBuilder data = new StringBuilder();
        for (String line : body.split("\\r?\\n", -1)) {
            if (line.isEmpty()) {
                if (eventName != null || data.length() > 0) {
                    events.add(new SseEvent(eventName == null ? "message" : eventName, data.toString()));
                }
                eventName = null;
                data.setLength(0);
                continue;
            }
            if (line.startsWith(":")) {
                continue;
            }
            int colon = line.indexOf(':');
            String field = colon < 0 ? line : line.substring(0, colon);
            String value = colon < 0 ? "" : line.substring(colon + 1);
            if (value.startsWith(" ")) {
                value = value.substring(1);
            }
            if ("event".equals(field)) {
                eventName = value;
            } else if ("data".equals(field)) {
                if (data.length() > 0) {
                    data.append('\n');
                }
                data.append(value);
            }
        }
        if (eventName != null || data.length() > 0) {
            events.add(new SseEvent(eventName == null ? "message" : eventName, data.toString()));
        }
        return events;
    }

    // ------------------------------------------------------------------ 数据库 / ES / 存储 / RabbitMQ 辅助方法

    protected long count(String sql, Object... args) {
        Long value = jdbcTemplate.queryForObject(sql, Long.class, args);
        return value == null ? 0L : value;
    }

    protected HttpResponse<String> es(HttpMethod method, String path, String jsonBody) throws Exception {
        TestEnvironment environment = TestEnvironment.current();
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(environment.elasticsearchUrl() + path))
                .timeout(Duration.ofSeconds(15));
        if (jsonBody == null) {
            builder.method(method.name(), HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json");
            builder.method(method.name(), HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    protected JsonNode esSearch(String queryJson) throws Exception {
        HttpResponse<String> response = es(HttpMethod.POST,
                "/" + TestEnvironment.ELASTICSEARCH_INDEX + "/_search", queryJson);
        assertEquals(200, response.statusCode(), () -> "ES _search 失败: " + response.body());
        return objectMapper.readTree(response.body());
    }

    protected long esTermCount(String field, long value) throws Exception {
        JsonNode root = esSearch("{\"query\":{\"term\":{\"" + field + "\":" + value + "}},\"track_total_hits\":true}");
        return root.path("hits").path("total").path("value").asLong();
    }

    protected long esCountForKb(long kbId) throws Exception {
        return esTermCount("kbId", kbId);
    }

    protected Path storagePath(String storageKey) {
        return Path.of(storageDir).toAbsolutePath().normalize().resolve(storageKey);
    }

    protected long storageFileCount() throws IOException {
        Path root = Path.of(storageDir).toAbsolutePath().normalize();
        if (!Files.exists(root)) {
            return 0L;
        }
        try (Stream<Path> paths = Files.walk(root)) {
            return paths.filter(Files::isRegularFile).count();
        }
    }

    /** 队列中当前 Ready 的消息数（被动声明，不创建队列）。 */
    protected int queueReadyMessages(String queue) {
        ChannelCallback<Integer> callback = channel -> channel.queueDeclarePassive(queue).getMessageCount();
        Integer count = rabbitTemplate.execute(callback);
        return count == null ? 0 : count;
    }

    protected void awaitQueueCount(String queue, int expected, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        int last = -1;
        while (System.nanoTime() < deadline) {
            last = queueReadyMessages(queue);
            if (last == expected) {
                return;
            }
            sleep(200);
        }
        throw new AssertionError("等待队列 " + queue + " 消息数=" + expected + " 超时(" + timeout.toSeconds()
                + "s)，最后观测值=" + last);
    }

    protected static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("测试等待被中断", ex);
        }
    }

    protected record SseEvent(String event, String data) {
    }

    protected record SseResult(int status, java.net.http.HttpHeaders headers, List<SseEvent> events) {

        List<SseEvent> events(String name) {
            return events.stream().filter(event -> name.equals(event.event())).toList();
        }

        List<String> eventNames() {
            return events.stream().map(SseEvent::event).toList();
        }

        String header(String name) {
            return headers.firstValue(name).orElse("");
        }
    }
}
