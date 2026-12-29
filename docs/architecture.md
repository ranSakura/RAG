# 架构与设计说明（Day 1）

> 本文记录 RAG 知识库后端当前**已经实现**的架构与设计，以及 Day 2 起的明确规划。凡未实现的模块都标注为“计划中”，不能当作现状引用。  
> 最后更新：2026-12-29（Day 1 完成时）。

## 1. 项目定位

`rag-knowledge-base` 是一个面向求职展示、同时用于系统学习 RAG 工程的 Java 后端项目。它不是 RAGFlow / LightRAG 的二次封装，而是用 Java 自研一条可解释、可验证的轻量 RAG 链路，用来练习以下能力：

- 后端工程化：REST、认证授权、统一异常、参数校验、Flyway、测试、文档；
- 文档工程：可靠异步入库、任务状态机、失败重试与补偿、幂等；
- 检索工程：切块、Embedding、BM25 + 向量检索、RRF/重排、权限过滤、评测；
- LLM 应用：Prompt、引用、拒答、SSE 流式、多轮会话、成本与延迟；
- 证据意识：每个结论有测试、验收或数据证据；不把规划包装成已实现。

RAGFlow（Apache-2.0）与 LightRAG（MIT）只作为设计参考和对照：前者偏平台级文档理解与引用体验，后者偏图谱化检索研究。本项目 v1 不复制其代码，也不覆盖 OCR、复杂版面、GraphRAG、Agent、模型微调等方向。

## 2. 目标架构与当前范围

### 2.1 目标链路（v1 规划）

```text
客户端
  │  HTTP / SSE
  ▼
TraceIdFilter → Spring Security(JWT) → Spring MVC
  │
  ▼
Controller → Service ─────────────► FileStorage（本地磁盘；Day 1 已实现）
               │
               ├─► MySQL（元数据：用户、知识库、文档、任务、切块、会话、消息、检索日志）
               │
               ├─► RabbitMQ（文档入库任务，Day 2 计划）
               │      └─ 消费者：解析 → 切块 → Embedding → 写 chunk/ES → 更新状态
               │
               ├─► Elasticsearch（BM25 + dense_vector，Day 3 计划）
               │
               └─► LLM / Embedding / Rerank（OpenAI-compatible 接口，Day 2+ 计划）
```

### 2.2 当前实现（Day 1）

```text
客户端
  │
  ▼
TraceIdFilter → Spring Security → Spring MVC
  │
  ├─► AuthController → AuthService → UserMapper ──► MySQL
  ├─► KnowledgeBaseController → KnowledgeBaseService → KB/Document Mapper → MySQL
  └─► DocumentController → DocumentService
                              ├─► LocalFileStorage → ./data/files
                              └─► Document/IngestTask Mapper → MySQL（同一事务，状态 PENDING）
```

当前**只有 MySQL 和本地磁盘被业务代码实际使用**。Redis、RabbitMQ、Elasticsearch 已在 Compose 中启动，但 Day 1 没有业务读写。Swagger/Knife4j、Actuator、统一异常与 traceId 已接入。

### 2.3 七天里程碑

| 阶段 | 内容 | 当前状态 |
|---|---|---|
| Day 1 | 骨架、基础设施、8 张表、JWT、知识库 CRUD、上传、任务 PENDING、异常、API 文档、测试与验收 | 已完成 |
| Day 2 | RabbitMQ 异步入库、解析、切块、Embedding、写 MySQL chunk 与 ES、重试/补偿/恢复 | 计划中 |
| Day 3 | ES 索引初始化、BM25 + kNN + RRF 检索、权限过滤、可选 Rerank、检索 API | 计划中 |
| Day 4 | 会话/消息、检索增强、非流式 + SSE、引用校验、拒答、多轮历史 | 计划中 |
| Day 5 | 评测集、评测脚本、VECTOR/HYBRID(/RERANK) 指标与评测报告 | 计划中 |
| Day 6 | 限流、trace 传播、恢复/清理测试、CI、工程加固文档 | 计划中 |
| Day 7 | 学习/面试文档、最终验收、v1.0.0 交付 | 计划中 |

