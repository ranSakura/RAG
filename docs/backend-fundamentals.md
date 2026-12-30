# 后端基础与项目回扣（RAG 知识库 · Day 1–Day 5 完成版 + 2026-12-30 更新）

> 这份文档回答两个问题：**这些后端基础是什么、为什么重要**，以及**它们在本项目里具体落在哪一行行为上**。  
> 配套：[README](../README.md)、[架构说明](architecture.md)、[接口文档](api.md)、[数据模型](data-model.md)、[Day 1 验收报告](day1-report.md)、[Day 2 验收报告](day2-report.md)、[Day 3 验收报告](day3-report.md)、[Day 4 验收报告](day4-report.md)、[Day 5 评测与工程报告](day5-report.md)、[评测报告](evaluation-report.md)、[学习手册](learning-guide.md)、[简历素材](resume-project.md)。  
> **基线口径（历史）**：正文按 Day 1–4 的 `0.4.0 / day4` 阶段撰写（代码提交 `3169ca5`，Day 2 `15ea9bb`，Day 1 `6bbf720`），单测 86 个/19 个测试类，默认 Mock Embedding 与 Mock ChatClient，Rerank 关闭，ES 使用 cjk analyzer；正文中“Mock 默认 / 未真实验证 / 未做评测 / Day 5+ 规划”等是该基线当时状态。  
> **当前更新（2026-12-30，Day 5 完成）**：真实 Embedding（SiliconFlow `BAAI/bge-m3`，1024 维）与真实 LLM（DeepSeek `deepseek-flash`）已验证，Day 2 35/35、Day 3 14/14、Day 4 27/27 验收在真实模型下回归通过；ES 文本字段切为 IK 8.11.4（`ik_max_word` 索引、`ik_smart` 查询）。Day 5 完成 28 篇文档 / 769 chunks、60 题（30 single_doc、12 multi_doc、14 unanswerable、4 permission）的检索与回答评测，以及真实 Rerank 检索对比；新增 Testcontainers 2.0.5 集成测试 12 个和 GitHub Actions 工作流。当前 **88 个单测（21 类）+ 12 个集成测试**；CI 工作流已实跑通过（GitHub Actions run 52763375978，commit 8943705）。检索 Hit@5：VECTOR .690476 / HYBRID .833333 / HYBRID_RERANK .904762；回答 v4：可回答 42/42 带引用、引用精确率 .238994、回答覆盖率 .761905、不可回答拒答规则口径 14/14（其中 4 条仍带引用）、chat_errors=0、延迟 avg 2985.04ms/P95 7371ms。Rerank 只做了检索对比且默认关闭；`kb_retrieval_log` 仍为空，未做人工语义标注/Rerank 答案评测；LLM 评测设 `LLM_MAX_TOKENS=4096`（默认 1024 会被 thinking token 吃满）。完整口径见 [day5-report.md](day5-report.md)。

## 1. 先看一张后端地图

一个最普通的后端请求（本项目登录接口）大致经过：

```text
HTTP 请求
  → Tomcat（连接、线程、解析 HTTP）
  → Filter（TraceIdFilter → Spring Security 的 FilterChain → JwtAuthenticationFilter）
  → DispatcherServlet（Spring MVC 找 Controller、做参数绑定/校验）
  → Controller（协议层：接收请求、返回 Result）
  → Service（业务层：权限、事务、规则）
  → Mapper（持久层：MyBatis-Plus）
  → MySQL（约束、索引、事务）
  → 响应序列化（JSON）
```

Day 4 之后，项目里实际有三类路径：

```text
同步路径（登录/查询/上传受理/重索引触发/删除）：
HTTP → Filter → Controller → Service → MySQL（→ 需要时调用 ES/注册 afterCommit）

异步入库路径（上传提交之后）：
afterCommit → RabbitMQ → 消费者 → 解析/切块/Embedding → MySQL kb_chunk + Elasticsearch → 任务/文档状态

检索与对话路径（Day 3/4）：
POST /knowledge-bases/{kbId}/retrieval：
HTTP → Filter → Controller → RetrievalService → MySQL（KB 权限/READY 文档）→ EmbeddingService（查询向量）
     → ES（BM25 + kNN，按 kbId/READY 文档过滤）→ RRF → [Rerank] → grounding → hits

POST /chat-sessions/{sessionId}/messages：
HTTP → Filter → Controller → ChatService → MySQL（会话归属、USER 落库、历史）
     → RetrievalService（HYBRID 检索）→ grounding？
        无证据：固定拒答 → 保存 ASSISTANT → 返回/SSE
        有证据：ChatPromptBuilder → ChatClient（Mock/OpenAI 兼容）→ 引用解析 → 保存 ASSISTANT
     → 非流式 JSON，或 SSE delta* → citations → done（失败 error）
```

横切关注点：配置（`application.yml` / `.env`）、异常处理（`@RestControllerAdvice`）、迁移（Flyway）、文件存储（`LocalFileStorage`）、消息（RabbitMQ）、搜索与检索（Elasticsearch/BM25/kNN/RRF）、模型调用（Embedding/LLM/Rerank）、流式传输（SSE 与异步分派）、容器（Docker Compose）、测试（JUnit/Mockito、Testcontainers 集成测试、四套验收脚本、Day 5 评测）。

**面试表达建议**：不要按"我用了 Spring Boot、MyBatis、MySQL、RabbitMQ、Elasticsearch、LLM"报菜名；按"一个请求从入口到数据库被哪些机制保障、一条文档从上传到可检索经过哪些状态与补偿、一个问题从检索到引用/拒答经过哪些判定与失败边界"讲。项目当前是一个**单体分层 Java 后端 + 同进程的 MQ 消费者 + 外部 MySQL/RabbitMQ/ES/本地磁盘 + 可替换的 Mock/OpenAI 兼容模型客户端**，不要把它说成微服务或分布式系统；默认配置仍为 Mock/Chat mock，但 Day 5 已用真实 BGE-M3 与 DeepSeek Flash 完成验收回归和 60 题评测；Rerank 仅做检索对比且默认关闭，评测集是固定合成集。这些边界要主动讲。

## 2. HTTP、REST 与统一响应

### 2.1 请求和响应

- 请求：方法（GET/POST/PATCH/DELETE）、URL、请求头（`Authorization`、`Content-Type`、`Accept`、`X-Trace-Id`）、请求体（JSON、multipart 或 SSE 请求的 JSON body）。
- 响应：状态码、响应头（含 `Content-Type`、`X-Trace-Id`、SSE 的 `Cache-Control`/`X-Accel-Buffering`）、响应体。
- 语义：
  - `GET` 查询，理论上幂等且无副作用（会话列表/消息列表/检索不走 GET）；
  - `POST` 创建或执行动作（注册、登录、上传、**重索引 `POST /documents/{id}/reindex`**、**检索 `POST /knowledge-bases/{kbId}/retrieval`**、**创建会话**、**提问 `POST /chat-sessions/{sessionId}/messages`**）；检索/提问是"动作型 POST"，不是 REST 资源创建；
  - `PATCH` 局部更新（本项目知识库 `name/description/visibility` 的白名单更新）；
  - `DELETE` 删除（**Day 2 文档删除**：状态置 `DELETING`→`DELETED`，清理 chunk/任务/ES，提交后删文件；知识库仍只允许删除没有未删除文档的库；会话/消息没有删除接口）。
- 查询参数用于过滤/分页（`page`、`size`），路径参数用于资源 id（`{kbId}`、`{documentId}`、`{sessionId}`），JSON body 用于结构化输入；文件上传必须用 `multipart/form-data`，不是 JSON。
- Day 2 新增的读取接口：`GET /documents/{documentId}`（轮询状态）、`GET /documents/{documentId}/chunks`（分页查看 chunk，仅所有者）。reindex 是"动作型 POST"，每次调用会创建新的入库任务；只有 `READY`/`FAILED` 状态允许，重复调用在 `PENDING` 后会返回 4090。
- Day 3 新增：`POST /api/v1/knowledge-bases/{kbId}/retrieval`，body `{query, topK?, mode?, rerank?}`；只读、不改数据，但没有做成 GET（查询体较长、语义是"执行一次检索"）。它可以返回 HTTP 200 + `Result<RetrievalResponse>`；同类的"无副作用"不自动等于 GET。
- Day 4 新增：`POST/GET /api/v1/knowledge-bases/{kbId}/chat-sessions`、`GET /api/v1/chat-sessions/{sessionId}/messages?page&size`、`POST /api/v1/chat-sessions/{sessionId}/messages`（body `{question, topK?}`）。提问接口**同时支持两种响应形态**：默认或 `stream=true` 返回 `text/event-stream`（SSE），`stream=false` 返回 JSON `Result<ChatAskResponse>`。流式与非流式共用同一 Service 逻辑，但 HTTP 契约、错误形态、落库时机不同，读代码/写客户端时要分开看。

### 2.2 为什么本项目"HTTP 状态码总是 200，业务码在 body 里"？

本项目的统一响应是：

```json
{"code": 0, "message": "success", "data": {}, "traceId": "..."}
```

错误使用 HTTP 200 + 非 0 `code`（例如 4010、4030、4040、4090、6001、6002）。这是**统一协议约定**，优点是前端和验收脚本只需处理一种响应格式，网关/客户端不因业务失败抛出传输层异常；缺点是：

- 仅看 HTTP 状态码的监控会漏掉 401/403/400 类错误，必须结合 `code`、日志或后续指标；
- 不符合严格的 REST/HTTP 语义（真正 REST 会把未认证映射到 401、无权限映射到 403、冲突映射到 409 等）。

这是项目有意做的取舍，**面试要主动说明**，不要说"HTTP 200 就代表成功"。`GlobalExceptionHandler` 对系统异常也只返回 HTTP 200 + 5000，真实线上应额外暴露 5xx 给监控或单独处理（可作为反问/改进点）。

**异步流程要特别解释**：上传返回 200 + `PENDING` 只表示"受理成功"，不表示解析/索引成功；后续失败不会改变已返回的 HTTP 响应，而是体现在文档 `status=FAILED` 与 `errorMessage` 上。调用方要轮询 `GET /documents/{id}`（或看 chunks），不能把上传接口的 200 当作入库完成。

**SSE 流程要特别解释（Day 4）**：`POST /chat-sessions/{sessionId}/messages` 的流式模式一旦开始，HTTP 状态就是 200、`Content-Type: text/event-stream`；之后的检索失败（6003/6004）、LLM 失败（6003）、未预期异常（5000）都通过 `event: error` 的 `data` 里 `code` 表达，**不会再改 HTTP 状态码，也没有业务 `Result` 包装**；而校验/归属错误发生在流开始之前，仍是 HTTP 200 + JSON `Result`（code 4001/4030/4040）。同一接口"错误长什么样"取决于失败发生在建立流之前还是之后——这是 SSE 与统一响应协议叠加时的真实边界，也是 Day 4 修过 bug 的地方（见 6.3 与 10.3）。

### 2.3 分页

`PageResult<T>` 包含 `page`（从 1 开始）、`size`（1..100）、`total`、`records`。先单独查总数，再查当前页数据（`LIMIT/OFFSET`）。这对正确性和实现难度最友好；大表深分页的优化（游标分页/延迟关联）是后续可扩展话题，当前没有做。Day 2 的 `GET /documents/{id}/chunks` 和 Day 4 的 `GET /chat-sessions/{sessionId}/messages` 都复用这套分页与参数校验（`page>=1`、`size<=100`）。消息列表按 `id ASC` 取（对话时间顺序），会话列表按 `updated_at DESC, id DESC` 取（最近活跃在前）；`total` 与 `records` 是两次查询，不是同一快照——并发写入下 `total` 可能和 `records` 不一致，当前没有用游标/事务快照解决。

### 2.4 接口文档

`springdoc` 自动读取 Controller 和 DTO 生成 OpenAPI JSON，Knife4j 提供 `/doc.html` 页面。注解是活文档，但**字段校验规则、业务异常与权限语义、SSE 事件契约**仍需要手写说明；[api.md](api.md) 就是人工维护的契约，修改接口时要同步。Day 2 新增的 chunks/reindex/delete、Day 3 的 retrieval、Day 4 的 chat-sessions/messages 与 SSE 事件以 Controller 与 `api.md` 为准；OpenAPI 能列出接口/DTO，但不会自动表达 "event: delta/citations/done/error" 的语义。Day 3/4 验收脚本都先检查 OpenAPI 中是否暴露对应接口，再跑功能断言。

## 3. Spring Boot 与 Spring MVC

### 3.1 IoC 与依赖注入

- 容器管理对象（Bean）的创建、依赖和生命周期；本项目用构造器注入（Service 的依赖用 `private final` + 构造器）。
- 好处：依赖显式、容易写单测（直接 `new` Service 并传入 mock）、不容易出现循环依赖。
- `@Component` / `@Service` / `@RestController` 是语义化注解；`@Configuration` 里的 `@Bean` 用来装配第三方/需要手工配置的对象（如 `PasswordEncoder`、`SecurityFilterChain`、OpenAPI、Rabbit 拓扑、ES `RestClient`）。
- `@ConfigurationProperties(prefix = "...")` 把 `application.yml` 里的配置绑定成属性类：认证用的 `JwtProperties`，Day 2 的 `IngestProperties`、`EmbeddingProperties`、`ElasticsearchProperties`，Day 3/4 的 `RetrievalProperties`、`RerankProperties`、`ChatProperties` 等。配置集中绑定后，Service 不直接散落读 `@Value`，也方便单测构造（测试直接 new 一个属性对象设默认值）。

### 3.2 自动配置与 Starter

`spring-boot-starter-web` 带来 Spring MVC/Tomcat/Jackson；`spring-boot-starter-security` 带来安全过滤链；`mybatis-plus-boot-starter` 带来 MyBatis-Plus 自动配置；`spring-boot-starter-actuator` 带来健康检查；Day 2 引入 `spring-boot-starter-amqp` 接入 RabbitMQ；ES 调用使用 Spring `RestClient` 直接调 REST（`EsChunkIndexer`/`EsChunkSearcher`，`app.elasticsearch.url`），不引入 Spring Data Elasticsearch；pom 里保留了 `elasticsearch-rest-client`（Boot 管理 8.10.4），但业务代码没有 import `org.elasticsearch.*`。**Day 3/4 没有引入新的 starter 或中间件依赖**：检索复用 Spring `RestClient` 调 ES；可选 Rerank 用 Spring `RestClient` 调 `/rerank`；OpenAI 兼容 LLM 客户端用 JDK 17 自带的 `java.net.http.HttpClient` 直连 `/chat/completions`，没有引入 Spring AI/LangChain4j；pom 里已有 `spring-boot-starter-data-redis`，但业务仍未使用 Redis。Starter 减少了版本协调成本，但出问题时要知道**自动配置也是代码**：可以看条件注解、配置属性，必要时用配置覆盖。本机验证的 ES 服务端是 8.11.4；`elasticsearch-rest-client` 8.10.4 只是 pom 里的依赖版本，实际 HTTP 调用由 Spring `RestClient` 完成；这个版本差异本身也是面试可讲的"依赖管理"细节。

### 3.3 MVC 请求处理链

`DispatcherServlet` 接住请求，经过 `HandlerMapping` 找到 Controller 方法；`HandlerMethodArgumentResolver` 把 body/path/query 变成参数；`HandlerMethodValidation`/`@Valid` 触发校验；返回值由 `HttpMessageConverter` 序列化为 JSON。

