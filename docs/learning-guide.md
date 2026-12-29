# RAG 知识库项目学习手册（Day 2）

> 这份文档是"给自己看的版本"：不只记录做了什么，更记录为什么这样做、代码从哪里看、哪里容易出错、后面怎么接上 RAG。  
> 配套：[README](../README.md)、[架构说明](architecture.md)、[接口文档](api.md)、[数据模型](data-model.md)、[Day 1 验收报告](day1-report.md)、[Day 2 验收报告](day2-report.md)、[后端基础](backend-fundamentals.md)、[简历素材](resume-project.md)。  
> 当前版本：`0.2.0 / day2`；Day 2 代码提交 `15ea9bb`（Day 1 代码基线 `6bbf720`）。  
> 当前进度：**Day 1（工程底座、认证、知识库、上传与任务落库）和 Day 2（异步入库、解析、切块、Embedding、写 MySQL chunk 与 ES 索引、失败恢复、重索引、删除）已完成并验收；Day 3 起的检索、对话、评测尚未实现**。  
> 验收口径：全量单测 46 个全过（11 个测试类）；Day 2 验收脚本 35 项通过 / 0 失败；Day 1 验收脚本已改为异步断言，HTTP-only 24 项通过，完整模式的 DB/文件校验受本机 Docker named pipe 权限限制。**Day 2 没有用真实 Embedding API Key 联调，默认走 Mock。** 文中凡出现"Day 3+ / 计划 / 后续"都只是规划，不要当成现状。

## 目录

1. 先看全景：目标、七天路线、为什么选 RAG
2. RAG 最小知识地图：概念与 Day 2 后走到了哪一步
3. 环境与启动：目录、配置坑点、启动顺序
4. Day 1 功能流程逐条拆解（认证、知识库、上传、事务、traceId）
5. 测试与验收：46 个单测、Day 1 / Day 2 验收脚本
6. Day 2 异步入库链路（已实现）：调用链、组件、状态机、失败恢复、重索引、删除、解析/切块/Embedding、ES、面试问答
7. Day 3+ 规划与难点：检索、对话、评测、加固
8. 模块地图
9. 推荐读代码顺序
10. 自测题（Day 1 基础 + Day 2 异步链路）
11. 常见误区与边界
12. 下一步学习提示
13. 相关文档

## 1. 先看全景

目标不是"做一个能聊天的页面"，而是做一个可以拿到后端面试里讲 10 分钟、并且每一句话都能落到代码和证据的项目。因此这个项目重点练五件事：

1. **后端工程底座**：Spring Boot + Security + JWT + MySQL + Flyway + 统一异常/参数校验/接口文档/测试。
2. **文档处理流水线**：上传、任务落库、MQ 异步消费、解析、切块、Embedding、索引、状态机、重试与补偿。
3. **检索**：Elasticsearch 8 的 BM25 与向量 kNN，RRF 融合，可选 Rerank，权限过滤，离线评测。
4. **LLM 应用闭环**：检索→Prompt→流式回答→引用校验→拒答→多轮会话→用量/延迟记录。
5. **可靠性与证据**：幂等、失败边界、任务恢复、验收脚本、单元测试、压测/评测报告、文档。

到 Day 2 结束：第 1 项已落地，第 2 项的主体（上传 → MQ → 解析/切块/Embedding → 写 MySQL 与 ES → 状态回写、恢复、重索引、删除）已落地；第 3～4 项仍是规划，第 5 项已有单测、两份验收脚本和恢复测试，但还没有评测集、压测、CI 与全链路追踪。

### 1.1 七天路线

| 天 | 要解决的问题 | 产出/验收 | 现状 |
|---|---|---|---|
| Day 1 | 工程骨架、基础设施、认证、知识库、文档上传与任务入库 | Day 1 基线 6 个测试类（Day 2 后全量 46 个）；认证/知识库/上传/任务落库；Day 1 验收脚本（Day 2 后已改为异步断言：HTTP 24 项 + 完整模式 DB/文件检查）；接口/架构/学习文档 | ✅ 已完成（`6bbf720`） |
| Day 2 | 异步解析、切块、Embedding、写 ES、任务状态机、失败恢复、重索引与删除 | RabbitMQ 消费链路、PDF/DOCX/MD/TXT 解析、切块、Embedding Provider（Mock + OpenAI 兼容）、ES `kb_chunks` 索引写入、恢复调度；全量 11 个测试类 46 单测；Day 2 验收 35 项通过 / 0 失败 | ✅ 已完成（`15ea9bb`） |
| Day 3 | BM25 + kNN + RRF 混合检索、权限过滤、Rerank、检索 API | 检索服务、检索单测、检索验收；复用 Day 2 写入的 `kb_chunks`（`content` 用 cjk、`contentEmbedding` 用 cosine） | 🚧 计划中（当前只有索引写入，没有查询 API） |
| Day 4 | 会话、检索增强、流式 SSE、引用与拒答、多轮 | Chat API、SSE、引用校验、消息落库 | 🚧 计划中 |
| Day 5 | 评测集与评测脚本、指标、报告 | 固定问题集、VECTOR/HYBRID(/RERANK) 对比、评测报告 | 🚧 计划中 |
| Day 6 | 可靠性加固、trace 传播、限流、CI、工程文档 | DLQ 重放/监控、ES 与 DB 对账、孤儿文件清理、trace 补全、CI、文档定稿 | 🚧 计划中（Day 2 已有基础恢复调度，但不等于 Day 6 的加固） |
| Day 7 | 学习/面试文档、最终验收、tag | learning、resume、面试问答、v1.0.0 | 🚧 计划中 |

### 1.2 为什么选 RAG 而不是再做一个"高并发写"项目

上一个项目（秒杀系统）重点在写路径的一致性、库存和 MQ。RAG 项目把重点转向：

- **读路径的质量**：检索准不准、引用是否可追溯、评测有没有数据；
- **长任务状态机**：一条文档从上传到可检索的异步链路；
- **系统边界和诚实的能力声明**：RAG 不是"接个模型就完事"，检索、权限、失败边界、成本都影响结果。

这也是后端 + AI 应用岗位常见的交叉能力。RAGFlow / LightRAG 只作为参考，不作为项目主体。

到 Day 2 结束，第二个重点已经从"设计"变成代码：上传请求只负责落库并尽快返回，耗时的解析/切块/Embedding/索引放进 RabbitMQ 消费者，靠任务状态机、CAS 认领、恢复调度、人工重索引来兜底。第一个重点（读路径质量）还没开始，检索质量不能拿 Day 2 的验收数字来证明。

## 2. RAG 最小知识地图（先建立框架，后面逐日填充）

RAG（Retrieval-Augmented Generation）的基本问题："模型不知道我的文档，所以先从文档里找出相关片段，再让模型基于这些片段回答。"

```text
离线阶段（入库）：
文档 → 解析 → 清洗/切块 → Embedding（向量化）→ 存索引（BM25 倒排 + 向量）

在线阶段（查询）：
用户问题 → 查询改写（可选）→ 检索候选（BM25 / 向量 / 混合）→ Rerank（可选）
       → 组装上下文 + Prompt → LLM 生成 → 引用 / 拒答 → 流式返回
```

- **Chunk**：切块。太小丢上下文，太大检索不准、费用高；本项目默认 600 字符 / 80 overlap，按解析块分别切，边界优先找标点/换行/空白（实现见 6.7）。`tokenCount` 只是估算值，不是模型真实 tokenizer。
- **Embedding**：把文本映射成向量；相似度常用余弦相似度。模型、维度、归一化方式必须匹配索引 mapping。本项目 Mock Provider 输出 1024 维、L2 归一化；OpenAI 兼容 Provider 已写好但**没有用真实 Key 联调**。
- **BM25**：基于词的倒排检索，擅长精确术语、编号；中文需要合适分词器。ES 的 `content` 字段已使用 `cjk` analyzer，但还没有查询 API。
- **向量检索（kNN）**：擅长语义相近但词面不同的表达。ES 已写入 `contentEmbedding`（dense_vector，1024 维，cosine），但还没有 kNN 查询。
- **混合检索（Hybrid）**：同时取两路候选，用 RRF 等方式合并；RRF 的直觉是"两路都靠前的片段优先"。Day 3 规划。
- **Rerank**：对少量候选做更精细的交叉编码打分，可选但增加延迟/成本。Day 3 规划。
- **引用**：回答中的 `[1]` 之类必须能对应到实际返回的 chunk；无效引用不能被模型伪造。Day 4 规划。
- **拒答**：没有检索到足够证据时明确说"资料中没有找到"比胡编更重要。Day 4 规划。
- **评测**：不能只凭主观"看起来不错"；要有固定问题集、标注、指标与可比实验。Day 5 规划。

到 Day 2 结束，**离线阶段**的"解析 → 切块 → Embedding → 写 MySQL chunk 与 ES 索引"已经可以跑通；**在线阶段**（检索、Rerank、Prompt、LLM、引用、拒答、评测）还没有实现。面试中可以说"实现了异步文档入库与索引写入"，不能说"实现了 RAG 问答"。

## 3. Day 1 环境与启动

### 3.1 目录

```text
RAG/
├── pom.xml                      # 0.2.0；AMQP、Tika、PDFBox、Spring RestClient（另有 ES 官方 rest-client 依赖未使用）等
├── docker-compose.yml
├── .env.example
├── src/main/java/io/github/ransakura/rag/
│   ├── RagApplication.java
│   ├── auth/        # JWT 认证
│   ├── kb/          # 知识库
│   ├── document/    # 文档上传与本地存储、解析、切块、chunk 查询
│   ├── ingest/      # 入库任务、MQ 发布/消费、处理器、生命周期、恢复调度
│   ├── embedding/   # Embedding Provider（Mock / OpenAI 兼容）
│   ├── search/      # ES 索引器 EsChunkIndexer（当前只写不查）
│   ├── common/      # 公共返回/异常/追踪
│   └── config/      # Security / MyBatis-Plus / OpenAPI / 自动填充
├── src/main/resources/
│   ├── application.yml
│   └── db/migration/V1__init.sql、V2__ingest_publish_attempts.sql
├── src/test/java...
├── scripts/day1-acceptance-test.py、day2-acceptance-test.py
└── docs/
```

### 3.2 配置的"坑点"

1. `application.yml` 使用 `spring.config.import: optional:file:./.env[.properties]`，所以**必须在仓库根目录启动**；否则 `.env` 读不到，`JWT_SECRET` 等变量会缺失；`JwtService` 构造时会因为密钥不足 32 字节而失败。
2. `.env` 被 `.gitignore` 忽略，仓库只保留 `.env.example`。
3. 本地验证端口：MySQL 3307、Rabbit 管理台 15673；默认端口被同机另一项目占用。`.env.example` 仍是标准端口 3306/15672，不要把本机端口硬编码进代码。
4. Compose 的四个服务：mysql、redis、rabbitmq、elasticsearch。**Day 2 业务实际连接 MySQL、RabbitMQ、Elasticsearch；Redis 仍只是随环境启动，业务代码没有使用**。验收前要求全部 healthy，因为后续阶段会继续使用。
5. **Docker 命令在沙箱里可能报 named pipe 权限错误**；执行 `docker`、`git push` 等外部操作需要相应的权限。PowerShell 会把原生命令写到 stderr 的进度信息当成 `NativeCommandError`，因此不能仅凭退出码 1 判断 Compose 失败，要看 `docker compose ps`。
6. Day 2 新增配置都有默认值：`EMBEDDING_PROVIDER=mock`（不配 Key 也能跑通入库，但向量没有语义）、`CHUNK_SIZE=600`、`CHUNK_OVERLAP=80`、`ES_INDEX=kb_chunks`、`ES_URL=http://127.0.0.1:9200`。真实 OpenAI 兼容 Provider 必须同时配置 `EMBEDDING_BASE_URL` / `EMBEDDING_API_KEY` / `EMBEDDING_MODEL`，缺一个就会以 `type=config` 失败且不重试。
7. 列表以 `.env.example` 为准；本机端口由 `.env` 覆盖，代码里不写死。改 `EMBEDDING_DIM` 之前先想清楚：ES mapping 的 `dense_vector.dims` 是在首次建索引时按当时配置生成的，已有索引不会自动改 mapping。

### 3.3 启动顺序

