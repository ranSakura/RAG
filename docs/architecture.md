# 架构与设计说明（Day 1–Day 5，含真实模型、完整评测与集成测试）

> 文档版本：0.4.0（2026-12-30 更新：Day 5 固定 60 题评测、真实 Rerank 检索对比、Testcontainers 集成测试与 CI）
> 代码与评测提交：`ccb2e3a`（集成测试 + CI）、`e0cc302`（Day 5 评测资产）；真实模型与分词器提交 `79687a5`，Day 3/Day 4 功能提交 `3169ca5`
> 适用代码：`RAG` 仓库当前 `main`；与源码、`docs/day1-report.md`–`docs/day5-report.md`、`docs/evaluation-report.md` 交叉核对
> 说明：本文描述**已落地并验证**的实现；未验证项与后续演进明确列在边界/计划章节，不把规划写成现状。

## 1. 文档目的与范围

本文回答四个问题：

1. 目标系统长什么样、当前实现走到了哪一步；
2. 代码如何分层、各模块职责与依赖关系；
3. 入库、检索、对话三条主链路的数据流与事务/一致性边界；
4. 关键设计为什么这么做、代价是什么、当前**没有**做什么。

当前基线（2026-12-30）：

- 版本 `0.4.0`，当前代码与评测提交 `ccb2e3a`、`e0cc302`（文档提交见 git 历史）；Day 1–Day 5 功能、真实模型接入、60 题固定集评测、Testcontainers 集成测试与 CI 工作流均已落地。
- 19 个业务接口：认证 3、知识库 5、文档 6、检索 1、对话会话/消息 4。
- 88 个 JUnit 单元测试通过（21 个测试类）+ 12 个 Testcontainers 集成测试（2 个测试类，真实 MySQL/RabbitMQ/ES）；验收脚本结果：Day 1 HTTP 24/24（脚本共 26 项，2 项 DB/文件检查受沙箱 Docker CLI 限制未执行）、Day 2 35/35、Day 3 14/14、Day 4 27/27（Day 2–4 已用真实模型配置复跑）。
- Day 5 固定 60 题评测（28 篇文档、769 chunks、topK=5）：VECTOR/HYBRID/HYBRID_RERANK 的 Hit@5 分别为 0.690476 / 0.833333 / 0.904762；HYBRID + DeepSeek Flash 带答案评测 `chat_errors=0`、42/42 可回答题有引用、citation_precision 0.238994、answerable 覆盖 0.761905、14/14 不可回答问题拒答。
- 默认配置仍使用 Mock Embedding 与 Mock LLM、Rerank 关闭，不依赖外部模型即可跑通全链路；本机 `.env` 中用 SiliconFlow `BAAI/bge-m3`（1024 维）、DeepSeek `deepseek-flash` 与 `BAAI/bge-reranker-v2-m3` 完成了真实验收/评测（Rerank 只做检索侧对比，最终配置关闭）。

不在本文范围：Rerank 带答案/成本评测、人工语义标注、并发/容量压测、生产部署与运维方案。

## 2. 目标架构与当前边界

### 2.1 目标架构

```
                 ┌──────────────────────────── 客户端（Web / curl / 后续前端）────────────────────────────┐
                 │  认证、知识库、上传、检索、对话（SSE 流式回答）                                            │
                 └───────────────────────────────────┬─────────────────────────────────────────────────┘
                                                     │ HTTP / JSON / SSE
                                      ┌──────────────▼──────────────┐
                                      │ Spring Boot 3.2.5（JDK 17） │
                                      │ Security + JWT / TraceId    │
                                      │ Controller → Service        │
                                      └──┬───────┬───────┬───────┬──┘
             ┌───────────────────────────┘       │       │       └────────────────────────────┐
             ▼                                   ▼       ▼                                    ▼
     ┌──────────────┐                   ┌─────────────┐ ┌──────────────┐            ┌──────────────────┐
     │ MySQL 8      │                   │ 本地文件存储 │ │ RabbitMQ     │            │ Embedding / LLM  │
     │ 业务数据     │                   │ 上传原文件   │ │ 入库任务队列 │            │ / Rerank（HTTP） │
     └──────────────┘                   └─────────────┘ └──────┬───────┘            └──────────────────┘
             │                                               │
             │                                    ┌──────────▼──────────┐
             │                                    │ Ingest Worker       │
             │                                    │ 解析 → 切块 → 向量化 │
             │                                    └──────────┬──────────┘
             │                                               │
             │                                    ┌──────────▼──────────┐
             └───────────────┬────────────────────│ Elasticsearch       │
                             │                    │ kb_chunks（BM25+kNN）│
                             │                    └─────────────────────┘
                  ┌──────────▼──────────┐
                  │ 检索：BM25 + kNN     │
                  │ → RRF → Rerank（可选）│
                  │ → 对话上下文 → LLM   │
                  └─────────────────────┘

   目标态还包括（当前未实现或未启用）：Redis（缓存/限流/会话）、检索日志 kb_retrieval_log、
   Rerank 带答案/成本评测、多消费者与管理端。
```

### 2.2 当前边界

| 组件 | 当前角色 | 状态 / 限制 |
| --- | --- | --- |
| Spring Boot 应用 | 全部业务 API、SSE 对话、异步入库消费者、恢复调度 | 单体；Web MVC（非 WebFlux） |
| MySQL 8 | 用户、知识库、文档、入库任务、chunk、会话、消息 | Flyway V1 + V2，共 8 张业务表；无 V3 |
| 本地文件存储 | 上传原文件落盘 | `APP_STORAGE_DIR`（默认 `./data/files`），单机本地盘 |
| RabbitMQ | 异步入库任务队列 + 失败/超时重发 | 单队列、单消费者；AUTO ACK；配置了 DLX/DLQ（`rag.ingest.dlx.exchange` / `rag.ingest.dlq`），但仅承接监听器/消息转换级异常，无自动重放；业务失败在消费端捕获并落 `FAILED` |
| Elasticsearch | `kb_chunks` 索引：文本 BM25 + 1024 维 dense_vector kNN | 单索引、IK Analyzer（`ik_max_word` 索引 / `ik_smart` 检索；2026-12-30 由 cjk 基线切换）；索引缺失时启动只告警、首次写入/检索再建 |
| Embedding | 入库与查询向量化 | 默认 Mock（确定性 1024 维）；OpenAI 兼容客户端已在 SiliconFlow `BAAI/bge-m3`（1024 维）上完成真实接口冒烟与验收回归；默认不依赖外部服务 |
| LLM | 对话回答 | 默认 Mock 流式；OpenAI 兼容流式客户端在 DeepSeek `deepseek-flash` 上完成真实接口冒烟与验收回归（流式 SSE + usage）；默认不依赖外部服务 |
| Rerank | 检索结果重排 | 默认关闭；HTTP `/rerank` 客户端已在 SiliconFlow `BAAI/bge-reranker-v2-m3` 上完成检索侧真实对比（未做带答案评测，最终配置关闭）；关闭时显式 `rerank=true` 返回 `6003` |
| Redis | 已编排容器 | **未使用**，不是运行必需依赖 |
| `kb_retrieval_log` | 预留检索记录表 | **未写入**；检索当前不落日志 |
| 评估 / 指标 | 分词器 A/B + Day 5 固定集评测 | `eval_analyzer.py`（20 docs×30 queries，cjk/IK，见 `docs/evaluation-report.md`）与 `scripts/eval_rag.py`（60 题检索/回答评测，见 `docs/day5-report.md`）；评测为合成集、规则指标；`kb_retrieval_log` 未写入 |
| Knife4j / OpenAPI | `/doc.html`、`/v3/api-docs` | 已启用；仅本地开发便利，未做生产安全收敛 |

### 2.3 启动与初始化顺序

1. 读取配置：`application.yml` 中大量 `${ENV:default}` 占位符；`.env` 通过 `spring.config.import: optional:file:./.env[.properties]` **可选加载**（当前工作目录为 `RAG/` 时生效），因此 env 变量与 `.env` 均可提供配置。**启动阶段没有集中的配置校验**：Embedding / LLM / Rerank 的必填项在**实际调用时**才校验（如 OpenAI Embedding 报 `未配置 OPENAI_BASE_URL` 等、对话报 `OpenAI 兼容对话配置不完整`、Rerank 报 `Rerank 服务未配置`），失败按 `6003` 映射。
2. Flyway 迁移：`V1__init_schema.sql`、`V2__day2_ingest_and_chunks.sql` 建表。
3. Spring Security、MyBatis-Plus 分页、Knife4j 初始化。
4. RabbitMQ 声明：`RabbitIngestConfig` 声明入库交换机/队列/绑定（`rag.ingest.exchange` → `rag.ingest.queue`，routing key `rag.ingest`）以及死信交换机/队列/绑定（`rag.ingest.dlx.exchange` → `rag.ingest.dlq`，routing key `rag.ingest.dead`）；监听器为 AUTO ACK（未设置 `acknowledge-mode`），`prefetch=4`、`default-requeue-rejected=false`。
5. `EsIndexInitializer`（`ApplicationRunner`）调用 `EsChunkIndexer.ensureIndex()` 幂等创建 `kb_chunks` 索引；**失败只记 warn**（`Elasticsearch 索引初始化失败，将在首次使用时重试`），不阻断启动。
6. `IngestRecoveryScheduler` 在 `app.ingest.recovery-interval-ms`（默认 60s，首次延迟同值）后开始扫描过期 `PENDING` / `PROCESSING` 任务。
7. 端口默认 `8080`；健康检查 `/actuator/health`；接口文档 `/doc.html`。