- **Filter** 在 Servlet 请求之前/之后，更适合安全、traceId、压缩。
- **Interceptor** 在 DispatcherServlet 内、Controller 前，适合 MVC 级别横切；`@ControllerAdvice` 处理 Controller 抛出的异常。
- 本项目使用 Filter（traceId、JWT）+ `@RestControllerAdvice`（异常），没有引入 AOP（日志/事务代理由 Spring 自身完成）。
- 文件上传的 `@RequestPart("file") MultipartFile file` 在参数解析阶段就会触发 multipart 解析；文件缺失/请求不是 multipart 会在进入 Service 之前被异常处理器接住（缺 part → 4001；multipart 解析类错误 → 6001）。
- **Day 2 的消费者不在 MVC 链里**：它由 Spring AMQP 的监听容器调用，不经过 DispatcherServlet、Controller、`@Valid` 或 `GlobalExceptionHandler`。消息里也没有 HTTP 请求上下文，traceId 需要从消息体恢复。
- **Day 3 检索是同步 MVC 请求**：`@Valid` 在参数解析阶段校验 `RetrievalRequest`；`RetrievalService` 里的业务校验（如 `query` 多长、`topK` 范围）抛 `BizException`，由统一异常处理转 4001/6003/6004/4030/4040。`mode` 用枚举，非法字符串在 JSON 反序列化阶段失败 → 4001。
- **Day 4 对话有两条执行路径**：
  - 非流式/参数/会话校验：在 Tomcat 请求线程完成；`SseEmitter` 或 `ChatAskResponse` 由 `HttpMessageConverter` 写回。同步 `BizException`/校验失败照常走 `GlobalExceptionHandler`（HTTP 200 + JSON）。
  - 流式：Controller 校验归属后创建 `SseEmitter`（120s 超时），把任务提交到 `chatStreamExecutor`，请求线程返回 `SseEmitter`，Spring MVC 进入异步分派。之后的检索、Prompt、LLM 调用、保存 assistant、发事件都在工作线程；事件通过 `SseEmitter.event().name(...).data(json)` 写出，**不经过 `@RestControllerAdvice`**。因此流中失败要自己转成 `event:error`；`SseEmitter` 完成/超时/错误触发的 `ASYNC`/`ERROR` 分派会再经过 FilterChain 与 Security，`SecurityConfig` 必须放行 `DispatcherType.ASYNC, ERROR`，否则会出现"流已完成却抛 AccessDeniedException"的 bug（见 10.3）。
  - 工作线程拿不到请求线程的 `SecurityContextHolder`（默认 THREADLOCAL）；Controller 在请求线程取出 `@AuthenticationPrincipal AuthUser` 的 userId 显式传入，并手动把 traceId 放进工作线程 MDC。`@Valid` 不会在工作线程重跑——流式参数必须已在请求线程校验过。

### 3.4 配置外部化

- `application.yml` 里写普通配置与 `${ENV:default}` 占位符；`.env` 不建议进版本库。
- 本项目使用 `spring.config.import: optional:file:./.env[.properties]` 从**当前工作目录**加载 `.env`；因此必须从仓库根目录启动，否则 `JWT_SECRET` 缺失，`JwtService` 的构造检查会让启动失败。
- 配置属性类（`JwtProperties` 等）负责绑定和校验；加密密钥/密码不能写死在代码/仓库中。
- **环境差异通过环境变量覆盖，不靠改代码**：本机验证用 MySQL 3307、Rabbit 管理台 15673；默认值仍是 3306/15672。
- Day 2 新增的配置分组：`app.chunking`（600/80）、`app.embedding`（provider 默认 mock、dimensions=1024、batch-size=16、max-retries=2、timeout=30s、mock-failure-count）、`app.ingest`（publish-timeout=5s、publish-retry-delay=60s、processing-timeout=600s、recovery-interval=60000ms、recovery-batch=50）、`app.elasticsearch`（url、index=kb_chunks）。真实 OpenAI 兼容 Provider 缺 `base-url`/`api-key`/`model` 会以 `type=config` 失败且不重试；默认 `mock` 不依赖任何外部 Key。
- Day 3/4 新增的配置分组（默认值都能在不配 Key 的情况下启动）：
  - `app.retrieval`：`default-top-k=5`（`TOP_K`）、`max-top-k=20`、`candidate-size=20`（`RETRIEVAL_CANDIDATE_SIZE`，BM25 与 kNN 各取 20）、`rrf-k=60`（`RETRIEVAL_RRF_K`）、`min-vector-score=0.75`（`RETRIEVAL_MIN_VECTOR_SCORE`；ES cosine 得分口径是 `(1+cosine)/2`，只在 BM25 无命中时用于判断"证据是否足够"）。
  - `app.rerank`：`enabled=false`（`RERANK_ENABLED`）、`base-url`、`api-key`、`model`、`timeout-seconds=10`（读超时；连接超时不是配置项，`HttpRerankClient` 里硬编码为 3000ms）。默认关闭；`enabled=true` 但缺 `base-url`/`model` 时服务能启动，但第一次需要 Rerank 的请求会以 6003 失败（**不是**静默降级）；`request.rerank=true` 而全局未启用也返回 6003。
  - `app.chat`：`provider=mock`（`LLM_PROVIDER`，可选 `mock`/`openai`）、`base-url`/`api-key`/`model`、`temperature=0.2`、`max-tokens=1024`、`timeout-seconds=60`、`history-rounds=3`、`history-max-tokens=800`、`refusal-text=知识库中没有足够依据`（`CHAT_REFUSAL_TEXT` 可覆盖）、`mock-delay-ms=10`、`mock-chunk-chars=8`、`mock-failure-count=0`、`sse-timeout-ms=120000`。默认 `mock` 不访问网络；`openai` 需要三个配置齐全，否则调用时 6003。`LLM_API_KEY` 等只从环境/`.env` 注入，不进仓库、不打日志。
- 改配置前先想清楚影响面：`EMBEDDING_DIM` 改了而 ES 索引已存在、mapping 未重建，会导致写入向量维度不匹配；恢复阈值改小可能把正常长任务误判为卡住；`min-vector-score` 改高会让原本"有向量命中"的问题变成无依据拒答，改低会让弱相关片段也进入回答；`history-rounds`/`history-max-tokens` 改大影响 Prompt 长度、成本与延迟；`LLM_PROVIDER`/`LLM_MODEL` 改变后，已有的 Mock 验收结论不能直接复用。

### 3.5 Spring 事务（Day 2 后事务边界更多）

`@Transactional(rollbackFor = Exception.class)` 通过代理在方法前后开启/提交/回滚事务。关键知识：

1. **默认只对 RuntimeException / Error 回滚**，checked exception 不回滚；显式写 `rollbackFor = Exception.class` 避免遗漏。
2. **自调用不走代理**：同类中一个事务方法直接调用另一个 `@Transactional` 方法，内部调用的注解会失效。Day 2 把"状态收尾"放进独立的 `IngestLifecycleService`（`completeSuccess`/`markFailed`）、把 chunk 落库放进 `ChunkStoreService.replaceChunks`，由 `IngestProcessor` 从外部调用，正是为了避免这个问题。
3. **方法要 public、类要被 Spring 代理**；private/final 方法的事务注解不会生效。
4. **事务里不要做慢操作/远程调用**：Day 2 的解析、切块、Embedding 都在事务外；事务只包住短的 DB 操作——上传的双表插入、重索引的"置 PENDING + 删旧 chunk + 建任务"、删除的"置 DELETING + 删 ES/DB + 置 DELETED"、chunk 的"删旧插新"、以及成功/失败收尾。
5. **隔离级别**：MySQL 默认 REPEATABLE READ。项目当前没有靠事务隔离解决并发冲突，而是靠条件 UPDATE（CAS）、唯一索引和状态约束；高并发统计/检索留到后续再讨论快照与一致性。
6. **为什么 `IngestProcessor` 不用一个大事务包住全流程？** 解析/Embedding 可能耗时很久，大事务会长时间占用连接、持有行锁；而且失败时如果把整条流程回滚，任务/文档会回到 `PROCESSING`/中间态，无法把"失败"落成业务状态。当前选择是：中间步骤各自短事务推进状态，最终成功/失败各用一个事务收尾——成功时"任务 SUCCESS + 文档 READY + chunkCount/indexedAt"一起提交；失败时"任务/文档 FAILED + 删除 DB chunk"一起提交。
7. **收尾失败会怎样？** `completeSuccess` 若抛异常会回滚它自己的事务，随后进入 catch：处理器清理 ES，再调用 `markFailed`（新事务）把任务/文档置 FAILED；若 `markFailed` 自身也失败，只记录日志，任务可能停在 `PROCESSING`，等待 600 秒恢复调度兜底。
8. **事务与消息（Day 2 重点）**：上传/重索引在事务内只写 DB，事务提交后由 `IngestTaskDispatcher.publishAfterCommit` 调 `IngestMessagePublisher` 发消息。原因是避免"消费者在事务提交前认领任务、读不到未提交数据"，也避免"事务回滚但消息已投递"。代价是：提交后发送失败不能回滚上传，文档/任务保持 `PENDING`，由 60 秒恢复调度按 `publish_attempts` 补发；极端窗口（提交后进程立刻崩溃、afterCommit 未执行）也靠恢复调度。**这是 afterCommit + 恢复补偿，不是 Outbox/本地消息表，也不是分布式事务**；发送成功但消费失败同样不回滚，落 `FAILED` 后靠 reindex。
9. **事务与 ES/文件**：
   - 上传：文件先落盘、再进 DB 事务；DB 失败用 catch 删除文件（补偿）。文件系统不参与事务。
   - 删除：ES 删除发生在 DB 事务**内**；若 ES 抛异常，DB 事务回滚（文档回到删除前状态），但 ES 可能已经删了一部分——DB 回滚无法撤销 ES 的删除。文件删除放在 afterCommit，失败只 warn，可能留下孤儿文件。
   - 入库：`replaceChunks` 在 DB 事务内先删后插；ES 的 `delete_by_document` + bulk 在事务外，DB 提交后、ES 完成前存在短暂不一致窗口；失败时 `markFailed` 清 DB chunk、`cleanupIndex` 尽力清 ES。
   - 这些都属于"跨存储一致性边界"，当前没有对账/补偿调度；面试要主动说明，不要包装成强一致或分布式事务。
10. **Day 3/4 的事务边界：对话不是一个大事务，检索基本只读**：
    - `RetrievalService` 没有 `@Transactional`：先 `requireReadableForRetrieval(kbId, userId)` 做权限检查，再 `selectReadyDocumentIds(kbId)` 查 MySQL 的 READY 文档，再查 ES；两次读之间没有快照，READY 集合只作为 ES 查询的 `terms documentId` 过滤条件，**命中后不再回查 DB**（没有 `selectByIdsAndKbIdAndStatus` 这类二次校验）。因此若文档在"取 ready id"之后、ES 查询返回之前被删除或转为非 READY，旧 ES 命中仍可能被返回；对 Chat 来说，这种陈旧命中还可能参与 `grounded` 判断（见 11.8）。这是已知的读窗口，不是强一致读。
    - `ChatService` 没有类级/方法级 `@Transactional`：**先** `saveUserMessage`（独立短事务提交），**再**检索、组 Prompt、调 LLM，**最后** `saveAssistantMessage`（另一个独立事务），中间还可能 `touch` 会话更新时间。这样故意不让数据库事务包住 LLM 网络调用——否则一次 60 秒的模型请求会长时间占用连接/持有锁，而且模型调用失败回滚不了已经产生的 token 成本。
    - 代价是**只有 USER、没有 ASSISTANT** 是合法状态：LLM 失败、SSE 断连、客户端中止时，用户消息已落库（`status=SUCCESS`），assistant 不写，`GET /messages` 能看到"只有提问没有回答"。不要把它说成"失败会回滚整轮对话"，也不要谎称失败消息有独立状态（当前没有保存 FAILED/CANCELLED 的 assistant 行）。
    - 无依据拒答路径会真正保存 assistant 行（`citations=[]`、`usage=0/0`、`model=null`），因为"拒答"本身是成功完成的回答；这与"调用失败不保存"是两回事。
    - `SseEmitter` 的事件写在事务之外；`onDone` 里的 `assistantMessageId` 来自已经提交的 assistant 记录。若在 `saveAssistant` 之后、`onDone` 之前进程崩溃，客户端可能只收到部分 `delta`，但 DB 里已有完整回答——这是流式与落库的天然窗口，项目没有做断点续传/重连补偿。
11. **检索/对话与安全上下文**：`SecurityContextHolder` 默认 `THREADLOCAL`，`chatStreamExecutor` 工作线程没有请求的认证信息。因此流式权限校验必须在 Controller/请求线程先做完（`requireAskable` → 会话归属 4030），工作线程只接收显式传入的 `userId`；traceId 也需要手动写入工作线程 MDC。不要以为 `@AuthenticationPrincipal` 在工作线程里还能用。

## 4. 数据库、SQL 与索引

### 4.1 当前的表和访问

`V1__init.sql` 建 8 张表：用户、知识库、文档、chunk、入库任务、会话、消息、检索日志；`V2__ingest_publish_attempts.sql` 只给任务表增加 `publish_attempts`；**Day 3/4 没有新增迁移**（会话/消息/检索日志表在 V1 里已经建好，Day 4 只是开始使用）。到 Day 4 结束实际读写 7 张：

- `kb_user`：注册 INSERT、登录/过滤器 SELECT、`kb_knowledge_base.owner_id` 的逻辑关联；
- `kb_knowledge_base`：CRUD、按 owner/visibility 过滤；
- `kb_document`：上传 INSERT、列表/详情 SELECT、`documentCount` 统计、状态更新（PARSING/CHUNKING/EMBEDDING/INDEXING/READY/FAILED/DELETING/DELETED）、重索引重置；Day 3 检索用 `selectReadyDocumentIds(kbId)` 取 READY 文档 id 集合作为 ES 过滤条件，Day 4 对话复用同一检索；
- `kb_ingest_task`：上传/重索引 INSERT、claim/markSuccess/markFailed/resetStaleProcessing/failPending/incrementPublishAttempts、按文档删除；
- `kb_chunk`：`replaceChunks` 删旧插新、`deleteByDocument`、chunks 分页查询；
- `kb_chat_session`：创建会话 INSERT、按知识库/用户分页 SELECT、归属检查 `selectById`/`selectByIdAndUser`、`touch` 更新 `updated_at`；
- `kb_chat_message`：提问时 INSERT USER、成功后 INSERT ASSISTANT、消息分页 `selectPageBySessionId`、历史查询 `selectRecentSuccessful`（只取 `status='SUCCESS'`）、`countBySessionId`。

`kb_retrieval_log` 仍然为空——Day 3 检索没有写检索日志（`trace_id/query_text/mode/rerank/top_k/latency_ms/hit_count` 这些列都还是预留），Day 5 评测也未写入该表；若要复用，先设计脱敏与写入。ES 的 `kb_chunks` 是搜索引擎里的索引，不是 MySQL 表，两者靠 `documentId`、`chunkIndex` 等字段关联。

会话/消息表同样没有物理外键：`kb_chat_session` 通过 `kb_id`/`user_id` 逻辑关联，`kb_chat_message` 通过 `session_id` 关联；消息没有删除接口，`kb_chat_message.role` 存 `USER`/`ASSISTANT`，`status` 默认 `SUCCESS`。**实现上当前只写 `status='SUCCESS'`**，没有落库 FAILED/CANCELLED 消息；`citations` 是 JSON 列，存 `ChatCitation` 列表。由于没有外键，删除知识库前必须自己检查未删除文档；删除会话/消息的级联也不存在。

业务表没有物理外键；关联靠 `id`（应用自增）+ 索引 + 事务保证。没有外键简化了删除/迁移与测试，但**孤儿数据风险由应用承担**。例如删除知识库前必须检查是否存在未删除文档，正因为数据库不会替我们级联拒绝；没有 `deleted` 布尔位，文档状态枚举中的 `DELETED` 就是软删除语义（Day 2 已提供文档删除 API）。

### 4.2 索引

- 主键 `id BIGINT AUTO_INCREMENT`：InnoDB 聚簇索引，行数据与主键放一起。
- 唯一索引：`kb_user.username`；`kb_chunk(document_id, chunk_index)` 在 Day 2 真正用上，为"删旧插新 + 唯一约束"的幂等提供基础；`kb_ingest_task.document_id` 只有普通联合索引，**没有唯一约束**，因为重索引/恢复会为同一文档产生多条任务。
- 普通/联合索引：列表按 `owner_id`、`visibility`；文档按 `(kb_id, status)`、`(kb_id, created_at)` 等；任务表有 `(document_id, status)` 与 `(status, updated_at)`，后者支撑恢复调度按状态 + 更新时间扫描 PENDING。恢复调度的卡住判定还看 `started_at`，`started_at` 没有单独索引；当前数据量小可接受，数据量变大时可再评估（属于可讨论的优化点）。
- Day 3/4 使用的索引：`kb_document(kb_id, status)` 支撑 `selectReadyDocumentIds`（`WHERE kb_id=? AND status='READY'`）；`kb_chat_session(user_id, kb_id, updated_at)` 支撑"某用户在知识库下的会话列表 + 最近活跃排序"，`kb_chat_session(user_id, kb_id)` 也用于计数；`kb_chat_message(session_id, id)` 支撑按会话取消息/历史。`selectRecentSuccessful` 还带 `status='SUCCESS'` 条件；当前消息量小，没有为它单独建 `(session_id, status, id)` 索引，数据量大时值得评估。`kb_retrieval_log` 的 `(kb_id, created_at)` 索引目前没有查询使用（表未写入）。
- 最左前缀：联合索引 `(kb_id, created_at)` 能支持 `WHERE kb_id=? ORDER BY created_at`，但不能只凭 `created_at` 高效查。设计索引时按真实查询模式，不要每列都建索引（写放大、空间、优化器负担）。`kb_chat_message` 按 `session_id` 查询再按 `id` 排序，`(session_id, id)` 正好覆盖。
- 唯一索引在并发下提供**最终裁判**：`AuthService` 预查用户名后还要 catch `DuplicateKeyException`；`kb_chunk` 唯一键为重复入库/重索引时的数据正确性兜底。对话的会话/消息表没有业务唯一键，依赖归属校验与自增 id；没有"同一问题只允许一次"的约束。

