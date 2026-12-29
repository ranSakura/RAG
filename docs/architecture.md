# 架构与设计说明（Day 1–Day 2）

> 本文记录 RAG 知识库后端当前**已经实现并验证**的架构与设计；Day 3 起的检索、会话、LLM 与评测仍标注为“计划中”。  
> 最后更新：2026-12-29（Day 2 完成时，版本 `0.2.0`，代码提交 `15ea9bb`）。

## 1. 项目定位

`rag-knowledge-base` 是一个面向求职展示、同时用于系统学习 RAG 工程的 Java 后端项目。它不是 RAGFlow / LightRAG 的二次封装，而是用 Java 自研一条可解释、可验证的轻量 RAG 链路，用来练习以下能力：

- 后端工程化：REST、认证授权、统一异常、参数校验、Flyway、测试、文档；
- 文档工程：可靠异步入库、任务状态机、失败重试/恢复、幂等；
- 检索工程（Day 3 起）：切块、Embedding、BM25 + 向量检索、权限过滤、评测；
- LLM 应用（Day 4 起）：Prompt、引用、拒答、SSE 流式、多轮会话；
- 证据意识：每个结论有测试、验收或数据证据；不把规划包装成已实现。

RAGFlow（Apache-2.0）与 LightRAG（MIT）只作为设计参考和对照：前者偏平台级文档理解与引用体验，后者偏图谱化检索研究。本项目 v1 不复制其代码，也不覆盖 OCR、复杂版面、GraphRAG、Agent、模型微调等方向。

## 2. 目标架构与当前范围

### 2.1 目标链路（v1）

```text
客户端
  │  HTTP / SSE
  ▼
TraceIdFilter → Spring Security(JWT) → Spring MVC
  │
  ├─► Controller → Service ─────────────► FileStorage（本地磁盘）
  │
  ├─► MySQL（元数据：用户、知识库、文档、任务、切块；会话/消息/检索日志表已建）
  │
  ├─► RabbitMQ（文档入库任务）→ 消费者：解析 → 切块 → Embedding → 写 chunk/ES → 更新状态
  │
  ├─► Elasticsearch（kb_chunks：文本字段 + dense_vector；检索与 RRF 在 Day 3）
  │
  └─► LLM / Embedding / Rerank（OpenAI-compatible 接口；Embedding 已接入，LLM/Rerank 计划中）
```

### 2.2 当前实现（Day 1–Day 2）

```text
客户端
  │
  ▼
TraceIdFilter → Spring Security → Spring MVC
  │
  ├─► AuthController / AuthService → UserMapper ──────────────► MySQL
  ├─► KnowledgeBaseController / KnowledgeBaseService ──────────► MySQL
  ├─► DocumentController → DocumentService
  │      ├─► LocalFileStorage ───────────────────────────────► ./data/files（事务失败时删除已写文件）
  │      ├─► DocumentMapper / IngestTaskMapper ───────────────► MySQL（同一事务：文档 + PENDING 任务）
  │      └─► IngestTaskDispatcher（事务提交后）→ RabbitMQ
  │
  └─► IngestMessageConsumer → IngestProcessor
         ├─► IngestTaskMapper.claim（CAS 认领，PROCESSING）
         ├─► DocumentParser（Tika / PDFBox / Markdown / TXT）
         ├─► TextChunker（600 字符 / 80 重叠）
         ├─► EmbeddingService → Mock 或 OpenAI-compatible /embeddings
         ├─► ChunkStoreService → MySQL kb_chunk
         ├─► EsChunkIndexer → Elasticsearch kb_chunks（写入/删除）
         └─► IngestLifecycleService（MySQL：文档 READY/FAILED、任务 SUCCESS/FAILED）

IngestRecoveryScheduler（每 60 秒）→ 补发 PENDING 任务 / 回收卡住的 PROCESSING 任务
```