## 3. 代码模块与职责（Day 1）

包根：`io.github.ransakura.rag`。

| 模块 | 关键类 | 职责 |
|---|---|---|
| 启动与配置 | `RagApplication`、`config/` | `@SpringBootApplication`、`@ConfigurationPropertiesScan`；Security、MyBatis-Plus、OpenAPI、自动填充 |
| 认证 | `auth/` | 注册、登录、JWT、`AuthUserDetailsService`、`JwtAuthenticationFilter`、当前用户 |
| 知识库 | `kb/` | KB 的增删改查、分页、`PRIVATE/PUBLIC` 可见性、所有者判断 |
| 文档 | `document/` | 上传校验、本地文件存储、文档/任务落库、文档查询 |
| 入库任务 | `ingest/` | `kb_ingest_task` 实体/枚举/Mapper；Day 1 只创建 `PENDING` 任务，**没有消费者** |
| 公共 | `common/` | `Result`、`PageResult`、`ErrorCode`、`BizException`、`GlobalExceptionHandler`、`TraceIdFilter`、`TimeUtils`、`SecurityResponseWriter` |

分层调用固定为 `Controller → Service → Mapper`，Controller 不直接调用 Mapper。所有需要登录的 Controller 显式从 `@AuthenticationPrincipal AuthUser` 取当前用户；Controller 层再做一次 `null` 检查（4010），避免绕过安全链直接调用 Service 时出现空指针。

## 4. 关键流程

### 4.1 启动与数据库迁移

1. Spring Boot 3.2.5 启动，激活 `application.yml`。
2. `application.yml` 通过 `spring.config.import: optional:file:./.env[.properties]` 读取**当前工作目录**下的 `.env`（因此必须在仓库根目录启动）。
3. Hikari 连接 MySQL（本地验证为 3307 端口、库 `rag_kb`）。
4. Flyway 校验并应用 `classpath:db/migration/V1__init.sql`，创建 8 张业务表与 `flyway_schema_history`。
5. `MybatisPlusConfig` 注册分页插件；`MybatisMetaObjectHandler` 在插入/更新时填充 `createdAt`、`updatedAt`（`TimeUtils.now()`，固定 `Asia/Shanghai`）。
6. 安全链装配 `JwtAuthenticationFilter`，最后 Tomcat 在 8080 端口启动。

> 首次启动时验证：应用启动约 19.848s，Flyway V1 成功应用，`/actuator/health` 返回 `UP`。

### 4.2 注册、登录与 JWT

- 密码使用 `BCryptPasswordEncoder` 加密存储，注册时用户名必须在 `kb_user` 唯一。
- 登录时 Spring Security `AuthenticationManager` 通过 `AuthUserDetailsService` 校验用户名/密码/状态；成功后由 `JwtService` 生成 HS256 JWT。
- JWT Claims：`sub` 为用户名、`uid` 为用户 id、`iat`、`exp`（默认 24 小时）；签名密钥 `security.jwt.secret` 从环境变量读取，`JwtService` 构造时校验至少 32 字节，不足会启动失败。
- `JwtAuthenticationFilter` 从 `Authorization: Bearer <token>` 提取用户名，再通过 `AuthUserDetailsService` **按用户名重新查询数据库**，构造 `AuthUser` 放入 `SecurityContext`。这样禁用用户/删除用户后旧 token 不能继续使用；代价是认证请求多一次数据库查询。无效 token 只清空上下文、不直接写响应，公开接口不会被坏 token 误拦，受保护资源由入口点按 4010 返回。
- 注册/登录不需要 token；`/api/v1/auth/me` 需要。JWT 缺失、失效、用户不存在时，过滤链交给统一 `AuthenticationEntryPoint` 返回 HTTP 200 + `code=4010`；无权限返回 4030。

### 4.3 知识库权限与操作