```text
docker compose up -d
  → MySQL / Redis / RabbitMQ / Elasticsearch（全部 healthy）
  → Spring Boot 启动
      → 读取 .env
      → 连接 MySQL（rag_kb）
      → Flyway 应用 V1__init.sql、V2__ingest_publish_attempts.sql
      → MyBatis-Plus 装配
      → RabbitMQ 声明 rag.ingest.exchange / rag.ingest.queue / DLX / DLQ，启动消费者（prefetch=4）
      → Security 过滤链装配 JwtAuthenticationFilter
      → 恢复调度器（每 60 秒扫描一次）
      → Tomcat 8080
  → 首次成功入库时按需创建 ES 索引 kb_chunks（ensureIndex）
```

各 Bean 的初始化先后由 Spring 决定，上图只表达依赖关系；验收前先确认 `docker compose ps` 全部 healthy、应用 `/actuator/health` 为 UP。Day 2 验收脚本不直接连 MySQL，ES/RabbitMQ 检查走 HTTP（见 5.3）。

## 4. Day 1 功能流程逐条拆解

> Day 2 没有改动注册、登录、JWT、知识库和上传校验的主体逻辑；本节保留 Day 1 的读法，只在涉及 Day 2 行为的地方补充说明。

### 4.1 注册：看似最简单的接口，包含哪些后端知识

```text
POST /api/v1/auth/register
  → RegisterRequest 校验（@NotBlank/@Size/@Pattern）
  → AuthService.register
       trim username
       查询用户名是否已存在 → 存在返回 4090
       BCrypt 加密密码
       INSERT kb_user
       数据库唯一约束并发兜底（DuplicateKeyException → 4090）
       → UserView（不含密码）
```

值得注意：

- **为什么用 BCrypt 而不是 SHA-256？** 密码存储需要慢哈希 + 随机盐，抗彩虹表和暴力破解；BCrypt 自带盐，适合密码。SHA-256 适合文件完整性（本项目的 `file_sha256`），不适合存密码。
- **校验在哪里做？** 语法/长度等简单规则在 DTO 注解；业务唯一性、trim 后判断在 Service。不要只依赖数据库异常给用户报错。
- **为什么预查后还要 catch DuplicateKeyException？** 预查和插入之间有并发窗口，最终一致性靠数据库唯一索引兜底。
- **事务**：注册方法带 `@Transactional(rollbackFor = Exception.class)`；当前只有一条插入，事务意义不大，但保持统一。

### 4.2 登录与 JWT

```text
POST /api/v1/auth/login
  → AuthenticationManager.authenticate(UsernamePasswordAuthenticationToken)
       → AuthUserDetailsService.loadUserByUsername()
       → 校验 BCrypt 密码、用户状态（isEnabled）
  → 查询用户（拿 id/状态）
  → JwtService.generateToken(userId, username)
        sub=username, uid=userId, iat, exp(默认 24h), HS256
  → AuthResponse{token, UserView}
```

- **BCrypt 的校验不在 Controller 里**，而是在 Spring Security 的认证流程里；失败统一转成 BizException(4010)，不暴露"用户名不存在"或"密码错误"的差异。
- **JWT 不是加密**：payload 只是 Base64URL，可被读取；不能放密码、密钥或敏感数据。它的安全性来自签名防篡改。
- **无状态**：服务端不保存 session，适合 API；代价是不能简单"退出即失效"（除非做黑名单/短有效期/refresh token）。项目当前没有 refresh token/登出黑名单。
- **为什么每个请求重新查用户？** 这样用户被禁用后旧 token 立刻不可用，而不是等 24 小时过期。代价是一次额外的数据库查询。这是"安全语义 vs 性能"的取舍。
- **密钥要求**：`JwtService` 构造时检查 `security.jwt.secret` 的 UTF-8 字节数 >= 32；否则启动失败。HS256 的密钥不要写在仓库里。

### 4.3 请求如何被认证：Spring Security 过滤链

```text
请求
 → TraceIdFilter（最高优先级）
 → SecurityFilterChain
      → JwtAuthenticationFilter（在 UsernamePasswordAuthenticationFilter 之前）
      → 路径是否公开 / 是否需要认证
      → 认证失败：AuthenticationEntryPoint → HTTP 200 + 4010
      → 已认证但无权限：AccessDeniedHandler → HTTP 200 + 4030
 → DispatcherServlet → Controller
```

`JwtAuthenticationFilter` 的行为：

1. 取 `Authorization`，不区分大小写匹配 `Bearer `，且当前 SecurityContext 没有认证；
2. `JwtService.extractUsername(token)` 取 `sub`；
3. `userDetailsService.loadUserByUsername(username)` 查数据库；
4. 用户启用则构造 `UsernamePasswordAuthenticationToken` 放入 `SecurityContextHolder`；
5. token 无效/用户不存在 → 清空上下文，**不直接写响应**，继续 filter chain；
6. 公开接口即使带坏 token 也不被误拦；受保护接口由入口点返回 4010。

这就是为什么 `JwtService.generateToken` 里虽然放了 `uid` claim，但过滤器实际是用 `sub=username` 查用户——权限以数据库当前状态为准，而不是 token 里的 id 或角色。

### 4.4 知识库：权限如何设计

三个角色关系：

| 场景 | 读 | 写（改/删/上传） |
|---|---|---|
| 所有者 | ✅ | ✅ |
| 其他登录用户 + PUBLIC | ✅ | ❌（4030） |
| 其他登录用户 + PRIVATE | ❌（4040） | ❌（4040） |

为什么 PRIVATE 非所有者返回 4040 而不是 4030？避免泄露"这个 id 存在但你没权限"——对外看起来和不存在一样。

`KnowledgeBaseService.requireReadable/requireOwned` 每次查库后判断，不信任请求体里的 ownerId。`PATCH` 用：

```java
LambdaUpdateWrapper<KnowledgeBase> update = Wrappers.<KnowledgeBase>lambdaUpdate()
        .eq(KnowledgeBase::getId, kbId);
if (request.name() != null) update.set(KnowledgeBase::getName, normalizeName(request.name()));
...
```

只 `set` 非空字段，避免把旧的库存/状态字段误覆盖（参考上一个项目的教训：复杂实体更新应使用白名单 SQL）。`description=null` 在当前接口表示"不修改"，没有实现清空描述。

`documentCount` 只统计 `status != DELETED`；删除知识库时若有任何这样的文档就返回 4090。Day 2 补上了文档删除 API 后，可以先把文档删到 `DELETED` 再删知识库；处于 `DELETING` 的文档仍计入，知识库仍删不掉。

Day 2 的文档接口同样以数据库里的 `kbId` 和资源归属为准：`GET /documents/{id}/chunks`、`POST /documents/{id}/reindex`、`DELETE /documents/{id}` 都先 `requireOwned(document.kbId, userId)`；PRIVATE 非所有者 4040，PUBLIC 非所有者写操作 4030。非所有者访问私有文档的 chunks 返回 4040，是 Day 2 验收里的明确一项。

### 4.5 文档上传：Day 1 最值得读的流程（Day 2 已接上异步发布）

```text
DocumentController.upload(kbId, MultipartFile file)
  → DocumentService.upload
      @Transactional
      ├─ requireOwned(kbId, userId)      // PRIVATE 非所有者 4040；PUBLIC 非所有者 4030
      ├─ file == null || empty           → 4001
      ├─ file.size > 20MB                → 6001
      ├─ 清洗文件名（仅 basename）        → 超 255 字符 4001
      ├─ 扩展名小写并白名单校验           → 非 pdf/docx/md/txt 6001
      ├─ LocalFileStorage.store()
      │    storageKey = kbId/UUID.ext
      │    计算 SHA-256；路径必须在 baseDir 内
      │    IOException → 6002
      ├─ documentMapper.insert()（PENDING/0/0） + ingestTaskMapper.insert()（PENDING/0/3/publish_attempts=0）
      ├─ ingestTaskDispatcher.publishAfterCommit(task, TraceContext.currentTraceId())
      │    只注册 afterCommit 回调；事务提交后才真正发送 MQ 消息
      └─ catch RuntimeException → fileStorage.delete(storageKey) 后抛出
  → 事务提交 → afterCommit 发送 IngestMessage{taskId, documentId, kbId, attempt, traceId}
  → DocumentUploadResponse{documentId, taskId, fileName, status=PENDING}
```

关键点：

- **为什么不直接用原文件名当磁盘路径？** 原文件名可含 `../`、`:`、中文/空格、超长、重复；必须服务端生成存储名。`LocalFileStorage.resolveInsideBase` 用 `normalize()` + `startsWith(baseDir)` 阻止路径穿越。
- **为什么要 SHA-256？** 后续可用于去重/审计/幂等；当前只计算并保存，没有去重。注意：`reindex` 不会重新计算 `file_sha256`，所以替换磁盘文件后这个字段仍是旧值。
- **文件保存 + DB 不是同一事务**：先写文件再写库；DB 失败用 `catch` 删除文件。若进程在两者之间崩溃，理论上有孤儿文件；当前不解决，未来可用清理任务扫描。**不要在面试中说这是分布式事务**。
- **为什么文档和任务要在同一个事务里插入？** 避免出现"文档存在但任务不存在"的半成品。事务内两次插入若任一失败会回滚，随后补偿删文件。
- **为什么消息要等事务提交后再发？** 如果事务内发消息，消费者可能在提交前就认领任务、读不到未提交的文档/任务，或者事务最终回滚但消息已经投递。`afterCommit` 保证"消息可见时数据已提交"；代价是提交后发送失败不会回滚上传，文档保持 `PENDING`，交给恢复调度补发。
- **发送失败会怎样？** `IngestMessagePublisher.publish` 最多等 5 秒 publisher confirm，并检查 `mandatory` 退回回调；确认超时、nack、被退回或抛异常时返回 `false`，不把异常抛给上传。`afterCommit` 中只记录 error 日志；上传仍返回 `PENDING`。恢复调度会重发（见 6.5），最多 `max_attempts=3` 次 `publish_attempts`。
- **上传成功 ≠ 入库成功**：接口只保证文件已落盘、文档和任务已落库、消息已尝试发布。必须轮询 `GET /documents/{id}` 或 `GET /documents/{id}/chunks`，看到 `READY` 且有 chunk 才算入库完成；失败是 `FAILED`。
- **为什么任务初始 attempt=0、max_attempts=3？** 消费者 CAS 认领时 `attempt+1`，达到上限不再认领；`publish_attempts` 是恢复调度重新发布消息的次数，初始 0，两者语义不同（见 6.4）。
- **大小限制为什么有两层？** 外层 Spring multipart 在请求解析阶段拦截超大请求（单文件 20MB、单请求 21MB）；Service 的 20MB 校验是业务边界，防止配置被放宽或调用方绕过。

### 4.6 统一响应、异常与 traceId

`Result<T>` 是 record：`(code, message, data, traceId)`。`Result.success()` 的 data 为 null；`Result.fail(ErrorCode)` 带枚举里的 message。`traceId` 来自 `TraceContext.currentTraceId()`（MDC）。

`GlobalExceptionHandler` 用 `@RestControllerAdvice` 把异常转换为 `Result`：

| 异常 | code | 说明 |
|---|---|---|
| `BizException` | 自带 ErrorCode | 业务规则 |
| `MethodArgumentNotValidException` / `BindException` / `ConstraintViolationException` | 4001 | 取第一条字段错误 message |
| 请求体格式/类型/missing part/方法/MediaType | 4001 | 统一友好提示 |
| `MaxUploadSizeExceededException` / `MultipartException` | 6001 | 文件上传边界 |
| `DataIntegrityViolationException` | 4090 | 唯一约束冲突等 |
| 其他 Exception | 5000 | 记录堆栈，不外泄细节 |

`TraceIdFilter` 使用 `OncePerRequestFilter`、最高优先级；从 `X-Trace-Id` 取值或生成 UUID，写 MDC/响应头，finally 清理。日志 pattern 中使用 `%X{traceId}`。

Day 2 把 traceId 带进了异步链路：上传线程把 `TraceContext.currentTraceId()` 放进 `IngestMessage`，消费者从消息里取出写入 MDC，消费/处理日志与上传请求可以用同一个 traceId 串起来；afterCommit 发送时也会临时设置 MDC。恢复调度重发的消息 traceId 是 `recovery-{taskId}`，不是原始上传请求的 traceId。**边界**：没有 OpenTelemetry span，恢复重发与最初上传请求无法自动关联，DLQ 中消息的 traceId 只在消息体内；这不是完整的全链路追踪，Day 6 再补。