当前**已实际使用**：MySQL、本地磁盘、RabbitMQ、Elasticsearch（只做索引写入/删除）、Embedding（默认 Mock）。  
当前**尚未用于业务**：Redis（容器已启动，保留给后续会话/缓存/限流）、Elasticsearch 检索查询（Day 3）、LLM 与 Rerank（Day 4–5）。

### 2.3 七天里程碑

| 阶段 | 内容 | 当前状态 |
|---|---|---|
| Day 1 | 骨架、基础设施、8 张表、JWT、知识库 CRUD、上传、任务 PENDING、异常、API 文档、测试与验收 | 已完成（`6bbf720`） |
| Day 2 | RabbitMQ 异步入库、解析、切块、Embedding、写 MySQL chunk 与 ES、发布补偿与卡住任务恢复、重索引/删除清理 | 已完成（`15ea9bb`） |
| Day 3 | BM25 + kNN + RRF 检索、权限过滤、可选 Rerank、检索 API 与测试 | 计划中 |
| Day 4 | 会话/消息、检索增强、非流式 + SSE、引用校验、拒答、多轮历史 | 计划中 |
| Day 5 | 评测集、评测脚本、VECTOR/HYBRID(/RERANK) 指标与评测报告 | 计划中 |
| Day 6 | 限流、跨异步链路观测、恢复/清理测试、CI、工程文档定稿 | 计划中（traceId 已部分传入 MQ 消费者） |
| Day 7 | 学习/面试文档、最终验收、v1.0.0 交付 | 计划中 |

### 2.4 当前版本

- 版本：`0.2.0`（`day2`）。
- 单元测试：46 个，全部通过（11 个测试类）。
- 验收：Day 2 验收脚本 35/35；Day 1 验收脚本已适配异步，HTTP-only 模式 24/24，完整模式另需 MySQL 行与文件检查。
- 代码提交：Day 1 `6bbf720`，Day 2 `15ea9bb`。详见 [Day 2 验收报告](day2-report.md)。

## 3. 代码模块与职责（Day 2）

包根：`io.github.ransakura.rag`。

| 模块 | 关键类 | 职责 |
|---|---|---|
| 启动与配置 | `RagApplication`、`config/` | `@SpringBootApplication`、属性扫描；Security、MyBatis-Plus、OpenAPI、Rabbit、调度；`ChunkingProperties`/`EmbeddingProperties`/`IngestProperties`/`ElasticsearchProperties` |
| 认证 | `auth/` | 注册、登录、JWT、`AuthUserDetailsService`、`JwtAuthenticationFilter`、当前用户 |
| 知识库 | `kb/` | KB 增删改查、分页、`PRIVATE/PUBLIC` 可见性、所有者判断 |
| 文档 | `document/` | 上传校验、本地存储、文档/任务落库、查询；`parse/` 解析、`chunk/` 切块、`storage/` 存储、`ChunkStoreService` |
| 入库任务 | `ingest/` | 任务实体/Mapper、入库消息、生产者确认/退回、`IngestMessageConsumer`、`IngestProcessor`、`IngestLifecycleService`、`IngestRecoveryScheduler` |
| Embedding | `embedding/` | `EmbeddingProvider` 抽象、`MockEmbeddingProvider`、`OpenAiEmbeddingProvider`、`EmbeddingService` 批量/重试 |
| 检索索引 | `search/` | `EsChunkIndexer`：`kb_chunks` 索引映射、bulk 写入、按文档删除 |
| 公共 | `common/` | `Result`、`PageResult`、`ErrorCode`、`BizException`、`GlobalExceptionHandler`、`TraceIdFilter`、`TimeUtils`、`SecurityResponseWriter` |

分层调用固定为 `Controller → Service → Mapper`，Controller 不直接调用 Mapper。需要登录的 Controller 显式从 `@AuthenticationPrincipal AuthUser` 取当前用户，并做空值保护（4010）。

## 4. 关键流程

### 4.1 启动与数据库迁移