- 所有 KB 操作都需要登录。
- 可读规则：`owner_id == 当前用户`，或 `visibility == PUBLIC`。对 `PRIVATE` KB 的非所有者，读写都按"不存在"（4040）处理，避免暴露资源是否存在。
- 可写规则：只有所有者。
- `list` 返回当前用户自己的 KB 与所有 `PUBLIC` KB，按 `created_at DESC, id DESC` 稳定排序；`documentCount` 只统计非 `DELETED` 文档。
- `PATCH` 只接受 `name`、`description`、`visibility` 三个字段；字段全空返回 4001；通过 `LambdaUpdateWrapper` 只 `set` 非空字段，避免把请求未传的字段覆盖为 null。`visibility` 缺省 `PRIVATE` 的值在创建时由 Service 填充。
- 删除前统计该 KB 下仍存在的文档；只要存在任何非 `DELETED` 文档就拒绝并返回 4090。删除只删 `kb_knowledge_base` 中的记录。Day 1 没有实现文档删除，所以实际上删除知识库几乎总会被拒绝；这是有意的最小安全边界。

### 4.4 文档上传（Day 1 核心）

```text
POST multipart file
  │
  ▼
Security(JWT) → DocumentController.upload(kbId, file)
  │
  ▼
DocumentService.upload(kbId, userId, file)  @Transactional
  ├─ 查询 KB + 校验所有者        （非所有者：4040 / 4030）
  ├─ 校验空文件、大小、文件名、扩展名
  ├─ 读取字节并算 SHA-256
  ├─ LocalFileStorage.store()    → ./data/files/{kbId}/{uuid}.{ext}
  ├─ INSERT kb_document          （PENDING, retry_count=0, chunk_count=0）
  ├─ INSERT kb_ingest_task       （PENDING, attempt=0, max_attempts=3）
  └─ 任一步失败 → 事务回滚 + 删除已写入的文件
  │
  ▼
返回 DocumentUploadResponse{documentId, taskId, fileName, status=PENDING}
```

关键点：

1. 文件保存与数据库写入不是一个事务，采用"先写文件，再写库，库失败清文件"的补偿策略；不能保证进程在两步之间崩溃时的绝对原子性（Day 1 已知限制）。
2. 存储名由服务端生成（`UUID + 小写扩展名`），原始文件名只用于展示；扩展名白名单只有 `pdf/docx/md/txt`。
3. 上传大小限制既在 Spring multipart 配置（20 MB/请求上限 21 MB）拦截，也在 Service 层校验，超过 20 MB 返回 6001。
4. Day 1 只完成"入库任务落库"，不会自动解析或索引；消费者、消息发送属于 Day 2。
5. 写入后返回的状态一定是 `PENDING`；`PARSING/CHUNKING/EMBEDDING/INDEXING/READY/FAILED/DELETING/DELETED` 已在枚举和表字段中预留，Day 1 不产生这些值（`DELETED` 在列表过滤中使用，但删除流程未实现）。

### 4.5 统一响应、异常与追踪

- 所有 API 返回 `Result<T>`（`code/message/data/traceId`）；业务错误不依赖 HTTP 状态码，统一 HTTP 200，由 `ErrorCode` 表达。
- `GlobalExceptionHandler` 映射：`BizException`、`MethodArgumentNotValidException`/`BindException`/`ConstraintViolationException`（首个字段错误文案，4001）、JSON 解析错误（4001）、类型不匹配/缺参/请求方法不支持/Content-Type 不支持（4001）、缺 multipart 字段（4001）、上传过大/Multipart 解析失败（6001）、无静态资源（4040）、数据库唯一约束等完整性冲突（4090）、兜底异常（5000，记录完整堆栈）。
- `TraceIdFilter` 先于安全链执行：请求头 `X-Trace-Id` 需匹配 `[A-Za-z0-9_-]{8,64}`，否则生成 32 位十六进制 UUID；写入 MDC 与响应头，`finally` 中清理，避免线程池串 traceId。
- 日志 pattern 增加 `%X{traceId}`；当前 traceId 只在 HTTP 线程中传播，**尚未跨 RabbitMQ 消费者/异步线程/定时任务**（Day 6 计划）。