### 4.7 数据库迁移与自动填充

- 不使用 `spring.jpa.hibernate.ddl-auto=update`：本项目用 Flyway 管理 schema，可审计、可回放、环境一致。
- `V1__init.sql` 一次建 8 张表（详见 [data-model.md](data-model.md)），后续所有改动只能追加 `V2__...sql`。
- Day 2 唯一的迁移是 `V2__ingest_publish_attempts.sql`：给 `kb_ingest_task` 加 `publish_attempts INT NOT NULL DEFAULT 0`；`attempt` / `max_attempts` 在 V1 里已经存在。不要修改已应用的 V1。
- 当前读写 5 张表：`kb_user`、`kb_knowledge_base`、`kb_document`、`kb_ingest_task`、`kb_chunk`；会话、消息、检索日志 3 张表仍为空（Day 4/5 才用）。ES 索引不是 MySQL 表。
- `MybatisMetaObjectHandler` 的 insertFill 写入 `createdAt/updatedAt`；updateFill 用 `setFieldValByName` 无条件更新 `updatedAt`，避免"先查实体再改某字段，结果更新时间不刷新"的问题。
- 时区：应用固定 `Asia/Shanghai`；`TimeUtils` 负责 `LocalDateTime ↔ OffsetDateTime`；数据库用 `DATETIME(6)` 保存微秒。恢复调度的超时判断用它比较 `updated_at` / `started_at`。

## 5. 测试与验收

### 5.1 单元测试清单（11 个测试类、46 个用例）

| 测试类 | 用例数 | 核心断言 |
|---|---:|---|
| `JwtServiceTest` | 3 | 生成→解析；短密钥构造失败；过期 token 失败 |
| `JwtAuthenticationFilterTest` | 3 | 合法 token 设置认证；无效 token 清空；非 Bearer 不认证 |
| `AuthServiceTest` | 6 | 注册写 BCrypt/ACTIVE；重复用户名 4090；登录成功/密码错误/禁用用户；me |
| `KnowledgeBaseServiceTest` | 6 | 默认 PRIVATE；PATCH 白名单；空更新 4001；删除空库/有文档拒绝；权限边界 |
| `DocumentServiceTest` | 7（Day 1 为 5） | 上传成功双表落库并发布消息；DB 异常删文件；扩展名/空文件/空白文件名拒绝；reindex 准备新任务并发布；删除清理 ES/chunk/任务/文件 |
| `LocalFileStorageTest` | 3 | 生成 key 与 SHA-256 正确；baseDir 异常；客户端文件名/扩展名清洗 |
| `TextChunkerTest` | 4 | 无边界时 overlap 生效；优先句末标点切；保留 sectionPath/pageNo；中英文 token 估算 |
| `DocumentParserTest` | 4 | Markdown 标题路径且忽略 fenced code 里的标题；PDF 逐页带 pageNo；BOM 先剥离再匹配标题；TXT 去 BOM |
| `EmbeddingServiceTest` | 3 | 可重试失败后重试并返回确定性向量；重试预算耗尽抛错；默认使用 Mock Provider |
| `IngestProcessorTest` | 3 | claim 失败时忽略重复消息；完整流水线成功；流水线异常时清理并标记失败 |
| `IngestRecoverySchedulerTest` | 4 | PENDING 超时重发并 touch；publish_attempts 耗尽标失败；卡住 PROCESSING 重置并重发；attempt 耗尽标失败 |

合计 46 个测试、0 失败/0 错误/0 跳过（`mvnw test`，BUILD SUCCESS）。Day 2 新增 5 个测试类（`DocumentParserTest`、`TextChunkerTest`、`EmbeddingServiceTest`、`IngestProcessorTest`、`IngestRecoverySchedulerTest`），`DocumentServiceTest` 从 5 个用例增加到 7 个。

单元测试不启动 Spring 容器，Service 的依赖用 Mockito mock；真实事务、MyBatis SQL、HTTP 安全链、RabbitMQ/ES 真实交互交给验收脚本。Mock 测试验证的是"编排/分支/调用顺序/状态写入"，不能替代真实中间件验证；反过来，验收脚本也不覆盖所有异常分支。

### 5.2 Mockito 的坑

首次运行出现 20 个初始化错误：`Could not initialize plugin: interface org.mockito.plugins.MockMaker` / "Could not self-attach to current VM using external process"。原因是 Mockito 默认的 inline mock maker 在 Windows/JDK 17 上 self-attach 失败。解决：新增测试资源：

```text
src/test/resources/mockito-extensions/org.mockito.plugins.MockMaker
内容：mock-maker-subclass
```

这不是业务代码 bug，但值得记录：测试依赖/运行环境也会影响构建；在 CI 中同样需要验证。

### 5.3 验收脚本（Day 1 与 Day 2 分开看）

**Day 1 脚本 `scripts/day1-acceptance-test.py`** 用 Python 标准库 `urllib` 直接发 HTTP，不依赖 Postman/curl 脚本；自动读 `.env`，完整模式用 `docker compose exec mysql` 校验数据库行和文件系统。

- Day 2 把上传改成异步后，Day 1 脚本改为"上传后轮询文档状态直到 READY/FAILED"，并断言新任务字段（`publish_attempts` 等）。
- 当前本机运行口径：**HTTP-only 模式 24/24 通过**（`--skip-db-check`）；完整模式中的 MySQL/文件检查因沙箱里 `docker compose exec` 的 named pipe 权限限制未通过，所以**不能写成"Day 1 完整验收全部通过"**。这是环境权限问题，不代表业务断言失败，但也不能把它说成已验证。
- [Day 1 验收报告](day1-report.md) 记录的是 Day 1 当时的 26 项验收，是**历史证据**；Day 2 改造后脚本改为异步断言（轮询 + 新任务字段），当前口径以本节为准。
- 覆盖范围：health、OpenAPI；注册/重复注册/错密码/登录/me/未登录 4010；知识库默认 PRIVATE、读/写权限、改 PUBLIC 后可读、非所有者写 4030；上传成功、PENDING、列表/详情、另一用户读 PUBLIC 文档；有文档删 KB 4090、非法扩展名 6001、空文件 4001；数据库双表状态、attempt/max_attempts、磁盘文件存在（完整模式）。
- 脚本支持 `--skip-db-check`、`--base-url`；测试数据会保留在本地库，没有清理脚本。

**Day 2 脚本 `scripts/day2-acceptance-test.py`** 是本轮新增的端到端验收：只用 Python 标准库，ES 与 RabbitMQ 检查走 HTTP（ES 9200、RabbitMQ 管理 API），不依赖 `docker` 命令；应用需先启动。最终结果：**35 项通过 / 0 失败**，覆盖：

- **BOM Markdown 全链路**：上传带 BOM 的 Markdown → 轮询到 `READY` → `GET /documents/{id}/chunks` 列表数 = `chunkCount` = 3 → 标题路径为 `秒杀系统 > 一致性与补偿` → ES 中 3 篇文档且 `content` 字段 analyzer 为 `cjk` → 中文内容正确。
- **PDF**：上传 PDF → `READY`，chunk 的 `pageNo=1`。
- **纯空白 Markdown**：上传后进入 `FAILED`，错误信息为 `文档入库失败: 未能从文档中提取文本`；DB 零 chunk、ES 零文档。
- **替换存储文件后 reindex**：把磁盘文件替换成新内容 → `POST reindex` → 重新 `READY`，读的是新文件内容。
- **重复消息幂等**：同一入库消息重复投递，不产生重复 chunk/ES 文档，状态不回退。
- **READY 状态 reindex**：重复 reindex 不产生重复 chunk/ES 文档。
- **删除 READY PDF**：`DELETE` 后 API 查文档 4040；ES 与 DB 的 chunk/任务清理；磁盘文件删除。
- **权限**：非所有者访问私有文档 chunks 返回 4040。

这 35 项证明的是"上传→异步消费→解析/切块/Mock Embedding→MySQL/ES 写入→状态回写→恢复/重索引/删除/权限"的链路和边界；**不证明检索质量、语义相关性、真实模型调用或 LLM 回答质量**——这些还没实现。脚本的 ES 检查还验证了 cjk analyzer 与映射确实生效。

**测试策略怎么讲**：纯函数/编排逻辑用 JUnit + Mockito；状态机与失败路径用单测固定；真实 HTTP、RabbitMQ、ES、MySQL、磁盘用验收脚本验证；检索/回答质量留到 Day 5 评测集。三层各自能证明什么、不能证明什么，要能说清楚。完整证据、问题与修复记录、已知限制见 [Day 2 验收报告](day2-report.md)。

## 6. Day 2 异步入库链路（已实现）

这一节是 Day 2 的主体：一条文档从上传到 `READY` 的完整路径、每个组件负责什么、失败/恢复/重试/重索引/删除怎么走、以及面试会被追问的边界。

### 6.1 从上传到 READY 的端到端调用链

```text
① 上传（同步，HTTP 线程）
POST /api/v1/knowledge-bases/{kbId}/documents
  → DocumentController.upload
  → DocumentService.upload（@Transactional）
       requireOwned(kbId, userId)
       校验空、20MB、文件名、扩展名（pdf/docx/md/txt）
       LocalFileStorage.store() → storageKey + SHA-256
       INSERT kb_document（PENDING, chunk_count=0, retry_count=0）
       INSERT kb_ingest_task（PENDING, attempt=0, max_attempts=3, publish_attempts=0）
       注册 afterCommit 回调：IngestTaskDispatcher.publishAfterCommit(task, traceId)
  → 事务提交
  → afterCommit（事务已提交，文件/DB 都可见）
       IngestMessagePublisher.publish(IngestMessage{taskId, documentId, kbId, attempt, traceId})
       ├─ publisher confirm ack 且未被退回 → true
       └─ 确认超时（默认 5s）/ nack / 被退回 / 异常 → false（记日志，不抛回上传）
  → 返回 DocumentUploadResponse{documentId, taskId, fileName, status=PENDING}

② 消费（异步，RabbitMQ 监听线程）
rag.ingest.queue → IngestMessageConsumer.onMessage
  → 取消息 traceId 写入 MDC（结束时恢复）
  → IngestProcessor.process(message)
       claim(taskId)
         UPDATE kb_ingest_task SET status='PROCESSING', attempt=attempt+1, started_at=now
         WHERE id=? AND status='PENDING' AND attempt < max_attempts
       ├─ 影响 0 行 → 记录"重复或非 PENDING 消息"，直接 return
       └─ 影响 1 行 → 读取任务与文档
              markStage(PARSING)  → 读存储文件 → DocumentParser.parse
              markStage(CHUNKING) → TextChunker.chunk
              markStage(EMBEDDING)→ EmbeddingService.embedAll
              markStage(INDEXING) → ChunkStoreService.replaceChunks（DB 删旧插新）
                                    → EsChunkIndexer.deleteByDocument
                                    → EsChunkIndexer.indexChunks（bulk, refresh=true）
              IngestLifecycleService.completeSuccess（同一事务）
                   文档 READY + chunk_count + indexed_at（retry_count=attempt）
                   任务 SUCCESS + finished_at
       └─ 任意异常（解析/切块/Embedding/DB/ES 异常）
             → cleanupIndex（ES delete_by_document；失败仅 warn）
             → IngestLifecycleService.markFailed（同一事务）
                  任务 FAILED + error_message
                  文档 FAILED + error_message + retry_count=attempt
                  删除该文档在 kb_chunk 的行
```

几个读代码时容易忽略的点：

- **`claim` 在处理器最前面**，不是消费者里；所以"重复消息忽略"是处理器用数据库 CAS 做的，不是靠消息去重表。
- **消息里的 `attempt` 只用于日志**；认领时真正判断/递增的是数据库里的 `attempt`。不要以为消息带 attempt 就能跳过 CAS。
- **文档状态在 `completeSuccess` 之前已经被推进到 `READY` 之外的各种中间态**（`PARSING`/`CHUNKING`/`EMBEDDING`/`INDEXING`），任务状态一直是 `PROCESSING`；任务状态管并发，文档状态主要给调用方/排障看。
- **ES 先删后写**：`deleteByDocument` 再 `indexChunks`，保证重索引/重放不会留下旧版本 chunk；两步不是原子操作，中间有短暂窗口。
- **异常处理在处理器内部完成**：`IngestProcessor` 捕获异常后 `markFailed`，监听方法正常返回，所以业务失败不会触发 RabbitMQ 的 requeue/DLQ（详见 6.3）。

