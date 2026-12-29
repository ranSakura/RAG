# RAG 知识库项目学习手册（Day 1）

> 这份文档是"给自己看的版本"：不只记录做了什么，更记录为什么这样做、代码从哪里看、哪里容易出错、后面怎么接上 RAG。  
> 配套：[README](../README.md)、[架构说明](architecture.md)、[接口文档](api.md)、[数据模型](data-model.md)、[Day 1 验收报告](day1-report.md)、[后端基础](backend-fundamentals.md)、[简历素材](resume-project.md)。  
> 当前进度：**Day 1 已完成并验收；Day 2 起的异步入库、检索、对话、评测尚未实现**。文中凡"计划/Day 2+"都只是设计，不要当成现状。

## 1. 先看全景

目标不是"做一个能聊天的页面"，而是做一个可以拿到后端面试里讲 10 分钟、并且每一句话都能落到代码和证据的项目。因此这个项目重点练五件事：

1. **后端工程底座**：Spring Boot + Security + JWT + MySQL + Flyway + 统一异常/参数校验/接口文档/测试。
2. **文档处理流水线**：上传、任务落库、MQ 异步消费、解析、切块、Embedding、索引、状态机、重试与补偿。
3. **检索**：Elasticsearch 8 的 BM25 与向量 kNN，RRF 融合，可选 Rerank，权限过滤，离线评测。
4. **LLM 应用闭环**：检索→Prompt→流式回答→引用校验→拒答→多轮会话→用量/延迟记录。
5. **可靠性与证据**：幂等、失败边界、任务恢复、验收脚本、单元测试、压测/评测报告、文档。

### 1.1 七天路线

| 天 | 要解决的问题 | 产出/验收 | 现状 |
|---|---|---|---|
| Day 1 | 工程骨架、基础设施、认证、知识库、文档上传与任务入库 | 26 单测 + 26 项验收 + 接口/架构/学习文档 | ✅ 已完成 |
| Day 2 | 异步解析、切块、Embedding、写 ES、任务状态机与失败恢复 | MQ 消费链路、解析/切块、Embedding Provider、索引写入、恢复测试 | 计划中 |
| Day 3 | BM25 + kNN + RRF 混合检索、权限过滤、Rerank、检索 API | 索引初始化、检索服务、单元测试 | 计划中 |
| Day 4 | 会话、检索增强、流式 SSE、引用与拒答、多轮 | Chat API、SSE、引用校验、消息落库 | 计划中 |
| Day 5 | 评测集与评测脚本、指标、报告 | 50–100 题、VECTOR/HYBRID(/RERANK) 对比、评测报告 | 计划中 |
| Day 6 | 可靠性加固、trace 传播、限流、CI、工程文档 | 恢复/清理测试、CI、文档定稿 | 计划中 |
| Day 7 | 学习/面试文档、最终验收、tag | learning、resume、面试问答、v1.0.0 | 计划中 |

### 1.2 为什么选 RAG 而不是再做一个"高并发写"项目

上一个项目（秒杀系统）重点在写路径的一致性、库存和 MQ。RAG 项目把重点转向：

- **读路径的质量**：检索准不准、引用是否可追溯、评测有没有数据；
- **长任务状态机**：一条文档从上传到可检索的异步链路；
- **系统边界和诚实的能力声明**：RAG 不是"接个模型就完事"，检索、权限、失败边界、成本都影响结果。

这也是后端 + AI 应用岗位常见的交叉能力。RAGFlow / LightRAG 只作为参考，不作为项目主体。

## 2. RAG 最小知识地图（先建立框架，后面逐日填充）

RAG（Retrieval-Augmented Generation）的基本问题："模型不知道我的文档，所以先从文档里找出相关片段，再让模型基于这些片段回答。"

```text
离线阶段（入库）：
文档 → 解析 → 清洗/切块 → Embedding（向量化）→ 存索引（BM25 倒排 + 向量）

在线阶段（查询）：
用户问题 → 查询改写（可选）→ 检索候选（BM25 / 向量 / 混合）→ Rerank（可选）
       → 组装上下文 + Prompt → LLM 生成 → 引用 / 拒答 → 流式返回
```