1. Spring Boot 3.2.5 启动，激活 `application.yml`。
2. `application.yml` 通过 `spring.config.import: optional:file:./.env[.properties]` 读取**当前工作目录**下的 `.env`（因此必须在仓库根目录启动）。
3. Hikari 连接 MySQL（本地验证为 3307 端口、库 `rag_kb`）。
4. Flyway 校验并应用 `V1__init.sql`（8 张业务表）与 `V2__ingest_publish_attempts.sql`（任务表增加 `publish_attempts`）。
5. `MybatisPlusConfig` 注册分页插件；`MybatisMetaObjectHandler` 自动填充 `createdAt`、`updatedAt`（固定 `Asia/Shanghai`）。
6. 应用启动时声明 RabbitMQ 交换机/队列；`SchedulingConfig` 开启定时任务（恢复调度）。Elasticsearch 索引在第一次入库时按需创建（`kb_chunks`）。
7. 安全链装配 `JwtAuthenticationFilter`，Tomcat 在 8080 端口启动。

### 4.2 注册、登录与 JWT

- 密码使用 `BCryptPasswordEncoder` 加密存储，用户名唯一。
- 登录由 Spring Security `AuthenticationManager` 校验；成功后由 `JwtService` 生成 HS256 JWT。
- JWT Claims：`sub` 为用户名、`uid` 为用户 id、`iat`、`exp`（默认 24 小时）；密钥至少 32 字节，太短启动失败。
- `JwtAuthenticationFilter` 从 `Authorization: Bearer <token>` 提取用户名，并按用户名重新查询数据库，构造 `AuthUser` 放进 `SecurityContext`。禁用/删除用户后旧 token 不能继续使用；代价是每次认证多一次数据库查询。
- 注册/登录不需要 token；`/api/v1/auth/me` 需要。JWT 缺失、失效、用户不存在由 `AuthenticationEntryPoint` 返回 HTTP 200 + `code=4010`；无权限返回 4030。

### 4.3 知识库权限与操作

- 所有 KB 操作都需要登录。
- 可读规则：`owner_id == 当前用户`，或 `visibility == PUBLIC`。对 `PRIVATE` 知识库的非所有者，读写都按“不存在”（4040）处理，避免暴露资源是否存在。
- 可写规则：只有所有者；`PUBLIC` 允许其他登录用户读，但改/删/上传/看 chunks/reindex 仍只有所有者。
- 列表返回“自己的 KB + 所有 PUBLIC KB”，按 `created_at DESC, id DESC` 排序；`documentCount` 只统计非 `DELETED` 文档。
- `PATCH` 只接受 `name`、`description`、`visibility`，空更新返回 4001，只 set 非空字段。
- 删除 KB 前统计仍存在的文档（`status != DELETED`）；只要存在任何未删除文档就返回 4090。**Day 2 已实现文档删除接口**；文档逻辑删除后可再删除空知识库。

### 4.4 文档上传与 MQ 投递（Day 2）

```text
POST multipart file
  │
  ▼
Security(JWT) → DocumentController.upload(kbId, file)
  │
  ▼
DocumentService.upload(kbId, userId, file)  @Transactional
  ├─ 查询 KB + 校验所有者（非所有者：4040/4030）
  ├─ 校验空文件、大小、文件名、扩展名
  ├─ 读取字节并计算 SHA-256
  ├─ LocalFileStorage.store() → ./data/files/{kbId}/{uuid}.{ext}
  ├─ INSERT kb_document（PENDING, retry_count=0, chunk_count=0）
  ├─ INSERT kb_ingest_task（PENDING, attempt=0, max_attempts=3, publish_attempts=0）
  ├─ 注册事务同步：afterCommit → IngestTaskDispatcher.publishAfterCommit()
  └─ 任一步失败 → 事务回滚 + 删除已写入文件（现有部署在本机文件系统）
  │
  ▼
返回 DocumentUploadResponse{documentId, taskId, fileName, status=PENDING}
  │（事务提交后）
  ▼
IngestMessagePublisher.publish（publisher confirm，最长等待配置 5 秒；检查 mandatory return）
  ├─ 确认成功且未被退回：完成
  └─ 确认失败/退回/超时：记录告警，文档与任务保持 PENDING，等待恢复调度补发
```