### 6.2 组件职责表

| 组件 | 职责 | 关键行为 / 边界 |
|---|---|---|
| `DocumentService` | 上传、重索引、删除、列表/详情/chunks 查询 | 上传/重索引/删除带事务；上传与重索引在事务提交后发消息；删除时 ES 删除发生在 DB 事务内（见 6.6） |
| `LocalFileStorage` | 本地文件保存、读取、删除 | 服务端生成 `kbId/UUID.ext`；路径限制在 baseDir 内；流式 SHA-256；`delete` 失败只 warn |
| `IngestTaskDispatcher` | 决定"何时发消息" | 有事务时注册 `afterCommit`；无事务时立即发；`afterCommit` 中发送失败只记 error，不抛回业务；维护 MDC traceId |
| `IngestMessagePublisher` | RabbitTemplate 发送 + 确认 | `CorrelationData` 等 publisher confirm（默认 5s）、`mandatory` + returns callback；失败返回 `false`，不向上抛 |
| Rabbit 配置类 | 声明拓扑与转换器 | `rag.ingest.exchange`、`rag.ingest.queue`、DLX、DLQ、JSON converter |
| `IngestMessageConsumer` | 监听 `rag.ingest.queue` | 从消息取 traceId 写 MDC，调用处理器，结束恢复；不负责写业务状态 |
| `IngestProcessor` | 入库编排 | claim→读文件→解析→切块→嵌入→写 DB/ES→成功/失败；非事务编排；阶段状态更新与失败清理 |
| `IngestLifecycleService` | 状态收尾事务 | `completeSuccess`：任务 SUCCESS + 文档 READY + chunkCount/indexedAt；`markFailed`：任务/文档 FAILED + 错误信息（截断 1000）+ 删除 DB chunk |
| `IngestRecoveryScheduler` | 定时补偿 | 每 60s；PENDING 超时重发、达到 `publish_attempts` 上限标失败；PROCESSING 卡住重置/标失败；每批 50 |
| `DocumentParser` | 解析 | PDF 逐页（pageNo）、DOCX 全文（Tika）、Markdown 标题路径、TXT；空文本/仅空白报 6002 |
| `TextChunker` | 切块 | 600 字符 / 80 overlap；按解析块分别切；边界优先标点/换行/空白；tokenCount 估算 |
| `EmbeddingService` + Provider | 向量化 | 批量 16；Mock（确定性、1024 维、L2 归一化）；OpenAI 兼容 `/embeddings`；仅对 408/429/5xx/网络重试 |
| `ChunkStoreService` | MySQL chunk 读写 | `replaceChunks` 在事务内先删后插；`deleteByDocument` |
| `EsChunkIndexer` | ES 索引写入 | 首次写入建 `kb_chunks`；`delete_by_document` + `_bulk?refresh=true`；UTF-8 字节；汇总最多 3 条 ES 错误 |
| `IngestMessage` | 消息体 | `{taskId, documentId, kbId, attempt, traceId}`，JSON 序列化 |

### 6.3 RabbitMQ 拓扑、确认与 DLQ 的真实边界

**拓扑**

| 名称 | 值 | 作用 |
|---|---|---|
| 业务 exchange | `rag.ingest.exchange` | 接收入库消息 |
| 业务 queue | `rag.ingest.queue` | 消费者监听；绑定 routing key `rag.ingest` |
| 死信 exchange（DLX） | `rag.ingest.dlx.exchange` | 业务队列拒绝/过期等死信转发目标 |
| 死信 queue（DLQ） | `rag.ingest.dlq` | 存放无法正常消费/转换的消息；dead routing key `rag.ingest.dead` |
| 转换器 | JSON | `IngestMessage` 与 JSON 互转 |
| 监听容器 | `prefetch=4`，默认 AUTO ack，`default-requeue-rejected=false` | 每条消息处理完自动 ack；被拒绝的消息不重新入队 |

消息路径：

```text
publisher → rag.ingest.exchange --rag.ingest--> rag.ingest.queue → consumer
                                                  │ 拒绝且 requeue=false / 其他死信条件
                                                  ▼
                                      rag.ingest.dlx.exchange --rag.ingest.dead--> rag.ingest.dlq
```

**publisher confirm 解决什么、不解决什么**

- 发送后通过 `CorrelationData` 等 broker 确认（默认最长 5 秒）；`mandatory=true` + returns callback 用来发现"exchange 收了但路由不到队列"的消息。确认超时、nack、被退回、异常都返回 `false`。
- 它解决的是"我有没有把消息可靠交给 broker"；**不解决**"消费者有没有成功处理"。
- 发送发生在事务提交之后。发送失败不会回滚上传：文档/任务已经提交，状态保持 `PENDING`；`afterCommit` 只打 error 日志，恢复调度负责补发（6.5）。
- 发送成功但消费者处理失败，也不是靠 confirm 发现，而是靠消费者落 `FAILED` 状态。
- 没有 Outbox / 本地消息表：**极端情况下"事务已提交、进程立刻崩溃、afterCommit 还没执行"**，消息不会发出；恢复调度在 60 秒后按 PENDING 扫描补发。这是本项目当前对"DB 与 MQ 一致性"的答案，不是生产级事务消息方案。

**为什么业务失败不进 DLQ**

- 监听容器是 Spring Boot 默认的 AUTO ack：监听方法正常返回后 ack。
- `IngestProcessor.process` 在内部 try/catch 所有异常（包括解析失败、空文本、DB/ES 异常），catch 里 `markFailed` 后**正常返回**；`IngestMessageConsumer` 只负责 MDC 和调用，所以业务失败消息会被 ack，而 DB 里任务/文档是 `FAILED`。
- **DLQ 主要接收无法正常消费/转换的消息**，例如消息体不是合法 JSON、监听器内部在处理器 try 之外抛出的异常等；`default-requeue-rejected=false` 让它被拒绝后不回到原队列，而是走 DLX 到 DLQ。不要笼统地说"处理失败会进 DLQ"。
- 当前**没有 DLQ 重放控制台/自动重放消费者**，也没有 DLQ 监控告警和针对 DLQ 的专门验收；DLQ 是兜底通道，不是自动重试机制。
- 当前**没有**消费者 auto retry/backoff、没有手动 ack、没有基于消息 attempt 的延迟重试队列。失败后的重新处理靠人工/脚本 `POST reindex`。

**"至少一次"与幂等**

- 发布侧：confirm 成功 + afterCommit；若 broker 已收但确认丢失/恢复调度误判，可能重复发送。消费侧：AUTO ack 在处理完成后，消费者崩溃会重投未 ack 的消息。所以整体是 **at-least-once** 语义，不是 exactly-once。
- 重复消息由 `claim` 的 CAS 挡住：只有 `PENDING` 且 `attempt<max_attempts` 的任务能被认领；成功后状态是 `SUCCESS`，再投递会被忽略；正在处理中是 `PROCESSING`，重复投递也会被忽略。注意这带来一个细节：**若消费者在处理中崩溃，未 ack 的消息重投时 `claim` 同样返回 0**（任务仍是 `PROCESSING`），真正把它救回来的是 600 秒后的恢复调度，而不是这条重投消息。
- 幂等不只靠消息层：`replaceChunks` 先删后插、`kb_chunk` 唯一键 `(document_id, chunk_index)`、ES 先 `delete_by_document` 再按确定性 `_id`（`{documentId}:{chunkIndex}`）bulk 写入、状态条件 UPDATE，共同保证重复执行不产生重复数据/状态回退。

### 6.4 任务状态机、CAS 与幂等

**任务状态（`kb_ingest_task`）**

```text
PENDING ──claim(CAS, attempt+1)──▶ PROCESSING ──completeSuccess──▶ SUCCESS
   │                                    │
   │                                    ├─ 处理异常 / 超时且 attempt≥max ──▶ FAILED
   │                                    └─ 超时且 attempt<max ──reset──▶ PENDING（保留 attempt）
   ├─ 恢复重发达到 publish_attempts 上限 ──▶ FAILED
   └─ 文档已删除/不存在 ──▶ FAILED
```

**文档状态（`kb_document`）**

```text
PENDING → PARSING → CHUNKING → EMBEDDING → INDEXING → READY
   │          │          │           │           │
   └──────────┴──────────┴───────────┴───────────┴─ 任意异常 ─▶ FAILED
READY / FAILED ──reindex（清字段、删旧 chunk、建新任务）──▶ PENDING
PENDING / READY / FAILED ──DELETE──▶ DELETING ──▶ DELETED
```

- 文档的中间状态由处理器在对应步骤**开始前**更新：读文件/解析前 `PARSING`，切块前 `CHUNKING`，嵌入前 `EMBEDDING`，写库/索引前 `INDEXING`；最后 `completeSuccess` 一次事务写 `READY` + `chunkCount` + `indexedAt`，任务 `SUCCESS`。
- 更新文档阶段用条件 UPDATE：`WHERE status NOT IN ('DELETING','DELETED')`；影响行数不是 1 就抛 `CONFLICT` 并走失败清理，防止正在删除的文档被入库流程改回中间态。
- 任务状态负责互斥和恢复，文档状态负责对外展示与操作前置条件；两者不是同一个状态机字段，不要混着讲。

**关键 CAS 语句（都在 Mapper 的 SQL 里）**

| 动作 | 条件（WHERE） | 效果 / 失败含义 |
|---|---|---|
| `claim` | `id=? AND status='PENDING' AND attempt<max_attempts` | `status=PROCESSING, attempt+1, started_at=now`；0 行=重复/过期/已达上限 |
| `markSuccess` | `id=? AND status='PROCESSING'` | 任务 SUCCESS；0 行说明状态已被改 |
| `markFailed` | `id=? AND status IN ('PENDING','PROCESSING')` | 任务 FAILED；不会把已 SUCCESS 的任务改回 FAILED |
| `resetStaleProcessing` | `status='PROCESSING' AND attempt<max_attempts` | 回到 PENDING，清 `started_at`，保留 `attempt` |
| `failPending` | `id=? AND status='PENDING'` | 文档已删/不存在时，直接 FAILED |
| `incrementPublishAttempts` | `id=? AND status='PENDING'` | `publish_attempts+1`；恢复重发前先占位 |
| `prepareReindex` | `status IN ('READY','FAILED')` | 置 PENDING，清 `chunk_count/retry_count/indexed_at/error_message` |
| `markDeleting` | `status IN ('PENDING','READY','FAILED')` | 置 DELETING；中间态/已删返回 0 |
| `markDeleted` | `status='DELETING'` | 置 DELETED |
| `updateStage` | `id=? AND status NOT IN ('DELETING','DELETED')` | 推进中间态；0 行=文档正在/已经被删 |
| `markReady` | `status NOT IN ('DELETING','DELETED')` | 写 READY、chunkCount、retryCount、indexedAt、清错误 |
| 文档 `markFailed` | `status NOT IN ('DELETING','DELETED')` | 写 FAILED、retryCount、errorMessage |

**为什么用 CAS 而不是"先查再改"**：两个消费者/恢复任务可能同时看到同一条 PENDING 任务；"先查状态再 UPDATE"之间有窗口，会重复处理。CAS 把判断和修改放进同一条 UPDATE，由数据库行锁保证原子性，用影响行数判断谁抢到。注意 CAS 不是"无锁"——UPDATE 本身会加行锁，只是锁的持有时间被压到一条语句内，避免了应用层的长临界区。

**attempt 与 publish_attempts 的区别（Day 2 最容易讲混）**

| 字段 | 含义 | 何时 +1 | 上限 | 达到上限后 |
|---|---|---|---|---|
| `attempt` | **处理认领**次数 | 消费者 `claim` 时 | `max_attempts=3` | 不能再被 claim；卡住恢复时直接失败 |
| `publish_attempts` | **恢复调度重发**消息次数 | 恢复调度对超时 PENDING 任务重发前 | `max_attempts=3` | 任务/文档标记 FAILED |