> 本地验收环境使用 `MYSQL_PORT=3307`、`ES_URL=http://127.0.0.1:9200`、`RABBITMQ_PORT=5672`（管理台 `15673`）等本地配置（见 `.env`）；Redis 容器即使启动也不参与业务。

## 3. 版本与里程碑

| 阶段 | 版本 | 提交 | 主要内容 | 验收 |
| --- | --- | --- | --- | --- |
| Day 1 | 0.1.0 | `6bbf720` | 工程骨架、统一响应/错误码/TraceId、JWT 认证、知识库 CRUD 与可见性、文档上传与本地存储、RabbitMQ 声明与消息发布、Flyway V1、Knife4j | HTTP 24/24（脚本 26 项中 2 项 DB/文件检查受沙箱 Docker CLI 限制） |
| Day 2 | 0.2.0 | `15ea9bb` | 异步入库（AUTO ACK + DLX/DLQ、发布确认、CAS 幂等、失败补偿、恢复调度）、Tika 解析、切块、Embedding Mock/OpenAI、ES 索引器、文档重试/重建/删除 | 35/35 |
| Day 3 | 0.3.0（未单独打 tag，合并于 `3169ca5`） | `3169ca5` | 检索 API（BM25 + kNN + RRF）、VECTOR 阈值、可选 HTTP Rerank、检索权限与错误码、ES 索引启动初始化 | 14/14 |
| Day 4 | 0.4.0 | `3169ca5` | 会话/消息 API、SSE 流式对话、历史窗口、引用解析与校验、无依据拒答、Mock 与 OpenAI 兼容流式客户端、会话权限 | 27/27 |
| 真实模型与分词器评测 | 0.4.0（2026-12-30） | `79687a5` | 真实 SiliconFlow BAAI/bge-m3 + DeepSeek deepseek-flash 验证；`stream_options.include_usage`；IK 8.11.4 + cjk→IK 分词器 A/B 评测 | 88 tests/21 classes；Day 2 35/35、Day 3 14/14、Day 4 27/27 真实模型回归；详见 `docs/evaluation-report.md` |
| Day 5 | 0.4.0（2026-12-30，Day 5 里程碑） | `ccb2e3a` / `e0cc302` | 固定 60 题检索与回答评测、真实 Rerank 检索对比、DeepSeek 思考模式 token 诊断、Testcontainers 集成测试（12）、GitHub Actions CI | 88 UT + 12 IT 全过；VECTOR/HYBRID/RERANK Hit@5 0.690476/0.833333/0.904762；详见 `docs/day5-report.md` |

> Day 3 与 Day 4 在同一提交 `3169ca5` 中完成；真实模型接入与分词器评测更新提交为 `79687a5`；Day 5 集成测试/CI 提交 `ccb2e3a`，评测资产提交 `e0cc302`。验证记录见 `docs/day3-report.md`–`docs/day5-report.md`、`docs/evaluation-report.md` 与 README 第 6、9 节。

## 4. 模块地图

根包：`io.github.ransakura.rag`（`src/main/java/io/github/ransakura/rag`）。

| 包 | 关键类 | 职责 |
| --- | --- | --- |
| `config` | `SecurityConfig`、`RabbitIngestConfig`、`ChatStreamConfig`、`MybatisPlusConfig`、`OpenApiConfig`、`SchedulingConfig`，各 `*Properties` | 安全过滤链、Rabbit 声明、SSE 线程池、分页插件、Knife4j、调度开关；配置绑定（`JwtProperties`、`RetrievalProperties`、`RerankProperties`、`EmbeddingProperties`、`ChunkingProperties`、`IngestProperties`、`ChatProperties` 等） |
| `common` | `Result`、`PageResult`、`ErrorCode`、`BizException`、`GlobalExceptionHandler`、`TraceContext` / `TraceIdFilter` | 统一响应与错误码、全局异常处理、TraceId（`X-Trace-Id`，`[A-Za-z0-9_-]{8,64}`，否则生成 32 位 UUID；写入 MDC 与响应头）；业务错误 `BizException` |
| `auth` | `AuthController`、`AuthService`、`JwtService`、`JwtAuthenticationFilter`、`AuthUser`、`AuthUserDetailsService` | 注册/登录/当前用户；BCrypt 密码；HS256 JWT；过滤器从 Bearer token 解析用户并**重新查库**加载最新状态；token 无效/用户不可用时不直接写响应，清空上下文交由入口点按 `4010` 返回 |
| `kb` | `KnowledgeBaseController` / `KnowledgeBaseService` | 知识库 CRUD；`PUBLIC` / `PRIVATE`（创建默认 `PRIVATE`）；`requireReadable` / `requireReadableForRetrieval` / `requireOwned` 权限判定（详见 6.2） |
| `document` | `DocumentController`、`DocumentService`、`DocumentParser`（Tika/PDFBox）、`TextChunker`、`ChunkStoreService`、`LocalFileStorage`、`DocumentMapper`、`ChunkMapper` | 上传（`file` 字段；扩展名白名单 `pdf/docx/md/txt`；空文件拒绝；20MB 上限；落盘 + SHA-256 记录，**不做内容去重**）、列表/详情/分片分页/重建/删除、解析与切块（600 字 / 80 重叠、标题路径、页码） |
| `ingest` | `IngestTaskDispatcher`、`IngestMessageConsumer`、`IngestProcessor`、`IngestRecoveryScheduler`、`IngestLifecycleService`、`IngestMessage` | 事务提交后发布入库消息（发布确认与超时）、AUTO ACK + DLX/DLQ、任务状态 CAS 认领、阶段推进、失败清理、恢复扫描与重发 |
| `embedding` | `EmbeddingService`、`MockEmbeddingProvider`、`OpenAiEmbeddingProvider`、`EmbeddingProvider` | Mock 确定性向量（SHA-256 派生，1024 维）与 OpenAI 兼容 `/embeddings`；批量 16、重试 2 次；错误映射 `6002`（入库场景） |
| `search` | `EsChunkIndexer`、`EsIndexInitializer`、`EsChunkSearcher`、`EsRetrievalQueryBuilder` | 索引创建/批量写入/按文档删除；`kb_chunks` 单索引；BM25 与 kNN 查询构造；`READY` 文档集合过滤 |
| `retrieval` | `RetrievalController`、`RetrievalService`、`RrfFusion`、`HttpRerankClient`、`RerankClient` | 检索参数校验与权限、向量化查询、BM25 + kNN 召回、应用层 RRF（k=60）、VECTOR 阈值判定、可选 Rerank、结果组装与错误码映射 |
| `chat` | `ChatController`、`ChatService`、`ChatSessionService`、`ChatPromptBuilder`、`CitationParser`、`MockChatClient`、`OpenAiCompatibleChatClient`、`SseChatStreamSink`、`AtomicChatStreamControl` | 会话与消息、历史窗口、检索与拒答、Prompt 构造、流式/同步输出、引用解析、消息持久化、SSE 生命周期与客户端断开取消 |

测试包（`src/test/java`）：21 个纯单元测试类（Mockito，无 Spring 上下文、无真实 MySQL/ES/MQ/Rabbit），对应 `auth`、`kb`、`document`、`ingest`、`embedding`、`retrieval`、`chat`；其中检索 4 个类 15 个测试（含 `EsChunkIndexerMappingTest`），对话 6 个类 27 个测试（含 `OpenAiCompatibleChatClientTest`）。详见第 8 节。

## 5. 数据模型与存储

### 5.1 MySQL 表（Flyway V1 + V2，共 8 张）

| 表 | 用途 | 关键字段 / 约束 |
| --- | --- | --- |
| `kb_user` | 用户 | `username` 唯一、`password_hash`（BCrypt）、`enabled` |
| `kb_knowledge_base` | 知识库 | `owner_id`、`name`、`description`、`visibility`（`PUBLIC`/`PRIVATE`） |
| `kb_document` | 文档 | `kb_id`、`file_name`、`file_ext`、`mime_type`、`file_size`、`file_path`、`sha256`、`status`（`PENDING`/`PROCESSING`/`READY`/`FAILED`）、`error_message`、`chunk_count`、`retry_count`、`indexed_at` |
| `kb_ingest_task` | 入库任务 | `document_id`、`status`（`PENDING`/`PROCESSING`/`SUCCESS`/`FAILED`/`CANCELLED`）、`attempt`、`max_attempts`、`publish_attempts`、`stage`、`error_message`、`started_at`、`finished_at` |
| `kb_chunk` | 文档分片（MySQL 侧） | `document_id`、`kb_id`、`chunk_index`、`content`、`token_count`、`section_path`、`page_no`；重建/删除时整文档替换或清除 |
| `kb_chat_session` | 对话会话 | `kb_id`、`user_id`、`title`（默认 `新对话`，≤255） |
| `kb_chat_message` | 会话消息 | `session_id`、`role`（`USER`/`ASSISTANT`）、`content`、`citations`（JSON 文本）、`prompt_tokens`、`completion_tokens`、`model`、`latency_ms`、`status` |
| `kb_retrieval_log` | 检索日志（预留） | **当前未写入**；仅建表，留待后续可观测性/评估使用 |

详细字段、索引与说明见 `docs/data-model.md`（由数据模型文档维护；本节只列架构相关摘要）。

### 5.2 Elasticsearch 索引 `kb_chunks`