关键点：

1. 文件保存与数据库写入不是一个事务，采用“先写文件，再写库，库失败清文件”的补偿策略；进程崩溃窗口仍可能留下孤儿文件。
2. 存储名由服务端生成（`UUID + 小写扩展名`），原始文件名只用于展示；扩展名白名单 `pdf/docx/md/txt`。
3. 上传大小限制既在 Spring multipart 配置（20 MB/请求上限 21 MB）拦截，也在 Service 层校验，超限返回 6001。
4. **消息只在数据库提交后发送**，避免消费者看到未提交的文档/任务；发布失败不阻止上传接口返回 PENDING，由恢复调度兜底。
5. 上传接口返回时唯一保证的是 PENDING；解析、切块、Embedding、索引在消费者中异步进行。
6. 重索引时 `prepareReindex` 清空 `error_message`、`chunk_count` 与 `indexed_at`，删除该文档现有 chunk 行并创建新任务；旧的 ES chunk 在新任务消费时先删除再重建。

### 4.5 异步入库流水线（Day 2 核心）

```text
IngestMessage{taskId, documentId, kbId, attempt, traceId}
  │
  ▼
IngestMessageConsumer：设置 MDC traceId → IngestProcessor.process
  │
  ├─ claim(taskId)：UPDATE ... SET status=PROCESSING, attempt=attempt+1, started_at=...
  │      条件：status='PENDING' AND attempt < max_attempts
  │      claim=0 → 视为重复消息/非 PENDING，直接返回（幂等）
  ├─ 读取 task/document，校验文档存在且未删除、kbId 一致
  ├─ PARSING：读取文件（FileStorage.read）→ DocumentParser.parse
  ├─ CHUNKING：TextChunker.chunk（默认 600 字符、80 重叠）
  ├─ EMBEDDING：EmbeddingService.embedAll（批量，Provider 内部有限重试）
  ├─ INDEXING：ChunkStoreService.replaceChunks（MySQL，同事务）→ 删除旧 ES chunk → EsChunkIndexer.indexChunks
  └─ 成功：IngestLifecycleService.completeSuccess → 文档 READY、任务 SUCCESS、chunk_count 更新
       失败：cleanupIndex（尝试删除该文档 ES chunk）→ markFailed（任务/文档 FAILED、清理 MySQL chunk 行、写入截断后的 error_message）
```

- **幂等**：消息可能重复投递。`claim` 条件更新保证同一任务只有一个消费者从 PENDING 进入 PROCESSING；重复消息直接跳过。消费侧再结合 `kb_chunk` 的 `(document_id, chunk_index)` 唯一索引与“先替换、后索引”，避免重复数据。
- **失败不自动重试**：处理管道内的异常统一捕获并置 FAILED；要重试由用户调用 `POST /api/v1/documents/{documentId}/reindex` 创建新任务。Embedding Provider 内部对网络/429/5xx 有有限重试（默认 2 次）。
- **不进入 DLQ 的常见原因**：Spring AMQP 默认 AUTO ack、`default-requeue-rejected=false`；`IngestProcessor` 自己捕获业务/处理异常，因此正常处理失败落在 FAILED 状态，而不是 DLQ。DLQ 主要留给消息转换/监听器层面未捕获的异常；当前没有 DLQ 重放控制台。
- **消息生产者确认**：`publish` 使用 `CorrelationData` 等待 publisher confirm（默认 5 秒）；检查 mandatory return。任何失败只返回 false 并记录日志，由恢复调度补发。
- **traceId**：`IngestMessage` 携带 HTTP 请求的 traceId；消费者将其写入 MDC 并在处理后清理，因此消费日志与请求日志可以关联。恢复调度发出的消息使用 `recovery-{taskId}`。

