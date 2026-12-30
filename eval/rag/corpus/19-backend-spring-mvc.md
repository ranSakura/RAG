# Backend: Spring Boot and MVC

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