单索引承载全部 chunk 的文本与向量，便于 BM25 与 kNN 在同一索引内完成。映射由 `EsChunkIndexer.buildMapping()` 在 `ensureIndex()` 中创建（`dynamic: false`）：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `chunkId` | `long` | MySQL `kb_chunk.id` |
| `kbId` | `long` | 知识库 ID，检索过滤 |
| `documentId` | `long` | 文档 ID，检索过滤与按文档删除 |
| `chunkIndex` | `integer` | 文档内分片序号（0 起） |
| `documentName` | `text` + IK（`ik_max_word` 索引 / `ik_smart` 检索） | 文件名，`_source` 返回；当前 BM25 查询只匹配 `content`，该字段不参与打分 |
| `content` | `text` + IK（`ik_max_word` 索引 / `ik_smart` 检索） | 分片正文，参与 BM25 |
| `contentEmbedding` | `dense_vector`（`dims=EMBEDDING_DIM`，默认 1024；`index=true`；`similarity=cosine`） | 问题与分片向量的 kNN 相似度 |
| `sectionPath` | `keyword` | 标题路径（如 `# 标题 > ## 小节`），返回展示 |
| `pageNo` | `integer` | PDF 页码；其他类型为空 |
| `tokenCount` | `integer` | 估算 token 数 |

- 文档 `_id` 固定为 `documentId:chunkIndex`，重复写入幂等覆盖；重建或删除时先 `_delete_by_query`（按 `documentId`）再写入/清理。
- 批量写入使用 `POST /{index}/_bulk?refresh=true`，请求体按 UTF-8 字节发送（Day 2 修复了中文/emoji 乱码问题）；`errors=true` 时抛 `6002`。
- 建索引是幂等的（`HEAD` 存在则跳过，双重检查 + 同步块）；ES 不可用时启动只告警，首次写入/检索时再尝试并可能返回 `6002`/`6004`/`6003`。
- 因 `EMBEDDING_DIM` 写入映射，修改维度后必须重建索引与文档；当前无自动迁移。

### 5.3 文件存储

- 上传原文件保存到 `APP_STORAGE_DIR`（默认 `./data/files`），路径由 `LocalFileStorage` 生成；数据库保存相对路径与 `sha256`（仅记录，不参与去重）。
- 文档物理删除时同时删除文件与 chunk；删除后旧文件不可恢复；不做回收站。

## 6. 关键流程

### 6.1 认证与 JWT

1. `POST /api/v1/auth/register`：校验用户名（3–32 位字母/数字/下划线）与密码（8–64 位），BCrypt 存储，返回 `id/username/createdAt`。
2. `POST /api/v1/auth/login`：校验密码，签发 HS256 JWT（`sub=username`，密钥来自 `JWT_SECRET`，至少 32 字节；有效期 `JWT_EXPIRE_MINUTES`，默认 1440 分钟）。
3. 后续请求携带 `Authorization: Bearer <token>`：`JwtAuthenticationFilter` 解析并重新从数据库加载用户（被禁用/删除的用户不会继续通过）；token 无效/过期时清空上下文，不写响应，由受保护接口的 `AuthenticationEntryPoint` 统一返回 `4010 未登录或 token 已失效`。
4. Spring Security 无状态（无 session）、关闭 CSRF/表单登录/HTTP Basic；公开路径：`/api/v1/auth/register`、`/api/v1/auth/login`，以及仅 GET 的 `/actuator/health`、`/actuator/info`、`/v3/api-docs/**`、`/swagger-ui/**`、`/swagger-ui.html`、`/doc.html`、`/knife4j/**`、`/webjars/**`、`/favicon.ico`。
5. 授权异常：`AccessDeniedHandler` 返回 `4030 无权限访问该资源`；未认证返回 `4010`。

### 6.2 权限模型

权限分三层，错误码语义严格区分「不存在」（`4040`）与「存在但无权」（`4030`），避免资源存在性泄露的取舍见第 7 节：

| 场景 | 方法 | 规则 | 失败 |
| --- | --- | --- | --- |
| 知识库详情、文档列表/详情 | `requireReadable(kbId, userId)` | `PUBLIC` 任意登录用户可读；`PRIVATE` 仅所有者可读；私有非所有者按「不存在」处理（防枚举） | 不存在 `4040 知识库不存在`；私有非所有者 `4040 知识库不存在` |
| 检索（`POST /retrieval`）、创建/列出会话、提问的检索阶段（`retrieveForChat`） | `requireReadableForRetrieval(kbId, userId)` | 可读判断同上，但检索/会话入口对私有库非所有者明确返回无权 | 不存在 `4040 知识库不存在`；私有非所有者 `4030 无权限访问该知识库` |
| 知识库修改/删除、上传文档、重建/删除文档、查看分块 | `requireOwned(kbId, userId)` | 仅所有者；`PUBLIC` 库也仅所有者可写 | 不存在 `4040 知识库不存在`；私有非所有者 `4040 知识库不存在`；公开非所有者 `4030 只有知识库所有者可以执行该操作` |
| 文档定位（详情/分块/重建/删除） | `requireDocument(documentId, allowDeleting)` | 按文档 ID 查出文档后，再按文档所属知识库做上述鉴权；不存在或已 `DELETED` → `4040 文档不存在`；`DELETING` 且未允许 → `4090 文档正在删除` | 见左；跨库访问按所属知识库可见性得到 `4040` 或 `4030` |
| 会话读取/提问 | `ChatSessionService.requireOwned(sessionId, userId)` | 仅会话所有者 | 不存在 `4040 会话不存在`；他人会话 `4030 无权限访问该会话` |
| 提问时 | `ChatService.requireAskable`（控制器同步阶段）→ `requireOwned`（服务层）→ `retrieveForChat`（检索前） | `requireAskable` 只校验会话归属；知识库可读性在 `retrieveForChat` 内按 `requireReadableForRetrieval` 复检。因此：他人会话在流建立前即返回 `4030`（JSON）；会话合法但知识库已不可读时，`USER` 消息已落库，随后返回 `4030`/`4040`（SSE 下为 `error` 事件） | 会话 `4040`/`4030`；知识库 `4040`/`4030` |

### 6.3 上传与事务边界

1. `POST /api/v1/knowledge-bases/{kbId}/documents`（multipart，`file` 字段）：`requireOwned` → 校验空文件/大小/文件名长度/扩展名 → 落盘 → 计算 SHA-256 → 插入 `kb_document`（`PENDING`）与 `kb_ingest_task`（`PENDING`，`max_attempts=3`）→ 返回 `documentId/taskId/fileName/status`。
2. 事务提交后发布 RabbitMQ 消息：`TransactionSynchronizationManager.registerSynchronization(afterCommit)` → `RabbitTemplate` 发送（`convertAndSend`），发布确认超时 `INGEST_PUBLISH_TIMEOUT_SECONDS`（默认 5s）；发布成功/超时/异常都**不撤销已有数据库记录**，由恢复调度兜底重发。
3. 发布失败只记录日志并保持 `PENDING`；恢复调度在 `INGEST_PUBLISH_RETRY_DELAY_SECONDS`（默认 60s）后重发，`publish_attempts` 达 `max_attempts`（3）时置任务 `FAILED`、文档 `FAILED`。
4. 不做内容去重：相同文件可重复上传，各自独立入库；SHA-256 仅用于后续排查。

### 6.4 异步入库流水线

消费端 `IngestMessageConsumer` 监听 `rag.ingest.queue`（Spring AMQP 默认 AUTO ACK）；业务处理在 `IngestProcessor` 中同步完成：

1. 收到 `IngestMessage(taskId, documentId, kbId, attempt, traceId)`（`traceId` 随消息传播：正常发布时为请求 TraceId，恢复重发时为 `recovery-{taskId}`；消费端放入 MDC，结束时恢复）；先 `claim(taskId)`：`UPDATE kb_ingest_task SET status='PROCESSING', attempt=attempt+1, started_at=now() WHERE id=? AND status='PENDING' AND attempt < max_attempts`。更新 0 行说明重复消息/已处理/超限 → 记录日志后直接返回忽略（幂等）。
2. 载入文档，检查非 `DELETING`/已删除（`4040 文档不存在或已删除`），且知识库一致（`4090 统计任务与文档所属知识库不一致`）；失败被 `IngestProcessor` 捕获并落入 `markFailed`。
3. 阶段推进（`stage` 字段）：`PARSING` → `CHUNKING` → `EMBEDDING` → `INDEXING`；每步 `markStage` 以 CAS 更新（0 行 → `4090 文档状态已变化，停止入库`）；同时把文档置 `PROCESSING`。
4. `PARSING`：`DocumentParser` 用 Tika 解析（Markdown/TXT 直接读文本，PDF 用 PDFBox 逐页提取，DOCX 用 Tika）；无文本 → `6002 未能从文档中提取文本`。Markdown 会去除 BOM（Day 2 修复）。
5. `CHUNKING`：`TextChunker` 按 600 字 / 80 字重叠切块，保留标题路径 `sectionPath` 与 PDF 页码 `pageNo`，估算 `tokenCount`；空结果 → `6002 文档切块结果为空`。
6. `EMBEDDING`：`EmbeddingService` 批量（16）向量化，失败重试 2 次（`EMBEDDING_MAX_RETRIES`）；最终失败抛 `ModelProviderException`，在入库链路映射为 `6002`。
7. `INDEXING`：`ChunkStoreService.replaceChunks` 在事务内整文档替换 `kb_chunk`；随后 `EsChunkIndexer.deleteByDocument(documentId)` + `indexChunks(document, chunks, vectors)`（单次 bulk，`refresh=true`）。
8. 成功：`completeSuccess(documentId)` → 文档 `READY`、`chunk_count` 更新、`indexed_at` 写入、清空 `error_message`；任务 `SUCCESS`。`retry_count` 不因成功重置（保留重试历史，用于排查）。
9. 失败：清理 ES 残留（尽力而为），`markFailed` 将文档置 `FAILED`、`error_message = "文档入库失败: " + 原因`、任务 `FAILED`；**消费端不自动重试**，重试由用户调用重建或恢复调度（针对超时/PENDING）驱动。
10. ACK 策略：**AUTO ACK**（`@RabbitListener` 方法正常返回即确认；代码中没有 `basicAck`/`basicNack`/`basicReject`）。业务失败已在 `IngestProcessor` 内捕获并置 `FAILED`，消息仍被正常确认，**不触发重试、不进死信队列**；只有消息转换或监听器抛出未处理异常时才由 Spring AMQP 拒绝，并按 `default-requeue-rejected: false` 路由到 DLQ（`rag.ingest.dlq`），不自动重放，需人工排查。