### 4.6 恢复调度与发布补偿（Day 2）

`IngestRecoveryScheduler` 使用 `@Scheduled(fixedDelay = initialDelay = app.ingest.recovery-interval-ms)`，默认每 60 秒执行：

1. **PENDING 补发**：选取 `status=PENDING` 且 `updated_at` 早于 `publish-retry-delay-seconds`（默认 60 秒）的任务（按 id 升序、每批最多 50 个）。
   - 文档不存在/正在删除/已删除 → `markFailed`（“文档不存在或已删除，取消入库”）。
   - `publish_attempts >= max_attempts` → `markFailed`（“入库消息重新发布达到最大尝试次数”）。
   - 否则 `publish_attempts+1` 后重新发送消息；发送成功则 touch 更新 `updated_at`。
2. **卡住 PROCESSING 回收**：选取 `status=PROCESSING` 且 `started_at` 超过 `processing-timeout-seconds`（默认 600 秒）的任务。
   - `attempt >= max_attempts` → `markFailed`（“入库任务处理超时且达到最大尝试次数”）。
   - 否则把任务重置为 PENDING（错误信息“入库处理超时，重新进入队列”）；文档已删除则 `failPending`，否则重新发布消息。

> `attempt` 表示消费者认领次数（每次 claim 加 1），`publish_attempts` 是 V2 新增的恢复调度补发次数；两者不是同一计数。当前两类重试都复用 `max_attempts` 作为上限（默认 3）。

### 4.7 文档维护 API（Day 2）

- **`GET /api/v1/documents/{documentId}`**：可读用户可看；文档状态 `FAILED` 时返回错误信息；DELETED 视为不存在（4040），DELETING 返回 4090。
- **`GET /api/v1/documents/{documentId}/chunks?page=1&size=20`**：仅所有者可读；按 `chunkIndex` 升序分页返回 `ChunkVO`（id、chunkIndex、content、tokenCount、sectionPath、pageNo、createdAt）。不存在或 DELETED → 4040；代码对 DELETING 文档允许读取（`requireDocument(..., true)`），正常提交后该状态很快变为 DELETED。
- **`POST /api/v1/documents/{documentId}/reindex`**：仅所有者；仅 READY/FAILED 状态允许，其他状态（PENDING/处理中/DELETING/DELETED）返回 4090。删除旧 chunk 行、创建新任务并返回 PENDING；旧 ES 数据由新任务在索引前清理。是失败后的手动重试入口。
- **`DELETE /api/v1/documents/{documentId}`**：仅所有者；允许 PENDING/READY/FAILED 状态，标记 DELETING，调用 ES 按文档删除，删除 chunk 行与任务行，markDeleted，事务提交后删除本地文件。ES 删除失败时抛 6002 并回滚数据库事务，文件保留。
- 状态转换都以 SQL 条件更新保证并发安全；`retryCount` 取最近一次任务 `attempt`（首次成功为 1），重索引后任务 attempt 重新从 0 开始。

### 4.8 解析、切块与 Embedding

- **解析**：`DocumentParser` 按 `fileExt` 分发：
  - Markdown：按标题层级维护 `sectionPath`，忽略 fenced code 内的 `#`，解析前去掉 UTF-8 BOM；
  - PDF：PDFBox 按页抽取文本，`pageNo` 从 1 开始；
  - DOCX：Tika 抽取文本；
  - TXT：按段落/换行切分，清理 BOM。
  - 不包含 OCR、表格结构还原、图片理解或复杂版面分析；提取为空时失败。
