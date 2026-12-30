# Backend: tests, integration, acceptance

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

- 合计 **19 个测试类、86 个用例**：Day 1 基线 6 类 28 个 + Day 2 新增 5 类 18 个 = 46 个（旧口径）；Day 3 新增 3 类 14 个；Day 4 新增 5 类 26 个。`mvnw test` 全绿（0 失败/0 错误/0 跳过）。
- **单元测试**不启动 Spring，用 JUnit 5 + Mockito 验证 Service/处理器/调度器逻辑与边界；`DocumentParser`/`TextChunker`、`RrfFusion`、`EsRetrievalQueryBuilder`、`CitationParser`、`ChatPromptBuilder` 是纯函数/纯构造测试，`IngestProcessor`/`IngestRecoveryScheduler`/`RetrievalService`/`ChatService` 等通过 mock Mapper/Publisher/Service/Searcher/EmbeddingService/ChatClient 验证编排与调用顺序。优点快、稳定；缺点不验证 SQL、事务、过滤器链、真实 JSON 序列化、真实 RabbitMQ/ES/LLM/SSE 传输。
- **Day 3 单测能证明什么**：VECTOR/HYBRID 的编排、RRF 公式（`1/(k+rank)`）与去重、`chunkId=documentId:chunkIndex`/refNo 从 1 开始、grounding 判定（BM25 命中或有向量分 ≥0.75）、Rerank 仅在启用且请求要求时调用、PRIVATE 非所有者 4030、无 READY 文档不 embed、Embedding/Rerank 错误码。**不能证明**：真实 ES 上 BM25/cjk/kNN 查询的召回质量、`num_candidates` 的实际行为、0.75 阈值是否合理、Rerank 的效果——这些需要真实 ES/真实模型和 Day 5 评测。
- **Day 4 单测能证明什么**：有依据时"先 USER 后 ASSISTANT"的落库顺序与内容、引用过滤、无依据时不调 LLM 且落库拒答（usage 0/0、model null）、LLM 失败时只留 USER、流式事件相对顺序、客户端取消后不保存 assistant；`ChatPromptBuilderTest` 证明历史轮数/token 预算、未配对消息过滤与资料/拒答约束文本进入 Prompt；`MockChatClientTest` 证明 mock 的分块/失败注入/取消语义。**不能证明**：真实 LLM 的回答质量、真实 SSE 在容器/代理下的行为、OpenAI 兼容客户端的连通性（未用真实 Key 验证）、多线程并发下的时序。
- **Mockito 配置**：本机 JVM 下默认 inline mock maker self-attach 失败，测试资源写 `mock-maker-subclass`；这是环境兼容性处理，面试可提"测试基础设施问题"但要能解释根因与影响。
- **测试的边界**：当前没有 Testcontainers、没有 Maven 构建内的真实 MQ/ES/LLM 集成测试、没有并发上传/并发消费/并发提问测试、没有故障注入、没有覆盖率门禁；`IngestProcessorTest` 的"失败清理"、`RetrievalServiceTest` 的 ES 失败都是 mock 级别，真实 ES 失败/清理只在验收或人工场景验证；SSE 在单测里验证的是 sink 调用顺序，不是 HTTP 连接/断开（HTTP 级 SSE 在 Day 4 验收脚本里验证）。

### 10.2 端到端验收（四个脚本分开看）