> 失败清理是「尽力而为」：若 ES 删除本身失败，只记录日志；残留数据因检索按 `READY` 文档集合过滤而不会被检索到，但会在重建时被 `_delete_by_query` 覆盖。DLQ 消息不带重放工具，恢复调度只扫描数据库中的 `PENDING` / 超时 `PROCESSING` 任务。

### 6.5 幂等、重试与恢复

| 机制 | 实现 | 边界 |
| --- | --- | --- |
| 消费幂等 | `claim` 状态 CAS（`PENDING` → `PROCESSING`，`attempt < max_attempts`） | 重复投递、已成功/已失败任务被忽略 |
| 阶段 CAS | `markStage` / 文档状态更新检查影响行数 | 任务/文档状态被并发改动时返回 `4090` 停止入库 |
| 发布恢复 | `IngestRecoveryScheduler.recoverPending`：`PENDING` 且 `updated_at < now - publish_retry_delay`，批量 50 | 重新发布前 `publish_attempts` 自增；达 `max_attempts` 置失败 |
| 处理超时恢复 | `recoverStaleProcessing`：`PROCESSING` 且 `started_at < now - processing_timeout`（默认 600s） | `attempt >= max_attempts` 直接 `markFailed`（`入库任务处理超时且达到最大尝试次数`）；否则 `resetStaleProcessing` 重置为 `PENDING` 后重发 |
| 自动重试上限 | `max_attempts=3` 在创建任务时写入（首次 + 2 次重试）；无环境变量 | 消费端**不**在异常时自动重试，只依赖恢复调度和重建 |
| 重建（Reindex） | `POST /documents/{documentId}/reindex`：`requireDocument` + `requireOwned`；`prepareReindex` 仅允许 `READY` / `FAILED` → `PENDING`（其余状态 `4090 当前文档状态不允许重建索引`）；删除 MySQL 旧分块，创建新入库任务，事务提交后发新消息 | 不直接删除 ES 旧数据：重建期间文档为 `PENDING`，检索按 `READY` 过滤不会命中；新任务 `INDEXING` 阶段先 `deleteByDocument` 再写入；不改变 `max_attempts` |
| 删除 | `DELETE /documents/{documentId}`：`markDeleting` CAS 将 `PENDING`/`READY`/`FAILED` → `DELETING`（否则 `4090 当前文档状态不允许删除`）→ 同步删除 ES 数据 → 删除 MySQL 分块与入库任务 → `markDeleted` → 事务提交后删除本地文件 | ES 删除失败抛 `6002` 并回滚 DB 事务（状态不会停留在 `DELETING`，但 ES 可能已部分删除）；删除过程中检索按 `READY` 过滤不会命中 |

### 6.6 解析与切块

- 支持格式：`.md` / `.txt` / `.pdf` / `.docx`（上传扩展名白名单与解析器均按扩展名分派；不支持返回 `6001`）。
- 解析块：`DocumentParser` 返回带 `sectionPath`、`pageNo` 的文本段；Markdown 标题层级生成 `sectionPath`（如 `# 标题 > ## 小节`）；PDF 逐页。
- 切块：`TextChunker` 在解析块内按 600 字窗口、80 字重叠切分，超长段落继续切；保留所属段的标题路径与页码；`tokenCount` 以启发式估算（非真实 tokenizer）。
- 已知限制：中文按字符切分、无语义边界；表格/代码块可能被截断；超长 Markdown 标题路径只保留层级文本；OCR 未支持（扫描版 PDF 无文本会失败）。

### 6.7 检索与 Rerank

`POST /api/v1/knowledge-bases/{kbId}/retrieval`：

1. 鉴权与参数校验（`@Valid`：`query` 非空且 ≤2000 字；`topK` 1–20；`mode` 枚举；`rerank` 可空）；`topK` 默认 `TOP_K`（5），超过 20 返回 `4001`。
2. 权限：`requireReadableForRetrieval(kbId, userId)`；私有非所有者 `4030`、不存在 `4040`。
3. 取 `READY` 文档 ID 集合：按 `kbId` 查询 `kb_document where status='READY'`；为空时**不调用 Embedding**，返回空 `hits`（`mode` 原样、`latencyMs` 为实际耗时），这是 `grounded=false` 的来源之一。
4. 查询向量化：`EmbeddingService.embedAll(List.of(query))`；失败（重试后）→ `6003`（`MODEL_PROVIDER_ERROR`，非入库链路的 `6002`）。
5. 召回：`EsRetrievalQueryBuilder` 构造两类查询并交给 `EsChunkSearcher`：
   - BM25：`match content`（IK Analyzer：`ik_max_word` 索引、`ik_smart` 检索；2026-12-30 前为 cjk 基线）+ `term kbId` + `terms documentId`（READY 集合）；
   - kNN：`contentEmbedding` 的 `knn` 查询，`k = candidateSize`、`num_candidates = min(10000, max(100, candidateSize*5))`，同样带 `kbId`/`documentId` 过滤；
   - 两路候选数 `candidateSize = max(topK, 20)`（`RETRIEVAL_CANDIDATE_SIZE` 默认 20），即默认各取 20。
6. 融合：`RrfFusion` 在应用层做 RRF：`score = Σ 1/(k + rank)`，`k=60`（`RETRIEVAL_RRF_K`）；按名次而非原始分融合，每路内部按 `_id` 去重（同一 `_id` 只占一个名次），跨路以同一 `_id` 合并分数；按 `score` 降序取 `candidateSize` 条。同分时依赖 `List.sort` 稳定性，保持合并插入顺序（向量命中在前、仅 BM25 命中在后），没有额外的 `chunkId` 排序键。
7. `mode` 与 `grounded` 语义（`grounded` 只用于对话拒答与对话是否 rerank，**不剔除** HTTP 检索命中）：
   - `HYBRID`（默认）：BM25 + kNN 两路融合；`grounded = !candidates.isEmpty() && (!bm25Hits.isEmpty() || topVectorScore >= RETRIEVAL_MIN_VECTOR_SCORE)`；若仅 BM25 命中，向量阈值不参与判定。
   - `VECTOR`：仅 kNN 一路，按向量分降序；**不做阈值过滤**，仍返回 topK 条命中；`grounded = !candidates.isEmpty() && topVectorScore >= RETRIEVAL_MIN_VECTOR_SCORE`（默认 0.75，ES 返回的 `(1+cosine)/2` 口径）。低于阈值时 HTTP 检索仍返回命中；对话同样用该阈值判定 `grounded`（对话固定 HYBRID，仅当 BM25 也无命中时才因低于阈值拒答）。
   - 接口没有纯 BM25 模式：`RetrievalMode` 枚举仅 `VECTOR` / `HYBRID`；`BM25` 只作为 `HYBRID` 内部的文本召回路径。
8. 可选 Rerank：`rerank` 请求字段为空时跟随 `RERANK_ENABLED`；`rerank=true` 且 `RERANK_ENABLED=false` → `6003 Rerank 服务未启用`。实际调用条件：`rerank && !candidates.isEmpty() && (!forChat || grounded)`——HTTP 检索（`POST /retrieval`）启用即调用；对话检索仅在 `grounded=true` 时调用。`HttpRerankClient` 以**全部候选**的 `content` 请求 `POST {baseUrl}/rerank`（Cohere/Jina 风格 `results[{index, relevance_score}]`，`top_n = min(topK, 候选数)`）；用 rerank 分数覆盖 `score`、按分数降序并截断 `topK`。客户端失败/异常 → `6003 Rerank 服务调用失败`；空结果或无有效 index → `6003 Rerank 服务未返回有效结果`；不静默降级。**该客户端未对真实 Rerank 服务验证**。
9. 参数校验失败 `4001`（如 `topK 必须在 1 到 20 之间`、`query 不能为空`）；ES 查询异常 `6004`（`检索索引查询失败` / `检索索引连接失败` / `检索请求或响应解析失败`）；Embedding / Rerank 异常 `6003`；响应 `query/mode/latencyMs/hits`，命中字段：`refNo`（1 起，按最终顺序）、`chunkId`（`documentId:chunkIndex` 字符串）、`documentId`、`documentName`、`chunkIndex`、`sectionPath`、`pageNo`、`content`、`score`。
10. 检索不写 `kb_retrieval_log`；无缓存、无限流；`score` 口径随模式变化（RRF 分 / rerank 分 / 向量相似度），**不是**跨模式可比的概率。
11. `RetrievalService.retrieveForChat` 复用同一检索（`mode=HYBRID`、`topK` 由对话配置校验，`rerank` 默认跟随配置、仅 `grounded` 时执行）；`RetrievalOutcome` 携带完整 `response`（含 `hits`）、`grounded`、`topVectorScore`、`bm25HitCount`；`ChatService.hasEvidence` 判定 `grounded && hits 非空`，不满足即拒答。

### 6.8 对话、SSE 与引用

接口（完整字段见 `docs/api.md`）：