- **切块**：`TextChunker` 默认 600 字符、80 字符重叠；在每个 ParsedBlock 内切块，尽量在边界截断；`tokenCount` 为估算值（CJK 约 1 字符/token，其他约 4 字符/token），并非特定模型的精确 tokenizer。
- **Embedding**：
  - `EmbeddingProvider` 抽象；`MockEmbeddingProvider` 无网络、确定性向量，维度 `EMBEDDING_DIM`（默认 1024），支持 `EMBEDDING_MOCK_FAILURE_COUNT` 模拟失败；
  - `OpenAiEmbeddingProvider` 调用 OpenAI 兼容 `/embeddings`，带超时；
  - `EmbeddingService` 按批（默认 16）调用，网络/429/5xx 等可重试异常最多重试 `EMBEDDING_MAX_RETRIES`（默认 2）次并退避。
  - 当前验收使用 Mock；未用真实 Key 做端到端验收。

### 4.9 Elasticsearch 索引（Day 2）

- 单索引 `kb_chunks`（名称可由 `ES_INDEX` 覆盖），首次入库时按需创建。
- Mapping：`dynamic=false`；字段包括 `chunkId`(long)、`kbId`(long)、`documentId`(long)、`chunkIndex`(integer)、`documentName`(text, cjk)、`content`(text, cjk)、`contentEmbedding`(dense_vector, dims=配置维度, index=true, similarity=cosine)、`sectionPath`(keyword)、`pageNo`(integer)、`tokenCount`(integer)。
- 文档 `_id` 为 `documentId:chunkIndex`；bulk 使用 `refresh=true`，请求体以 UTF-8 字节发送；删除使用 `documentId` 的 term 查询，`_delete_by_query?refresh=true&conflicts=proceed`。
- Day 2 **只写索引/删除索引**，没有检索查询、别名或重建策略；检索与 BM25/kNN/RRF 属 Day 3。

### 4.10 统一响应、异常与追踪

- 所有 API 返回 `Result<T>`（`code/message/data/traceId`）；业务错误不依赖 HTTP 状态码，统一 HTTP 200，由 `ErrorCode` 表达。
- `GlobalExceptionHandler` 覆盖：`BizException`、参数校验（4001）、JSON/类型/缺参/方法/Content-Type（4001）、缺 multipart 字段（4001）、上传超限/Multipart 解析失败（6001）、数据库唯一约束（4090）、未知异常（5000，记录堆栈仅服务端）。
- `TraceIdFilter`：`X-Trace-Id` 需匹配 `[A-Za-z0-9_-]{8,64}`，否则生成 32 位十六进制 UUID；写入 MDC 与响应头，finally 清理；日志 pattern 使用 `%X{traceId}`。
- Day 2：traceId 经 `IngestMessage` 传给 RabbitMQ 消费者，消费者设置 MDC；恢复调度使用 `recovery-{taskId}`；不再返回 HTTP 线程之外的完整链路保证（LLM/SSE 等 Day 4 后继续扩展）。
- 业务错误码包括 `4001/4010/4030/4040/4090/5000/6001/6002/6003/6004/4290`；当前 6002 用于文档处理/ES 同步删除失败，6003/6004/4290 为预留或后续模型/检索/限流错误。

### 4.11 安全配置

- 无状态（`SessionCreationPolicy.STATELESS`），关闭 CSRF、httpBasic、formLogin、logout；`OPTIONS /**` 放行。
- 公开路径：`/api/v1/auth/register`、`/api/v1/auth/login`、`/actuator/health`、`/actuator/info`、OpenAPI/Swagger/Knife4j 文档与静态资源、`/favicon.ico`；其余需要认证。
- `JwtAuthenticationFilter` 在 `UsernamePasswordAuthenticationFilter` 前执行；安全错误由 `SecurityResponseWriter` 写 HTTP 200 JSON（4010/4030）。
- 当前普通用户只有 `ROLE_USER`；无管理员角色、RBAC、团队空间或租户隔离。

## 5. 数据模型