### 4.6 安全配置

- 无状态（`SessionCreationPolicy.STATELESS`），关闭 CSRF、httpBasic、formLogin、logout；`OPTIONS /**` 放行。
- 公开路径：`/api/v1/auth/register`、`/api/v1/auth/login`、`/actuator/health`、`/actuator/info`、OpenAPI/Swagger/Knife4j 静态资源、`/favicon.ico`。
- 其余全部要求认证。`JwtAuthenticationFilter` 在 `UsernamePasswordAuthenticationFilter` 前执行。
- 安全错误由 `SecurityResponseWriter` 写 HTTP 200 JSON（4010/4030），与业务错误约定一致。
- 角色：当前普通用户只有 `ROLE_USER`，没有管理员角色、RBAC、团队空间或租户隔离；如果需要，应在后续明确迭代，不混入 Day 1 的范围。

## 5. 数据模型

8 张表由 Flyway 一次建立（详见 [data-model.md](data-model.md)）：

- `kb_user`、`kb_knowledge_base`、`kb_document`、`kb_ingest_task` 在 Day 1 有实际写入；
- `kb_chunk`、`kb_chat_session`、`kb_chat_message`、`kb_retrieval_log` 为 Day 2–5 预留，当前不写入；
- 所有表无物理外键（应用层校验，便于后续拆分/迁移）；主键 `BIGINT AUTO_INCREMENT`；时间使用 `DATETIME(6)`；
- `kb_document.file_sha256` 已保存（未来可用于去重/审计），Day 1 未做去重判定；
- 文档状态和任务状态用 `VARCHAR` 存枚举名，映射到 Java enum；不使用 MySQL `ENUM`。

## 6. 设计取舍

| 决策 | 理由 | 代价/边界 |
|---|---|---|
| HTTP 200 + 业务 code | 前端/测试统一处理，SSE 与 JSON 风格一致 | 不符合纯 REST；网关/监控不能只看 HTTP 状态码 |
| JWT 无状态 + 每请求查库 | 支持禁用用户立即生效，简单可解释 | 每次请求一次 DB 查询；无 refresh token、登出黑名单 |
| 文件先落盘再写库 | 实现简单，便于本地开发 | 非分布式事务，崩溃窗口依赖清理任务兜底 |
| 无物理外键 | 后续分区/分库更方便，也便于测试造数 | 数据完整性依赖应用层/测试约束 |
| 预留 8 张表 | 减少后续频繁改表，状态枚举可提前统一 | 部分表空置，需在文档中说明未使用 |
| 不使用 RAGFlow/LightRAG 代码 | 项目需体现自研与可解释性 | 功能覆盖远少于平台产品；只学习其思想 |
| MyBatis-Plus 自动填充 | 减少手动维护时间戳错误 | 特殊批量 SQL 仍需显式写时间 |

## 7. 测试与验证（Day 1）

- **单元测试**：26 个，覆盖 JWT 签发/解析/过期、JWT 过滤器、AuthService（注册/重复/登录失败/success/me）、KnowledgeBaseService（CRUD/权限/删除限制）、DocumentService（上传校验/任务落库/失败清理）、LocalFileStorage（路径/哈希/非法路径），全部通过。测试使用纯 Mockito（无 Spring 容器），`src/test/resources/mockito-extensions/org.mockito.plugins.MockMaker` 指定 `mock-maker-subclass` 以兼容 Byte Buddy 的 self-attach 限制。
- **端到端验收**：`scripts/day1-acceptance-test.py` 对运行中的服务发起真实 HTTP 请求，读取 `.env` 做 MySQL 行校验，26 项全部通过。
- **启动验证**：Flyway V1 应用成功；8 张业务表及 `flyway_schema_history` 存在；Actuator health 为 UP。
- **详细记录**：见 [day1-report.md](day1-report.md)。

## 8. Day 2+ 规划架构（尚未实现）