- `POST /api/v1/knowledge-bases/{kbId}/chat-sessions`（`{title?}`；默认 `新对话`；≤255；trim 后为空回落默认）→ 会话；
- `GET /api/v1/knowledge-bases/{kbId}/chat-sessions`（当前用户在该知识库下的会话，按 `updated_at` 倒序、`id` 倒序，分页；成功回答 / 拒答会 `touch` 刷新 `updated_at`）；
- `GET /api/v1/chat-sessions/{sessionId}/messages?page&size`（会话消息，按 `id` 升序；`size` 1–100）；
- `POST /api/v1/chat-sessions/{sessionId}/messages`（`{question, topK?}`；**默认 SSE**；`?stream=false` 返回 `Result<ChatAskResponse>` JSON；`?stream=true` 显式 SSE）。

**一次提问的流水线（`ChatService.askStream`，同步与 SSE 共用）：**

1. 控制器同步阶段（流未建立）：认证（`4010`）、`requireAskable`（**仅校验会话归属**：会话不存在 → `4040 会话不存在`；非本人 → `4030 无权限访问该会话`）、请求体 Bean Validation（`@Valid`：`question` 非空且 ≤2000、`topK` 1–20，失败 `4001` 统一 JSON，即使 `Accept: text/event-stream`）。消息 / 提问的归属只校验会话所有者；知识库可读性在创建 / 列出会话时校验（`requireReadableForRetrieval`：不存在 `4040`、私有库非所有者 `4030`），提问时还会在检索阶段（`USER` 消息保存之后）由 `retrieveForChat` 再次校验：知识库被删除 → `4040`，转为私有且提问者非所有者 → `4030`，SSE 下发 `error` 事件、保留 `USER`、不写 `ASSISTANT`。
2. 服务阶段：`requireOwned(sessionId, userId)` 再次校验 → 题目 trim / 长度（≤2000，空白 `4001`）、`topK` 范围校验（1–20，`4001`；与 Bean Validation 双重校验，服务层兜底）。
3. 读取历史：**在保存本轮用户消息之前**读取 `selectRecentSuccessful`（`WHERE session_id=? AND status='SUCCESS' ORDER BY id DESC LIMIT ?`，取最近 `rounds*2+4` 条成功消息，`USER`/`ASSISTANT` 都取），倒序成时间正序后交由 `ChatPromptBuilder.buildHistory`：只配对完整的 `USER→ASSISTANT` 轮次，忽略未配对消息（如失败轮次残留的 `USER`），取最近 `LLM_HISTORY_ROUNDS`（3）轮，且估算 token 不超过 `LLM_HISTORY_MAX_TOKENS`（800），超出时丢弃最旧完整轮。
4. 先保存本轮 `USER` 消息（`status=SUCCESS`，`citations=[]`、token/model 为空）——保证即使用户之后看到失败，问题也已被记录。
5. 检索：`retrievalService.retrieveForChat(kbId, userId, question, topK)`。
6. 无依据判断：`hasEvidence` 不成立（`grounded=false` 或 `hits` 为空；对话固定用 `HYBRID`：无命中，或 BM25 无命中且 kNN 最高分低于 `RETRIEVAL_MIN_VECTOR_SCORE`；HTTP `VECTOR` 模式下低于阈值的命中仍会返回，但该阈值只影响 `grounded`，对话不使用 `VECTOR` 模式）→ **不调用 LLM**，使用固定拒答文案 `CHAT_REFUSAL_TEXT`（默认 `知识库中没有足够依据`）；保存 `ASSISTANT` 消息（`citations=[]`、`prompt_tokens=0`、`completion_tokens=0`、`model=null`、`latency_ms` 实测）；SSE 下依次发 `delta`、`citations(空)`、`done`；同步模式返回同样结果的 JSON。
7. 有依据：`ChatPromptBuilder` 构造 system prompt（要求仅依据给定资料回答，并用 `[n]` 标注来源）+ 历史 + 当前问题 + 来源列表（按 `refNo` 编号，包含 `content`、`documentName`、`sectionPath`、`pageNo`）；`resolveClient(provider)` 选择 Mock 或 OpenAI 兼容流式客户端。
8. 流式输出：每个 `delta` 立即推给 SSE 并累积；`AtomicChatStreamControl` 被取消（客户端断开、SSE 超时/错误）时停止上游读取（取消回调/中断），不发送 `error` 事件，直接结束（已产生的内容不落库，`USER` 消息保留）。
9. 完成：校验最终回答非空（否则 `6003 模型服务未返回内容`）；`CitationParser` 解析所有 `[n]`，仅保留 `1 ≤ n ≤ hits.size()` 的引用，按首次出现去重并保序；保存 `ASSISTANT` 消息（`content`、`citations`、`prompt_tokens`、`completion_tokens`、`model`、`latency_ms`）；SSE 依次发 `citations`、`done{assistantMessageId, usage, latencyMs}`。
10. 异常：LLM 失败（`ModelProviderException`，含 Mock `mockFailureCount` 模拟失败；对话链路**不自动重试**）→ `6003`，同步模式返回错误 JSON，SSE 发 `error{code,message,traceId}`；SSE 下 `USER` 消息保留、**不保存** `ASSISTANT` 消息；`BizException` 按自身错误码（如 `4040`/`4030`/`6003`）；未知异常 `5000`；每个 `error` 的 `traceId` 来自请求进入时捕获并传播到对话线程的 TraceId（可能为空串）。
11. 会话标题：不自动根据首问重命名；保持创建时标题。会话更新时间在提问/拒答持久化时更新。

**同步 vs 流式错误边界（Day 4 修复点）：**

- 同步阶段错误（认证、会话/知识库权限、`@Valid` 请求体校验）统一返回 `application/json` 的 `Result`，**即使**客户端带 `Accept: text/event-stream` 也是如此（`GlobalExceptionHandler` 显式 `ResponseEntity<Result<Void>>` + `application/json`）。修复前 `Accept: text/event-stream` 的错误请求无法按 JSON 协商写出统一错误体（内容协商失败）。
- 事件流建立后的错误通过 `error` 事件返回，HTTP 状态仍为 200（SSE 协议限制）；因此客户端必须以事件内容而非 HTTP 状态判断失败。
- `SseEmitter` 完成后容器会以 `ASYNC` 分派再次进入过滤链；`SecurityConfig` 放行 `DispatcherType.ASYNC` 与 `ERROR`，避免完成时二次 `AccessDeniedException`（Day 4 修复点）。`TraceIdFilter` 是 `OncePerRequestFilter`，不会在 ASYNC 分派重复执行；对话线程在任务开始时把捕获的 traceId 放入 MDC，结束清理。

**SSE 事件协议**（`SseChatStreamSink`）：事件名 `delta` / `citations` / `done` / `error`；每事件 `data:` 为单行 JSON；序列固定为 `delta`（0..n 次）→ `citations` → `done`；失败时为 `delta*` → `error`（不保证有 `citations`/`done`）。`done.assistantMessageId` 等于已持久化的助手消息 ID；`delta` 拼接结果等于持久化 `content`；`citations` 等于持久化引用。SSE 超时为 `CHAT_SSE_TIMEOUT_MS`（默认 120000ms）；超时触发取消并 `emitter.complete()`，不落库半截回答。

**流式线程模型**：控制器在 `chatStreamExecutor`（`core=2, max=8, queue=50`，线程前缀 `chat-stream-`，关闭等待 10s）上执行 `chatService.askStream`；不占用请求线程；`SseEmitter` 超时/错误/完成回调取消 `AtomicChatStreamControl`。队列满时 `execute` 抛 `TaskRejectedException`，当前没有降级处理（由全局异常处理兜底为 `5000`，且流尚未建立），属于已知边界。

**历史与上下文边界**：查询按 `status='SUCCESS'` 取最近 `rounds*2+4` 条 `USER`/`ASSISTANT` 消息；`ChatPromptBuilder` 只把完整 `USER→ASSISTANT` 配对为历史轮次，未配对消息（如失败轮次残留的 `USER`）被忽略；拒答消息 `tokens=0` 但 `status=SUCCESS`，会作为有效回答参与后续历史；历史不含 `citations` 原文与检索资料正文；3 轮 / 800 token 为估算值（`TokenEstimator`），不是精确 tokenizer，超出时丢弃最旧完整轮。

**模型客户端**：`MockChatClient` 确定性生成：有来源时返回带 `[1]` 的固定回答，无来源时返回拒答文案；支持分片延迟、`mockFailureCount` 前 N 次调用模拟失败、取消；**对话链路没有自动重试**。`OpenAiCompatibleChatClient` 调用 `{baseUrl}/chat/completions` 流式 SSE（`stream=true`，并发送 `stream_options.include_usage=true`），解析 `data:` 增量、`[DONE]` 与 usage chunk，支持连接/读取超时、流超时与取消；错误带 retryable 标记，但 `ChatService` 当前不据此自动重试；已在 DeepSeek `deepseek-flash` 上做过真实接口冒烟与 Day 4 验收回归，其他 OpenAI 兼容服务的流式格式/错误体仍可能不同。默认 `LLM_PROVIDER=mock`；`provider` 不是 `mock`/`openai` 时在调用前抛 `6003 不支持的对话 provider`。

### 6.9 错误处理与追踪