- `attempt` 在 V1 就存在；`publish_attempts` 是 Day 2 的 `V2__ingest_publish_attempts.sql` 唯一新增列（默认 0）。
- 文档的 `retry_count` 在成功/失败收尾时被写成当前 `attempt`；`reindex` 会清 0，新任务重新从 0 开始。
- `max_attempts` 被两个计数器共用为上限，但"处理次数"和"补发次数"是两条独立维度；不要用"重试 3 次"笼统概括。

### 6.5 失败、恢复、重试与重索引

**处理失败时的动作（`IngestProcessor` 的 catch）**

```text
任意异常
  → reason = "文档入库失败: " + 异常 message（message 为空用类名）
  → cleanupIndex(documentId)：ES delete_by_document；失败只 warn（可能残留 ES 数据，属于已知边界）
  → IngestLifecycleService.markFailed（事务）：
       任务 FAILED + error_message + finished_at
       文档 FAILED + error_message + retry_count=attempt
       删除 kb_chunk 中该文档的行
  → 若 markFailed 自身抛异常：只记 error 日志；任务可能停在 PROCESSING，之后由恢复调度（600s）兜底
```

- 典型错误信息：`文档入库失败: 未能从文档中提取文本`（纯空白 Markdown 验收项）；`文档入库失败: 文档切块结果为空`；ES 写入失败等也是同一前缀。`error_message` 入库前截断到 1000 字符。
- **失败后不会自动重试**：处理器把消息正常消费掉，任务/文档置 `FAILED`，不会自动重新入队。用户或验收脚本调用 `POST /api/v1/documents/{documentId}/reindex` 触发新任务重试。
- **Embedding 组件内部的自动重试**是另一回事：只对 408/429/5xx/网络错误重试，最多 2 次、退避 300ms；配置缺失（缺 base-url/api-key/model）的 `type=config` 错误不重试；解析失败、空文本、切块为空等业务错误不重试。重试仍在同一次消息处理内进行，不涉及任务状态机。
- `cleanupIndex` 只清 ES，不负责 DB；DB 的 chunk 清理由 `markFailed` 事务完成。若 ES 清理失败，可能出现 DB 已 FAILED/无 chunk、ES 仍有旧文档的窗口；当前没有对账任务（Day 6 议题）。

**恢复调度（`IngestRecoveryScheduler`，每 60 秒，`app.ingest.recovery-interval-ms`）**

| 场景 | 判定条件 | 动作 | 结果 |
|---|---|---|---|
| 消息没发出去/没被消费 | `status='PENDING' AND updated_at < now-60s`，批 50 | 文档不存在/已删 → 任务/文档 FAILED；`publish_attempts >= max_attempts` → FAILED；否则先 CAS `publish_attempts+1`，再重发消息（traceId=`recovery-{taskId}`），发布成功 `touch` | 任务保持 PENDING 等待消费；达到补发上限则失败 |
| 消费者崩溃/卡住 | `status='PROCESSING' AND started_at < now-600s`，批 50 | 先判断 `attempt >= max_attempts`：是 → 任务/文档 FAILED（"入库任务处理超时且达到最大尝试次数"）；否 → `resetStaleProcessing` 回 PENDING（**保留 attempt**），随后若文档不存在/已删 → `failPending`（仅任务置 FAILED，不再改文档）；否则本轮立即重发（traceId=`recovery-{taskId}`），发布成功 `touch` | 下一轮/下一次投递重新 claim；若本次发布失败，任务留 PENDING（`updated_at` 已由重置刷新），60 秒后 PENDING 分支递增 `publish_attempts` 再补发 |

- 恢复调度兜底的是**消息丢失、发送失败、消费者宕机/卡住**，不是"业务处理失败自动重试"。
- 时间阈值：PENDING 等 60 秒（`publish-retry-delay-seconds`）；PROCESSING 等 600 秒（`processing-timeout-seconds`）。恢复周期 60 秒、批大小 50。正常处理远快于阈值；长文档若处理超过 600 秒会被误判为卡住，这是当前阈值下的边界风险（可通过配置调大）。
- 恢复重发同样走 `IngestMessagePublisher`（confirm 超时 5 秒）；`publishNow` 的返回值决定是否 `touch`。
- 恢复重发不会重置 `publish_attempts`；`reindex` 新建任务时新任务从 0 开始。

**重索引（`POST /api/v1/documents/{documentId}/reindex`）**

```text
DocumentController.reindex → DocumentService.reindex（@Transactional）
  → requireDocument(documentId, false)   // 不存在/DELETED → 4040；DELETING → 4090
  → requireOwned(document.kbId, userId)  // PRIVATE 非所有者 4040；PUBLIC 非所有者 4030
  → DocumentMapper.prepareReindex         // 仅 READY/FAILED 可进入；否则 4090
        status=PENDING, error_message=NULL, chunk_count=0, retry_count=0, indexed_at=NULL
  → ChunkStoreService.deleteByDocument    // 删旧 kb_chunk 行
  → 新建任务（PENDING, attempt=0, max_attempts=3, publish_attempts=0）
  → publishAfterCommit（提交后发布）
  → 返回 DocumentUploadResponse{status=PENDING}
```

- 允许状态只有 `READY` 与 `FAILED`；`PENDING`/中间态不能 reindex（返回 4090），`DELETING`/`DELETED` 也不能（4090/4040）。非所有者按知识库可见性规则返回 4040 或 4030。
- **会读当前磁盘文件**：reindex 不重新上传文件，处理器读 `storage_key` 指向的文件；验收里"替换存储文件后 reindex"能读到新内容，就是因为没有缓存旧文本。注意 `file_sha256` / `file_size` 不会更新（当前不重算文件元数据），这是已知边界。
- 旧 ES 文档不在 reindex 事务里删除，而是在下一次消费时由 `deleteByDocument` + bulk 覆盖；中间存在"DB 已删旧 chunk、ES 还有旧文档"的窗口。若新任务失败，ES 会被清理（至少尽力清理），文档为 `FAILED`。
- `READY` 状态重复 reindex 不会产生重复 chunk/ES 文档：`prepareReindex` 条件、`replaceChunks` 删旧插新、ES `_id` 确定性都保证了这一点（验收覆盖）。
- reindex 需要人工/脚本触发；没有"失败自动重跑"配置，也没有管理后台。

### 6.6 删除流程与跨存储一致性

```text
DELETE /api/v1/documents/{documentId}
  → DocumentService.delete（@Transactional）
       requireDocument(documentId, false)  // 不存在/DELETED → 4040；DELETING → 4090
       requireOwned(document.kbId, userId)
       markDeleting（仅 PENDING/READY/FAILED 可成功；中间态 4090）
       EsChunkIndexer.deleteByDocument        // ES 删除发生在 DB 事务内
       ChunkStoreService.deleteByDocument     // 删 kb_chunk
       IngestTaskMapper.deleteByDocument      // 删该文档全部任务
       markDeleted（DELETING → DELETED）
       deleteFileAfterCommit                  // 事务提交后删磁盘文件；失败只 warn
  → 返回成功
```

- 删除后：`GET /documents/{id}` 返回 4040；`GET /documents/{id}/chunks` 也返回 4040（`requireDocument` 对 `DELETED` 一律 4040）；ES 按 `documentId` 删除、DB chunk/任务清理（验收覆盖）；磁盘文件在提交后删除。
- **`DELETING` 是短暂的中间态**：`GET /documents/{id}` 用 `requireDocument(documentId, false)`，对 `DELETING` 返回 4090（"文档正在删除"）；`GET /documents/{id}/chunks` 用 `requireDocument(documentId, true)`，`DELETING` 仍可只读查询；文档列表只排除 `DELETED`，因此 `DELETING` 文档仍会出现在列表里（`status=DELETING`）。`DELETED` 对详情/chunks 都是 4040。
- **整体不是单个事务**：DB 的 `markDeleting`、chunk 删除、任务删除、`markDeleted` 在同一个 MySQL 事务里；但 ES 删除发生在该事务**内部**（如果 ES 删除抛异常，DB 事务会回滚，文档回到删除前状态，但 ES 可能已经删掉一部分/全部，出现"DB 还有、ES 没有"的不一致）；磁盘文件删除在 **afterCommit**，失败仅 warn，可能留下孤儿文件。当前没有跨存储的补偿/对账/重试，也没有 Outbox。
- 若删除与在途消费并发：处理器 `markStage` 的条件 UPDATE 会因 `DELETING` 影响 0 行而抛 `CONFLICT`，随后走失败清理并尝试 `markFailed`（`markFailed` 的文档 UPDATE 对 `DELETING`/`DELETED` 不生效，但任务可能被置 FAILED）；删除事务随后会删除任务/chunk。最终文档为 `DELETED`。这里依赖状态条件 UPDATE 而不是分布式锁；并发细节没有专门的验收覆盖，面试时不要把它说成"严格串行化"。
- 删除接口可重复调用：第一次后文档 `DELETED`，第二次返回 4040；`DELETING` 期间重试返回 4090（"文档正在删除"）。没有删除任务/清理孤儿文件的调度。

### 6.7 解析、切块与 Embedding

**解析（`DocumentParser`，支持 pdf/docx/md/txt）**

| 格式 | 实现 | 产出与边界 |
|---|---|---|
| PDF | PDFBox 逐页提取 | 保留页码 `pageNo`（从 1 开始）；不做 OCR，扫描件/纯图片 PDF 提取为空 → 6002；复杂表格/多栏只能按文本流提取，效果有限 |
| DOCX | Apache Tika 解析全文 | 不保留页信息/标题层级（`pageNo` 为空、无 sectionPath）；当前不做表格结构还原 |
| Markdown | 按标题层级生成标题路径 | `sectionPath` 形如 `秒杀系统 > 一致性与补偿`；忽略 fenced code 里的 `#` 标题；先剥离开头 BOM 再识别标题（验收项）；按标题分块交给切块器 |
| TXT | 读取全文去 BOM/清理 | 作为单个解析块交给切块器；无标题路径/页码 |

- 空文本或仅空白：抛 `DOCUMENT_PROCESS_FAILED`，消息 `未能从文档中提取文本`；处理器也检查 `blocks` 为空，错误消息一致，最终存成 `文档入库失败: 未能从文档中提取文本`。
- 文本清理：多余空行会收敛；BOM 在 Markdown/TXT 入口剥离。解析失败、不支持 OCR、没有病毒扫描/MIME 魔数校验，这些都要在面试里主动说明为当前边界。
- 解析是纯 CPU/内存操作，失败不会重试；非法/损坏 PDF 会抛异常并被统一落 `FAILED`，错误信息可能带底层异常文本。

**切块（`TextChunker`，默认 600 字符 / 80 overlap，`app.chunking`）**

- 对**每个解析块分别切块**，不会把不同标题/不同 PDF 页的内容混进同一个 chunk；`sectionPath`、`pageNo` 从解析块带到 chunk。
- 每块目标长度 600 字符；相邻块重叠 80 字符（overlap 最多取 `size/2`，防止 overlap ≥ size 死循环）。边界搜索在后半段（`start+size/2` 到硬结尾）倒序找标点/换行/分号（`。！？.!?;；\n`），找不到再找空白；尽量不截断英文单词；找不到合适边界才硬切。
- `tokenCount` 是估算值：CJK 字符（汉字/假名/谚文）约 1 字符 = 1 token，其他字符按 `ceil(字符数/4)`，空白不计，最小 1。它用于展示/元数据，不是模型真实 tokenizer，不能拿来精确算费用。
- 600/80 只是起点，不保证检索效果；PDF 页眉页脚、表格、跨页段落没有专门处理。切块质量对检索影响很大，但当前没有检索评测数据。

**Embedding（`EmbeddingService` + Provider 接口，配置前缀 `app.embedding`）**

- 批量默认 16；`EmbeddingService.embedAll` 按批调用 Provider；`max-retries=2`、`retry-backoff-ms=300`、`timeout-seconds=30`。
- **MockEmbeddingProvider**：用 SHA-256 派生确定性向量，1024 维、L2 归一化；同一文本得到同一向量，可配置 `mock-failure-count` 模拟失败（用于测试重试）。仅用于本地开发/测试/验收——**向量没有语义相似性**，不能拿它评估检索效果，也不能对外说"做了 Embedding 模型接入"。
- **OpenAiEmbeddingProvider**：调用 OpenAI 兼容 `/embeddings`，支持 base-url/api-key/model；缺配置抛 `type=config` 的 6003 且不重试；无真实 API Key 联调记录。
- 维度：默认 1024，必须与 ES `contentEmbedding` 的 `dims` 一致；修改 `EMBEDDING_DIM` 需要重建索引，否则写入的向量维度与 mapping 不匹配会被 ES 拒绝（最终文档 `FAILED`）。
- Day 2 **没有**调用检索/排序/生成模型，没有 token 成本统计、没有模型降级/多 Provider 路由，也没有 embedding 缓存。