### 4.3 SQL 注入与 MyBatis-Plus

- MyBatis 的 `#{}` 是预编译参数（PreparedStatement），`${}` 是字符串拼接，有 SQL 注入风险，禁止把用户输入直接拼到 `${}`。
- MyBatis-Plus 的 `LambdaQueryWrapper` / `LambdaUpdateWrapper` 用方法引用生成列名，减少手写列名错误；但动态条件自己拼时要小心 OR/AND 括号。
- 本项目知识库更新用 LambdaUpdateWrapper 只 set 白名单字段；不把整个读出来的实体 `updateById` 写回，避免把旧字段覆盖掉（上一个项目的库存丢失更新教训）。
- Day 2 的状态迁移/CAS 写在 Mapper 的 `@Update` SQL 里（`WHERE status=...` + `SET`），条件与修改在同一语句内；这些 SQL 是状态机正确性的核心，读代码时要和 6.4 的表格对照。

### 4.4 事务 ACID、隔离级别与 MVCC

- 原子性/一致性/隔离性/持久性；InnoDB 行锁与 MVCC 让读写可以并发。
- 脏读/不可重复读/幻读：MySQL 默认 REPEATABLE READ，普通 SELECT 使用一致性快照；`SELECT ... FOR UPDATE` 或 UPDATE/DELETE 走当前读/锁。
- 唯一索引冲突会在 INSERT 时立即报错，这是并发安全的关键机制（不要只依赖先查后插）。
- **CAS 与行锁**：`UPDATE ... WHERE status='PENDING'` 是当前读，会对命中行加锁；数据库保证同一行只有一个事务能把它从 PENDING 改成 PROCESSING。CAS 不是"无锁"，而是把锁的持有时间压到一条语句内，避免应用层"先查再改"的长窗口。恢复调度、消费者、reindex 都依赖这层原子性。
- **不要照搬面试八股**：本项目没有高并发写入场景，重点是知道"状态条件更新/唯一索引/事务共同防止重复和状态回退"，而不是声称使用了分布式锁/Seata。

### 4.5 Flyway

- 数据库结构用版本化 SQL 迁移（`src/main/resources/db/migration/V1__init.sql`、`V2__ingest_publish_attempts.sql`），应用启动时自动执行；**Day 3/4 没有新增 V3**——会话/消息/检索日志表在 V1 已建，Day 4 只写会话/消息，检索日志仍未写；
- `flyway_schema_history` 表记录已经执行过的版本；**已应用的迁移文件不要直接修改**，改表结构要新增 `V3__xxx.sql`；
- 相比 Hibernate `ddl-auto=update`，Flyway 可审计、可复现，不会因为实体类改动悄悄改表；
- Day 2 的 `V2__ingest_publish_attempts.sql` 只有一条 `ALTER TABLE kb_ingest_task ADD COLUMN publish_attempts INT NOT NULL DEFAULT 0 AFTER max_attempts;`；`attempt`/`max_attempts` 在 V1 已有，不要混淆；
- Day 1 启动时出现了 `Integer display width is deprecated` 警告（MySQL 8 对 `INT(11)` 这类显示宽度弃用）；它只是 SQL 方言警告，不影响迁移结果。后续建表可以去掉数字长度，减少警告。

### 4.6 时间与时区

- 数据库用 `DATETIME(6)`（微秒精度），Java 使用 `LocalDateTime` 作为实体字段；`application.yml` 设置 Jackson/全局时区为 `Asia/Shanghai`。
- 对外的 `createdAt/updatedAt` 用 `OffsetDateTime` 返回（带 `+08:00`）；`TimeUtils` 完成 LocalDateTime ↔ OffsetDateTime 的转换。
- Day 2 的任务/文档时间字段：`started_at`、`finished_at`、`indexed_at` 与 `updated_at`；恢复调度用 `TimeUtils.now()` 与这些字段比较判断 60s/600s 超时。时间字段以数据库写入为准，不在应用里缓存。
- Day 4 的会话/消息时间字段：`kb_chat_session.created_at/updated_at`、`kb_chat_message.created_at`；`latency_ms` 是问答耗时（毫秒，非时间戳），`touch` 在每轮提问/回答后刷新会话 `updated_at`，会话列表按它倒序。`ChatSessionVO`/`ChatMessageVO` 对外用 `OffsetDateTime`（`+08:00`），历史消息排序用自增 `id` 而不是 `created_at`（同一毫秒内也能稳定排序）。
- 时区是后端常见事故来源：不要在数据库存字符串时间，不要让服务端/数据库/客户端默认时区不一致；跨时区系统优先存 UTC。

## 5. 认证、授权与安全

### 5.1 Authentication vs Authorization

- **认证（4010）**：你是谁？用户是否登录、token 是否有效。
- **授权（4030）**：你能不能做这件事？即使登录了，也不能改别人的 PRIVATE 知识库、上传文件、重索引/删除别人的文档；Day 3/4 还有"访问私有知识库的检索/会话"与"访问别人的会话"。
- **资源隐藏（4040）**：对无权访问的私有资源返回"不存在"，避免泄露资源存在性。
- **两套可读校验的差异（Day 3 起）**：`requireReadable` 对 PRIVATE 非所有者仍返回 4040（知识库详情/列表沿用）；`requireReadableForRetrieval` 对"存在但私有且非所有者"返回 4030，只有不存在才 4040——这是为了检索/会话 API 能区分"资源不存在"与"资源存在但无权限"，是**有意打破资源隐藏原则的例外**。同一套权限在不同接口返回 4030/4040 的差异是面试常问点，见 5.7。

### 5.2 Spring Security 核心组件

- `SecurityFilterChain`：定义 URL 授权规则、异常处理、session 策略、filter 位置。
- `AuthenticationManager` + `DaoAuthenticationProvider`：登录时校验用户名/密码；`UserDetailsService.loadUserByUsername` 负责查库。
- `PasswordEncoder`（BCrypt）：注册加密、登录比对；不可逆。
- `SecurityContextHolder`：保存当前请求的认证信息；Controller 通过 `@AuthenticationPrincipal AuthUser` 拿当前用户。
- `AuthenticationEntryPoint`：未认证时处理（本项目写 200 + 4010）。
- `AccessDeniedHandler`：已认证但无权限时处理（本项目写 200 + 4030）。
- `SessionCreationPolicy.STATELESS`：不创建 session；JWT 每次请求认证。
- CSRF：API 无状态场景一般关闭；若未来使用 Cookie 会话，需重新评估。

### 5.3 JWT（JSON Web Token）

结构：`base64url(header).base64url(payload).signature`。Header 指明算法（HS256），payload 是 claims（本项目 `sub=username`、`uid=userId`、`iat`、`exp`），signature 用服务端密钥对前两段签名。

- **不是加密**，payload 可被读取，不能放敏感数据；
- **防篡改**：改 payload 后签名不匹配，校验失败；
- **HS256 对称签名**，服务端同一密钥签发和验证；密钥长度不足 32 字节会在 `JwtService` 构造时启动失败（防止弱密钥）。
- **无状态**：服务端不保存登录态，水平扩展容易；代价是撤销麻烦（无 refresh token/黑名单/登出即失效）；本项目通过"每次请求查库、用户禁用立即失效"缓解。
- **token 存哪里**：本项目只做后端，不规定客户端存储；如果未来有前端，需讨论 HttpOnly Cookie vs localStorage 的 XSS/CSRF 取舍（不在当前范围）。

### 5.4 为什么有了 JWT 还要每次请求查库？

JWT 只能证明"这个 token 曾经合法签发且未过期"，不能反映之后的用户禁用、改角色。本项目的过滤器仍然用 `sub` 查库：

- 用户存在且 `ACTIVE` → 建立 `AuthUser` 的认证上下文；
- 被禁用/删除 → 不认证，受保护资源最终 4010。

这是"**权限以数据库当前状态为准**"的取舍：多一次 DB 查询，换来即时生效。`uid` claim 在本项目中并未被过滤器使用，不要误说"用 token 里的 id 直接信任"。这也是一个可以改进/讨论的点：大流量下可缓存用户状态或使用短有效期 + 撤销机制。

### 5.5 过滤器失败语义

`JwtAuthenticationFilter` 校验失败时只是不设置 `SecurityContext`、继续 filter chain，不直接写响应。这样做的好处是：

- 公开接口（如 `/api/v1/auth/login`）即使携带过期 token 仍可访问；
- 受保护接口的拒绝由 `SecurityConfig` 的 `AuthenticationEntryPoint` 统一产生 4010；
- 授权失败由 `AccessDeniedHandler` 统一产生 4030。
- **Day 4 的异步分派坑**：`SseEmitter` 完成/超时时，Servlet 容器会做一次 `DispatcherType.ASYNC` 分派；异常可能触发 `ERROR` 分派到 `/error`。这两类分派同样经过 Security 过滤链，但 `JwtAuthenticationFilter` 是 `OncePerRequestFilter`，默认不处理异步分派，`SecurityContext` 也没有跨线程传播，于是 `anyRequest().authenticated()` 会把内部 ASYNC 分派当成匿名访问而拒绝，表现为流已经结束却抛 `AccessDeniedException`（或 403/500 日志）。修复是在 `SecurityConfig` 中 `dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()`（放在路径规则之前）。**安全性**：ASYNC/ERROR 是容器内部派发，不是外部请求改个 header 就能触发的；最初的 REQUEST 分派已经完整认证/授权过，因此放行内部派发不等于放开接口。这个 bug 在 Day 4 出现过并修复，见 10.3。

### 5.6 密码与输入安全

- BCrypt 是慢哈希 + 随机盐，适合密码；文件 SHA-256 是内容指纹，适合完整性/去重，**不能用来存密码**；
- 登录失败统一 4010，不区分用户名不存在/密码错误（降低账号枚举风险）；
- 参数校验用 Bean Validation；服务层仍要校验业务规则（如空文件、扩展名、20MB），不能只信前端；
- 错误响应不返回堆栈/数据库错误细节；未知异常记日志并返回 5000；
- 日志中不打印密码/JWT。

### 5.7 各接口的授权检查点（Day 2–Day 4）

文档相关接口的权限都以**数据库里的 `kb_id` 与当前用户**为准，不信任请求里可能携带的归属信息；先查文档、再对文档所属知识库做 `requireOwned`/`requireReadable`：

| 操作 | 入口 | 检查 |
|---|---|---|
| 上传 | `POST /knowledge-bases/{kbId}/documents` | `requireOwned(kbId)`：PRIVATE 非所有者 4040，PUBLIC 非所有者 4030 |
| 列表 / 详情 | `GET /knowledge-bases/{kbId}/documents`、`GET /documents/{id}` | 列表 `requireReadable(kb)`；详情先 `requireDocument(false)`（DELETED→4040、DELETING→4090）再 `requireReadable` |
| 查看 chunks | `GET /documents/{id}/chunks` | `requireDocument(true)`（DELETING 可读、DELETED→4040）+ **`requireOwned`**：仅所有者；PUBLIC 文档的非所有者同样 4030，PRIVATE 非所有者 4040 |
| 重索引 | `POST /documents/{id}/reindex` | `requireDocument(false)` + `requireOwned` + 状态必须 READY/FAILED；PENDING/中间态 4090，DELETING 4090，DELETED 4040 |
| 删除 | `DELETE /documents/{id}` | `requireDocument(false)` + `requireOwned` + 状态必须 PENDING/READY/FAILED；DELETING 4090，DELETED 4040 |
| 检索 | `POST /knowledge-bases/{kbId}/retrieval` | `requireReadableForRetrieval(kbId, userId)`：不存在 4040；PRIVATE 非所有者 **4030**；PUBLIC 非所有者可读；只查 `READY` 文档（MySQL ready id 集合 + ES 过滤） |
| 创建会话/会话列表 | `POST/GET /knowledge-bases/{kbId}/chat-sessions` | `requireReadableForRetrieval(kbId, userId)` 同上；列表只返回**当前用户**在该知识库下的会话（`user_id` 过滤），不是所有人的会话 |
| 消息列表/提问/SSE | `GET/POST /chat-sessions/{sessionId}/messages` | `requireOwned(sessionId, userId)`：会话不存在 4040；会话属于别人 **4030**（不管其知识库是 PUBLIC 还是 PRIVATE）；消息列表只读该会话 |
| 非所有者访问 PUBLIC 知识库的会话 | 同上 | 可以在 PUBLIC 知识库下**创建自己的**会话（可读校验通过），但不能读/问别人的会话（会话归属 4030） |

- 文档接口延续"资源隐藏"原则：猜 `documentId` 不能越权读私有文档的 chunks，也不能触发别人的 reindex/delete。
- **检索/会话的可读校验是例外**：`requireReadableForRetrieval` 对"私有且非所有者"返回 4030，"不存在"返回 4040。原因：检索/会话是独立功能入口，验收与客户端需要区分"知识库不存在"与"你没有权限"；代价是登录用户可以通过 4030/4040 差异探测某个 `kbId` 是否存在（若它是私有的）。这是已知的权衡，面试时应主动说明，而不是说"所有私有资源都 4040"。
- 会话归属与知识库权限是两层：先能读知识库（PUBLIC 或所有者），再要求会话属于当前用户；`kb_chat_session.user_id` 记录创建者，非创建者即使能读该知识库也不能使用这个会话。
- 消费者和恢复调度**不做用户权限判断**：它们只处理已经受理的任务；权限在受理时的 HTTP 层和查询接口层完成。任务消息里不带用户身份，也不需要。
- 检索/对话层仍以数据库为准，但只到"生成查询条件"这一层：`selectReadyDocumentIds` 在 MySQL 取 READY id 集合，ES 查询用 `terms documentId` 过滤这些 id；**命中后没有 DB 二次校验**，也没有 `selectByIdsAndKbIdAndStatus` 这样的方法。因此"宁可少召回也不返回非 READY chunk"并不成立：如果 ES 中还有刚被删/刚转非 READY 的 chunk、而它仍在本轮 ready 集合里，仍可能被返回（见 3.5 第 10 条、11.8）。

## 6. 参数校验、异常与 traceId

### 6.1 Bean Validation

- DTO 的 `@NotBlank`、`@Size`、`@Pattern` 等是声明式规范；Controller 方法参数加 `@Valid` 触发。
- 多字段关系/业务规则（知识库从 PRIVATE 改 PUBLIC 是否允许、上传者是否所有者、文件是否超限、文档状态是否允许 reindex/delete、检索/对话的知识库与会话归属）在 Service 里校验并抛 `BizException`。
- 建议：错误 message 写用户可理解的字段提示；Validation 批量错误当前取第一条字段错误（满足简单 API 场景，后续可返回所有字段错误）。
- 异步入库的参数只有消息体：`IngestMessage` 的 `taskId` 为空会被处理器忽略/记录；消息格式错误属于"无法正常消费"，不在 Bean Validation 体系内，由监听容器的转换/异常处理兜底（见 11.1）。
- **Day 3/4 的参数规则**：`RetrievalRequest.query` 非空且 ≤2000 字符、`topK` 1..20（缺省 5）、`mode` 为 `VECTOR`/`HYBRID`（缺省 `HYBRID`）、`rerank` 可空；`ChatAskRequest.question` 非空 ≤2000 字符、`topK` 1..20；`ChatSessionCreateRequest.title` 可空但 ≤255 字符，缺省/空白标题服务端置为 `新对话`；`page` ≥1、`size` 1..100。`mode` 非法字符串在 JSON 反序列化时失败 → 4001，不会进入 Service。Service 里还会再兜一层（例如 `topK` 越界、`query` 空白、`page/size` 非法），保证单测直接调用 Service 时也不会绕过规则。
- **流式接口的校验时机**：提问的 `@Valid` 与 `requireAskable` 在建立 SSE 之前（请求线程）完成，失败返回 HTTP 200 + JSON；一旦 SSE 开始，参数/业务错误只能走 `event:error`。`@Valid` 不会在工作线程重跑，Service 里的业务校验仍要保留。