- 统一响应 `Result<T>`：`{code, message, data, traceId, timestamp}`；成功 `code=0`；分页 `PageResult<T>`：`{page, size, total, records}`（无 `totalPages`/`list` 字段，以 `docs/api.md` 为准）。
- 业务错误抛 `BizException(ErrorCode, message)`，`GlobalExceptionHandler` 转为 HTTP 200 + `Result`（错误通过 `code` 区分）；参数/类型/缺失参数等映射 `4001`；上传超限 `6001`；数据冲突 `4090`；未匹配资源 `4040`。
- 业务错误码全集见 `docs/api.md` 第 2 节。易混淆点：`6002` 用于「文档入库/处理失败」；`6003` 用于「模型/Embedding/Rerank 服务调用失败」（检索、对话、rerank 显式请求）；`6004` 用于「检索查询失败」（ES 查询）；`6005` 文档未就绪、`6010` 未实现。
- 追踪：入口 `TraceIdFilter` 读取/生成 `X-Trace-Id` 并写入 MDC 与响应头；错误响应 `traceId` 回填；SSE `error` 事件携带请求 traceId；日志 pattern 输出 `[%X{traceId:-}]`。跨线程（对话线程）在任务开始时手工放入 MDC 并清理；入库链路 `IngestMessage` 携带 `traceId`（正常发布为请求 TraceId，恢复重发为 `recovery-{taskId}`），`IngestMessageConsumer` 在消费线程恢复 MDC 后调用 `IngestProcessor`，finally 还原；`TraceIdFilter` 不覆盖 MQ 线程。
- 日志：`log.info` 记录关键动作（上传、发布、认领、阶段、完成/失败、检索、对话完成/拒答、SSE 断开），异常按级别记录；未接入 Micrometer/Prometheus 指标（Actuator 仅健康检查/信息）。

### 6.10 安全与信任边界

- 已做：JWT 鉴权、`BCrypt` 密码、资源级权限（知识库可见性、会话归属、文档归属）、请求体校验、上传扩展名/大小限制、检索只取 `READY` 文档、引用只保留有效 `refNo`、错误信息不泄露堆栈（`5000` 泛化），`traceId` 不直接暴露内部路径。
- 未做 / 边界：
  - 无速率限制、无登录失败锁定、无验证码；JWT 无刷新/吊销机制（改密码后旧 token 仍可用至过期）；过滤器每次请求重新查库并要求用户 `enabled`（`UserStatus.ACTIVE`），因此禁用用户的旧 token 会被拒绝（`4010`）；
  - 无内容安全审核、无 Prompt 注入防护（仅靠 system prompt 约束；库内恶意文本可能诱导模型偏离，引用校验只能保证 `[n]` 合法，不能保证答案事实正确）；
  - 文件解析未做病毒扫描/沙箱；Tika 解析不可信文档存在资源消耗风险（无解析超时/大小硬限制）；
  - 无审计日志、无多租户隔离、无 HTTPS 终端配置（由部署层负责）；
  - 上传文件通过受保护接口读取，但本地存储目录未做权限隔离；默认 `JWT_SECRET` 为占位值，上线必须替换；
  - `Rerank` / `Embedding` / `LLM` 的 `baseUrl` 由配置控制，未做 SSRF 白名单（管理员可配任意地址；不面向不可信用户配置）。

## 7. 关键设计取舍

| 决策 | 当前选择 | 理由 | 代价 / 边界 |
| --- | --- | --- | --- |
| 入库同步 vs 异步 | RabbitMQ + DB 任务表；上传只落库+发消息 | 解析/向量化耗时且易失败，异步解耦并支持状态查询/重试 | 最终一致；需要恢复调度；单消费者串行，吞吐有限 |
| 任务可靠性 | 数据库状态 CAS + 恢复扫描 + RabbitMQ AUTO ACK + 发布确认 + DLX/DLQ | 不引入额外调度框架；重复消息可幂等；监听/反序列化层异常有 DLQ 兜底 | 正常入库失败在消费端捕获并 `markFailed`，不进 DLQ 也不自动重试；DLQ 无重放/监控/管理；超时后重置会重复处理；`publish_attempts` 与 `attempt` 独立计数 |
| 向量存储 | MySQL 存 chunk 元数据/文本，ES 单索引存文本+向量 | 不引入独立向量库，部署简单；BM25/kNN 同一过滤条件 | ES 映射固定维度；需保证 MySQL 与 ES 一致（当前靠流水线顺序 + 清理）；IT 使用 cjk 分词覆盖链路，生产默认映射为 IK（由单测和 A/B 评测覆盖） |
| 中文分词 | 2026-12-30 将 cjk 切换为 IK 8.11.4（`ik_max_word` 索引 / `ik_smart` 检索） | 中文词语级切分，可配词典；以 cjk 为基线做 A/B | 需版本匹配插件，映射不可热改，必须重建索引并重灌；当前仅在 20 docs×30 queries 合成集上验证 BM25 提升，API HYBRID/VECTOR 已饱和，不能证明 RRF 改善 |
| 混合检索融合 | 应用层 RRF（k=60），不依赖 ES 原生 RRF | 实现透明、可单测、易调参 | 两次查询+应用合并；API 仅支持 `VECTOR` / `HYBRID` 两种模式，无纯 BM25 模式；Rerank 通过独立 `rerank` 开关启用（评测中的 `HYBRID_RERANK` = HYBRID + rerank=true）；无 rerank 时排序质量有限 |
| VECTOR 阈值 | `(1+cosine)/2 ≥ 0.75`，仅用于 `grounded` 判定（不剔除 HTTP 检索命中）与对话是否 rerank | 防止低相似度也被当作依据 | 阈值经验值；Mock 向量下语义相关性有限；HYBRID 下 BM25 命中即认为有依据；HTTP `VECTOR` 低于阈值仍返回命中 |
| 无依据拒答 | 检索 `grounded=false` 时不调 LLM，固定文案、usage 0、model null | 避免幻觉；节省成本；可验收 | 措辞固定不可配置扩展（可配 `CHAT_REFUSAL_TEXT`）；检索召回不足时直接拒答 |
| 会话持久化顺序 | 先存 USER，成功后存 ASSISTANT；失败/断开只留 USER | 用户问题不丢；不保存半截答案 | 失败后会话中出现未配对 USER；历史只取成功配对，后续轮次会忽略它；无重新生成 |
| SSE 输出 | Spring MVC `SseEmitter` + 独立线程池；默认流式；`?stream=false` 同步 | 不引入 WebFlux；Mock/真实客户端都用流式；同步便于测试/脚本 | 线程池上限 8、队列 50 无降级；同步错误与异步错误返回形态不同；HTTP 状态无法表达流内错误 |
| 引用格式 | 只识别 `[n]`，按 `refNo` 校验，按首次出现保序 | 简单可控、可测 | 不支持 `[1,2]`/`[1-3]` 等格式；模型可能输出越界编号（被丢弃）；不校验事实正确性 |
| 历史窗口 | 3 轮 / 800 token 估算，丢最旧完整轮 | 控制上下文与成本 | 非精确 tokenizer；长回答可能整轮被丢弃；不含更早摘要 |
| 错误码 | HTTP 200 + 业务 `code`；`4040`/`4030` 区分不存在/无权；`6002`/`6003`/`6004` 区分入库/模型/检索 | 前端按 `code` 处理；便于验收脚本断言 | 不遵循 REST HTTP 状态语义；SSE 同步/异步错误形态不同；`6003` 在检索与对话中复用，需看接口上下文 |
| 权限默认 | 知识库创建默认 `PRIVATE`；读/检索与写操作区分 | 默认最小可见；写操作严格限所有者 | 详情/文档读取私有库非所有者按 `4040` 防枚举，但检索/会话入口对私有库非所有者返回 `4030`、写公开库非所有者返回 `4030`，对已登录用户仍可推断资源存在；修改/删除仅所有者（PUBLIC 亦然） |
| Mock 与真实服务 | Embedding/LLM 默认 Mock；Rerank 默认关闭；2026-12-30 用 `.env` 的真实 SiliconFlow BAAI/bge-m3、DeepSeek deepseek-flash、BAAI/bge-reranker-v2-m3 完成验证与 Day 5 评测 | 无外部密钥仍能跑通全链路与验收；真实服务验证用于核对协议与引用链路 | 真实服务只属小规模合成评测 + 验收回归，非生产质量证明；Rerank 仅验证检索侧；Mock 不代表真实效果 |
| 配置加载 | `application.yml` + `.env` 可选导入 + 环境变量 | 本地简单；容器可覆盖 | 无集中校验；OpenAI/Rerank 缺配置在调用时才失败（`6003`）；`JWT_SECRET` 占位值有安全风险 |
| 数据库迁移 | Flyway V1/V2；`kb_retrieval_log` 预留但不写；无 V3 | 先保证主链路可验收 | 检索日志/评估所需数据缺失；后续加表需 V3 并兼容已有数据 |
| 文档去重 | 不做内容去重，重复上传各自入库 | 降低首版复杂度、避免去重语义歧义 | 存储与索引冗余；重复文件产生多份命中（RRF 按 `chunkId` 去重，不能跨文档去重） |
| Redis | 容器编排但不使用 | 当前无缓存/限流/分布式锁需求 | 增加本地启动项；文档明确其非必需；后续限流/缓存需接入 |

## 8. 测试与验证矩阵

### 8.1 单元测试（88 个，21 个类，Mockito 纯单元）