- **Chunk**：切块。太小丢上下文，太大检索不准、费用高；默认 600 字/80 overlap，后续需按文档类型调整。
- **Embedding**：把文本映射成向量；相似度常用余弦相似度。模型、维度、归一化方式必须匹配索引 mapping。
- **BM25**：基于词的倒排检索，擅长精确术语、编号；中文需要合适分词器。
- **向量检索（kNN）**：擅长语义相近但词面不同的表达。
- **混合检索（Hybrid）**：同时取两路候选，用 RRF 等方式合并；RRF 的直觉是"两路都靠前的片段优先"。
- **Rerank**：对少量候选做更精细的交叉编码打分，可选但增加延迟/成本。
- **引用**：回答中的 `[1]` 之类必须能对应到实际返回的 chunk；无效引用不能被模型伪造。
- **拒答**：没有检索到足够证据时明确说"资料中没有找到"比胡编更重要。
- **评测**：不能只凭主观"看起来不错"；要有固定问题集、标注、指标与可比实验。

Day 1 还没有上述任何一段实现，只完成了"上传并把任务排队"的最小前置。面试中必须诚实说明这一点。

## 3. Day 1 环境与启动

### 3.1 目录

```text
RAG/
├── pom.xml
├── docker-compose.yml
├── .env.example
├── src/main/java/io/github/ransakura/rag/
│   ├── RagApplication.java
│   ├── auth/        # JWT 认证
│   ├── kb/          # 知识库
│   ├── document/    # 文档上传与本地存储
│   ├── ingest/      # 入库任务
│   ├── common/      # 公共返回/异常/追踪
│   └── config/      # Security / MyBatis-Plus / OpenAPI / 自动填充
├── src/main/resources/
│   ├── application.yml
│   └── db/migration/V1__init.sql
├── src/test/java...
├── scripts/day1-acceptance-test.py
└── docs/
```

### 3.2 配置的"坑点"

1. `application.yml` 使用 `spring.config.import: optional:file:./.env[.properties]`，所以**必须在仓库根目录启动**；否则 `.env` 读不到，`JWT_SECRET` 等变量会缺失；`JwtService` 构造时会因为密钥不足 32 字节而失败。
2. `.env` 被 `.gitignore` 忽略，仓库只保留 `.env.example`。
3. 本地验证端口：MySQL 3307、Rabbit 管理台 15673；默认端口被同机另一项目占用。`.env.example` 仍是标准端口 3306/15672，不要把本机端口硬编码进代码。
4. Compose 的四个服务：mysql、redis、rabbitmq、elasticsearch。Day 1 业务实际只连接 MySQL；但验收前要求全部 healthy，因为后续阶段会直接使用。
5. **Docker 命令在沙箱里可能报 named pipe 权限错误**；执行 `docker`、`git push` 等外部操作需要相应的权限。PowerShell 会把原生命令写到 stderr 的进度信息当成 `NativeCommandError`，因此不能仅凭退出码 1 判断 Compose 失败，要看 `docker compose ps`。

### 3.3 启动顺序

```text
docker compose up -d
  → MySQL / Redis / RabbitMQ / Elasticsearch
  → Spring Boot 启动
      → 读取 .env
      → 连接 MySQL（rag_kb）
      → Flyway 应用 V1__init.sql
      → MyBatis-Plus 装配
      → Security 过滤链装配 JwtAuthenticationFilter
      → Tomcat 8080
```

## 4. Day 1 功能流程逐条拆解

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

`documentCount` 只统计 `status != DELETED`；删除知识库时若有任何这样的文档就返回 4090。Day 1 因为没有文档删除 API，所以几乎总是删不掉；这是为了避免留下孤儿文档的保守设计。

### 4.5 文档上传：Day 1 最值得读的流程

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
      ├─ documentMapper.insert()（PENDING/0/0） + ingestTaskMapper.insert()（PENDING/0/3）
      └─ catch RuntimeException → fileStorage.delete(storageKey) 后抛出
  → DocumentUploadResponse{documentId, taskId, fileName, status=PENDING}