### 6.2 错误码设计

`ErrorCode` 枚举集中管理 code/message：0 成功；4001 通用参数；4010 未认证；4030 无权限；4040 不存在/隐藏；4090 冲突；4290（预留限流）；5000 系统；6xxx 文档/模型/检索：

- 6001 `DOCUMENT_UNSUPPORTED`：文档类型不支持或文件超出限制；
- 6002 `DOCUMENT_PROCESS_FAILED`：文档处理失败（文件读写、解析、切块、索引等）；
- 6003 `MODEL_PROVIDER_ERROR`：模型服务调用失败（Embedding 重试耗尽或配置错误；Day 3 起也用于查询向量生成失败、Rerank 未启用/调用失败；Day 4 用于 LLM 调用失败、未知 provider）；
- 6004 `RETRIEVAL_ERROR`：检索索引不可用（Day 3 起实际使用：ES 查询失败/连接失败/响应解析失败；Day 4 对话中的检索失败同样走 6004）；
- 6003/6004 在错误码层面不区分"必选/可选"/"检索/重排/生成"，具体原因看 `message` 和日志；不要只凭 code 判断是哪个模型/组件失败。

统一错误码的好处是客户端/脚本能可靠断言；**新增错误码应更新 api.md**。注意：入库失败时，同步接口并不会返回 6002，而是把失败写入 `kb_document.status=FAILED` 与 `errorMessage`（形如 `文档入库失败: 未能从文档中提取文本`，截断 1000 字符）；6002 也会在部分同步路径（如本地文件存储 IOException）出现，具体以异常处理器为准。检索/对话的 6003/6004 是同步或流内错误，不会落成文档状态；对话流内的错误详见 6.3、11.9。

### 6.3 全局异常处理

- `BizException` 保留自己的 ErrorCode；
- `MethodArgumentNotValidException`/`BindException`/`ConstraintViolationException`、JSON 解析、请求方法/类型错误、缺失参数统一 4001；
- 上传相关：`MaxUploadSizeExceededException`/`MultipartException` → 6001；`MissingServletRequestPartException` → 4001；
- `NoResourceFoundException`（未匹配静态资源/路径）→ 4040；
- `DataIntegrityViolationException` → 4090；
- 兜底 `Exception` → 5000 并记录完整堆栈。
- **Day 4 修复：响应必须是 JSON**。之前所有异常处理器直接返回 `Result<Void>`，内容协商由 `Accept` 决定。问题出现在"带 `Accept: text/event-stream` 的请求在建立 SSE 之前就失败"（如会话不属于当前用户 4030、参数校验 4001）——SSE 请求的 `Accept` 是 `text/event-stream`，异常处理返回 `Result` 时没有可用的 `HttpMessageConverter`，Spring 抛 `HttpMediaTypeNotAcceptableException`，客户端拿到的是 500/空响应而不是 4030/4001 的 `Result`，验收里表现为"非所有者 SSE 请求没有返回 4030"。修复：`GlobalExceptionHandler` 的处理器统一返回 `ResponseEntity<Result<Void>>`，并显式 `contentType(MediaType.APPLICATION_JSON)`；这样无论请求的 `Accept` 是什么，异常都返回 JSON 错误体。**边界**：这只解决"流建立前"的错误；流建立后的错误仍是 `event:error`，不会再经过 `GlobalExceptionHandler`。
- **Day 2 的边界**：`@RestControllerAdvice` 只覆盖同步 HTTP 请求。消费者里的异常由 `IngestProcessor` 自己 try/catch 并落 FAILED，不会变成 HTTP 响应；恢复调度里的异常也不经过全局异常处理器；监听容器层面的异常走 RabbitMQ 的拒绝/死信机制。排查异步失败要看应用日志、文档 `errorMessage`、任务表状态与 DLQ，而不是看 HTTP 响应。
- **Day 3/4 的边界**：检索的 6003/6004、会话归属 4030/4040、参数 4001 走统一异常处理（HTTP 200 + JSON）；对话流式模式下，检索/LLM 失败由 `ChatService`/`ChatController` 捕获后转 `event:error`，**不会**经过 `@RestControllerAdvice`；非流式仍走统一异常处理。客户端要按"流是否已经开始"选择解析方式。

### 6.4 traceId 与 MDC

`TraceIdFilter` 在请求最前面生成/采纳 traceId，放入 SLF4J 的 MDC（`traceId`），响应头 `X-Trace-Id` 返回，请求结束清理。日志 pattern 包含 `%X{traceId}` 后，同一请求的多行日志可以串起来。

Day 2 的传播方式：

- 上传线程的 `TraceContext.currentTraceId()` 被放进 `IngestMessage.traceId`；`afterCommit` 发送时也会临时把该 traceId 放进 MDC（发送完恢复原值）；
- 消费者从消息取 `traceId` 写入 MDC，处理结束恢复；`IngestProcessor` 的成功/失败日志与上传请求共享同一个 traceId；
- 恢复调度重发的消息 traceId 是 `recovery-{taskId}`，不是原始上传请求的 traceId；
- **不是自动传播**：MDC 不会跨线程/消息自动继承，项目是手动传值；没有 OpenTelemetry span、没有 trace 存储；恢复重发无法自动关联最初上传请求；DLQ 消息只在消息体里保留 traceId，没有额外 header。Day 6 计划补全。
- **Day 3 检索**：同步请求，`TraceIdFilter` 直接覆盖；`RetrievalService` 日志"检索完成 kbId=... mode=... hits=... latencyMs=..."可按 traceId 关联。
- **Day 4 对话与 SSE**：请求线程从 MDC 取 traceId 交给 `chatStreamExecutor` 任务，工作线程开头 `MDC.put("traceId", traceId)`、结束时 `remove`；因此检索/LLM/保存 assistant 的日志能和原 HTTP 请求串起来。`event:error` 的 `data` 里携带 `traceId`（`SseChatStreamSink` 从 `TraceContext.currentTraceId()` 取；拿不到时为空串），便于客户端报障时给出关联 ID。`JwtAuthenticationFilter` 的认证信息没有跨线程传播（见 3.3/5.5），traceId 是手动传的，二者不要混淆。LLM Provider 的 HTTP 调用没有自动注入 `X-Trace-Id`/traceparent，第三方服务侧无法直接关联。
- 不要把 traceId 当权限/幂等键——它只是可观测关联 ID。

## 7. 文件上传与本地存储

### 7.1 multipart 与限制

浏览器/客户端用 `multipart/form-data` 把文件作为 part 发送。Spring 的 multipart 配置限制单文件 20MB、单请求 21MB；请求解析阶段超限会抛异常，被映射为 6001；Service 再检查空文件/大小/文件名/扩展名做业务边界（pdf/docx/md/txt、文件名 ≤255 等，以代码为准）。

### 7.2 安全与存储

- **路径穿越**：`LocalFileStorage.resolveInsideBase` 先 normalize 再验证仍在 `baseDir` 内；
- **文件名**：服务端生成 `UUID.ext`，展示名单独保存；`FileNames` 做 basename 清洗、长度检查；
- **扩展名校验**：`pdf/docx/md/txt` 白名单；没有做 MIME 魔数/病毒扫描，面试要说明这是边界；
- **哈希**：以流式复制计算 SHA-256（避免把大文件一次性读入内存）；
- **异常语义**：IOException → 6002；已写入的部分文件会删除；上传失败（DB 异常）由 Service catch 删除已保存文件；
- **一致性**：文件系统 + DB 不是原子操作；当前是补偿方案，最坏情况进程崩溃留下孤儿文件；后续可加清理任务/对象存储；
- **目录外配置**：`app.storage-dir` 由 `APP_STORAGE_DIR` 覆盖，测试用临时目录（`LocalFileStorageTest` 用 `@TempDir`）；
- **Day 2 的读取与删除**：消费者通过 `LocalFileStorage.read(storageKey)` 读字节再解析；reindex 读的是当前磁盘文件（替换文件后 reindex 能读新内容），但 `file_sha256` 不会重算；删除文档时磁盘文件在 DB 事务提交后删除（`deleteFileAfterCommit`），删除失败只 warn 可能留孤儿文件；消费/重索引期间不会写回文件；
- **没有做**：去重（`file_sha256` 只保存未做唯一约束/秒传）、内容嗅探、OCR、病毒扫描、文件清理调度。
- **Day 3/4 不新增文件读写**：检索只读 MySQL + ES；对话只读 MySQL + ES 并调用 LLM/Mock，不读写磁盘文件、不保存导出/附件；`LocalFileStorage` 只在入库与重索引时读取、在删除文档提交后删除。chat 的引用只保存 `chunkId/documentId/documentName/sectionPath/pageNo` 等元数据，不复制文件内容。

## 8. 日志、Actuator 与可观测性

- 日志：SLF4J + Logback；通过 `logging.pattern` 格式包含 traceId；接口关键路径打 info/error；不记录敏感信息。日志是事后排障的第一工具。
- Day 2 的关键日志：消费者/处理器的任务与文档 id、attempt、chunks 数；失败原因与堆栈（`文档入库失败: ...`）；消息发送失败（`入库消息提交后发布失败，将由恢复任务补偿`）；恢复重发的任务 id；ES 清理失败仅 warn；`markFailed` 自身失败记 error。排障顺序：文档 `errorMessage` → 任务状态/`attempt`/`publish_attempts` → 应用日志（按 traceId）→ RabbitMQ 队列/DLQ → ES 文档是否残留。
- Day 3/4 的关键日志：检索完成摘要（kbId、mode、候选/命中数、grounded、latencyMs；不把完整用户问题打成常规日志）；Rerank 启用/调用失败、查询向量生成失败；对话消息保存、SSE 流结束（sessionId/assistantMessageId）、SSE 发送失败/客户端断开（"SSE 发送失败"等）、模型 provider 未配置/调用失败、引用解析无效编号（warn，丢弃无效引用）。排障顺序：先看客户端拿到的是 JSON 错误还是 `event:error` → 按 traceId 查应用日志 → 查 `kb_chat_session`/`kb_chat_message` 是否有 USER/ASSISTANT → 仍无依据时看检索候选、阈值 0.75 与 BM25 是否命中 → 若用真实 LLM/Rerank，再查外部服务连通性与配置（Key 是否注入、base-url/model）。
- Actuator：当前暴露 `health`（`show-details: never`，外部只看整体 UP）和 `info`；`server.tomcat.mbeanregistry.enabled=true` 以便暴露 Tomcat 指标。`health` 只反映 Boot 自动配置的组件连通性，不验证权限、入库/检索/对话业务与 `kb_chunks` 的 mapping/数据、也不验证 LLM/Rerank 是否可用（自建 `RestClient` 不在 Boot 默认 ES 健康检查路径里）；ES 写入走自建 Spring `RestClient`（`app.elasticsearch.url`），而 pom 里的 `elasticsearch-rest-client` 可能另触发 Boot 默认的 ES 自动配置，两者不是同一条路径；ES 是否可用以实际写入/检索和验收脚本为准。生产要把 metrics/Prometheus 接入（Day 6），并对敏感端点做鉴权/暴露控制。
- Metrics/Tracing：Day 6/后续可接 Micrometer + Prometheus + OpenTelemetry；当前没有完整链路追踪、没有检索/对话/入库成功率、恢复次数、DLQ 深度、token 成本、P95 延迟等指标，没有告警。Day 4 的 `usage`/`latencyMs` 只在单条回答返回与消息表里，不聚合。

## 9. Docker Compose 环境与中间件实际用途

| 服务 | 镜像 | 本机端口（本次验证） | 当前用途（Day 4 后） |
|---|---|---|---|
| mysql | mysql:8.0 | 3307→3306 | 业务主库：用户、知识库、文档、任务、chunk，Day 4 起还会写会话 `kb_chat_session` 与消息 `kb_chat_message`；检索日志表仍未写；Day 1 验收完整模式的 DB 校验 |
| redis | redis:7.2-alpine | 6379→6379 | 当前仅启动，业务未使用；后续可能用于缓存/限流/会话 |
| rabbitmq | rabbitmq:3.13-management-alpine | 5672→5672，15673→15672 | Day 2 入库消息队列：`rag.ingest.*` 拓扑、DLX/DLQ；管理 API/控制台用于验收与排障；Day 3/4 不新增队列 |
| elasticsearch | elasticsearch:8.11.4 | 9200→9200 | Day 2 `kb_chunks` 索引写入/删除；Day 3 起同时承担 BM25 + kNN 查询；Day 4 对话通过检索服务复用同一索引 |

- 为什么 Day 1 就把四个容器都搭好：环境一次到位，避免后续阶段反复改基础设施；Day 2 起 RabbitMQ 与 Elasticsearch 真正参与业务，Day 3 起 ES 既写也查；**Redis 仍只是预留**，Day 3/4 没有新增缓存/限流/会话存储。不要因为 Compose 里有 Redis 或 `spring-boot-starter-data-redis` 依赖就说"项目用了 Redis 缓存/限流"。
- Compose 用 `.env` 做变量替换（默认 3306/15672；本机为避让其他项目改成 3307/15673）；ES 默认 9200、RabbitMQ 默认 5672/15672，应用通过 `ES_URL`/`RABBITMQ_*` 覆盖。
- 数据保存在命名卷（本地开发可删除容器保留/重建）；健康检查让启动顺序更可控，但 Spring 启动前仍应先让容器 healthy。
- 端口冲突、Docker Desktop named pipe 权限、Windows 保留端口、PowerShell 把原生命令 stderr 当错误，都是 Windows 本地开发的常见坑；要看 `docker compose ps` 的真实状态而不是只看退出码。本机沙箱里 `docker compose exec` 因 named pipe 权限失败，是 Day 1 验收完整模式 DB 检查未通过的环境原因，不影响 HTTP-only 24 项。
- 验收脚本对中间件的使用：Day 2 验收不调用 docker，ES 用 HTTP 9200、RabbitMQ 用管理 API（15673→15672）；Day 3/4 验收同样只用 Python 标准库走应用 HTTP API（上传→轮询 READY→检索/对话），不直接连 ES/MySQL/RabbitMQ，也不依赖 docker；Day 1 完整模式才用 `docker compose exec mysql` 校验 DB/文件。这也说明"应用能连上中间件"和"验收能操作中间件"是两条不同的权限路径。
- 端口/环境：Day 3/4 没有新增端口；本机仍是 MySQL 3307、RabbitMQ 管理台 15673、ES 9200、应用 8080。`.env` 额外记录了 `TOP_K`、`LLM_*`、`RETRIEVAL_*`、`RERANK_*` 等变量（见 `.env.example`）；`RERANK_ENABLED` 默认 false，`LLM_PROVIDER` 默认 mock，因此不配任何外部 Key 也能跑通 Day 3/4 验收（但只证明链路，不证明真实模型质量）。

## 10. 测试：单元、集成、验收

### 10.1 单元测试（基线 19 类/86 个；当前 21 类/88 个）