### 6.8 ES 索引与写入

- 索引名 `kb_chunks`（`app.elasticsearch.index`）；用 Spring `RestClient` 直接调 ES REST API（本机 ES 8.11.4；pom 里另有 `elasticsearch-rest-client` 8.10.4 依赖但业务未使用，实际调用走 Spring `RestClient`）。首次写入时 `ensureIndex` 按需创建索引，`dynamic=false`。
- 映射：

| 字段 | 类型 / 参数 | 说明 |
|---|---|---|
| `chunkId` | `long` | MySQL `kb_chunk.id` |
| `kbId` | `long` | 知识库 id，后续检索按知识库过滤 |
| `documentId` | `long` | 文档 id，删除/重索引用 |
| `chunkIndex` | `integer` | 文档内序号，从 0 开始 |
| `documentName` | `text` + `cjk` analyzer | 文件展示名；中文分词检索可用 |
| `content` | `text` + `cjk` analyzer | chunk 正文；中文检索的核心字段 |
| `contentEmbedding` | `dense_vector`，`dims=1024`，`index=true`，`similarity=cosine` | 向量；维度必须与 Embedding 配置一致 |
| `sectionPath` | `keyword` | 标题路径，精确过滤/聚合；不参与分词 |
| `pageNo` | `integer` | PDF 页码 |
| `tokenCount` | `integer` | 估算 token |

> 注：当前代码的 mapping 与写入体里**没有** `createdAt` 字段（`EsChunkIndexer.buildMapping/buildChunkBody`）；`dynamic=false` 下即使写入多余字段也不会进索引。若 Day 3 需要按时间排序/过滤，要先改 mapping 并重建索引。

- 批量文档 `_id` 固定为 `{documentId}:{chunkIndex}`：重复写入同一 chunk 是覆盖而不是新增，这是幂等/重索引的基础之一。
- 写入流程：`ensureIndex` → `POST /{index}/_bulk?refresh=true`，请求体用 UTF-8 字节发送；响应里 `errors=true` 时汇总最多 3 条 `index.error` 并抛错；`refresh=true` 让写后立即可查（代价是刷新开销；当前数据量小，可接受）。此前修过中文 bulk 的 UTF-8 编码/截断问题，验收用 ES 中的中文内容与 cjk analyzer 做了确认。
- 删除/清旧：`POST /{index}/_delete_by_query?refresh=true&conflicts=proceed`，按 `documentId` 删除；`conflicts=proceed` 让版本冲突不阻塞删除。删除为按查询删除，不是单文档事务，失败时可能部分删除。
- 当前只做**索引写入/删除**，没有检索查询、没有别名/滚动重建、没有 ES 与 MySQL 的对账任务；`refresh=true` 与"写后即查"是当前简化选择。

### 6.9 关键配置（`application.yml`）

| 配置 | 默认值 | 说明 |
|---|---|---|
| `app.chunking.size` / `overlap` | 600 / 80 | `CHUNK_SIZE` / `CHUNK_OVERLAP` |
| `app.embedding.provider` | `mock` | `EMBEDDING_PROVIDER`；真实调用用 OpenAI 兼容 Provider |
| `app.embedding.dimensions` | 1024 | 必须与 ES mapping 一致；`EMBEDDING_DIM` |
| `app.embedding.batch-size` | 16 | 每次 Provider 调用批量 |
| `app.embedding.max-retries` / `retry-backoff-ms` | 2 / 300 | 只对 408/429/5xx/网络错误 |
| `app.embedding.timeout-seconds` | 30 | OpenAI 兼容 Provider HTTP 超时 |
| `app.embedding.mock-failure-count` | 0 | 模拟前 N 次失败，用于开发/测试 |
| `app.ingest.publish-timeout-seconds` | 5 | publisher confirm 等待上限 |
| `app.ingest.publish-retry-delay-seconds` | 60 | PENDING 超过多久视为"没发出去/没被消费" |
| `app.ingest.processing-timeout-seconds` | 600 | PROCESSING 超过多久视为卡住 |
| `app.ingest.recovery-interval-ms` | 60000 | 恢复调度周期（首次延迟同值） |
| `app.ingest.recovery-batch-size` | 50 | 每类每次最多处理条数 |
| `spring.rabbitmq.listener.simple.prefetch` | 4 | 每个消费者未 ack 的预取上限 |
| `spring.rabbitmq.listener.simple.default-requeue-rejected` | false | 拒绝不重入原队列，配合 DLX/DLQ |
| `app.elasticsearch.url` / `index` | `http://127.0.0.1:9200` / `kb_chunks` | `ES_URL` / `ES_INDEX` |

环境变量与 `.env.example` 为准；端口在本机通过 `.env` 覆盖。改这些参数会直接影响恢复/重试行为，面试时建议能说出"为什么 60s/600s/5s"和它们的取舍（阈值太小会误判、太大会拉长故障恢复时间）。

### 6.10 面试问答（Day 2 高频）

1. **上传返回 PENDING 后，消息什么时候发？为什么不在事务里直接发？** 事务提交后由 `TransactionSynchronization.afterCommit` 发。避免消费者看到未提交数据或事务回滚后消息已投递；代价是提交后发送失败不回滚上传，需要恢复调度补发。当前没有 Outbox。
2. **消息发送失败会怎样？** `publish` 等待 confirm 最长 5 秒，超时/nack/被退回/异常返回 `false`；`afterCommit` 只记 error，上传仍返回 PENDING；恢复调度在文档/任务 PENDING 超过 60 秒且 `publish_attempts<3` 时递增后重发；达到上限标 FAILED。发送失败不影响上传接口的"成功"响应，但入库不会完成——所以调用方要轮询状态。
3. **为什么业务处理失败不进 DLQ？** 处理器内部 catch 并 `markFailed`，监听方法正常返回，AUTO ack；DLQ 主要接无法正常消费/转换的消息。项目没有自动重试、没有 DLQ 重放控制台；失败靠 reindex 人工重试。
4. **重复消息怎么幂等？** `claim` 的 `WHERE status='PENDING' AND attempt<max_attempts`；成功后状态 SUCCESS，重复 claim 为 0；处理中为 PROCESSING，也 0；DB `replaceChunks` 先删后插 + 唯一键；ES 先 `delete_by_document` 再按 `{documentId}:{chunkIndex}` 覆盖。消息里的 `attempt` 只用于日志。
5. **消费者崩溃/卡住怎么恢复？** 未 ack 消息会被重投，但任务已是 PROCESSING，重投的 claim 返回 0 被忽略；600 秒后恢复调度把 `attempt<max_attempts` 的 PROCESSING 重置为 PENDING 并立即重发（保留 attempt），达到上限则标 FAILED。重发失败时留在 PENDING，下一轮按 PENDING 分支递增 `publish_attempts`。
6. **`attempt` 和 `publish_attempts` 区别？** attempt 是处理认领次数（claim 时 +1），publish_attempts 是恢复调度重发次数（重发前 +1）；两者都以 max_attempts=3 为上限，语义独立；V2 只新增了 publish_attempts。
7. **为什么用 CAS，不用"先查再改"？** 并发下先查后改存在窗口，会重复处理；单条条件 UPDATE 用影响行数决定归属。CAS 不是无锁，只是把行锁时间压到一条语句。
8. **文档状态和任务状态是什么关系？** 任务状态负责互斥/恢复（PENDING/PROCESSING/SUCCESS/FAILED），文档状态负责展示与操作前置（PENDING/PARSING/CHUNKING/EMBEDDING/INDEXING/READY/FAILED/DELETING/DELETED）；两者不是同一状态机，文档中间态由处理器在对应步骤前更新。
9. **Embedding 失败会重试吗？** 408/429/5xx/网络错误重试最多 2 次、退避 300ms；缺配置的 config 错误不重试；解析/空文本等业务失败不重试。重试耗尽后抛错，由处理器 markFailed；不自动重跑任务。
10. **Mock Embedding 能说明什么？** 只能说明向量生成、批量/重试、维度/mapping、索引写入、状态链路能跑通；SHA-256 派生向量没有语义相似性，不能证明检索效果、不能算"接入了真实 Embedding 模型"。真实 OpenAI 兼容 Provider 已实现但未用真实 Key 联调。
11. **ES 里怎么保证不重复/不乱？** `_id={documentId}:{chunkIndex}` 覆盖写；写入前按 documentId `delete_by_query` 清旧；`content` cjk、`contentEmbedding` dense_vector 1024 cosine、`sectionPath` keyword；`refresh=true` 便于验收读后即查；`errors=true` 时汇总最多 3 条错误抛出。`dynamic=false` 防止字段漂移。
12. **写 ES 失败会怎样？** 抛错进入 catch；`cleanupIndex` 尽力删除 ES 中该文档数据；`markFailed` 把文档/任务置 FAILED 并删除 DB chunk；`error_message` 记录原因（截断 1000）。若 ES 清理也失败只 warn，可能残留；无对账。
13. **reindex 做什么？哪些状态能做？** 仅 READY/FAILED；`prepareReindex` CAS 置 PENDING、清 chunkCount/retryCount/indexedAt/error、删旧 DB chunk、建新任务、提交后发布；读**当前磁盘文件**；旧 ES 文档等下次消费先删后写；不更新 `file_sha256`；PENDING/中间态 4090，DELETING/DELETED 不允许。
14. **删除做了什么？为什么不是单个事务？** 置 DELETING → ES 删除 → 删 DB chunk/任务 → 置 DELETED → afterCommit 删文件。ES 在 DB 事务内删，失败会回滚 DB 但 ES 可能已部分删除；文件删除在提交后、失败仅 warn；没有跨存储补偿/对账。这是当前一致性边界，不要说成"强一致"或"分布式事务"。
15. **traceId 怎么跨异步？** 上传时放进消息 `traceId`；消费者写入 MDC；发送/消费日志都能关联；恢复重发用 `recovery-{taskId}`。没有 OTel span、没有自动关联恢复与原始请求，DLQ 消息体的 traceId 也保留，但不算全链路追踪。
16. **Day 2 验收 35 项能证明什么？** 证明真实 HTTP + RabbitMQ + MySQL + ES 下的异步链路、解析/切块、Mock 向量、cjk 索引、失败清理、幂等、reindex、删除、权限；不能证明检索/回答质量或真实模型调用。46 个单测覆盖编排/分支/状态写入，与验收互补。
17. **当前能说"实现了 RAG"吗？** 不能。已实现"异步文档入库 + chunk 落库 + ES 索引写入"；检索、Rerank、LLM 生成、引用/拒答、评测都未实现；真实 Embedding API 未联调。可以说"完成了 RAG 的离线入库链路"。

### 6.11 Day 2 验收与边界（别夸大）

- 已实现：上传/事务后发布、RabbitMQ 拓扑与 confirm/return、消费者、CAS 认领、PDF/DOCX/MD/TXT 解析、600/80 切块、Mock + OpenAI 兼容 Embedding、`kb_chunk` 落库、ES `kb_chunks` 索引写入/删除、失败清理、定时恢复（PENDING 重发 + 粘滞 PROCESSING 重置）、reindex、删除、chunks 查询。
- 未实现：检索/排序/生成模型调用、BM25/kNN/RRF/Rerank/检索 API、LLM/SSE/引用/拒答、评测集/指标、真实 Embedding 联调（无 Key）、OCR/扫描件、DLQ 重放控制台/监控告警、Outbox/本地消息表、自动重试业务失败、ES/MySQL 对账、孤儿文件清理、全链路 tracing、限流、CI、Testcontainers、压测/评测报告。
- 验收数字口径：全量单测 46（11 类）；Day 2 验收 35 通过/0 失败；Day 1 验收 HTTP-only 24 项通过，完整模式 DB/文件检查受本机 Docker named pipe 权限限制；历史 [Day 1 验收报告](day1-report.md) 中的 26 项是 Day 1 当时的结果，不当作当前全量数字。
- 当前 `kb_ingest_task` 每次入库/重索引都新建任务；`max_attempts`/`publish_attempts` 都按单任务计数；没有任务历史清理。单测/验收数据会留在本地库和 ES，没有清理脚本。