```

关键点：

- **为什么不直接用原文件名当磁盘路径？** 原文件名可含 `../`、`:`、中文/空格、超长、重复；必须服务端生成存储名。`LocalFileStorage.resolveInsideBase` 用 `normalize()` + `startsWith(baseDir)` 阻止路径穿越。
- **为什么要 SHA-256？** 后续可用于去重/审计/幂等；Day 1 只计算并保存，没有去重。
- **文件保存 + DB 不是同一事务**：先写文件再写库；DB 失败用 `catch` 删除文件。若进程在两者之间崩溃，理论上有孤儿文件；Day 1 不解决，未来可用清理任务扫描。**不要在面试中说这是分布式事务**。
- **为什么文档和任务要在同一个事务里插入？** 避免出现"文档存在但任务不存在"的半成品。事务内两次插入若任一失败会回滚，随后补偿删文件。
- **为什么任务初始 attempt=0、max_attempts=3？** Day 2 消费者认领时累加次数，达到上限置为 FAILED；Day 1 只保证初始状态一致。
- **大小限制为什么有两层？** 外层 Spring multipart 在请求解析阶段拦截超大请求；Service 的 20MB 校验是业务边界，防止配置被放宽或调用方绕过。Spring multipart 配置单文件 20MB、单请求 21MB。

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

`TraceIdFilter` 使用 `OncePerRequestFilter`、最高优先级；从 `X-Trace-Id` 取值或生成 UUID，写 MDC/响应头，finally 清理。日志 pattern 中使用 `%X{traceId}`。Day 1 的 traceId 不跨 MQ 消费者、异步线程和定时任务；Day 6 计划通过消息 header/上下文传播。

### 4.7 数据库迁移与自动填充

- 不使用 `spring.jpa.hibernate.ddl-auto=update`：本项目用 Flyway 管理 schema，可审计、可回放、环境一致。
- `V1__init.sql` 一次建 8 张表（详见 [data-model.md](data-model.md)），后续所有改动只能追加 `V2__...sql`。
- 当前 Day 1 只写用户、知识库、文档、任务 4 表；其他表为空。
- `MybatisMetaObjectHandler` 的 insertFill 写入 `createdAt/updatedAt`；updateFill 用 `setFieldValByName` 无条件更新 `updatedAt`，避免"先查实体再改某字段，结果更新时间不刷新"的问题。
- 时区：应用固定 `Asia/Shanghai`；`TimeUtils` 负责 `LocalDateTime ↔ OffsetDateTime`；数据库用 `DATETIME(6)` 保存微秒。

## 5. 测试怎么读

### 5.1 单元测试清单

| 测试类 | 用例数 | 核心断言 |
|---|---:|---|
| `JwtServiceTest` | 3 | 生成→解析；短密钥构造失败；过期 token 失败 |
| `JwtAuthenticationFilterTest` | 3 | 合法 token 设置认证；无效 token 清空；非 Bearer 不认证 |
| `AuthServiceTest` | 6 | 注册写 BCrypt/ACTIVE；重复用户名 4090；登录成功/密码错误/禁用用户；me |
| `KnowledgeBaseServiceTest` | 6 | 默认 PRIVATE；PATCH 白名单；空更新 4001；删除空库/有文档拒绝；权限边界 |
| `DocumentServiceTest` | 5 | 上传成功两表落库；DB 异常删文件；扩展名/空文件拒绝；非所有者拒绝 |
| `LocalFileStorageTest` | 3 | 文件名、路径安全、SHA-256 正确 |

单元测试不启动 Spring 容器，Service 的依赖用 Mockito mock；持久化/真实事务/HTTP 安全链交给 Day 1 验收脚本。这种"单元 + 端到端"组合是面试里值得讲的测试策略。

### 5.2 Mockito 的坑

首次运行出现 20 个初始化错误：`Could not initialize plugin: interface org.mockito.plugins.MockMaker` / "Could not self-attach to current VM using external process"。原因是 Mockito 默认的 inline mock maker 在 Windows/JDK 17 上 self-attach 失败。解决：新增测试资源：

```text
src/test/resources/mockito-extensions/org.mockito.plugins.MockMaker
内容：mock-maker-subclass
```

这不是业务代码 bug，但值得记录：测试依赖/运行环境也会影响构建；在 CI 中同样需要验证。

### 5.3 验收脚本

`scripts/day1-acceptance-test.py` 用 Python 标准库 `urllib` 直接发 HTTP，不依赖 Postman/curl 脚本；自动读 `.env`，用 `docker compose exec mysql` 校验数据库行和文件系统。当前 26 项全部通过：

- 基础：health、OpenAPI；
- 认证：注册、重复注册、错密码、登录、me、未登录 4010；
- 知识库：默认 PRIVATE、所有者读/列表、他人不可见、改 PUBLIC 后可读、非所有者写 4030；
- 文档：上传成功、PENDING 状态、列表/详情、另一用户读 PUBLIC 文档；
- 边界：有文档删除 KB 4090、非法扩展名 6001、空文件 4001；
- 数据：数据库双表状态、attempt/max_attempts、磁盘文件存在。

脚本可选择 `--skip-db-check` 跳过 Docker 内 DB 校验，`--base-url` 指定不同端口。测试数据会保留在本地库，没有清理脚本。

## 6. 目标完整业务流程（Day 2+ 规划，尚未实现）

下面这条流程是**最终产品要实现的完整链路**，不是当前状态。学习时可以把每一段当成后续某一天的主题。

```text
① 管理员/用户注册登录（已实现）
② 创建知识库（已实现）
③ 上传文件（已实现）、文档 PENDING、入库任务 PENDING（已实现）
④ Day 2：消息发送与消费者
     上传事务提交后向 RabbitMQ 发消息（publisher confirm）
     消费者 CAS 认领任务、解析 Tika/PDFBox、切块、Embedding、写 kb_chunk 与 ES
     成功：文档 READY、任务 SUCCESS；失败重试/DLQ/定时恢复