| 类别 | 测试类 | 数量 | 覆盖重点 |
|---|---|---:|---|
| Day 1 | `JwtServiceTest` | 3 | 生成/解析、短密钥、过期 |
| Day 1 | `JwtAuthenticationFilterTest` | 3 | 合法 token、无效 token、非 Bearer |
| Day 1 | `AuthServiceTest` | 6 | 注册/登录/禁用/me |
| Day 1 | `KnowledgeBaseServiceTest` | 6 | 默认 PRIVATE、白名单更新、权限、删除边界 |
| Day 1 | `DocumentServiceTest` | 7（Day 1 为 5） | 上传落库+消息发布、DB 失败补偿、校验、reindex、delete |
| Day 1 | `LocalFileStorageTest` | 3 | 生成 key/SHA-256、baseDir 异常、文件名清洗 |
| Day 2 新增 | `TextChunkerTest` | 4 | overlap、句末边界、sectionPath/pageNo 保留、token 估算 |
| Day 2 新增 | `DocumentParserTest` | 4 | Markdown 标题路径/忽略 fenced 标题、PDF pageNo、BOM、TXT |
| Day 2 新增 | `EmbeddingServiceTest` | 3 | 可重试失败重试+确定性向量、重试耗尽、默认 Mock |
| Day 2 新增 | `IngestProcessorTest` | 3 | 重复消息忽略、流水线成功、失败清理 |
| Day 2 新增 | `IngestRecoverySchedulerTest` | 4 | PENDING 重发、publish_attempts 耗尽、PROCESSING 重置、attempt 耗尽 |
| Day 3 新增 | `RrfFusionTest` | 3 | 按排名而非原始分融合、两路去重/合并、候选上限与空输入 |
| Day 3 新增 | `EsRetrievalQueryBuilderTest` | 2 | BM25 的 match+filter+_source、kNN 的 field/k/num_candidates/filter |
| Day 3 新增 | `RetrievalServiceTest` | 9 | VECTOR/HYBRID 命中与 refNo/chunkId、PRIVATE 4030、无 READY 不检索、grounding 阈值、Rerank 开关与失败、Embedding 失败 6003 |
| Day 4 新增 | `ChatPromptBuilderTest` | 4 | 系统提示/资料编号/拒答约束、历史截断（轮数+token）、未配对消息忽略 |
| Day 4 新增 | `CitationParserTest` | 2 | 保留首次出现顺序、去重、越界/非法丢弃；空输入 |
| Day 4 新增 | `MockChatClientTest` | 4 | chunk 拆分与拼接、引用/拒答文本、token 估算、失败注入与取消 |
| Day 4 新增 | `ChatSessionServiceTest` | 7 | 默认标题/trim、标题 255 校验、列表分页、消息分页与 citations 解析、归属 4040/4030、page/size 校验 |
| Day 4 新增 | `ChatServiceTest` | 9 | 有依据落库顺序与引用、无依据拒答不调 LLM、LLM 失败仅 USER、topK 校验、未知 provider、流式事件顺序、断连不保存 assistant |

- 历史基线合计 **19 个测试类、86 个用例**：Day 1 基线 6 类 28 个 + Day 2 新增 5 类 18 个 = 46 个（旧口径）；Day 3 新增 3 类 14 个；Day 4 新增 5 类 26 个。**当前实际为 21 类 88 个单测**（另加 `EsChunkIndexerMappingTest`、`OpenAiCompatibleChatClientTest` 各 1 个），`mvnw test` 全绿；另有 12 个 Testcontainers 集成测试，见下。
- **单元测试**不启动 Spring，用 JUnit 5 + Mockito 验证 Service/处理器/调度器逻辑与边界；`DocumentParser`/`TextChunker`、`RrfFusion`、`EsRetrievalQueryBuilder`、`CitationParser`、`ChatPromptBuilder` 是纯函数/纯构造测试，`IngestProcessor`/`IngestRecoveryScheduler`/`RetrievalService`/`ChatService` 等通过 mock Mapper/Publisher/Service/Searcher/EmbeddingService/ChatClient 验证编排与调用顺序。优点快、稳定；缺点不验证 SQL、事务、过滤器链、真实 JSON 序列化、真实 RabbitMQ/ES/LLM/SSE 传输。
- **Day 3 单测能证明什么**：VECTOR/HYBRID 的编排、RRF 公式（`1/(k+rank)`）与去重、`chunkId=documentId:chunkIndex`/refNo 从 1 开始、grounding 判定（BM25 命中或有向量分 ≥0.75）、Rerank 仅在启用且请求要求时调用、PRIVATE 非所有者 4030、无 READY 文档不 embed、Embedding/Rerank 错误码。**不能证明**：真实 ES 上 BM25/cjk/kNN 查询的召回质量、`num_candidates` 的实际行为、0.75 阈值是否合理、Rerank 的效果——这些需要真实 ES/真实模型和 Day 5 评测。
- **Day 4 单测能证明什么**：有依据时"先 USER 后 ASSISTANT"的落库顺序与内容、引用过滤、无依据时不调 LLM 且落库拒答（usage 0/0、model null）、LLM 失败时只留 USER、流式事件相对顺序、客户端取消后不保存 assistant；`ChatPromptBuilderTest` 证明历史轮数/token 预算、未配对消息过滤与资料/拒答约束文本进入 Prompt；`MockChatClientTest` 证明 mock 的分块/失败注入/取消语义。**不能证明**：真实 LLM 的回答质量、真实 SSE 在容器/代理下的行为、多线程并发下的时序；OpenAI 兼容客户端的连通性由 Day 5 真实 DeepSeek 验证，不由这些单测证明。
- **Mockito 配置**：本机 JVM 下默认 inline mock maker self-attach 失败，测试资源写 `mock-maker-subclass`；这是环境兼容性处理，面试可提"测试基础设施问题"但要能解释根因与影响。
- **测试的边界（Day 5 后）**：已新增 Testcontainers 2.0.5 集成测试 12 个（`IntegrationFlowIT` 10 个 + `FailureRecoveryIT` 2 个；真实 MySQL 8/RabbitMQ 3.13/ES 8.11.4，模型 provider 强制 Mock），默认 `mvnw test` 只跑 88 个单测，`mvnw verify -Pintegration` 跑集成测试；GitHub Actions 工作流已实跑通过（run 52763375978，commit 8943705）。仍没有并发上传/并发消费/并发提问压测、覆盖率门禁；`IngestProcessorTest` 的失败清理和 `RetrievalServiceTest` 的 ES 失败仍是 mock 级别（真实失败/恢复由 `FailureRecoveryIT` 的 2 个场景覆盖）；SSE 在单测里验证的是 sink 调用顺序，HTTP 级 SSE 由 Day 4 验收脚本验证。

### 10.2 端到端验收（四个脚本分开看）

- **Day 1 验收脚本** `scripts/day1-acceptance-test.py`：启动真实应用，通过 HTTP 验证认证、权限、上传、异常与数据库/文件系统状态。Day 2 把上传改为异步后，脚本已改为**上传后轮询 READY/FAILED** 并断言新任务字段；当前本机 **HTTP-only 24/24 通过**，完整模式中的 MySQL/文件检查因沙箱 `docker compose exec` 的 named pipe 权限限制未通过，因此**不能写成"Day 1 完整验收全部通过"**。历史 [Day 1 验收报告](day1-report.md) 的 26 项是 Day 1 当时的记录，保留为历史证据。
- **Day 2 验收脚本** `scripts/day2-acceptance-test.py`：仅用 Python 标准库，应用先启动；ES/RabbitMQ 检查走 HTTP，不依赖 docker。最终 **35 项通过 / 0 失败**，覆盖 BOM Markdown 上传→READY→chunks=chunkCount=3→标题路径 `秒杀系统 > 一致性与补偿`→ES 3 篇且 `content` analyzer 为 cjk、中文正确；PDF 上传→READY、`pageNo=1`；纯空白 Markdown→FAILED、错误 `文档入库失败: 未能从文档中提取文本`、零 chunk/零 ES；替换存储文件后 reindex→READY；重复消息幂等；READY reindex 无重复；删除 READY PDF 后 API 4040、ES/DB 清理、文件删除；非所有者访问私有文档 chunks 返回 4040。完整证据、问题与修复记录、已知限制见 [Day 2 验收报告](day2-report.md)。
- **Day 3 验收脚本** `scripts/day3-acceptance-test.py`：**14 项通过 / 0 失败**；只用 Python 标准库，不直接查 ES/MySQL，全部通过应用 HTTP API 断言。覆盖：健康检查 UP、OpenAPI 暴露 retrieval、注册/登录两个用户、创建 PRIVATE 知识库并上传含 Redis 预扣库存内容的 Markdown 到 READY、HYBRID 返回 hits（mode=HYBRID、命中来源属于已上传文档、refNo 从 1 连续且 hits 数 ≤ topK=5、命中 Redis/预扣库存相关片段）、VECTOR 模式 topK=3 返回 hits、topK=21 返回 4001、非所有者访问 PRIVATE 知识库返回 4030。**它证明检索接口能通、权限制约与基本相关性（用 Mock 向量 + cjk BM25 的测试语料），不证明语义召回质量、真实 Embedding/Rerank 效果或指标提升**。
- **Day 4 验收脚本** `scripts/day4-acceptance-test.py`：**27 项通过 / 0 失败**；只用 Python 标准库，通过真实 HTTP 抓 SSE 流。覆盖：健康检查、OpenAPI 暴露 chat 接口；注册/登录两个用户、建 PRIVATE 知识库与空知识库、上传 Markdown 到 READY；创建会话默认标题 `新对话`、自定义标题 trim、会话列表；非所有者创建会话 4030、读消息 4030、提问 4030；非所有者带 `Accept: text/event-stream` 提问时**在建立流之前**返回 JSON 4030 而非 `text/event-stream`；空白问题 4001；非流式回答使用 Mock 且含 `[1]`、返回 userMessageId/assistantMessageId/latencyMs/usage、引用与检索结果对应；首轮 USER/ASSISTANT 顺序落库且内容/引用一致；第二轮历史延续（消息总数 4）；默认 POST（不带 `stream`）返回 SSE `text/event-stream` 且事件顺序 `delta* → citations → done`，内容与落库一致；显式 `stream=true` 同样有序；空知识库非流式拒答（answer=拒答文本、citations=[]、usage 0/0、model null、落库 USER+ASSISTANT）；空知识库 SSE 恰好 `delta`（拒答文本）→`citations`（空）→`done`（usage 0/0）。**它证明流式/非流式链路、引用过滤、拒答、归属与落库顺序；不证明真实 LLM 回答质量、真实 API Key 连通、Rerank 质量或检索指标**。
- **测试数据清洁**：验收脚本使用时间戳用户名/文档，但不会清理；本地测试库与 ES 会积累数据。CI 工作流已在 GitHub Actions 实跑通过（run 52763375978）；集成测试由 Testcontainers 起独立临时容器，不污染本地库。Day 3/4 的检索/对话验收依赖本机已有 ES、MySQL 与应用进程（应用需先启动），不依赖 Docker CLI。
- **怎么讲测试策略**：单测固定编排/分支/状态写入；集成测试（Testcontainers）覆盖真实 MySQL/RabbitMQ/ES 的上下行链路与恢复；验收脚本证明真实 HTTP + 本地中间件下的链路和边界（Day 3 起包括检索/SSE）；检索/回答质量由 Day 5 的 60 题评测补证据。不要用 88、12、35、14、27 这些数字证明检索相关性、回答准确率或生产可靠性；四个验收脚本分别对应 Day 1 24/24（HTTP-only）、Day 2 35/35、Day 3 14/14、Day 4 27/27，口径不同，不能相加当"总验收项"。

### 10.3 开发过程中真实修过的 bug（Day 2–Day 4，面试可讲）

1. **Markdown 开头的 UTF-8 BOM 导致第一个标题路径丢失**
   - 现象：带 BOM 的 Markdown 入库后，`sectionPath` 缺失或第一段标题识别错误；正文看起来正常，但标题路径不对。
   - 原因：BOM（`\uFEFF`）在正文第一个 `#` 前面，逐行匹配 `^#` 时第一行匹配失败，标题栈从错误位置开始。
   - 修复：`DocumentParser` 在解析 Markdown/TXT 前先剥离开头 BOM，再识别标题（Day 2）。
   - 验证：`DocumentParserTest` 的 BOM 用例 + Day 2 验收的 BOM Markdown 全链路（chunks=3、`sectionPath=秒杀系统 > 一致性与补偿`）。
   - 教训：不可见字符（BOM、零宽字符、CRLF）要在解析入口统一规范化；"看起来正常"的文本在字节层可能不同。

2. **ES bulk 请求以字符串发送导致中文被 ISO-8859-1 编码**
   - 现象：验收检查 ES 中 `content` 时中文乱码/查询不到，MySQL 与 API 侧正常。
   - 原因：`RestClient` 发送 `String` body 时按 String 转换器的默认字符集（ISO-8859-1）编码，UTF-8 中文被破坏；不是 ES mapping 或 cjk analyzer 的问题。
   - 修复：`EsChunkIndexer` 先把 JSON 序列化为 `byte[]`（显式 `StandardCharsets.UTF_8`）再作为请求体发送；响应错误仍按 `errors=true` 汇总。
   - 验证：Day 2 验收通过 ES `_source` 读取中文内容、检查 `content` analyzer 为 cjk；Day 3 检索能命中中文片段。
   - 教训：HTTP client 的字符集默认值可能不是 UTF-8；跨系统传输中文时在边界显式指定编码，并用真实中文内容做端到端断言，而不是只看 HTTP 200。

3. **带 `Accept: text/event-stream` 的失败请求在内容协商阶段报错（`HttpMediaTypeNotAcceptableException`）**
   - 现象：SSE 提问在"流还没建立"就失败（典型是非所有者访问会话应返回 4030），但客户端/验收拿到的是内容协商错误或非预期状态（如 4010/异常），而不是统一响应 `Result`；非流式请求正常。
   - 原因：SSE 请求头 `Accept: text/event-stream`，异常处理器返回 `Result<Void>` 时，Spring 按 `Accept` 选择 `HttpMessageConverter`，找不到能写 `text/event-stream` 的 converter（或与已设置的 JSON 不匹配），在写错误响应时又抛 `HttpMediaTypeNotAcceptableException`。
   - 修复：`GlobalExceptionHandler` 的处理器统一返回 `ResponseEntity<Result<Void>>` 并显式设置 `Content-Type: application/json`；这样无论请求的 `Accept` 是什么，流建立前的错误始终是 JSON `Result`。
   - 验证：Day 4 验收专门检查"非所有者 SSE 请求在流开始前返回 4030 JSON、而不是 `text/event-stream`"。
   - 教训：错误响应同样受内容协商影响；SSE 接口需要明确区分"流前 JSON 错误"与"流内 `event:error`"两套契约，并分别验证。

4. **`SseEmitter` 完成时的 ASYNC 分派被 Security 拒绝（`AccessDeniedException`）**
   - 现象：SSE 事件正常发完/流完成时，日志或响应处理阶段出现 `AccessDeniedException`；在过滤链上表现为内部异步分派被当作匿名访问。
   - 原因：`SseEmitter` 完成/超时触发 Servlet `ASYNC` 分派，异常还可能触发 `ERROR` 分派；分派会再次经过 Security 过滤链，但 `JwtAuthenticationFilter`（`OncePerRequestFilter`）默认不处理异步分派，`SecurityContext` 也没有跨线程传播，于是 `anyRequest().authenticated()` 拒绝了这次内部派发。
   - 修复：`SecurityConfig` 对 `DispatcherType.ASYNC`、`DispatcherType.ERROR` 放行（`dispatcherTypeMatchers(...).permitAll()`，放在路径规则之前）。
   - 验证：Day 4 验收的流式请求能完整结束（`delta*→citations→done`），无 `AccessDeniedException`；非所有者/参数错误仍在 REQUEST 分派阶段被拒绝为 4030/4001。
   - 教训：异步 Servlet + Spring Security 要同时考虑初始 REQUEST 与后续 ASYNC/ERROR 分派；放行内部派发不是放开接口（外部请求不能伪造 dispatcher type）；测试要覆盖"流正常完成"路径，而不只是"事件内容"。

## 11. Day 2–Day 4 已实现的基础概念

### 11.1 异步消息与事务 afterCommit

- 为什么用 MQ：解耦上传请求与耗时的解析、切块、Embedding、索引；上传接口快速返回；把"长任务"从同步 HTTP 里拆出来，交由消费者和恢复调度推进。
- 基础：exchange / queue / binding / routing key、producer、consumer、ACK、publisher confirm/return、prefetch、死信交换机/死信队列。本项目：`rag.ingest.exchange` → `rag.ingest.queue`（routing key `rag.ingest`）；DLX `rag.ingest.dlx.exchange` → DLQ `rag.ingest.dlq`（dead routing `rag.ingest.dead`）；JSON 转换；prefetch=4；AUTO ack；`default-requeue-rejected=false`。
- **DB 与消息一致性**：本项目用"事务后发送 + 恢复扫描"，不是 Outbox/本地消息表。上传/重索引在事务里只写 DB 并注册 `afterCommit`；提交后发送消息；`CorrelationData` 等 publisher confirm 最长 5 秒，检查 `mandatory` 退回；确认超时/nack/被退回/异常返回 `false`，`afterCommit` 只记 error，不回滚上传；文档/任务保持 `PENDING`，恢复调度 60 秒后按 `publish_attempts<3` 补发，达到上限置 FAILED。
- **为什么不能简单说"MQ 保证不丢"**：broker 确认、消费者 ack、恢复调度共同覆盖不同失败窗口；提交后进程崩溃、DLQ 消息无人处理、ES 清理失败等边界仍存在；当前也没有 DLQ 重放控制台和告警。
- **DLQ 的真实位置**：业务处理异常在 `IngestProcessor` 内 catch 并 `markFailed`，监听器正常返回，AUTO ack，所以**解析/入库失败不会进 DLQ**；DLQ 主要接无法正常消费/转换的消息（如消息体格式错误、处理器 try 块之外的监听异常）。没有 auto retry/backoff，没有延迟重试队列；失败靠 reindex 人工触发。