## 7. Day 3+ 规划与难点

下面这条链路是**最终产品要实现的完整链路**；到 Day 2 结束，①～④ 已实现，⑤～⑧ 是规划。学习时可以把每一段当成后续某一天的主题。

```text
① 注册登录（Day 1 已实现）
② 创建知识库（Day 1 已实现）
③ 上传文件、文档/任务 PENDING、事务后发消息（Day 1 落库 + Day 2 发布）
④ Day 2 异步入库（已实现）：
     RabbitMQ 消费 → CAS 认领 → 解析/切块/Embedding → 写 kb_chunk 与 ES
     成功：文档 READY、任务 SUCCESS；失败：FAILED + 清理；恢复调度兜底；reindex 重试
⑤ Day 3 检索：
     Embedding 查询向量 → ES BM25 + kNN → RRF 融合 → 可选 Rerank
     过滤 kbId、READY 文档、权限；返回 chunk + 分数 + 来源元数据
⑥ Day 4 对话：
     会话/消息落库 → 检索上下文 → Prompt（系统约束 + 上下文 + 历史）
     → LLM 流式生成 → SSE delta → 引用校验 → done/error
     无上下文时拒答；取消时清理；记录 tokens/延迟/模型
⑦ Day 5 评测：
     固定语料/问题集 → 运行 VECTOR/HYBRID(/RERANK) → 指标 → 报告
⑧ Day 6 加固：
     DLQ 重放/监控、恢复测试、trace 跨消息/重发、限流、Prometheus、CI、ES/DB 对账、孤儿文件清理
```

### 7.1 Day 3 检索的难点

- 当前已有资产：`kb_chunks` 里 `content`（cjk analyzer）与 `contentEmbedding`（dense_vector 1024 / cosine）已经写入，并保留 `kbId/documentId/sectionPath/pageNo/chunkIndex`；缺的是**查询 API 与检索服务**，以及把用户问题变成查询向量的路径。
- **Mock Embedding 不能用于评估检索质量**：向量由 SHA-256 派生，没有语义；Day 3 要评估语义召回，需要接真实 Embedding API 或固定测试向量；如果继续用 Mock，只能验证"检索流程能跑通"，不能声称"召回效果好"。
- BM25 与向量各自召回候选，**RRF**：`score = Σ 1/(k + rank)`（k 常用 60），在不知道各检索分数尺度时是稳健的融合方式；要在实现时记录公式、k 值、候选数。BM25 查询要确认 ES 对 `content` 的 cjk analyzer 行为，可能需要 multi_match/字段权重。
- **权限过滤必须在检索层/过滤条件里生效**，不能只在返回后过滤，否则有泄露风险：按 `kbId` 过滤，并确认文档在 MySQL 中仍是可读的 READY 状态、当前用户有读权限；注意删除/重索引窗口里 ES 与 DB 的短暂不一致，必要时以 DB 状态做二次校验。
- `top_k`、候选数、相似度阈值、Rerank 开关要有配置；没有实测数据不要声称"提升了 xx%"。
- 评测：Hit@5、Recall@5、MRR、引用准确率/覆盖率、拒答正确率、P95 延迟、token 成本；VECTOR/HYBRID(/RERANK) 对比要同语料、同问题、同模型。
- 可以基于 Day 2 的 `retrieval_logs` 表做查询日志，但当前没有写；Day 3 是否落库/怎么脱敏要先设计。

### 7.2 Day 4 对话的难点

- 上下文拼装：系统约束（只根据资料回答、引用编号）、检索片段（含来源/编号）、最近历史；超长时截断/压缩，不能让上下文无限增长。
- 引用：模型输出的 `[n]` 必须能映射到本轮返回的 chunk；无效引用不能展示；没有可靠证据时触发拒答。
- SSE：`text/event-stream`，事件 `delta/citations/done/error`；客户端断开时要能取消上游流，消息状态不能丢。
- 安全：Prompt injection、越权访问知识库、模型泄露系统提示、日志记录用户内容与 Key 泄露都要考虑。
- 数据：保存用户问题、助手回答、引用 JSON、token、延迟、模型；失败/取消状态。`kb_chat_session`/`kb_chat_message` 表已建但尚未使用。
- 真实 LLM Provider 必须做成可替换的接口，测试用 Mock；不要在没有 Key/没有评测的情况下声称"已回答准确"。

### 7.3 Day 5 评测与 Day 6 加固

- **Day 5 评测**：固定语料与问题集、标注（相关性/标准答案/引用）、指标（Hit@k、Recall@k、MRR、引用准确率/覆盖率、拒答正确率、P95 延迟、token 成本）；VECTOR/HYBRID(/RERANK) 同语料同问题对比；报告写清配置、数据规模、失败样本，不能编造数字。当前没有评测集、没有评测脚本、没有报告。
- **Day 6 加固**：
  - 恢复/清理：DLQ 重放或人工处理流程、DLQ 监控告警、ES 与 MySQL 对账/重建、孤儿文件清理、删除失败补偿、长文档超时阈值评估；
  - 一致性：可选 Outbox/本地消息表（当前未实现；先想清楚是否值得），或接受"afterCommit + 恢复调度"的最终一致方案并写清窗口；
  - trace：OpenTelemetry/MDC 跨线程、恢复重发与原始请求关联、DLQ 消息元数据；
  - 工程：Testcontainers/集成测试、CI、限流（4290 预留）、Prometheus metrics、压测；
  - 验收：并发上传、并发消费、重复消息、故障注入。
- Day 6 的可靠性工作与 Day 2 的"基础恢复调度"不是一回事：Day 2 解决了 PENDING 补发和 PROCESSING 卡住的最小闭环；DLQ 重放、对账、补偿、监控、故障注入测试都还没有做。

## 8. 各部分核心内容（模块地图）

| 模块 | 核心问题 | 当前现状（Day 2 后） | 后续关键点 |
|---|---|---|---|
| 认证 | 你是谁？每次请求如何证明？ | BCrypt + JWT + 每请求查库（未改） | refresh token/登出、角色（如需要） |
| 知识库 | 资源归属与可见性 | PRIVATE/PUBLIC + 所有者判断；文档删到 DELETED 后可删 KB | 团队/租户（如需要）、统计 |
| 文档上传 | 输入可信吗？文件存哪？谁负责清理？ | 校验/本地存储/SHA-256/双表事务/事务后发消息；PENDING 返回 | 内容嗅探、病毒扫描、对象存储、孤儿文件清理 |
| 异步消息 | 消息可靠发出、可恢复吗？ | RabbitMQ exchange/queue/DLX/DLQ、confirm+return、afterCommit、prefetch=4；无 Outbox、无 DLQ 重放 | Outbox（可选）、DLQ 监控/重放、发送/消费指标 |
| 入库任务 | 长任务如何可靠推进？ | CAS 认领、attempt/max_attempts、publish_attempts、状态机、60s 恢复调度、600s 卡住重置 | 自动重试策略（当前人工 reindex）、任务清理、告警 |
| 解析/切块 | 如何把文档变成可检索片段？ | PDF/DOCX/MD/TXT 解析、BOM/标题路径、600/80 切块、token 估算；无 OCR/表格结构 | 表格/OCR、标题/页码质量、按文档类型调参 |
| Embedding | 文本如何变成向量？维度/成本？ | Provider 抽象、批 16、重试、Mock（1024 维）+ OpenAI 兼容；无真实 Key 联调 | 真实模型联调、维度/索引对齐、成本/缓存、评测 |
| MySQL chunk | 分块如何落库、如何幂等？ | `kb_chunk` 删旧插新；唯一键 `(document_id, chunk_index)` | 检索日志、chunk 清理/统计 |
| 索引 | MySQL 与 ES 如何一致？ | `kb_chunks` 写入/删除；cjk + dense_vector；`_id` 幂等；无查询、无对账 | 检索 API、别名/重建、ES/DB 对账、权限过滤 |
| 检索 | 如何找回真正相关的片段？ | 未实现（只有索引写入） | BM25/kNN/RRF/Rerank、权限过滤、评测 |
| 对话 | 如何让答案有据可查、可拒答？ | 未实现 | Prompt、引用校验、SSE、多轮、取消 |
| 评测 | 怎么证明检索/回答更好？ | 未实现 | 固定题集、标注、指标、消融实验、报告 |
| 可观测 | 出问题如何定位？ | traceId 覆盖 HTTP + 上传→MQ→消费；恢复 trace=`recovery-{taskId}`；Actuator health/info；无指标/span | OTel/Prometheus、恢复关联、DLQ/恢复指标 |
| 工程化 | 如何稳定交付？ | Flyway V1/V2、46 单测、Day 1/Day 2 验收脚本、文档 | Testcontainers、CI、负载/故障测试、并发用例 |

## 9. 推荐读代码顺序

1. `src/main/java/io/github/ransakura/rag/RagApplication.java`：启动入口与配置扫描。
2. `src/main/resources/application.yml`、`.env.example`：配置从哪来，Day 2 新增哪些开关。
3. `common/web/Result.java`、`common/error/ErrorCode.java`、`common/web/GlobalExceptionHandler.java`：全局约定。
4. `common/trace/TraceIdFilter.java` + `TraceContext.java`：请求追踪；对照 `IngestMessage.traceId`。
5. `auth/` 按调用链读：`AuthController` → `AuthService` → `AuthUserDetailsService`/`JwtService` → `JwtAuthenticationFilter` → `SecurityConfig`。
6. `kb/`：Controller → Service（重点看 `requireReadable/requireOwned/update/delete`）→ DTO 校验规则。
7. `document/`：`DocumentController` → `DocumentService`（upload / reindex / delete / listChunks）→ `LocalFileStorage`/`FileNames`；再看 `DocumentMapper` 的条件 SQL。
8. `ingest/`：从 `IngestTaskDispatcher` → `IngestMessagePublisher` → Rabbit 配置 → `IngestMessageConsumer` → `IngestProcessor`，对照 `IngestLifecycleService` 与 `IngestTaskMapper` 的 CAS SQL。
9. `document/parse/` 与 `document/chunk/`：`DocumentParser`、`TextChunker`（纯函数，配单测读最快）。
10. `embedding/`：`EmbeddingService`、Mock/OpenAI Provider；`search/EsChunkIndexer`：mapping、bulk、delete_by_query。
11. `ingest/` 的 `IngestRecoveryScheduler`：对照恢复测试与 6.5 的表格读。
12. `src/main/resources/db/migration/V1__init.sql`、`V2__ingest_publish_attempts.sql`：对照表结构与索引读实体。
13. 测试：按测试类对应 Service 阅读，注意 Mockito 验证点；尤其 `IngestProcessorTest`、`IngestRecoverySchedulerTest`、`DocumentServiceTest`。
14. `scripts/day1-acceptance-test.py`、`scripts/day2-acceptance-test.py`：对照真实 API 流程、异步轮询、ES/MySQL 校验。
15. 文档：`docs/architecture.md`、`docs/api.md`、`docs/data-model.md`、`docs/day1-report.md`。

## 10. 自测题

### 10.1 Day 1 基础（保留，按 Day 2 现状校正）