⑤ Day 3：检索
     Embedding 查询向量 → ES BM25 + kNN → RRF 融合 → 可选 Rerank
     过滤 kbId、READY 文档、权限；返回 chunk + 分数 + 来源元数据
⑥ Day 4：对话
     会话/消息落库 → 检索上下文 → Prompt（系统约束 + 上下文 + 历史）
     → LLM 流式生成 → SSE delta → 引用校验 → done/error
     无上下文时拒答；取消时清理；记录 tokens/延迟/模型
⑦ Day 5：评测
     固定语料/问题集 → 运行 VECTOR/HYBRID(/RERANK) → 指标 → 报告
⑧ Day 6：加固
     恢复测试、trace 跨线程、限流、Prometheus、CI、清理
```

### 6.1 Day 2 入库链路的难点

- **消息发出去就成功了吗？** 不是。publisher confirm 超时/失败时，文件与任务已经落库，需要状态回滚/补偿或兜底扫描；Day 2 要明确失败语义。
- **重复消息**：至少一次投递 + 消费者可能重试，因此按 documentId/状态 CAS/唯一索引幂等。
- **切块**：600 字/80 overlap 只是起点；PDF 有页眉页脚、表格、跨页段落；Markdown 可按标题切。切块边界会直接影响检索质量。
- **Embedding**：批量请求失败要重试；向量维度必须与 ES mapping 一致；不能把 API Key 写进仓库。
- **一致性**：MySQL `kb_chunk` 与 ES 索引不是同一事务；先写哪边、失败如何重试/重建要做设计。唯一键 `(document_id, chunk_index)` 为幂等提供基础。
- **任务恢复**：消费者崩溃会留下 `PROCESSING`；定时扫描 + attempt 上限 + 重新入队是 Day 2/6 的可靠性重点。

### 6.2 Day 3 检索的难点

- BM25 与向量各自召回候选，**RRF**：`score = Σ 1/(k + rank)`（k 常用 60），在不知道各检索分数尺度时是稳健的融合方式；要在实现时记录公式、k 值、候选数。
- 权限过滤必须在检索层/过滤条件里生效，不能只在返回后过滤，否则有泄露风险。
- `top_k`、候选数、相似度阈值、Rerank 开关要有配置；没有实测数据不要声称"提升了 xx%"。
- 评测：Hit@5、Recall@5、MRR、引用准确率/覆盖率、拒答正确率、P95 延迟、token 成本；VECTOR/HYBRID(/RERANK) 对比要同语料、同问题、同模型。

### 6.3 Day 4 对话的难点

- 上下文拼装：系统约束（只根据资料回答、引用编号）、检索片段（含来源/编号）、最近历史；超长时截断/压缩，不能让上下文无限增长。
- 引用：模型输出的 `[n]` 必须能映射到本轮返回的 chunk；无效引用不能展示；没有可靠证据时触发拒答。
- SSE：`text/event-stream`，事件 `delta/citations/done/error`；客户端断开时要能取消上游流，消息状态不能丢。
- 安全：Prompt injection、越权访问知识库、模型泄露系统提示、日志记录用户内容与 Key 泄露都要考虑。
- 数据：保存用户问题、助手回答、引用 JSON、token、延迟、模型；失败/取消状态。

## 7. 各部分核心内容（模块地图）

| 模块 | 核心问题 | Day 1 现状 | 后续关键点 |
|---|---|---|---|
| 认证 | 你是谁？每次请求如何证明？ | BCrypt + JWT + 每请求查库 | refresh token/登出、角色（如需要） |
| 知识库 | 资源归属与可见性 | PRIVATE/PUBLIC + 所有者判断 | 团队/租户（如需要）、统计 |
| 文档上传 | 输入可信吗？文件存哪？谁负责清理？ | 校验/本地存储/SHA-256/双表事务 | 内容嗅探、病毒扫描、对象存储、文档删除 |
| 入库任务 | 长任务如何可靠推进？ | 只创建 PENDING | MQ、CAS、状态机、重试、恢复、幂等 |
| 解析/切块 | 如何把文档变成可检索片段？ | 未实现 | Tika/PDFBox、中文、表格、标题路径、overlap |
| Embedding | 文本如何变成向量？维度/成本？ | 未实现 | Provider 抽象、批处理、重试、Mock、维度配置 |
| 索引 | MySQL 与 ES 如何一致？ | 8 张表已建、ES 容器在跑，无索引代码 | mapping、分词器、索引别名/重建、幂等 |
| 检索 | 如何找回真正相关的片段？ | 未实现 | BM25/kNN/RRF/Rerank、权限过滤、评测 |
| 对话 | 如何让答案有据可查、可拒答？ | 未实现 | Prompt、引用校验、SSE、多轮、取消 |
| 评测 | 怎么证明检索/回答更好？ | 未实现 | 固定题集、标注、指标、消融实验、报告 |
| 可观测 | 出问题如何定位？ | traceId（HTTP 内）、Actuator | MQ/异步 trace、Prometheus、结构化日志 |
| 工程化 | 如何稳定交付？ | Flyway、26 单测、验收脚本、文档 | Testcontainers、CI、负载/故障测试 |

## 8. 推荐读代码顺序

1. `src/main/java/io/github/ransakura/rag/RagApplication.java`：启动入口与配置扫描。
2. `src/main/resources/application.yml`、`.env.example`：配置从哪来。
3. `common/web/Result.java`、`common/error/ErrorCode.java`、`common/web/GlobalExceptionHandler.java`：全局约定。
4. `common/trace/TraceIdFilter.java` + `TraceContext.java`：请求追踪。
5. `auth/` 按调用链读：`AuthController` → `AuthService` → `AuthUserDetailsService`/`JwtService` → `JwtAuthenticationFilter` → `SecurityConfig`。
6. `kb/`：Controller → Service（重点看 `requireReadable/requireOwned/update/delete`）→ DTO 校验规则。
7. `document/`：`DocumentController` → `DocumentService.upload` → `LocalFileStorage` / `FileNames`；再看 `ingest` 的实体与 Mapper。
8. `src/main/resources/db/migration/V1__init.sql`：对照表结构读实体。
9. 测试：按测试类对应 Service 阅读，注意 Mockito 验证点。
10. `scripts/day1-acceptance-test.py`：对照真实 API 流程与 DB 校验。
11. 文档：`docs/architecture.md`、`docs/api.md`、`docs/data-model.md`、`docs/day1-report.md`。

## 9. 自测题（Day 1）

1. **JWT 的 payload 是加密的吗？** 不是，只是编码；不能放敏感信息。签名防的是篡改。
2. **为什么 `JwtAuthenticationFilter` 不直接使用 JWT 里的 `uid`？** 项目选择用 `sub=用户名` 查库重新加载用户状态/权限；权限以数据库当前状态为准，因此禁用用户立即生效。`uid` 在该实现中未被过滤器使用。
3. **为什么接口返回 HTTP 200 但 code 非 0？** 项目统一用业务码表达业务结果，便于前端/脚本统一处理；代价是监控不能只看 HTTP 状态码。
4. **JWT 过期后客户端怎么办？** 当前没有 refresh token，客户端需要重新登录（本项目未做刷新机制）。
5. **为什么 `AuthService.register` 先查重、还要 catch DuplicateKeyException？** 查重解决常见提示；唯一索引解决并发竞态。
6. **为什么非所有者访问 PRIVATE 知识库返回 4040 而不是 4030？** 避免泄露资源存在性；PUBLIC 可读、写操作才返回 4030。
7. **`@NotBlank`、`@Size` 等校验在哪触发？** Controller 方法参数上的 `@Valid`（或 `@Validated` 方法级约束），异常由 `GlobalExceptionHandler` 转 4001。
8. **为什么上传要先写磁盘再写数据库？能保证原子性吗？** 文件存储不支持参与 DB 事务；当前是补偿式（DB 失败删文件）。进程崩溃窗口存在，不是分布式事务。
9. **`storageKey` 为什么不用客户端文件名？** 防路径穿越、重名、非法字符；并让展示名与物理位置解耦。
10. **上传后数据库两张表分别是什么状态？** `kb_document.status=PENDING, retry_count=0, chunk_count=0`；`kb_ingest_task.status=PENDING, attempt=0, max_attempts=3`。
11. **为什么 Day 1 就建好 8 张表？** 统一数据模型、减少后续反复迁移；文档明确当前只使用 4 张。
12. **Flyway 与 Hibernate 自动建表有什么区别？** 版本化、可追踪、可回放；避免生产结构漂移。
13. **`MybatisMetaObjectHandler` 为什么用 `setFieldValByName`？** 更新时确保 `updatedAt` 刷新，避免已经加载的旧值让填充失效。
14. **`Result.fail(ErrorCode)` 返回的 HTTP 状态码是多少？** 200；错误在 JSON 的 `code` 中。
15. **`traceId` 怎么生成、怎么清理？** 合法请求头优先，否则生成 32 位 hex UUID；写入 MDC/响应头，`finally` 中 `MDC.remove`。
16. **`documentCount` 怎么统计？** `kb_document` 中该 kb 且 `status != DELETED` 的数量；Day 1 无删除 API。
17. **为什么删除有文档的知识库被拒绝？** 防止文档/任务成为孤儿；没有文档删除接口时这是保守但安全的行为。
18. **为什么 Mockito 要 `mock-maker-subclass`？** 当前 JDK/Windows 环境 inline mock maker self-attach 失败；子类 mock 可运行。
19. **单测有 Mock 为什么还要验收脚本？** 单测不覆盖真实 HTTP 安全链、事务、MyBatis SQL、数据库约束、磁盘；验收脚本覆盖端到端路径。
20. **当前能否声称"实现了 RAG"？** 不能。只有上传/任务落库；解析、切块、Embedding、ES、检索、LLM、SSE、评测都尚未实现。

## 10. 常见误区与边界

- "写了 Redis/RabbitMQ 依赖就等于用了"——不是；Day 1 业务只访问 MySQL 和本地磁盘。
- "表建好了就是功能完成了"——不是；表只是未来数据结构，Day 1 只使用 4 张。
- "上传成功就是解析完成了"——不是；状态只是 PENDING，Day 2 才有消费者。
- "JWT 保证权限"——不，JWT 只证明身份；权限判断在 Service 每个请求查库完成。
- "HTTP 200 就没有错误"——必须以 `code` 判断。
- "只要用了唯一索引就不会有并发问题"——唯一索引只保证唯一约束，仍要处理异常语义与重试。
- "ChatGPT 说这个很常见，所以我写上了"——简历/文档只写仓库真实实现与实测数据。

## 11. 下一步学习提示

- Day 2 前：复习 Spring 事务/异常、MQ 确认、幂等、状态机；读 [architecture.md](architecture.md) 第 8 节的规划。
- 实现 Day 2 时重点写测试：解析/切块纯函数单测、消费者幂等测试、任务状态 CAS、失败重试和恢复；验收脚本加真实 MQ 链路。
- Day 3 检索要保留旧版本基线，先用固定评测集量化，再谈优化。
- Day 4 SSE/LLM 测试用 Mock Provider，避免真实 API 依赖；记录 token/延迟/成本。
- Day 5 写好 `docs/evaluation-report.md`，没有实测的数字不能编造。
- 面试前只看 [resume-project.md](resume-project.md) 与各日 report 中的"证据"，每个数字都能说出处。

## 12. 相关文档

- [README](../README.md)：启动/命令/环境
- [架构说明](architecture.md)：模块/流程/取舍/边界/规划
- [接口文档](api.md)：请求响应/错误码/示例
- [数据模型](data-model.md)：表/索引/枚举/一致性
- [Day 1 验收报告](day1-report.md)：实际环境/验收结果/修复记录
- [后端基础](backend-fundamentals.md)：知识基础与项目映射
- [简历素材](resume-project.md)：当前可写要点与待补能力