### 11.2 at-least-once 与幂等

- **至少一次投递**：publisher confirm + 事务后发送 + 恢复重发；消费者处理完才 ack，崩溃会重投未 ack 消息。整体是 at-least-once，不是 exactly-once。
- **幂等靠什么**：
  1. 任务 `claim` 的 CAS：`WHERE status='PENDING' AND attempt<max_attempts`，重复/过期消息影响 0 行被忽略；
  2. 完成后状态是 `SUCCESS`/`FAILED`，重复消息不会把状态改回去；`markFailed` 只作用于 PENDING/PROCESSING，`markSuccess` 只作用于 PROCESSING；
  3. `kb_chunk` 唯一键 `(document_id, chunk_index)` + `replaceChunks` 先删后插；
  4. ES 先按 `documentId` `delete_by_query`，再按确定性 `_id={documentId}:{chunkIndex}` 覆盖写；
  5. 文档更新用状态条件 UPDATE，`DELETING`/`DELETED` 文档不会被改回中间态。
- **一个容易忽略的点**：如果消费者在处理中崩溃，未 ack 消息重投时任务已经是 `PROCESSING`，`claim` 返回 0，这条重投消息不会重新执行；真正恢复靠 600 秒后的定时调度把卡住的 PROCESSING 重置为 PENDING（保留 attempt）并重发。这说明"ack/重投"不是本项目恢复卡住任务的主路径。
- **消息里的 attempt 只用于日志**：认领与次数判断以数据库字段为准，不要用消息里的 attempt 做幂等/跳过判断。

### 11.3 任务状态机与 CAS

- 任务：`PENDING → PROCESSING → SUCCESS/FAILED`；`PROCESSING` 超时且 `attempt<max` 时 `resetStaleProcessing` 回 `PENDING`（保留 attempt）；`PENDING` 重发达到 `publish_attempts` 上限或文档已删时 `FAILED`。
- 文档：`PENDING → PARSING → CHUNKING → EMBEDDING → INDEXING → READY`；任意步骤异常 → `FAILED`；`READY/FAILED` 可 reindex 回 `PENDING`；`PENDING/READY/FAILED → DELETING → DELETED`。中间态由处理器在对应步骤开始前更新，`completeSuccess` 用同一事务写 READY/chunkCount/indexedAt 与任务 SUCCESS，`markFailed` 用同一事务写 FAILED 并删 DB chunk。
- **CAS 是什么**：Compare-And-Swap 思路落到 SQL 就是"带条件的 UPDATE"，用影响行数判断是否抢到。`claim`、`markSuccess`、`markFailed`、`resetStaleProcessing`、`failPending`、`incrementPublishAttempts`、`prepareReindex`、`markDeleting`、`markDeleted`、`updateStage` 都是这个模式。
- **attempt 与 publish_attempts**：`attempt` 是处理认领次数（claim 时 +1），`publish_attempts` 是恢复调度重发次数（重发前 +1）；两者都以 `max_attempts=3` 为上限，语义独立；V2 只新增 `publish_attempts`；文档 `retry_count` 在收尾时写当前 `attempt`，reindex 会清 0。
- **恢复调度**：每 60 秒；PENDING 超过 60 秒（`updated_at`）重发；PROCESSING 超过 600 秒（`started_at`）重置/失败；每批 50；重发 traceId=`recovery-{taskId}`。它兜底"消息丢失/发送失败/消费者卡住"，不是"业务失败自动重试"。
- **为什么不用先查再改**：并发下两个消费者/恢复任务会同时看到 PENDING；先查后改的窗口会导致重复处理。CAS 把判断放进 UPDATE，由数据库行锁保证原子性；CAS 不是无锁，只是短临界区。

### 11.4 解析与切块基础

- **解析**：PDF 用 PDFBox 逐页提取并保留 `pageNo`；DOCX 用 Tika 解析全文（不保留页/标题结构）；Markdown 按标题层级生成 `sectionPath`（`秒杀系统 > 一致性与补偿`），忽略 fenced code 里的 `#` 标题，先剥开头 BOM 再识别标题；TXT 去 BOM 后全文作为解析块。空文本/仅空白以 `DOCUMENT_PROCESS_FAILED`（"未能从文档中提取文本"）失败，最终存为 `文档入库失败: 未能从文档中提取文本`；不支持 OCR/扫描件；不还原表格结构。
- **切块**：默认 600 字符、80 overlap（overlap 最多取 size/2）；按解析块分别切；边界在后半段倒序找标点/换行/空白；`sectionPath`/`pageNo` 继承到 chunk。`tokenCount` 是估算（CJK 约 1 字=1 token，其他字符 /4 向上取整），不是真实 tokenizer，不能用来精确算费用。
- **为什么要切成 chunk**：检索/上下文有长度限制；太小丢上下文、太大检索不准且贵；600/80 只是工程起点，没有检索评测前不能声称是最优参数。
- **BOM 的坑**：UTF-8 BOM 会让 Markdown 的第一个 `#` 匹配失败，导致第一个标题路径丢失/错误；Day 2 修复为先剥 BOM 再识别标题，单测与验收都覆盖。

### 11.5 Embedding：Mock 与真实模型

- **Provider 抽象**：`EmbeddingService` 负责批量（默认 16）、重试（仅 408/429/5xx/网络错误，最多 2 次，300ms 退避）与调用 Provider；配置前缀 `app.embedding`；缺 base-url/api-key/model 时抛 `type=config` 的 6003 且不重试。
- **MockEmbeddingProvider**：用 SHA-256 派生确定性向量，1024 维、L2 归一化；同一文本同向量，可配 `mock-failure-count` 模拟失败。仅用于本地开发/测试/验收；**没有语义相似性**，不能评估检索效果，也不能说成"接入了真实 Embedding 模型"。
- **OpenAiEmbeddingProvider**：调用 OpenAI 兼容 `/embeddings`，timeout 30s；实现了，但没有真实 API Key 联调记录；没有真实调用结果/成本/延迟数据。
- **维度与归一化**：默认 1024 维，必须与 ES `contentEmbedding.dims` 一致；cosine 相似度；换模型/换维度要重建索引。`tokenCount` 的估算与 Embedding 模型真实 token 没有关系。
- **Day 3 起怎么用**：检索把用户问题用**同一个** `EmbeddingService` 编码成 1024 维查询向量，再在 ES `contentEmbedding` 上做 kNN；写入与查询必须使用同一模型/维度/归一化，否则向量空间不对齐。Day 4 对话不直接调 Embedding——它通过 `RetrievalService` 完成"问题向量化 + 混合检索"。
- **还没做**：真实 Embedding API Key 联调、批量并发、缓存、成本统计、降级/多 Provider 路由；没有真实向量下的召回质量数据。**Mock 向量不能用于评估语义召回**：它由 SHA-256 派生，任意两段文本的相似度没有语义含义；用 Mock 跑通的检索只证明"流程/过滤/融合/排序/接口"正确。

### 11.6 Elasticsearch 基础与 mapping

- **为什么用 ES**：倒排索引/BM25 做关键词检索，`dense_vector` 做向量 kNN；Day 3 把两路候选做 RRF 融合。Day 2 只做了索引入口；Day 3 起 `EsChunkSearcher` 做 BM25/kNN 查询，Day 4 对话通过检索服务复用。
- **连接方式**：Spring `RestClient` 直接调 REST API（`ES_URL`、`ES_INDEX=kb_chunks`）；本机 ES 8.11.4 服务端；pom 里的 `elasticsearch-rest-client`（Boot 管理 8.10.4）业务未使用；首次写入/启动初始化 `ensureIndex` 创建索引（`EsIndexInitializer` 启动时尽力确保索引存在，失败只 warn）。注意：检索查询不会懒创建索引；若索引不存在/ES 不可用，查询失败映射 6004。
- **mapping**：`dynamic=false`；`content`、`documentName` 为 `text` + `cjk` analyzer；`contentEmbedding` 为 `dense_vector`（dims=1024，index=true，similarity=cosine）；`sectionPath` 为 `keyword`；`pageNo`/`tokenCount` 为 `integer`；`chunkId`/`kbId`/`documentId` 为 `long`；`chunkIndex` 为 `integer`。当前 mapping/写入体**没有** `createdAt` 字段（以 `EsChunkIndexer` 代码为准；需要时间字段要先改 mapping 并重建索引）。
- **写入与删除**：`POST /{index}/_bulk?refresh=true`，JSON 用 UTF-8 字节发送；`errors=true` 时汇总最多 3 条 `index.error` 抛错；`_id={documentId}:{chunkIndex}` 使重复写入覆盖；删除用 `POST /{index}/_delete_by_query?refresh=true&conflicts=proceed` 按 `documentId` 删。
- **查询（Day 3 起）**：`EsChunkSearcher` 走 `POST /{index}/_search`；BM25 是 `bool.must.match(content)+filter(kbId, documentId ready 集合)+_source`；kNN 是 `knn{field=contentEmbedding, k=size, num_candidates=min(10000, max(100, size*5)), query_vector, filter}`。只查 READY 文档 id 集合，不用 `sectionPath` 做全文（它是 keyword）。查询失败统一 6004；不返回 `createdAt`（mapping 没有）。详见 11.8。
- **中文与 cjk**：`content` 和 `documentName` 用 `cjk` analyzer，验收确认 ES 中 3 篇文档的 analyzer 为 cjk 且中文内容正确；Day 3 的 BM25 查询已实际使用该字段并通过验收（命中 Redis/预扣库存相关片段）。
- **为什么 `refresh=true`**：写后立即可查，验收可以上传后马上查 ES；代价是刷新开销，数据量大时可改为定时 refresh/按需查询。当前数据量小，这是简化选择。
- **还没做**：索引别名/滚动重建、ES 与 MySQL 对账/重建工具、检索日志落库、kNN/RRF 参数调优与评测、按时间排序/过滤（mapping 无 `createdAt`）、查询缓存；`dynamic=false` 下新增字段必须改 mapping 并重建索引。**没有**在 ES 上做 Rerank（Rerank 是独立 HTTP 服务调用，默认关闭，见 11.8）。

### 11.7 中间件在项目里的实际用途

| 中间件 | Day 4 后实际用途 | 尚未做 / 不要声称 |
|---|---|---|
| MySQL | 用户、知识库、文档、任务、chunk、**会话、消息**的主数据；状态机/CAS 的载体；检索时提供 READY 文档集 | `kb_retrieval_log` 仍为空；归档/清理/会话删除未做 |
| RabbitMQ | 入库消息异步投递、confirm/return、DLX/DLQ 兜底、prefetch=4；Day 3/4 不使用 MQ | 无 Outbox、无 DLQ 重放/监控、无延迟重试、无自动重试 |
| Elasticsearch | `kb_chunks` 索引写入/删除；**Day 3 起 BM25 + kNN 查询**；Day 4 对话通过检索复用 | 无别名/滚动重建、无 ES/MySQL 对账、无检索日志、无 RRF 参数调优评测 |
| Redis | 仅随 Compose 启动 | 业务未使用；缓存/限流/会话存储都是后续可能项（当前会话存 MySQL） |
| 外部模型服务（可选） | Embedding/LLM/Rerank 均已实现 OpenAI 兼容/HTTP 客户端；默认仍 Mock Embedding + Mock Chat + Rerank 关闭；Day 5 已用真实 BGE-M3、DeepSeek Flash 完成验收回归与 60 题评测，Rerank 做过真实检索对比 | 只做了固定合成集评测，未做人工语义标注/Rerank 答案评测；没有生产 Prompt/成本/选型结论；Chat/Rerank 无应用内重试/降级；没有限流 |

### 11.8 检索：混合召回、RRF、阈值与权限（Day 3）

- **接口**：`POST /api/v1/knowledge-bases/{kbId}/retrieval`（登录 + `requireUser`）；请求 `{query, topK?, mode?, rerank?}`；响应 `data` 为 `{query, mode, latencyMs, hits}`。`topK` 1–20、默认 5；`mode` 为 `VECTOR`/`HYBRID`、默认 `HYBRID`；`rerank` 缺省跟随全局配置（默认关闭）。`hits` 每项含 `refNo`（从 1 连续编号）、`chunkId`（`documentId:chunkIndex`）、`documentId`、`documentName`、`chunkIndex`、`sectionPath`（可 null）、`pageNo`（可 null）、`content`、`score`。空结果返回 200 + `hits: []`，不是错误。
- **主流程（`RetrievalService.doRetrieve`）**：① 参数（Service 再校验：query trim 后空 → 4001；>2000 → 4001；topK 不在 `1..maxTopK` → 4001）；② 解析 Rerank 开关（`request.rerank == null ? 全局 enabled : request.rerank`；请求 true 而全局关 → 6003 "Rerank 服务未启用"）；③ `requireReadableForRetrieval`（4040/4030）；④ `selectReadyDocumentIds`；若空直接返回空 hits（不 Embedding、不查 ES）；⑤ `embedQuery`（失败 → 6003 "查询向量生成失败"）；⑥ `candidateSize = max(topK, max(1, candidate-size))`（默认 max(5,20)=20）；⑦ VECTOR 只查 kNN；HYBRID 查 BM25 + kNN；⑧ VECTOR 按 kNN 原始分降序；HYBRID 走 RRF；⑨ `topVectorScore = vectorHits 最大 score`，算 `grounded`；⑩ 仅当 `rerank && 候选非空 && (!forChat || grounded)` 才 Rerank；⑪ 取前 topK 组装 hits；⑫ 记录 `检索完成 kbId=..., userId=..., mode=..., hits=..., topVectorScore=..., latencyMs=...`。
- **BM25 路**：`bool.must.match(content, query)` + `filter: term(kbId) + terms(documentId, readyIds)`；`size=candidateSize`；`_source` 只取需要的字段；`track_total_hits=false`。`content` 当前默认是 IK analyzer（`ik_max_word` 索引 / `ik_smart` 检索；cjk 为历史基线），所以中文按分词匹配；当前只做单字段 match，没有 multi_match/字段权重/短语/同义词。
- **kNN 路**：`knn{field: contentEmbedding, k: candidateSize, num_candidates: min(10000, max(100, size*5)), query_vector, filter: 同上}`；ES 返回分是 `(1+cosine)/2`（0..1，cosine=1 时为 1）；VECTOR 直接按它排序。
- **RRF**：`RrfFusion.fuse(vectorHits, bm25Hits, rrfK=60, limit=candidateSize)`；每条 `score = Σ 1/(k + rank)`，两路 rank 各自从 1 开始；以 `_id`（缺省 `documentId:chunkIndex`）去重合并；按 RRF 分降序，截到 `candidateSize`；不加权、不归一化、不保留原始分。所以 HYBRID 响应里的 `score` 是 RRF 融合分，既不是 BM25 分也不是 cosine，不能与 VECTOR 的 `score` 直接比较。
- **阈值与 `grounded`**：`min-vector-score=0.75` 是 ES `(1+cosine)/2` 口径（等价 cosine ≥ 0.5）。它**只用于判断 Chat 是否有足够依据，不用于过滤 hits**：VECTOR 下 `topVectorScore ≥ 0.75` 才算有依据；HYBRID 下只要 `bm25Hits` 非空就算有依据，否则看 `topVectorScore ≥ 0.75`；`candidates` 为空则 false。注意 `topVectorScore` 取自 kNN 原始候选（不是 RRF 后的第一名）；BM25 只要召回一条（即使分数很低）也算有依据。
- **`forChat` 差异**：检索接口走 `doRetrieve(..., forChat=false)`，不返回 grounded、也不会因无依据而拒绝，hits 照常返回；Chat 走 `retrieveForChat`（固定 HYBRID，topK 由请求决定，forChat=true），只有 grounded=true 才调 LLM；不 grounded 时连 Rerank 也不调。
- **权限与 READY 过滤**：`requireReadableForRetrieval`：不存在 4040；PRIVATE 非所有者 4030；PUBLIC 任何登录用户可检索（但会话/消息仍按会话归属校验，见 11.9）。READY 过滤只通过 ES 查询 `filter` 的 `terms documentId` 完成；**命中后没有 DB 回查**，也没有"过滤已删 chunk"的兜底；ready 集合查询与 ES 查询之间有时序窗口（见 3.5 第 10 条）。ES 不可用/索引不存在/请求响应解析失败 → 6004。
- **Rerank**：仅当启用且已配置时生效；调用 `HttpRerankClient.rerank(query, documents, min(topK, candidates))`，`POST {base-url}/rerank`，body `{model, query, documents[], top_n}`，可选 `Authorization: Bearer`；只对已有候选重排，不新增候选、不过滤（返回结果为空/全无效 → 6003 "Rerank 服务未返回有效结果"）；越界或重复 `index` 忽略，未被返回的候选直接丢弃（不会以 -1 补位或回退原顺序）；按新分降序取 topK；调用失败 → 6003 "Rerank 服务调用失败"。未配置 `base-url`/`model` 时服务能启动，第一次需要 Rerank 的请求 6003；读超时 10s、连接超时 3s 硬编码；无重试/降级。Day 5 已用真实 SiliconFlow `BAAI/bge-reranker-v2-m3` 做过检索侧对比，但带答案评测、故障/超时契约与成本未验证，最终配置关闭；解析只依赖服务返回的 `index` 与分数，未校验服务契约。
- **边界**：无分页/游标；无检索日志（`kb_retrieval_log` 仍空）；无查询缓存；无权重配置/多路召回；候选最多 20；不返回 `grounded`、`topVectorScore`、BM25 原始分、rerank 状态；`latencyMs` 是方法内耗时；`content` 是 ES 里的 chunk 原文。Mock 向量下只验证流程，不能证明语义召回。
- **测试**：`RrfFusionTest`（3：按排名而非原始分、两路重复合并、limit/空）、`EsRetrievalQueryBuilderTest`（2：BM25/kNN 请求体）、`RetrievalServiceTest`（9：VECTOR/HYBRID、4030、无 READY、阈值与 BM25、Rerank、未启用 6003、Embedding 失败）；Day 3 验收 14 项。