- **Day 1 验收脚本** `scripts/day1-acceptance-test.py`：启动真实应用，通过 HTTP 验证认证、权限、上传、异常与数据库/文件系统状态。Day 2 把上传改为异步后，脚本已改为**上传后轮询 READY/FAILED** 并断言新任务字段；当前本机 **HTTP-only 24/24 通过**，完整模式中的 MySQL/文件检查因沙箱 `docker compose exec` 的 named pipe 权限限制未通过，因此**不能写成"Day 1 完整验收全部通过"**。历史 [Day 1 验收报告](day1-report.md) 的 26 项是 Day 1 当时的记录，保留为历史证据。
- **Day 2 验收脚本** `scripts/day2-acceptance-test.py`：仅用 Python 标准库，应用先启动；ES/RabbitMQ 检查走 HTTP，不依赖 docker。最终 **35 项通过 / 0 失败**，覆盖 BOM Markdown 上传→READY→chunks=chunkCount=3→标题路径 `秒杀系统 > 一致性与补偿`→ES 3 篇且 `content` analyzer 为 cjk、中文正确；PDF 上传→READY、`pageNo=1`；纯空白 Markdown→FAILED、错误 `文档入库失败: 未能从文档中提取文本`、零 chunk/零 ES；替换存储文件后 reindex→READY；重复消息幂等；READY reindex 无重复；删除 READY PDF 后 API 4040、ES/DB 清理、文件删除；非所有者访问私有文档 chunks 返回 4040。完整证据、问题与修复记录、已知限制见 [Day 2 验收报告](day2-report.md)。
- **Day 3 验收脚本** `scripts/day3-acceptance-test.py`：**14 项通过 / 0 失败**；只用 Python 标准库，不直接查 ES/MySQL，全部通过应用 HTTP API 断言。覆盖：健康检查 UP、OpenAPI 暴露 retrieval、注册/登录两个用户、创建 PRIVATE 知识库并上传含 Redis 预扣库存内容的 Markdown 到 READY、HYBRID 返回 hits（mode=HYBRID、命中来源属于已上传文档、refNo 从 1 连续且 hits 数 ≤ topK=5、命中 Redis/预扣库存相关片段）、VECTOR 模式 topK=3 返回 hits、topK=21 返回 4001、非所有者访问 PRIVATE 知识库返回 4030。**它证明检索接口能通、权限制约与基本相关性（用 Mock 向量 + cjk BM25 的测试语料），不证明语义召回质量、真实 Embedding/Rerank 效果或指标提升**。
- **Day 4 验收脚本** `scripts/day4-acceptance-test.py`：**27 项通过 / 0 失败**；只用 Python 标准库，通过真实 HTTP 抓 SSE 流。覆盖：健康检查、OpenAPI 暴露 chat 接口；注册/登录两个用户、建 PRIVATE 知识库与空知识库、上传 Markdown 到 READY；创建会话默认标题 `新对话`、自定义标题 trim、会话列表；非所有者创建会话 4030、读消息 4030、提问 4030；非所有者带 `Accept: text/event-stream` 提问时**在建立流之前**返回 JSON 4030 而非 `text/event-stream`；空白问题 4001；非流式回答使用 Mock 且含 `[1]`、返回 userMessageId/assistantMessageId/latencyMs/usage、引用与检索结果对应；首轮 USER/ASSISTANT 顺序落库且内容/引用一致；第二轮历史延续（消息总数 4）；默认 POST（不带 `stream`）返回 SSE `text/event-stream` 且事件顺序 `delta* → citations → done`，内容与落库一致；显式 `stream=true` 同样有序；空知识库非流式拒答（answer=拒答文本、citations=[]、usage 0/0、model null、落库 USER+ASSISTANT）；空知识库 SSE 恰好 `delta`（拒答文本）→`citations`（空）→`done`（usage 0/0）。**它证明流式/非流式链路、引用过滤、拒答、归属与落库顺序；不证明真实 LLM 回答质量、真实 API Key 连通、Rerank 质量或检索指标**。
- **测试数据清洁**：验收脚本使用时间戳用户名/文档，但不会清理；本地测试库与 ES 会积累数据；CI 应该用独立/临时数据库。当前没有 CI。Day 3/4 的检索/对话验收依赖本机已有 ES、MySQL 与应用进程（应用需先启动），不依赖 Docker CLI。
- **怎么讲测试策略**：单测固定编排/分支/状态写入；验收脚本证明真实 HTTP + MySQL + RabbitMQ + ES + 磁盘下的链路和失败边界（Day 3 起还包括真实 HTTP 的检索/SSE 路径）；检索/回答质量留给 Day 5 评测集。不要用 86、35、14、27 这些数字去证明检索相关性、回答准确率或生产可靠性；四个验收脚本分别对应 Day 1 24/24（HTTP-only）、Day 2 35/35、Day 3 14/14、Day 4 27/27，口径不同，不能相加当"总验收项"。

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