- Flyway：`V1__init.sql` 创建 8 张表；`V2__ingest_publish_attempts.sql` 为 `kb_ingest_task` 增加 `publish_attempts INT NOT NULL DEFAULT 0`。
- 实际写入：`kb_user`、`kb_knowledge_base`、`kb_document`、`kb_ingest_task`、`kb_chunk` 五张表；`kb_chat_session`、`kb_chat_message`、`kb_retrieval_log` 仍为 Day 3–5 预留。
- 无物理外键；主键 `BIGINT AUTO_INCREMENT`；时间 `DATETIME(6)`；枚举以 `VARCHAR` 保存枚举名。
- 文档状态：`PENDING → PARSING → CHUNKING → EMBEDDING → INDEXING → READY/FAILED`；删除：`DELETING → DELETED`。任务状态：`PENDING → PROCESSING → SUCCESS/FAILED`。
- `kb_chunk` 以 `(document_id, chunk_index)` 唯一约束支撑幂等；`kb_ingest_task` 没有 `document_id` 唯一约束（一次上传一个任务，重索引/重试会产生多个任务，消费者按任务状态显式处理）。
- 文档 `retry_count` 记录最近任务 attempt；`chunk_count`、`error_message`、`indexed_at` 由 Day 2 流程写入；删除是逻辑删除（`DELETED`），同时清理 ES、chunk 行和任务行。
- 详见 [data-model.md](data-model.md)。

## 6. 设计取舍

| 决策 | 理由 | 代价/边界 |
|---|---|---|
| RabbitMQ 异步 + 至少一次投递 | 上传接口快速返回、削峰；使用 confirm/return、CAS、幂等 | 非 exactly-once；没有 Outbox；Redis 未使用 |
| 文档级处理失败手动重索引 | 业务失败多为确定性失败（空文本、解析错误等），避免无效自动重试 | 用户需要调用 reindex；恢复调度的自动重试只覆盖发布/卡住任务 |
| 消息成功后不自动删除任务 | 保留任务历史用于排查/重索引证据 | 没有任务进度查询 API，数据会增长 |
| 单索引 + cjk + dense_vector | 为 Day 3 的 BM25/kNN/RRF 打基础，避免引入独立向量库 | Day 2 尚无检索；标准 cjk 分词效果未评测 |
| Mock Embedding 默认 | 本地开发不依赖外部 Key、可重复验收 | 向量无语义质量，真实模型未做端到端验收 |
| ES 删除在数据库删除事务内 | 实现简单，删除接口同步返回 | OS/ES 删除失败会导致事务回滚，提交失败后 ES 无法回滚；文件删除在提交后可能失败留下孤儿文件 |
| 文件先落盘再写库 | 实现简单，便于本地开发 | 非分布式事务，崩溃窗口依赖清理补偿 |
| HTTP 200 + 业务 code | 前后端/测试统一处理 | 不符合纯 REST；监控需依据 code |
| JWT 每请求查库 | 禁用用户立即生效 | 每次认证多一次 DB 查询；无 refresh token/黑名单 |
| 无物理外键 | 便于测试和后续扩展 | 数据完整性依赖应用层/验收 |
| 不使用 RAGFlow/LightRAG 代码 | 体现自研与可解释性 | 功能覆盖远少于平台；只学习思想 |

## 7. 测试与验证（Day 1–Day 2）

- **单元测试**：46 个，11 个测试类，全部通过（JUnit 5/Mockito；无 Spring 容器）。覆盖：JWT、过滤器、AuthService、KnowledgeBaseService、LocalFileStorage、DocumentService（含重索引/删除）、DocumentParser、TextChunker、EmbeddingService、IngestProcessor、IngestRecoveryScheduler。  
  测试基础设施：`src/test/resources/mockito-extensions/org.mockito.plugins.MockMaker` 设为 `mock-maker-subclass`，避免 Windows/JDK 17 下 inline mock maker self-attach 失败。