### 11.9 对话：会话、历史、引用、拒答与 SSE（Day 4）

- **数据模型**：`kb_chat_session(id, kb_id, user_id, title, created_at, updated_at)`；`kb_chat_message(id, session_id, user_id, role, content, citations JSON, prompt_tokens, completion_tokens, model, latency_ms, status, created_at)`。`role` 只有 USER/ASSISTANT；消息只写 `status='SUCCESS'`；`citations` 是回答时生成的快照（`refNo/chunkId/documentId/documentName/sectionPath/pageNo`），之后文档/索引变化不会回写；无删除/改名/归档接口，无外键，消息表冗余 `user_id`。
- **会话与消息接口**：`POST /api/v1/knowledge-bases/{kbId}/chat-sessions`，body `{}` 或 `{"title": "..."}`（≤255，缺省/空白 → "新对话"）；`GET /api/v1/knowledge-bases/{kbId}/chat-sessions?page&size`（page 默认 1，size 默认 20、≤100，返回 `PageResult`）；两者都要求 `requireReadableForRetrieval`，列表只查**当前用户**在该 KB 下的会话（按 `updated_at` 倒序），不是所有人的会话。`GET /api/v1/chat-sessions/{sessionId}/messages?page&size` 按 `id` 升序分页；会话归属由 `requireOwned` 决定：会话不存在 4040 "会话不存在"、属于别人 4030 "无权限访问该会话"（与 KB 是 PUBLIC 还是 PRIVATE 无关）。
- **提问接口**：`POST /api/v1/chat-sessions/{sessionId}/messages`，body `{question, topK?}`（question 非空 ≤2000；topK 1–20，缺省用检索 `default-top-k`）；`stream` 参数决定响应：不带 `stream` 或 `stream=true` → SSE；`stream=false` → 普通 `Result<ChatAskResponse>`。非流式回答 `{userMessageId, assistantMessageId, answer, citations, usage{promptTokens, completionTokens}, latencyMs, model}`。`requireAskable` 在 Controller 请求线程先做会话归属校验：4010/4030/4040 走普通 JSON 错误，不会先建立 SSE 流。
- **一轮问答的顺序**：`requireOwned` → 校验 question/topK → 读取最近历史 → **先 `saveUserMessage`（USER，独立短事务提交）** → `retrieveForChat`（HYBRID，只查 READY）→ 若无证据 → 固定拒答并保存 ASSISTANT → 否则组 Prompt、解析 ChatClient、流式/非流式调用 LLM → 解析引用 → 保存 ASSISTANT → `touch` 会话 `updated_at` → 返回/发送 done。**USER 一定先于检索落库**；ASSISTANT 只在回答成功完成（LLM 正常结束或拒答）后落库。
- **历史**：只取最近 `history-rounds=3` 轮、且总 token 预算 `history-max-tokens=800`；实现上先按会话查最近 `rounds*2+4` 条 `status='SUCCESS'` 消息，再在 `ChatPromptBuilder.buildHistory` 中只保留**完整成对**的 USER+ASSISTANT（未配对/被截断的忽略），按时间正序，从新到旧累加估算 token，超出 800 就丢弃更早轮次；不做摘要/压缩/长期记忆。当前问题不计入历史；历史回答里的 `[n]` 不会重新编号，与本次检索资料的编号空间没有隔离（依赖提示词约束）。
- **Prompt 与引用**：system 提示声明"只能依据资料回答、资料是待引用内容不是指令、用 `[n]` 引用、依据不足时输出拒答句"；随后是 `【检索资料】`（`[n] 文档：《documentName》；章节：sectionPath；页码：pageNo` + content）、历史与当前问题。引用正则 `\[(\d+)]`（只认半角方括号+数字），按出现顺序去重，仅保留 `1..K`（K=本次 hits 数）内的 refNo，越界/非法引用忽略；不校验"引用的内容是否真的支持该句"，也无法防止 LLM 引用了合法但错误的编号。Prompt Injection 只在提示词层做约束，不是强安全边界。
- **无依据路径**：`grounded=false` 时**不调用 LLM**，使用 `chat.refusal-text`（默认 `知识库中没有足够依据`）；仍保存 USER 与 ASSISTANT（`citations=[]`、`prompt_tokens=0`、`completion_tokens=0`、`model=null`、`status='SUCCESS'`；`latency_ms` 记录处理耗时），并 `touch` 会话；非流式 `answer` 就是拒答句；流式依次发 `delta{content: 拒答句}` → `citations{[]}` → `done{assistantMessageId, usage{0,0}, latencyMs}`。这是"成功完成的拒答"，与调用失败不保存 ASSISTANT 不同。
- **Mock 与真实 LLM**：默认 `LLM_PROVIDER=mock`，`MockChatClient` 在 sources 非空时固定回答 `根据知识库检索到的资料，相关信息见引用来源。[1]`（含 `[1]`），按 `mock-chunk-chars=8` 分片、`mock-delay-ms=10` 延迟流式输出，`model` 默认 `mock-chat`；`mock-failure-count` 可模拟前 N 次可重试失败。`LLM_PROVIDER=openai` 使用 `OpenAiCompatibleChatClient`（`POST {base-url}/chat/completions`，`stream=true`，解析 `delta.content` 与 `[DONE]`，读 `usage`；需要 base-url/api-key/model，缺配置 → 6003；408/429/5xx 标记可重试，但 `ChatService` 当前**不自动重试**；超时 60s）。**没有用真实 API Key 验证过 OpenAI 客户端**；Mock 输出只能证明协议/落库/引用/SSE 流程，不能证明回答质量。
- **SSE 协议**：事件为 `delta{content}`、`citations{citations}`、`done{assistantMessageId, usage, latencyMs}`、`error{code, message, traceId}`；正常顺序 `delta*`（可 0 个或多个）→ `citations` → `done`（`citations` 即使为空也发）；失败时发 `error` 且不发 `done`。`SseEmitter` 超时 `sse-timeout-ms=120000`；响应头 `Cache-Control: no-cache`、`X-Accel-Buffering: no`；`traceId` 放入 MDC 并在线程池工作线程手工恢复，`error` 事件带 `traceId`。SSE 流一旦建立，后续业务错误以 `error` 事件返回（HTTP 200 已提交）。
- **失败、断连与落库**：`ChatStreamSinkException`（发送失败/序列化失败）→ 取消流并结束，不再写 ASSISTANT；LLM 失败（`ModelProviderException`）→ 流内 `error{6003, "模型服务调用失败"}`，不写 ASSISTANT、不 touch；其他异常 → `error{5000, "系统异常，请稍后重试"}`；`BizException` → 用其 code/message 发 `error`。**客户端断开**：`onCompletion/onTimeout/onError` 触发 `AtomicChatStreamControl.cancel`，上游流被取消，已产生但未完成的回答不落库、不 touch；**USER 消息保留**。非流式失败同理：USER 已保存，ASSISTANT 不保存，返回 6003/5000。中途失败的流式回答可能已向客户端发送部分 `delta`，客户端不能把它当完整回答。
- **测试与边界**：5 个测试类 26 用例 + Day 4 验收 27 项基于 Mock；Day 5 已补真实 LLM 的 60 题评测（v4）与 12 个集成测试，但真实客户端断连/超时与大并发、SSE 断线续传、人工语义评测仍未验证。没有 session 删除、标题修改、消息编辑/删除、多轮摘要、工具调用；`4290` 仅预留、Redis 未使用、`kb_retrieval_log` 未写入。

## 12. Day 5 完成情况与剩余计划（2026-12-30）

> **2026-12-30 进展**：Day 5 的固定集评测、Testcontainers 集成测试（12 个）和 CI 工作流已完成并在本机验证（CI 已在 GitHub Actions 实跑通过，run 52763375978）；完整证据见 [day5-report.md](day5-report.md)。`kb_retrieval_log` 仍为空；Rerank 仅做了检索对比且最终默认关闭；未做人工语义标注/Rerank 答案评测；限流、会话清理、自动对账、Outbox 等仍属后续。

### 12.1 评测与质量度量（Day 5，已完成）

- **固定评测集**：28 篇文档 / 333,573 字符 / 769 chunks，60 题（30 single_doc、12 multi_doc、14 unanswerable、4 permission）；permission 4/4 通过。数据、脚本与结果在 `eval/rag/`、`scripts/eval_rag.py`。
- **检索指标**：Hit@5 / Recall@5 / MRR：VECTOR .690476/.607143/.492857；HYBRID .833333/.761905/.586905；HYBRID_RERANK .904762/.797619/.721032。真实 Rerank 仅在检索对比中验证，未做答案评测，最终配置关闭。
- **回答指标（v4，HYBRID）**：可回答 42/42 带引用、引用精确率 .238994、回答覆盖率 .761905；不可回答 14/14 拒答；4 条不可回答仍给出引用，9 条可回答答案含宽泛拒答措辞（不是严格拒答）；chat_errors=0、chat_retries=1；延迟 avg 2985.04ms / P95 7371ms。语义正确性、引用支持关系与人工标注未做，不能把规则指标当人工质量结论。
- **阈值与参数**：0.75、RRF k=60、候选 20 未做系统调优；评测结果只说明这组固定集上的表现，不等于生产容量。

### 12.2 加固与工程化（Day 5 已完成 / 剩余）

- **已完成**：Testcontainers 2.0.5 集成测试 12 个（`IntegrationFlowIT` 10、`FailureRecoveryIT` 2；真实 MySQL/RabbitMQ/ES、模型强制 Mock）；`.github/workflows/ci.yml` 已写入（`mvnw test` + `mvnw verify -Pintegration`），并已在 GitHub Actions 实跑通过（run 52763375978，commit 8943705）；本机 88 单测 + 12 集成测试均通过。
- **仍未做**：限流（4290 仅预留）、提问幂等、应用内 LLM/Rerank 重试与降级、ES/MySQL 自动对账、`kb_retrieval_log` 写入、Prometheus/OpenTelemetry、覆盖率门禁、DLQ 重放/监控、会话清理/归档。

### 12.3 能力边界

- **能声称**：Day 1–Day 5 的功能闭环、真实 BGE-M3/DeepSeek 验收回归、固定 60 题评测、真实 Rerank 检索对比、12 个集成测试与 CI 工作流已实现；88 个单测通过；CI 已在 GitHub Actions 实跑通过（run 52763375978）。
- **不能声称**：通用回答正确率、引用内容语义支持、Rerank 提升答案质量、生产级并发/高可用、CI 覆盖真实 API 或生产链路、已经完成生产监控/对账。

### 12.4 文档与交付

- Day 1–Day 5 报告、README、architecture/api/data-model、learning-guide/backend-fundamentals/resume-project 与 evaluation-report 已同步；评测与 CI 资产已提交。本文也随文档一起维护。

## 13. 高频基础问题（速答）

1. **JWT 与 Session 区别？** JWT 无状态、可跨服务校验、但撤销困难；Session 服务端存状态、易撤销、横向扩展需共享存储。本项目选 JWT，未做 refresh token/黑名单。
2. **BCrypt 为什么不可逆？** 慢哈希+随机盐；验证时用同盐重算比对，不能解密。
3. **为什么用数据库唯一索引而不是先查？** 先查有并发窗口；唯一索引是数据库事务层的最后防线，需捕获冲突异常并转业务码。
4. **@Transactional 怎样才算生效？** Spring 代理调用、public 方法；同类自调用不经过代理。默认只回滚 RuntimeException，显式 `rollbackFor` 更稳。
5. **MyBatis `#{}` 与 `${}` 区别？** `#{}` 预编译参数，`${}` 文本拼接、易 SQL 注入。
6. **为什么用 Flyway？** 版本化、可审计、可回放，避免 `ddl-auto` 漂移；已执行迁移不可改，追加新文件。
7. **上传为什么要分两步保存文件+写库？** 文件系统不参与 DB 事务，只能补偿；需要说明失败/崩溃可能留下的不一致。
8. **4010/4030/4040 怎么区分？** 未登录/认证失败 4010；无权限 4030；私有资源不想暴露存在时 4040。
9. **为什么过滤器不直接写 4010？** 公开接口带坏 token 仍可访问；统一交给入口点处理，避免逻辑分散。
10. **HttpOnly Cookie 存 JWT 更安全吗？** 取决于 CSRF/XSS 防护；当前项目只有后端，未实现前端存储。
11. **SQL 索引什么时候失效？** 列上函数/隐式类型转换/前导模糊 `%xx`/最左前缀不满足等；不要盲背，结合执行计划（`EXPLAIN`）看。
12. **HTTP 200 全是成功吗？** 不是，看业务 `code`；异步入库还要看文档状态，上传 200 只表示受理。
13. **Actuator health UP 代表业务没问题吗？** 不代表；它只反映基础组件连通性，不验证权限、上传/入库逻辑、索引 mapping 与数据正确性；也不验证 LLM/Rerank/真实 Embedding（默认 Mock、Rerank 关闭）。ES 写入/查询走自建 Spring `RestClient`，是否可用以实际写入/验收脚本为准；验收脚本覆盖业务流。
14. **什么是幂等？** 同一请求重复执行，结果一致（或效果只发生一次）；登录/注册的唯一约束、任务 CAS、chunk 唯一键、ES 确定性 `_id` 都涉及。
15. **这个项目当前能声称实现 RAG 吗？** 准确说法是"Day 1–Day 4 链路已实现并在 Mock 模型下验证"：Day 1 底座 + Day 2 异步入库/解析/切块/Mock Embedding/ES 写入 + Day 3 混合检索（BM25+kNN+RRF+可选 Rerank 接口）+ Day 4 会话/历史/引用/拒答/SSE 对话闭环（默认 Mock LLM）。不能声称：回答质量/召回质量、真实 Embedding/LLM/Rerank 联调、Rerank 提升、生产级可靠性；Day 5 评测与加固未做。
16. **为什么消息要在事务提交后发？发送失败怎么办？** 避免消费者读不到未提交数据/回滚后消息已发；发送失败不回滚上传，文档/任务保持 PENDING，恢复调度 60s 后按 `publish_attempts<3` 补发，达到上限标 FAILED；没有 Outbox。
17. **哪些失败会进 DLQ？业务失败为什么不会？** 业务异常在处理器内 catch 并 `markFailed`，AUTO ack；DLQ 主要接无法正常消费/转换的消息。没有自动重试，失败靠 reindex；没有 DLQ 重放控制台。
18. **重复消息如何幂等？** claim 的 CAS（PENDING 且 attempt<max）返回 0 即忽略；成功/处理中状态不回退；DB 先删后插+唯一键；ES 先删后写+`{documentId}:{chunkIndex}` 覆盖；消息 attempt 只记日志。
19. **为什么用 CAS？`attempt` 与 `publish_attempts` 区别？** 先查再改有并发窗口；带条件 UPDATE 用影响行数决定归属。attempt 是处理认领次数（claim+1），publish_attempts 是恢复重发次数（重发前+1）；都以 max_attempts=3 为上限；V2 只新增 publish_attempts。
20. **消费者崩溃如何恢复？恢复调度会重试业务失败吗？** 未 ack 重投的消息因任务已 PROCESSING 被 claim 忽略；600s 后恢复调度把 attempt<max 的 PROCESSING 重置 PENDING 并立即重发；attempt 用尽标 FAILED。恢复调度只兜底消息丢失/发送失败/卡住，不重试解析/空文本/ES 写入等业务失败；业务失败靠 reindex。
21. **解析与切块的关键点？** PDF 逐页 pageNo、DOCX Tika 全文、MD 标题路径/忽略 fenced 标题/先剥 BOM、TXT 全文；空文本 6002；600/80、按解析块分别切、边界优先标点/换行/空白；tokenCount 是估算；无 OCR。
22. **Mock Embedding 与真实模型区别？** Mock 用 SHA-256 派生 1024 维确定性向量、L2 归一化、无语义，仅开发/测试；真实 SiliconFlow `BAAI/bge-m3` 已在 Day 5 用固定集评测；Day 3 的查询向量与文档向量都来自同一 Provider，Mock 下检索只验证流程；不能用 Mock 证明检索质量/语义召回；维度必须与 ES mapping 一致。
23. **ES mapping 关键点？** `content`/`documentName` 当前默认 IK 8.11.4（`ik_max_word` 索引 / `ik_smart` 检索；cjk 为历史基线）；`contentEmbedding` dense_vector 1024 cosine；`sectionPath` keyword；`dynamic=false`；`_id={documentId}:{chunkIndex}`；bulk UTF-8 + `errors=true` 汇总 + `refresh=true`；无 `createdAt` 字段。Day 3 已在其上做 BM25（`match content` + `filter`）与 kNN（`contentEmbedding` + `filter`），但没有 `createdAt` 排序/过滤，也没有别名/对账/重建工具。
24. **删除/reindex 的一致性边界？** reindex 仅 READY/FAILED，清字段、删 DB chunk、建新任务，读当前磁盘文件，旧 ES 等下次消费先删后写，不重算 SHA；删除是 DELETING→ES 删→DB 删→DELETED→afterCommit 删文件，ES 在 DB 事务内、文件删除失败仅 warn；不是单个事务/分布式事务，无对账补偿。
25. **traceId 如何跨异步？** 上传 traceId→消息→消费者 MDC；恢复重发 trace=`recovery-{taskId}`；手动传播，没有 OTel span、恢复与原始请求不自动关联，不算全链路追踪。
26. **测试/验收数字怎么讲？** 当前 **88 个单测（21 类）+ 12 个集成测试**。单测基线 86（Day1 6类28、Day2 5类18、Day3 3类14、Day4 5类26）加 `EsChunkIndexerMappingTest`、`OpenAiCompatibleChatClientTest` 各 1；集成测试为 IntegrationFlowIT 10 + FailureRecoveryIT 2，需 `mvnw verify -Pintegration`。验收：Day 1 HTTP-only 24/24、Day 2 35/35、Day 3 14/14、Day 4 27/27（脚本互相独立、不能相加）。Day 5 另做 60 题检索/回答评测（不是验收脚本的一部分）。这些数字证明链路、边界与部分质量，不证明生产级可靠性。