以下内容来自 `rag-system-plan.md`，用于说明后续方向；**当前代码没有这些实现**。

### 8.1 异步入库状态机（Day 2）

```text
上传成功（PENDING 任务）
  → 发布 RabbitMQ 消息（publisher confirm）
  → 消费者 CAS 认领任务（attempt、状态、并发保护）
  → 解析（Tika / PDFBox）→ 切块（600/80）→ 批量 Embedding
  → 写 kb_chunk（唯一 document_id+chunk_index）与 ES 文档
  → 成功：文档 READY、任务 SUCCESS、chunk_count 更新
  → 失败：有限重试、状态 FAILED/回退，必要时重投/DLQ
  → 定时恢复：扫描卡住的 PROCESSING 任务
```

设计上要求：任务处理幂等（重复消息不重复 chunk）、状态 CAS 防并发、消费者手工 ACK、失败分类、重试上限、任务可恢复；消息只传 documentId/kbId 等轻量字段，不传文件内容。

### 8.2 检索、对话与评测（Day 3–5）

- Elasticsearch 8 作为检索引擎，同一索引同时存 `content`（中文分词 BM25）与 `content_embedding`（dense_vector, cosine）；Day 3 初始化索引/映射，索引别名/重建策略后续完善。
- `VECTOR`、`HYBRID`（BM25 + kNN，RRF 融合）与可选 `RERANK`；过滤知识库/文档状态，只检索 READY 文档的 chunk。
- 对话：保存会话与消息；检索→Prompt→LLM；无足够上下文时固定拒答；解析并校验引用，SSE 事件为 `delta/citations/done/error`；记录 token、延迟、模型。
- 评测：50–100 题、20–30 份语料；指标 Hit@5、Recall@5、MRR、引用准确率/覆盖率、拒答正确率、答案正确性、P95 延迟与成本；报告写入 `docs/evaluation-report.md`，没有实测的数据不得编造。
- 模型接入：`ChatClient`、`EmbeddingClient`、`RerankClient` 抽象 + Mock/OpenAI-compatible 实现；API Key 只从环境变量读取。测试不能依赖真实 LLM。

### 8.3 可靠性/工程化后续（Day 5–6）

- Outbox/本地消息表、自动对账与 Redis key 丢失安全重建只作为扩展方向讨论，不混入 Day 1 已实现范围；
- traceId 传播到 RabbitMQ 消息/消费者/定时任务，接入 Micrometer/Prometheus、结构化日志；
- Testcontainers 集成测试、GitHub Actions、README/学习文档/简历文档随实现更新。

## 9. 已知边界（Day 1）

- 文档上传后没有任何解析、切片、Embedding、索引或检索；`PENDING` 任务没有消费者。
- 上传只按扩展名/大小/文件名校验，不做内容魔数、病毒扫描、OCR。
- 没有文档删除/重索引/物理删除 API；知识库删除因存在文档而被拒绝（4090）。
- Redis/RabbitMQ/Elasticsearch 只有容器，没有业务读写；pom 中 Redis/AMQP 依赖尚未被使用。
- 单实例本地磁盘存储；不支持对象存储、多副本、跨节点共享。
- 安全只有 JWT 无状态认证，没有 refresh token、登出黑名单、权限角色/团队/租户。
- 没有限流、没有 Prometheus 指标、没有 MQ 消费者链路恢复，traceId 不跨线程/MQ。
- 本地验收会留下测试数据；没有清理脚本。

## 10. 相关文档

- [README](../README.md)：启动、命令、环境、验证记录
- [API 文档](api.md)：Day 1 接口契约与示例
- [数据模型](data-model.md)：表结构、枚举、索引与后续规划
- [Day 1 验收报告](day1-report.md)：验收结果、问题与修复、证据
- [学习手册](learning-guide.md)：给自己看的 Day 1 详细笔记与后续学习地图
- [后端基础](backend-fundamentals.md)：基础知识与项目回扣
- [简历项目素材](resume-project.md)：当前可写与不能写的内容