- **Day 2 端到端验收**：`scripts/day2-acceptance-test.py` 35 项全部通过（真实 HTTP、RabbitMQ、Elasticsearch 与 MySQL 状态；含 BOM Markdown、PDF、失败后重索引、重复消息幂等、删除清理与非所有者权限）。`Day 2 acceptance: passed=35 failed=0`。
- **Day 1 回归**：`scripts/day1-acceptance-test.py` 已改为轮询异步入库状态；HTTP-only 模式 24 项通过（`--skip-db-check`）。完整模式还会校验 MySQL 行与磁盘文件；本开发沙箱 Docker CLI named pipe 权限不足，未能执行 DB 检查。
- **修复记录**：Markdown BOM 导致首标题丢失；ES bulk 默认 String 编码导致中文按 ISO-8859-1 发送、批量失败/乱码；恢复调度缺少发布次数上限（新增 V2 `publish_attempts`）。
- 详细报告：[day1-report.md](day1-report.md)、[day2-report.md](day2-report.md)。

## 8. 后续规划架构（Day 3+，尚未实现）

以下为 `rag-system-plan.md` 的后续方向，当前代码没有这些实现：

- **检索（Day 3）**：在 `kb_chunks` 上做 `content` BM25、`contentEmbedding` kNN、RRF 融合，按知识库/文档状态/权限过滤；可选 Rerank；检索 API 与日志表 `kb_retrieval_log`；只检索 READY 文档的 chunk。索引别名/重建、分词效果评测需单独验证。
- **会话与问答（Day 4）**：`kb_chat_session` / `kb_chat_message`、检索增强、Prompt、非流式 + SSE、引用解析/校验、无充分上下文拒答、多轮历史、`delta/citations/done/error` 事件。
- **评测（Day 5）**：50–100 题、20–30 份语料；Hit@5、Recall@5、MRR、引用准确率、拒答正确率、答案正确性、P95 延迟/成本；`scripts/eval_rag.py` 与 `docs/evaluation-report.md`。
- **工程化（Day 6–7）**：限流、Outbox/对账（设计扩展）、可观测性（Micrometer/Prometheus/OTel）、Testcontainers 集成测试、CI、最终文档与 v1.0.0。
- 模型接入规划：ChatClient / EmbeddingClient / RerankClient 抽象与 Mock/OpenAI-compatible 实现；API Key 只从环境变量读取，测试不依赖真实 LLM。

## 9. 已知边界（Day 2）

- 仍不是完整 RAG：没有检索 API、BM25/kNN/RRF、Rerank、会话、LLM 问答或 SSE；当前只完成文档入库与 ES 索引写入/删除。
- 真实 Embedding 模型未验收；验收用 Mock；解析只做文本抽取（无 OCR、表格恢复、版面分析）。
- 处理失败不会自动重试（需 reindex）；没有 Outbox/本地消息表、没有 DLQ 重放界面。
- 消费使用 AUTO ack；正常业务失败在 `IngestProcessor` 捕获，通常不进入 DLQ。
- 删除场景的跨存储一致性有窗口：ES 删除在数据库事务内，DB 提交失败不能让 ES 回滚；文件删除在提交后，失败会留下孤儿文件。
- 文件安全仅扩展名/大小/文件名校验；无 MIME 魔数检测、病毒扫描、内容去重。
- Redis 仅启动，未被业务使用；无 CI、限流、Prometheus、完整异步链路追踪。
- 本地验收会留下测试数据；没有清理脚本。

## 10. 相关文档

- [README](../README.md)：启动、命令、环境、验证记录
- [API 文档](api.md)：Day 1–Day 2 接口契约与示例
- [数据模型](data-model.md)：表结构、V2 字段、枚举、索引与 ES 映射
- [Day 1 验收报告](day1-report.md)：Day 1 历史验收、问题与修复
- [Day 2 验收报告](day2-report.md)：Day 2 验收、问题与修复、已知限制
- [学习手册](learning-guide.md)：Day 1–Day 2 学习地图与业务流程
- [后端基础](backend-fundamentals.md)：基础知识与项目回扣
- [简历项目素材](resume-project.md)：当前可写与不能写的内容