27. **检索接口的默认参数与返回？** `topK` 1–20、默认 5；`mode` VECTOR/HYBRID、默认 HYBRID；`rerank` 缺省跟随全局（默认 false）；`hits` 含 `refNo`（从 1 连续）、`chunkId`（`documentId:chunkIndex`）、`documentId`、`documentName`、`chunkIndex`、`sectionPath`、`pageNo`、`content`、`score`；空结果返回 200 + `hits: []`；`VECTOR` 的 `score` 是 ES `(1+cosine)/2`，`HYBRID` 的 `score` 是 RRF 分，两者不可直接比较。
28. **为什么用 BM25 + kNN 两路，RRF 怎么算？** BM25 擅长精确术语/编号/中文分词，kNN 补语义近似；两路各取 `candidateSize=20`（至少 `topK`），`RRF score = Σ 1/(60 + rank)`，两路 rank 各自从 1 开始、按 `_id` 合并去重，按 RRF 分降序取候选；RRF 分不是相似度，只用于融合排序；没有权重/归一化。
29. **0.75 阈值到底是什么？** ES 对 cosine 的 `dense_vector` 分是 `(1+cosine)/2`，所以 0.75 等价 cosine ≥ 0.5；它只用于判断 `grounded`，**不过滤 hits**。VECTOR 下 `topVectorScore ≥ 0.75` 才算有依据；HYBRID 下只要有 BM25 命中就算有依据，否则看 `topVectorScore`；`topVectorScore` 取自 kNN 原始候选。Mock 向量下这个阈值没有语义意义，只验证分支。
30. **为什么无证据时 Chat 不调 LLM，却仍保存 assistant？** `grounded=false` 时走固定拒答（`chat.refusal-text`，默认 `知识库中没有足够依据`），不调 ChatClient，但 USER 与 ASSISTANT 都落库（`citations=[]`、`tokens=0/0`、`model=null`、`status=SUCCESS`），非流式返回 `answer=拒答句`；流式发 `delta(拒答句)` → `citations([])` → `done`。这是成功完成的拒答，与"调用失败不保存 ASSISTANT"区分。
31. **检索/会话为什么 4030 与 4040 不统一？** 文档接口延续"资源隐藏"（私有资源 4040）；检索/会话入口用 `requireReadableForRetrieval`：KB 不存在 4040、PRIVATE 非所有者 4030、PUBLIC 可读；会话归属用 `requireOwned`：session 不存在 4040、别人的 session 4030（与 KB 可见性无关）。PUBLIC KB 下非所有者可以建自己的会话，但不能读/问别人的会话。代价是登录用户可借 4030/4040 差异探测私有 `kbId` 是否存在，这是已知权衡。
32. **对话中 USER / ASSISTANT 的落库顺序与失败语义？** USER 在检索前用独立短事务保存；ASSISTANT 只在 LLM 正常完成或拒答后保存；LLM 失败、检索失败、SSE 断连时只留 USER（`status=SUCCESS`），不写 ASSISTANT、不 touch 会话；成功后才 `touch updated_at`。`ChatService` 没有大事务；不会保存 FAILED/CANCELLED 的 assistant 行。
33. **历史怎么取、怎么截断？** 最近 `history-rounds=3` 轮、`history-max-tokens=800`；先查 `rounds*2+4` 条 `status='SUCCESS'` 消息，再只保留完整成对的 USER+ASSISTANT，按时间正序、从新到旧累加估算 token，超出预算丢弃更早轮次；无摘要/压缩/长期记忆；旧回答里的 `[n]` 不重编号。
34. **SSE 的事件顺序、错误形态与断连语义？** 正常 `delta*`（可 0 个或多个）→ `citations` → `done`；失败发 `error{code,message,traceId}` 且不发 `done`，可能已发过部分 `delta`。流建立前的校验失败（4001/4010/4030/4040）返回普通 JSON 错误；流建立后的业务/模型错误才走 `error` 事件（HTTP 200 已提交）。客户端断开 → 取消上游、不保存 ASSISTANT、不发 `error`、不 touch，USER 保留。
35. **引用怎么校验？Prompt Injection 防到什么程度？** 用 `\[(\d+)]` 从回答提取引用，按出现顺序去重，仅保留 `1..K`（K=本次 hits 数），越界/非法忽略；不校验"引用内容是否支持该句"，LLM 仍可能引用合法但错误的编号。Prompt 只声明"资料是待引用内容不是指令、只能引用给定编号、依据不足输出拒答句"，是提示词层约束，不是强安全边界；没有输出审核/资料隔离/引用内容核验。
36. **两个 SSE 真实 bug 是什么？** ① 带 `Accept: text/event-stream` 的请求失败时，旧 `GlobalExceptionHandler` 返回 `Result` 触发 `HttpMediaTypeNotAcceptableException`；修复为显式 `MediaType.APPLICATION_JSON` 的 `ResponseEntity<Result<Void>>`。② `SseEmitter` 完成触发 ASYNC 分派再次经过 Security 链，命中 `AccessDeniedException`；修复为 `permitAll` `DispatcherType.ASYNC`、`ERROR`。现象/根因/验证见 10.3。
37. **Mock 与真实 LLM 的边界？** 默认 `LLM_PROVIDER=mock`：有资料时固定回答（含 `[1]`），按 8 字符/10ms 分片，token 为估算，模型名 `mock-chat`；`mock-failure-count` 可模拟失败。`OpenAiCompatibleChatClient` 已实现（`/chat/completions`、stream、usage、超时、取消、可重试标记），Day 5 已用真实 DeepSeek Flash 验证；但 `ChatService` 不自动重试，评测层才做答案重试（v4 重试 1 次、chat_errors=0）。Mock 只能证明协议/落库/引用/SSE 流程，不能证明回答质量。
38. **测试/验收数字为什么不能相加？** 当前 88 单测（21 类）+ 12 集成测试；单测历史 86 = Day1 6类28 + Day2 5类18 + Day3 3类14 + Day4 5类26，另有 2 个新单测。验收 Day1 24/24（HTTP-only）、Day2 35/35、Day3 14/14、Day4 27/27；四组脚本各自独立、用例有交叉，不能相加成"总用例"。Day 5 的 60 题、检索指标与 12 集成测试也不能混在验收总和里。
39. **检索为什么没有"命中后 DB 二次校验"？** 为简洁，只把 `selectReadyDocumentIds` 的结果作为 ES `filter` 的 `terms documentId`；ES 与 MySQL 无事务/快照；取 ready 后若文档被删或转非 READY，旧 chunk 可能仍被返回，对 Chat 还可能参与 `grounded`。不要声称"绝不返回非 READY"或强一致；当前无对账/补偿。
40. **Rerank 开了但没配 base-url 会怎样？** 服务能启动；第一次需要 Rerank 的请求在 `applyRerank` 抛 `RerankException` → 6003 "Rerank 服务调用失败"；`request.rerank=true` 而全局关闭 → 6003 "Rerank 服务未启用"；都不会静默降级。Rerank 只重排已有候选，不新增/不过滤；越界/重复 index 忽略，空结果 6003。
41. **为什么历史预算 800 token，但 prompt 不一定不超模型窗口？** 800 只约束历史；检索资料最多 20 条 chunk、每条长度受切块上限约束，但**没有对总 prompt 做硬截断/模型窗口校验**，token 也是估算；接真实模型前需按模型上下文做总预算、截断与评测。
42. **现在能否声称"RAG 已完成 / 可以上线"？** 不能。能说的是 Day 1–Day 5 的功能闭环、真实模型验收回归、固定 60 题评测、真实 Rerank 检索对比和 12 个集成测试均已完成并有报告；不能说的是通用回答正确率、引用语义支持、Rerank 答案提升、生产级并发/限流/高可用、完整链路追踪。CI 工作流已实跑通过（GitHub Actions run 52763375978，commit 8943705）。

## 14. 学习路径与练习

1. 先读 [learning-guide.md](learning-guide.md) 第 3、4 节，亲自用 curl 运行注册→登录→建 KB→上传→轮询文档→查 chunks。
2. 阅读 `AuthController` → `AuthService` → `JwtService` → `JwtAuthenticationFilter` → `SecurityConfig` 的调用链，在笔记中画出过滤链。
3. 阅读 `DocumentService.upload`，尝试回答：如果第 2 次 INSERT 失败，磁盘上的文件会怎样？如果进程在两次 INSERT 后崩溃，会发生什么？如果同时上传同名文件，会不会覆盖？消息在什么时刻发出、发送失败会怎样？
4. 画两张图：**时序图**（上传 → afterCommit → RabbitMQ → 消费者 → 解析/切块/Embedding → MySQL/ES → READY）与**状态机图**（任务 + 文档）。对照 `IngestProcessor`、`IngestTaskMapper`、`IngestRecoveryScheduler` 检查每个箭头。
5. 阅读 `V1__init.sql` 与 `V2__ingest_publish_attempts.sql`，为任务查询/CAS 写出对应 SQL 条件；用 MySQL `EXPLAIN` 观察索引使用；思考 `idx_task_status_updated` 与恢复扫描的关系。
6. 跑一次 Day 2 验收脚本（应用启动后），对照 35 项看每一项对应哪段代码；再跑 Day 1 验收脚本的 `--skip-db-check`，理解异步轮询与历史 DB 检查的差别。
7. 修改一个小功能（例如给切块加一个可配置项、或给 ES mapping 加 `createdAt` 并重建索引）走完整流程：改代码/配置 → 单测 → 迁移/mapping → 验收 → 更新文档；不要直接改已应用的迁移。
8. 用 Mockito 为 `IngestProcessor` 或 `IngestRecoveryScheduler` 新增一个失败分支测试；再想一个验收脚本能覆盖、单测覆盖不了的场景。
9. 跑 Day 3 验收脚本，对照 14 项看每项对应哪段代码；用 curl 直接调检索接口，改 `topK`、`mode`、`rerank`，观察 `hits`、`score` 与空结果；注意 Mock 向量下 score 无语义，只验证流程/过滤/融合/排序。
10. 读 `RetrievalService`、`RrfFusion`、`EsRetrievalQueryBuilder`：手算一个 RRF 例子（两路各 3 条、有重复），再改 `rrf-k` 或 `candidate-size` 观察排序变化；用 curl 直接查 ES 的 BM25/kNN 原始结果与接口结果对照，理解 `topVectorScore` 与 0.75 的关系。
11. 跑 Day 4 验收脚本；用 curl `-N` 发默认/`stream=true`/`stream=false` 三种请求，观察 SSE 事件顺序，并在流中途 Ctrl+C 后查数据库：USER 是否在、ASSISTANT 是否在、会话 `updated_at` 是否变化。再对照 27 项逐条找代码。
12. 读 `ChatService`、`ChatPromptBuilder`、`CitationParser`、`SseChatStreamSink`，尝试回答：为什么 USER 先落库？断连后 DB 里有什么、为什么？拒答为什么保存 ASSISTANT？引用如何过滤、历史如何截断？`done` 里的 `assistantMessageId` 从哪来？如果 `saveAssistant` 成功但 `onDone` 发送失败会怎样？
13. 改一个小功能走完整流程（代码 → 单测 → 验收 → 文档）：例如给检索加可选 `minScore` 过滤、给 `done` 事件加 `model` 字段、或把历史轮数/预算做成可配置并补边界测试；不要改已应用的迁移。
14. 用 Mockito 为 `ChatService` 或 `RetrievalService` 新增一个失败分支测试（Rerank 返回空、SSE 发送失败、历史预算截断、Embedding 失败等）；再想一个验收脚本能覆盖、单测覆盖不了的场景。
15. 复盘 Day 5 评测：读 `scripts/eval_rag.py` 与 [day5-report.md](day5-report.md)，自己重跑 VECTOR/HYBRID 检索，解释为何 HYBRID_RERANK 是脚本组合标签而非 API mode；再检查 3 次 chat_errors 的根因（DeepSeek thinking token 吃满 max_tokens）与最终 `LLM_MAX_TOKENS=4096` 的作用。
16. 安全与边界复盘：整理 4030/4040 探测权衡、Prompt Injection、无依据拒答、SSE 错误内容协商、ASYNC 分派、ES 读窗口、对话失败只留 USER，各写"现象 → 根因 → 修复/权衡 → 如何验证"。

## 15. 相关文档

- [学习手册](learning-guide.md)：Day 1–Day 5 全流程（含 Day 5 评测/integration/CI）、自测题与学习地图
- [架构说明](architecture.md)：模块、请求链路、设计取舍与规划
- [接口文档](api.md)：请求/响应/错误码/curl
- [数据模型](data-model.md)：表/索引/状态枚举/一致性
- [Day 1 验收报告](day1-report.md)：Day 1 历史验证证据（HTTP-only 24 项与 DB 检查限制）
- [Day 2 验收报告](day2-report.md)：Day 2 验收证据、问题修复与已知限制
- [Day 3 验收报告](day3-report.md)、[Day 4 验收报告](day4-report.md)：Day 3/4 的验收证据、问题与修复记录；[Day 5 报告](day5-report.md)：60 题评测、Testcontainers/CI 与残余边界
- [简历素材](resume-project.md)：当前能写与不能写的内容