| 领域 | 测试类 | 数量 | 覆盖重点 |
| --- | --- | --- | --- |
| 认证/安全 | `JwtAuthenticationFilterTest`、`JwtServiceTest`、`AuthServiceTest` | 3 + 3 + 6 = 12 | token 解析/校验/过期、过滤器无效 token 不拦截、注册/登录/当前用户、重复用户名 |
| 知识库 | `KnowledgeBaseServiceTest` | 6 | 创建默认 PRIVATE、列表/详情、更新/删除权限、4040/4030 |
| 文档/解析/存储 | `DocumentServiceTest`、`LocalFileStorageTest`、`DocumentParserTest`、`TextChunkerTest` | 7 + 3 + 4 + 4 = 18 | 上传校验/落盘/任务创建、重试/重建/删除、Markdown BOM/标题、PDF 逐页、切块重叠与标题路径 |
| 入库/向量 | `EmbeddingServiceTest`、`IngestProcessorTest`、`IngestRecoverySchedulerTest` | 3 + 3 + 4 = 10 | Mock/OpenAI 向量、批次与重试、认领幂等、失败清理、PENDING 重发、PROCESSING 超时重置/达上限失败 |
| 检索/索引 | `RetrievalServiceTest`、`RrfFusionTest`、`EsRetrievalQueryBuilderTest`、`EsChunkIndexerMappingTest` | 9 + 3 + 2 + 1 = 15 | 向量命中/模式切换、RRF 融合与去重、BM25 空+向量低阈值→无依据、私有权限 4030、无 READY 不向量化、rerank 启用/关闭 6003、Embedding 失败 6003、查询构造过滤；IK 映射 analyzer/search_analyzer |
| 对话 | `ChatServiceTest`、`ChatSessionServiceTest`、`ChatPromptBuilderTest`、`CitationParserTest`、`MockChatClientTest`、`OpenAiCompatibleChatClientTest` | 9 + 7 + 4 + 2 + 4 + 1 = 27 | 检索+历史+引用+持久化、无依据拒答、失败只留 USER、topK/provider 校验、SSE 事件序列、Llm 失败 error 事件、断开取消不报错；会话标题/分页/引用反序列化/越权；历史轮数与 token 预算；引用过滤保序；Mock 流式/拒答/失败/取消；OpenAI 流式请求含 `stream_options.include_usage` 且解析 usage chunk |

> 以上 88 个是纯单元测试（Mockito），不启动 Spring 上下文。**另有 12 个 Testcontainers 集成测试**（真实 MySQL/RabbitMQ/ES），见 8.2；Web 层异常分支仍主要由验收脚本与集成测试覆盖，未单独写 `@WebMvcTest`。

### 8.2 集成测试（12 个，Testcontainers 2.0.5）

| 测试类 | 数量 | 覆盖 |
| --- | --- | --- |
| `IntegrationFlowIT` | 10 | 健康检查 + Flyway V1/V2 + ES 映射；注册/登录/me/重复注册 4090/错误密码 4010/越权 4040/4030；上传 refund.md、onboarding.md 到 READY，并核对 chunk/DB/ES/文件；VECTOR 与 HYBRID 检索、topK、未启用 rerank 时 6003；非流式 Mock 问答与引用/消息落库；无依据拒答；SSE 成功事件序列 delta*→citations→done；SSE 拒答；reindex；删除后 ES/chunk/task/文件清理与不可见 |
| `FailureRecoveryIT` | 2 | Mock Embedding 失败 → FAILED 且无 chunk/ES 残留 → reindex 恢复 READY 可检索；停 listener 重发旧入库消息 → 队列清空后 task 仍 SUCCESS、attempt 不变、chunk 与 ES 不重复 |

- 运行环境：`TestEnvironment` 用 `mysql:8.0`、`rabbitmq:3.13-management-alpine`、`elasticsearch:8.11.4`，随机端口与临时 storage；`IntegrationTestBase` 用 `@DynamicPropertySource` 强制 Mock Embedding/Chat、清空 API key/base URL、禁用 Redis 健康检查并覆盖 ES 连接/`app.*`。ES 容器关闭 security（`xpack.security.enabled=false`），映射在 IT 中显式用内置 `cjk` analyzer 覆盖，生产默认仍为 IK。Testcontainers 2.0.5 的 `ElasticsearchContainer` 8.x 默认开启安全，且 `getHttpHostAddress()` 只返回 host:port；`TestEnvironment.elasticsearchUrl()` 负责补 `http://`。
- 本机（Windows / Docker Desktop）运行：`$env:DOCKER_HOST='npipe:////./pipe/dockerDesktopLinuxEngine'`，在 `RAG/` 下 `.\mvnw.cmd -B -s ..\.tmp\mvn-settings.xml verify -Pintegration`；CI 中直接 `./mvnw -B verify -Pintegration`。完整运行本机约 2 分 45 秒，surefire 跑 88 个单元测试，failsafe 跑 12 个 IT。
- CI：`.github/workflows/ci.yml` 在 ubuntu-latest 上安装 Temurin JDK 17、跑单元测试和集成 profile、上传 surefire/failsafe 报告；仅设置假 `JWT_SECRET` 与 Mock provider，不使用真实 key。**工作流已实跑通过：run 52763375978（commit 8943705，88 单测 + 12 集成测试）。**

### 8.3 验收脚本（端到端，真实依赖）

| 脚本 | 项数 | 覆盖 | 最近结果 | 限制 |
| --- | --- | --- | --- | --- |
| `scripts/day1-acceptance-test.py` | 26（24 HTTP + 2 DB/文件） | 认证、知识库、上传、错误码、TraceId、分页、健康检查 | HTTP 24/24；2 项 DB/文件检查因沙箱 Docker CLI 不可用未执行 | 不覆盖异步完成（Day 2 起由 Day 2 脚本覆盖） |
| `scripts/day2-acceptance-test.py` | 35 | 异步入库成功/失败恢复/重试/重建/删除、多格式、PDF、权限、ES 状态 | **35/35**（2026-12-30 用真实 SiliconFlow BAAI/bge-m3 复跑） | 真实 MySQL/ES/RabbitMQ；未覆盖 Rerank/OCR；不是生产负载测试 |
| `scripts/day3-acceptance-test.py` | 14 | 检索 HYBRID/VECTOR、来源正确性、refNo 排序、相关性、topK 校验、私有权限 | **14/14**（2026-12-30 用真实 BGE-M3 复跑） | Rerank 关闭；未覆盖 `6004`（ES 故障注入）、真实 Rerank；仅支持 `VECTOR` / `HYBRID` 两种模式；当前为 IK 映射 |
| `scripts/day4-acceptance-test.py` | 27 | 会话/消息 CRUD、默认与显式 SSE、同步 JSON、拒答（同步/SSE）、引用来源校验、历史轮次、权限（含 SSE 同步 4030）、持久化一致性 | **27/27**（2026-12-30 用真实 BGE-M3 + DeepSeek deepseek-flash 复跑） | Mock LLM 仍用于单元测试/离线；未覆盖 SSE 超时、真实客户端断开取消、`error` 事件端到端、并发 |

- 历史验收日志：2026-12-29 Day 2 22:24:27（`KB=18`）、Day 3 22:24:16（`KB=17`）、Day 4 22:23:19（`KB=15`，SSE 事件序列 `delta×4 → citations → done`）；详见 `docs/day2-report.md`、`docs/day3-report.md`、`docs/day4-report.md`。2026-12-30 真实模型回归（SiliconFlow BGE-M3 + DeepSeek Flash + IK）Day 2 35/35、Day 3 14/14、Day 4 27/27，记录见 `docs/evaluation-report.md`。
- 评测脚本：`scripts/eval_analyzer.py`（30 固定查询 × 20 合成文档，cjk 基线 vs IK 8.11.4）：BM25 Hit@5 0.966667→1.0、Recall@5 0.95→1.0、MRR 0.95→0.983333（仅 q21 由 miss 变 hit）；API HYBRID/VECTOR 已饱和（Hit@5=1、Recall=1、MRR=.983333），不能据此证明 RRF 提升；结果文件在 `eval/analyzer/results/`，细节见 `docs/evaluation-report.md`。
- 验收脚本会创建数据（含 `KB=15/17/18` 等 ID）；手动复跑前建议先清空/隔离测试库，或直接重跑整个脚本链路。

### 8.4 Day 5 固定集评测（60 题，topK=5）

- 数据：28 篇当前文档冻结为 28 个 Markdown 快照（约 333,573 字符、769 个 chunks），入 eval KB；60 个问题（30 single_doc、12 multi_doc、14 unanswerable、4 permission）。参考答案/引用由 DeepSeek Flash 生成，脚本为 `scripts/eval_rag.py`，结果文件在 `eval/rag/results/`，方法、逐题数据与限制见 `docs/day5-report.md`。
- 检索结果（同一 60 题、topK=5、4 个权限题另计）：

| 模式 | Hit@5 | Recall@5 | MRR | 延迟均值 / P95 |
| --- | --- | --- | --- | --- |
| VECTOR | 0.690476 | 0.607143 | 0.492857 | 311.18ms / 425ms |
| HYBRID | 0.833333 | 0.761905 | 0.586905 | 280.62ms / 392ms |
| HYBRID_RERANK（真实 SiliconFlow bge-reranker-v2-m3） | 0.904762 | 0.797619 | 0.721032 | 580.02ms / 734ms |

- 回答结果（HYBRID + DeepSeek `deepseek-flash`，最终 `full-hybrid-answers-v4.json`）：`chat_errors=0`、`chat_retries=1`（m03 重试一次成功）；可回答题 42/42 有引用，citation_precision 0.238994（正确 38 / 总数 159），answerable citation_coverage 0.761905（single 0.866667、multi 0.5）；14/14 不可回答题含拒答措辞，但其中 4 题同时带引用；严格 `false_refusal_rate=0`，另记录 9 条 answerable 答案中有拒绝措辞（宽泛检测，多为提到拒答机制的措辞）；平均答案延迟 2985.04ms、P95 7371ms，usage prompt 88945 / completion 27593。前三轮 v1–v3 分别有 7/4/3 个 `chat_errors=6003`，根因是 DeepSeek `deepseek-flash` 默认思考模式：应用默认 `LLM_MAX_TOKENS=1024` 被 reasoning 占满、流中无 content；Day 5 本地评测改用 `LLM_MAX_TOKENS=4096`、`LLM_TIMEOUT_SECONDS=120`，v4 才达到 0 errors（应用默认值仍为 1024，非思考模型配置未回改）。Rerank 只做了检索侧评测，未做带答案评测。

