# Learning guide: Day 1 flows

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

Day 3/4 的检索接口，以及"按知识库创建/列出会话"接口，改用 `requireReadableForRetrieval`：PRIVATE 非所有者返回 4030（不是 4040），不存在仍 4040；`KnowledgeBaseService` 的 javadoc 说明这是为了便于检索验收区分"不存在"和"无权限"。知识库详情、文档列表等既有接口仍沿用 4040。代价是已登录用户可以通过检索/会话接口探测 PRIVATE 知识库是否存在；这是当前实现的取舍，见 7.2。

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
- 当前读写 7 张表：`kb_user`、`kb_knowledge_base`、`kb_document`、`kb_ingest_task`、`kb_chunk`、`kb_chat_session`、`kb_chat_message`；`kb_retrieval_log` 仍为空（Day 5 评测/检索日志才用）。ES 索引不是 MySQL 表。Day 3/4 没有新增迁移，最新迁移仍是 `V2__ingest_publish_attempts.sql`。
- `MybatisMetaObjectHandler` 的 insertFill 写入 `createdAt/updatedAt`；updateFill 用 `setFieldValByName` 无条件更新 `updatedAt`，避免"先查实体再改某字段，结果更新时间不刷新"的问题。
- 时区：应用固定 `Asia/Shanghai`；`TimeUtils` 负责 `LocalDateTime ↔ OffsetDateTime`；数据库用 `DATETIME(6)` 保存微秒。恢复调度的超时判断用它比较 `updated_at` / `started_at`。