1. **JWT 的 payload 是加密的吗？** 不是，只是编码；不能放敏感信息。签名防的是篡改。
2. **为什么 `JwtAuthenticationFilter` 不直接使用 JWT 里的 `uid`？** 项目选择用 `sub=用户名` 查库重新加载用户状态/权限；权限以数据库当前状态为准，因此禁用用户立即生效。`uid` 在该实现中未被过滤器使用。
3. **为什么接口返回 HTTP 200 但 code 非 0？** 项目统一用业务码表达业务结果，便于前端/脚本统一处理；代价是监控不能只看 HTTP 状态码。
4. **JWT 过期后客户端怎么办？** 当前没有 refresh token，客户端需要重新登录（本项目未做刷新机制）。
5. **为什么 `AuthService.register` 先查重、还要 catch DuplicateKeyException？** 查重解决常见提示；唯一索引解决并发竞态。
6. **为什么非所有者访问 PRIVATE 知识库返回 4040 而不是 4030？** 避免泄露资源存在性；PUBLIC 可读、写操作才返回 4030。
7. **`@NotBlank`、`@Size` 等校验在哪触发？** Controller 方法参数上的 `@Valid`（或 `@Validated` 方法级约束），异常由 `GlobalExceptionHandler` 转 4001。
8. **为什么上传要先写磁盘再写数据库？能保证原子性吗？** 文件存储不支持参与 DB 事务；当前是补偿式（DB 失败删文件）。进程崩溃窗口存在，不是分布式事务。
9. **`storageKey` 为什么不用客户端文件名？** 防路径穿越、重名、非法字符；并让展示名与物理位置解耦。
10. **上传后数据库两张表分别是什么状态？** `kb_document.status=PENDING, retry_count=0, chunk_count=0`；`kb_ingest_task.status=PENDING, attempt=0, max_attempts=3, publish_attempts=0`。被消费者领取后任务 `attempt=1`。
11. **为什么 Day 1 就建好 8 张表？** 统一数据模型、减少后续反复迁移。Day 2 后实际读写 5 张（新增 `kb_chunk`），会话/消息/检索日志仍为空；ES 索引不是 MySQL 表。
12. **Flyway 与 Hibernate 自动建表有什么区别？** 版本化、可追踪、可回放；避免生产结构漂移。Day 2 新增迁移是 `V2__ingest_publish_attempts.sql`。
13. **`MybatisMetaObjectHandler` 为什么用 `setFieldValByName`？** 更新时确保 `updatedAt` 刷新，避免已经加载的旧值让填充失效。
14. **`Result.fail(ErrorCode)` 返回的 HTTP 状态码是多少？** 200；错误在 JSON 的 `code` 中。
15. **`traceId` 怎么生成、怎么清理？** 合法请求头优先，否则生成 32 位 hex UUID；写入 MDC/响应头，`finally` 中 `MDC.remove`。Day 2 起还会随 `IngestMessage` 进入消费者。
16. **`documentCount` 怎么统计？** `kb_document` 中该 kb 且 `status != DELETED` 的数量；`DELETING` 仍计入。
17. **为什么删除有文档的知识库被拒绝？** 防止文档/任务成为孤儿；Day 2 后需先把文档删到 `DELETED`，否则仍返回 4090。
18. **为什么 Mockito 要 `mock-maker-subclass`？** 当前 JDK/Windows 环境 inline mock maker self-attach 失败；子类 mock 可运行。
19. **单测有 Mock 为什么还要验收脚本？** 单测不覆盖真实 HTTP 安全链、事务、MyBatis SQL、数据库约束、磁盘、RabbitMQ/ES；验收脚本覆盖端到端路径。Day 2 是 46 个单测 + 35 项验收，两者互补。
20. **当前能否声称"实现了 RAG"？** 不能声称实现了 RAG 问答。Day 2 已实现异步文档入库与 ES 索引写入；检索、LLM 生成、引用/拒答、评测、真实 Embedding 联调都还没有。

### 10.2 Day 2 异步链路

1. **上传返回 PENDING 后，消息什么时候发？为什么不是事务内直接发？** 事务提交后 afterCommit 发；避免消费者看到未提交数据/回滚后消息已投递；发送失败不回滚上传，靠恢复调度补发。
2. **消息发送失败会怎样？** confirm 超时/nack/被退回/异常时 `publish` 返回 `false`，afterCommit 记 error；文档/任务保持 PENDING；恢复调度 60 秒后重发，`publish_attempts` 最多 3 次，达到上限标 FAILED。
3. **为什么业务失败不进 DLQ？** 处理器 catch 后 `markFailed` 并正常返回，AUTO ack；DLQ 主要接无法正常消费/转换的消息；没有自动重试、没有 DLQ 重放。
4. **重复消息怎么幂等？** `claim` 的 CAS 条件（PENDING 且 attempt<max）；成功后/处理中重复 claim 返回 0；DB replaceChunks 先删后插+唯一键；ES 先删后写+确定性 `_id`；消息 attempt 只记日志。
5. **消费者崩溃后，重投的消息为什么可能被忽略？靠什么恢复？** 任务已 PROCESSING，重投 claim=0；600 秒后恢复调度把 attempt<max 的 PROCESSING 重置 PENDING 并立即重发；attempt 用尽则标 FAILED。
6. **恢复调度怎么处理 PENDING 和 PROCESSING？** PENDING 超 60 秒：文档已删→FAILED；publish_attempts≥3→FAILED；否则 CAS +1 后重发（trace=`recovery-{taskId}`）。PROCESSING 超 600 秒：attempt≥3→FAILED；否则重置 PENDING（保留 attempt）并立即重发。每批 50。
7. **`attempt` 和 `publish_attempts` 区别？** 处理认领次数 vs 恢复重发次数；claim 时 +1 vs 恢复重发前 +1；都受 max_attempts=3 限制；V2 只加了 publish_attempts。
8. **处理失败会自动重试吗？** 不会；markFailed 后人工/脚本 reindex 新任务。Embedding 只对 408/429/5xx/网络重试最多 2 次；配置错误/业务错误不重试。
9. **为什么用 CAS 而不是先查再改？** 并发窗口会重复处理；单条条件 UPDATE + 影响行数决定归属；CAS 仍会加行锁，不是无锁。
10. **文档状态和任务状态分别做什么？** 任务状态管互斥与恢复；文档状态管展示和前置条件；中间态在对应步骤前更新，最后 completeSuccess 用同一事务写 READY+chunkCount+indexedAt 和任务 SUCCESS。
11. **解析支持哪些格式？各有什么边界？** PDF 逐页带 pageNo；DOCX 用 Tika 全文不保留结构；Markdown 标题路径、忽略 fenced code、先剥 BOM；TXT 全文。无 OCR；空文本/纯空白报 6002 `未能从文档中提取文本`。
12. **切块 600/80 怎么切？tokenCount 准吗？** 按解析块分别切；边界在块后半段优先找标点/换行/空白；overlap 最多 size/2；tokenCount 是 CJK≈1 字/1 token、其他 /4 向上取整的估算，不是真实 tokenizer。
13. **Mock Embedding 与真实模型有什么区别？** Mock 用 SHA-256 派生 1024 维确定性向量并 L2 归一化，无语义，仅开发/测试；OpenAI 兼容 Provider 已实现但未真实联调；不能拿 Mock 证明检索质量。
14. **ES mapping 关键点？** `content`/`documentName` text+cjk；`contentEmbedding` dense_vector dims=1024 index=true similarity=cosine；`sectionPath` keyword；`pageNo`/`tokenCount` integer；`kbId/documentId` long；`dynamic=false`；`_id={documentId}:{chunkIndex}`；bulk UTF-8、`errors=true` 汇总、`refresh=true`。
15. **reindex 的流程和限制？** 仅 READY/FAILED；prepareReindex 清字段→删 DB chunk→新任务→afterCommit 发布；读当前磁盘文件；不重算 file_sha256；旧 ES 在下次消费先删后写；PENDING/中间态 4090，DELETING/DELETED 不允许。
16. **删除流程与一致性边界？** 置 DELETING→ES 删除→删 chunk/任务→置 DELETED→afterCommit 删文件；ES 在 DB 事务内，可能部分删除后 DB 回滚；文件删除失败仅 warn；无跨存储补偿/对账，不是单个事务。
17. **traceId 如何跨异步？** 上传 traceId→消息→消费者 MDC；恢复重发 trace=`recovery-{taskId}`；无 OTel span、恢复与原始请求不自动关联，不算全链路追踪。
18. **Day 2 的 46 单测 + 35 验收能证明什么、不能证明什么？** 证明异步链路/解析切块/Mock 向量/cjk 索引/失败清理/幂等/reindex/删除/权限；不能证明检索与回答质量、真实模型调用或生产级可靠性。

## 11. 常见误区与边界

- **"写了 Redis/RabbitMQ 依赖就等于用了"**：Day 2 确实用了 RabbitMQ（发布/消费/恢复）；**Redis 仍只是随 Compose 启动，业务没有使用**。
- **"表建好了就是功能完成了"**：Day 2 后 `kb_chunk` 已写入，但 `kb_chat_session`、`kb_chat_message`、`kb_retrieval_log` 仍为空；功能是否完成以测试/验收为准。
- **"上传成功就是解析完成了"**：上传只返回 PENDING；要轮询到 READY 且 chunks 可查才算完成；失败是 FAILED。
- **"消息发出去就算入库成功"**：publisher confirm 只证明 broker 收了；消费失败会落 FAILED；发送失败/丢失靠恢复调度；调用方看文档状态。
- **"处理失败会进 DLQ / 会自动重试"**：业务失败在处理器内被捕获并 ack，不进 DLQ；恢复调度只处理 PENDING 超时和 PROCESSING 卡住；业务失败要 reindex。DLQ 用于无法正常消费/转换的消息，没有重放控制台。
- **"RabbitMQ 保证不丢/恰好一次"**：整体是 at-least-once；发布 confirm、afterCommit、恢复调度、CAS、幂等写入共同降低重复/丢失的影响；没有 Outbox，极端窗口仍存在。
- **"恢复调度会自动重试业务失败"**：不会。它只重发"没发出去/没被消费"的消息，以及重置"卡住"的任务；attempt 用尽/补发用尽就失败。
- **"ES 与 MySQL 强一致"**：不是。`replaceChunks` 先落 DB，再删/写 ES；删除时 ES 在 DB 事务内；reindex 时旧 ES 等下轮消费才清；失败可能留下短暂/残留不一致，无对账。
- **"Mock Embedding 能证明检索效果/接了真实模型"**：不能。Mock 向量无语义；没有真实 API Key 联调，没有检索/LLM 调用。
- **"reindex 会自动更新文件 SHA/清理旧 ES"**：不重算文件元数据；旧 ES 在下次消费才删；reindex 只是新建任务重新处理。
- **"JWT 保证权限"**：JWT 只证明身份；权限判断在 Service 每个请求查库完成；chunks/reindex/delete 额外校验文档所属知识库的 owner。
- **"HTTP 200 就没有错误"**：必须以 `code` 判断；入库失败则看文档的 `status`/`errorMessage` 或轮询结果。
- **"只要用了唯一索引就不会有并发问题"**：唯一索引只保证唯一约束，仍要处理异常语义与重试；并发控制还依赖 CAS 与状态条件 UPDATE。
- **"ChatGPT 说这个很常见，所以我写上了"**：简历/文档只写仓库真实实现与实测数据；Day 2 的 35 项与 46 个单测有脚本/报告佐证，检索质量尚无数据。

## 12. 下一步学习提示

- **Day 3 前**：重读本章 6.1～6.4，把"上传 → afterCommit → MQ → claim → 解析/切块/Embedding → DB/ES → READY"的时序图自己画一遍；再读 `architecture.md`、`api.md`、`data-model.md` 中 Day 2 同步后的内容，确认接口与表结构口径一致。
- **Day 3 检索**：先用现有 `kb_chunks` 做最小检索（BM25 + 向量 + RRF），保留旧版本基线，用固定小评测集量化后再谈优化；注意 Mock 向量不能评估语义召回，检索质量要么接真实 Embedding，要么明确只验证流程。
- **Day 4 SSE/LLM**：测试用 Mock Provider，避免真实 API 依赖；记录 token/延迟/成本；引用校验与拒答要能单测。
- **Day 5 评测**：写好评测报告，没有实测的数字不能编造；把 Day 2 的验收边界（Mock、无检索）写进限制说明。
- **Day 6 可靠性**：优先补 DLQ 监控/处理流程、ES/DB 对账、孤儿文件清理、并发/故障测试；Outbox 是可选方案，先写清当前窗口与取舍。
- **面试前**：准备 6.10 的 17 问；每个数字都能说出处（46 单测、35 项 Day 2 验收、Day 1 HTTP-only 24 项、DB 检查受本机 Docker 权限限制）；主动说明未实现项，比被追问更稳。

## 13. 相关文档

- [README](../README.md)：启动/命令/环境
- [架构说明](architecture.md)：模块/流程/取舍/边界/规划
- [接口文档](api.md)：请求响应/错误码/示例
- [数据模型](data-model.md)：表/索引/枚举/一致性
- [Day 1 验收报告](day1-report.md)：Day 1 历史环境与验收结果
- [Day 2 验收报告](day2-report.md)：Day 2 环境、验收证据、问题修复与已知限制
- [后端基础](backend-fundamentals.md)：知识基础与项目映射
- [简历素材](resume-project.md)：当前可写要点与待补能力