### 8.5 未被测试/验收覆盖的关键路径

- `GlobalExceptionHandler` 各类异常分支（除验收中触发的 4001/4030/4040/4090/6001 外）没有逐条单测；`SecurityConfig` 的 ASYNC/ERROR 放行靠 Day 4 SSE 验收与集成测试验证；
- Rerank 的真实检索对比已跑，但带答案评测、失败/超时契约与成本未验证；
- `6004`（ES 查询异常）无端到端故障注入；
- SSE 客户端断开（取消）只在 `ChatServiceTest` 用 mock 控制验证，未做真实 HTTP 断连验收；SSE 超时未验收；
- 并发（多用户同时检索/提问/同一文档并发重建）无压测；恢复调度只做了时间参数缩短的验收场景或在 Day 2 脚本中验证；未做故障注入；
- 入库 consumer 的 DLQ 路径（仅监听/反序列化层异常进入 `rag.ingest.dlq`）与 RabbitMQ 不可用时的上传行为未做端到端验证（见各日报告）；CI workflow 已在 GitHub Actions 实跑通过（run 52763375978，commit 8943705）。

## 9. 已知边界与未完成事项

**评估与真实模型（2026-12-30 更新）**

- 已实现分词器 A/B 评测（20 合成文档、30 固定查询，topK 5）及脚本、结果与报告；BM25 Hit@5 .966667→1.0、Recall@5 .95→1.0、MRR .95→.983333（仅 q21 由未命中变命中），但 API HYBRID/VECTOR 已饱和、延迟受本机负载影响，不能证明 RRF 或端到端回答提升。
- Day 5 已完成 60 题检索/回答评测：VECTOR/HYBRID/HYBRID_RERANK Hit@5 0.690476/0.833333/0.904762；HYBRID + DeepSeek Flash 0 chat error、citation_precision 0.238994、citation_coverage 0.761905；均为单次小规模合成集、规则指标，没有人工标注或统计显著性；Rerank 只做检索侧对比，带答案评测与成本未验证，最终配置关闭 Rerank。
- 只支持 `VECTOR` / `HYBRID` 两种 API 检索模式，没有纯 BM25 模式；`HYBRID_RERANK` 是评测脚本对 `HYBRID + rerank=true` 的称呼，不是新增 API 枚举。评分口径（RRF/rerank/向量相似度）不可直接互比，需在评测前明确；真实向量阈值未校准，`min-vector-score=0.75` 仍是经验值。
- 无检索日志（`kb_retrieval_log` 未写入），无法做线上效果分析/回归对比；现有评测来自合成语料与固定脚本。
- DeepSeek `deepseek-flash` 默认思考模式会先消耗 token 再生成正文；应用默认 `LLM_MAX_TOKENS=1024` 在高难问题上可能被 reasoning 占满而返回空内容，表现为 `6003`。Day 5 评测在 `.env` 调至 4096 验证，但应用默认未改；长回答/多轮场景仍需按模型与预算配置，且未做所有模型的兼容性验证。

**检索**

- 无查询改写/同义词/停用词/字段权重调优；当前使用 IK Analyzer（`ik_max_word` 索引 / `ik_smart` 检索），需版本匹配插件且映射变更需重建索引；rerank 分数不与 RRF 分归一化（rerank 直接覆盖 `score`）。
- 无分页/游标（只返回 topK）；无跨知识库检索；无过滤条件（时间、文档、标签）。
- `topK` 上限固定 20；候选数固定 20；阈值经验值。
- ES 索引映射固定维度，不支持在线变更；无索引别名/重建切换；无自动补偿（MySQL 与 ES 不一致时需重建文档）。

**对话**

- 无多轮摘要、无系统提示词管理、无温度/模型按会话配置；无重新生成、编辑、删除会话/消息、反馈接口。
- 无流式断点续传；客户端断开不保存半截回答；SSE 建立后的错误只能通过 `error` 事件感知。
- 无 token 精确计数（估算）；无上下文裁剪后的提示（用户无感知）。
- 无依据拒答固定文案，不区分「检索为空」与「向量低于阈值」；不向用户解释原因。
- 历史只含成功配对；失败轮次的 USER 消息会残留在会话中且不参与历史。
- 无 Prompt 注入/内容安全防护；引用校验只保证编号有效，不保证事实正确。
- OpenAI 兼容客户端已在 DeepSeek `deepseek-flash` 上冒烟/验收；其他服务的流式格式、错误体、超时与取消行为仍可能不同，未做广泛兼容性验证。

**工程与运维**

- 单实例、单消费者；无水平扩展/分布式锁/限流/缓存；Redis 未使用。
- 已有 12 个 Testcontainers 集成测试与 GitHub Actions 工作流（push/PR 跑单元与集成 profile），但无覆盖率门槛、无性能测试与容量评估；CI 已实跑通过（run 52763375978，commit 8943705）。本地 Windows 运行 IT 需要可用的 Docker daemon 与正确 `DOCKER_HOST` 命名管道。
- 无指标/链路追踪（仅 TraceId 日志）、无告警、无审计；`/actuator` 仅 health/info。
- DLQ 仅作为监听/反序列化层异常的兜底，无重放、监控、告警与后台管理；正常入库失败由 `markFailed` 记录，不进 DLQ；恢复调度依赖单实例 `@Scheduled`，多实例会重复扫描（依赖 CAS 幂等，但会浪费）。
- 无数据清理/归档策略；上传文件与 chunk/ES 的孤儿数据无巡检；无备份恢复演练。
- 无生产安全收敛（HTTPS、限流、密钥管理、文件扫描、SSRF 白名单、CORS 策略）；`JWT_SECRET` 默认值仅用于本地。
- 无 Docker/部署文档之外的发布流程（当前为本地 Maven 构建 + 本地中间件）。

**数据与文档**

- 无 V3 迁移；`kb_retrieval_log` 预留未用；`retry_count` 写回当前任务 `attempt`（重建时由 `prepareReindex` 清零，成功/失败时按本次尝试次数写回），不代表累计失败次数。
- 文档（README、`docs/api.md`、`docs/architecture.md`）与每日报告口径需随代码变更同步；历史 Day 1/2 报告保留当时事实，不回改。
- 4 项模板文档（`data-model.md`、`learning-guide.md`、`resume-project.md`、`backend-fundamentals.md`）为学习/展示用途，与源码一致性以 `docs/api.md`、`docs/architecture.md` 为准。

## 10. 后续演进计划（未实现）

以下均为**计划**，当前代码中不存在，不应在验收/文档中当作已支持：

1. **评估深化**：在固定 60 题基础上扩大真实候选集、无答案问题与多轮问题，引入人工语义标注/LLM-as-judge 与多次重复统计，校准真实 BGE-M3 下的向量阈值；对比不同 Embedding/LLM 组合。
2. **Rerank 与检索增强**：真实 Rerank 已做检索侧对比，但仍需带答案评测、成本评估、失败/超时契约与生产开关策略；如需纯 BM25 模式先新增独立枚举与查询路径；字段权重、候选数、IK 词典与查询改写；补检索日志与查询分析。
3. **对话增强**：重新生成、会话/消息删除、失败轮次重试；精确 token 计数与上下文摘要；SSE 错误分级与重连；Prompt 注入防护与内容安全；真实客户端断开/超时端到端测试。
4. **工程化**：在已有 12 个集成测试和 CI 基础上补覆盖率门槛、更多故障注入与并发/容量测试；Micrometer 指标与链路追踪；多消费者/分区、DLQ 重放与监控、限流与缓存（Redis 接入）；容器化部署与配置校验启动 fail-fast。
5. **产品化**：前端页面、会话管理、引用跳转原文/分片、反馈与审计。

## 11. 相关文档

- 接口契约：[`docs/api.md`](api.md)（Day 1–Day 4 全量接口、错误码、SSE 协议、权限矩阵、curl 示例）
- 评测报告：[`docs/evaluation-report.md`](evaluation-report.md)（真实模型验证与 cjk→IK 分词器 A/B 的方法、数据、限制与复现）与 [`docs/day5-report.md`](day5-report.md)（Day 5 固定 60 题检索/回答评测、集成测试与 CI）
- 数据模型：[`docs/data-model.md`](data-model.md)（表结构、字段、索引；**以该文档为准**）
- 每日报告：[`docs/day1-report.md`](day1-report.md)、[`docs/day2-report.md`](day2-report.md)、[`docs/day3-report.md`](day3-report.md)、[`docs/day4-report.md`](day4-report.md)、[`docs/day5-report.md`](day5-report.md)
- 学习与展示：[`docs/learning-guide.md`](learning-guide.md)、[`docs/backend-fundamentals.md`](backend-fundamentals.md)、[`docs/resume-project.md`](resume-project.md)
- 项目入口：[`README.md`](../README.md)（快速开始、配置、验收结果与边界）

> 维护约定：`docs/api.md` 与 `docs/architecture.md` 是接口与架构的唯一权威来源；学习/展示类文档如与二者冲突，以二者为准。本文中的测试/验收数字随每次验收更新，最近核对时间 2026-12-30（Day 5 提交 `ccb2e3a` / `e0cc302`）。
