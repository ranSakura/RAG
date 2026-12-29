# 接口文档（Day 2）

> 当前包含已经实现并验证过的 Day 1–Day 2 接口：认证、知识库、文档上传与查询、chunks 列表、重索引、删除；文档入库由 RabbitMQ 异步推进。  
> Day 3+ 的检索、Rerank、会话、SSE 对话尚未实现；其接口设计在实现后再补充，本文不会把规划当作现成 API。  
> 最后更新：2026-12-29（Day 2 完成时）。

## 1. 通用约定

### 1.1 地址与格式

- 默认地址：`http://127.0.0.1:8080`
- 除文件上传外，请求与响应体均为 `application/json; charset=UTF-8`。
- 文件上传使用 `multipart/form-data`，文件字段名为 `file`。
- 时间字段为带时区的 ISO-8601 字符串，例如 `2026-12-29T19:30:00+08:00`；业务时区固定为 `Asia/Shanghai`。
- 当前公开接口：`POST /api/v1/auth/register`、`POST /api/v1/auth/login`。其余业务接口需要 `Authorization: Bearer <token>`。

### 1.2 统一响应

所有接口（包括文件上传）的响应统一为：

```json
{
  "code": 0,
  "message": "success",
  "data": {},
  "traceId": "4d7f1f31cb1e4b7e9b8d9f6a1c2d3e4f"
}
```

| 字段 | 类型 | 说明 |
|---|---|---|
| `code` | int | 0 表示成功；非 0 为业务错误码 |
| `message` | string | 人类可读的描述 |
| `data` | object/array/null | 业务数据；无数据时为 `null` |
| `traceId` | string | 请求追踪 ID；优先沿用合法请求头 `X-Trace-Id`，否则自动生成 |

> **重要约定：** 业务错误、参数校验错误、未认证/无权限都返回 **HTTP 200**，错误由响应体 `code` 表达；真正的未预期异常也走 `code=5000`。不要只检查 HTTP 状态码。

### 1.3 分页响应

分页接口的 `data` 结构为：

```json
{
  "page": 1,
  "size": 20,
  "total": 2,
  "records": []
}
```

- `page` 从 1 开始，默认 1；`size` 默认 20，范围 1–100。
- 越界参数返回 `code=4001`。
- 知识库列表、文档列表按创建时间倒序、id 倒序稳定排序；文档 chunk 列表按 `chunkIndex` 升序（见 5.4）。

### 1.4 请求追踪

客户端可以发送 `X-Trace-Id`，格式需匹配 `[A-Za-z0-9_-]{8,64}`；不合法或缺失时由服务端生成 32 位 UUID。服务端在响应头回写 `X-Trace-Id`，并在日志 MDC 中使用同名 `traceId`。

Day 2 起，文档上传时发送的 `IngestMessage` 会携带当前 traceId；消费者将其写入 MDC，日志中可看到与上传请求相同的 traceId。恢复调度补发的消息使用 `recovery-{taskId}`。traceId 不会自动延续到所有后续异步步骤或跨进程；异步链路不保证全程同一个 traceId。

## 2. 错误码

| code | 枚举 | 含义 |
|---|---|---|
| 0 | `SUCCESS` | 成功 |
| 4001 | `PARAM_ERROR` | 参数校验失败、请求体/参数格式错误、缺少参数、请求方法/Content-Type 不支持 |
| 4010 | `UNAUTHORIZED` | 未登录、token 缺失/过期/签名错误、用户不存在或已禁用 |
| 4030 | `FORBIDDEN` | 已登录但无权访问（例如对 PUBLIC 知识库执行写操作） |
| 4040 | `NOT_FOUND` | 资源不存在；对非所有者的 PRIVATE 知识库也返回 4040，避免泄露资源存在性 |
| 4090 | `CONFLICT` | 唯一约束冲突（如用户名已存在）、当前状态不允许操作（如删除仍有文档的知识库） |
| 4290 | `TOO_MANY_REQUESTS` | 限流（错误码已预留，当前未实现限流） |
| 5000 | `SYSTEM_ERROR` | 未预期系统异常 |
| 6001 | `DOCUMENT_UNSUPPORTED` | 文档类型不支持、文件超出大小限制、multipart 解析失败 |
| 6002 | `DOCUMENT_PROCESS_FAILED` | 文档处理失败（Day 1 本地存储异常同步返回此码；Day 2 异步解析/切块/入库失败会写入文档 `errorMessage` 并以 `FAILED` 状态体现，不会让上传接口直接返回 6002） |
| 6003 | `MODEL_PROVIDER_ERROR` | 模型服务调用失败（错误码已预留；当前 Embedding 调用失败会按入库失败处理并记录错误信息） |
| 6004 | `RETRIEVAL_ERROR` | 检索索引不可用（Day 3+ 预留） |

认证/权限错误统一格式示例：

```json
{"code": 4010, "message": "未登录或 token 已失效", "data": null, "traceId": "..."}
```

## 3. 认证

### 3.1 注册

`POST /api/v1/auth/register`

不需要 token。

请求体：

| 字段 | 类型 | 必填 | 校验 |
|---|---|---|---|
| `username` | string | 是 | 3–32 个字符；只允许字母、数字、下划线 `[A-Za-z0-9_]+`；全局唯一 |
| `password` | string | 是 | 8–64 个字符；服务端用 BCrypt 哈希后保存，永不返回明文 |

```bash
curl -s -X POST http://127.0.0.1:8080/api/v1/auth/register \
  -H "Content-Type: application/json" \
  -d '{"username":"alice_01","password":"Password123"}'
```

成功响应 `data`（`UserView`）：

```json
{
  "id": 1,
  "username": "alice_01",
  "status": "ACTIVE",
  "createdAt": "2026-12-29T19:30:00+08:00"
}
```

说明：注册成功只返回用户信息，**不返回 token**；需再调用登录接口取得 JWT。密码哈希与状态 `ACTIVE` 由服务端设置。

常见错误：

| code | 场景 |
|---|---|
| 4001 | 用户名为空/长度不合法/含非法字符；密码为空/长度不合法 |
| 4090 | 用户名已存在（并发注册时由数据库唯一索引兜底） |

### 3.2 登录

`POST /api/v1/auth/login`

不需要 token。

请求体：

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `username` | string | 是 | 非空 |
| `password` | string | 是 | 非空 |

```bash
curl -s -X POST http://127.0.0.1:8080/api/v1/auth/login \
  -H "Content-Type: application/json" \
  -d '{"username":"alice_01","password":"Password123"}'
```

成功响应 `data`（`AuthResponse`）：

```json
{
  "token": "eyJhbGciOiJIUzI1NiJ9...",
  "user": {
    "id": 1,
    "username": "alice_01",
    "status": "ACTIVE",
    "createdAt": "2026-12-29T19:30:00+08:00"
  }
}
```

- token 使用 HS256 签名；默认有效期 24 小时（`security.jwt.expire`，由 `.env` 的 `JWT_EXPIRE` 控制）。
- 后续请求带 `Authorization: Bearer <token>`。
- 用户名不存在、密码错误或账号被禁用，统一返回 `code=4010`，不区分具体原因。

### 3.3 当前用户

`GET /api/v1/auth/me`

需要 token。成功响应 `data` 为 `UserView`。

```bash
curl -s http://127.0.0.1:8080/api/v1/auth/me \
  -H "Authorization: Bearer <token>"
```

当前用户由 token 用户名重新查询数据库后决定，用户被禁用或删除后旧 token 将无法通过认证。若 token 在筛选链中未解析成功，接口也会返回 4010。

## 4. 知识库

所有知识库接口都需要登录。权限规则：

- **读**：所有者，或 `visibility=PUBLIC` 的任一登录用户；
- **写**（修改、删除、上传）：仅所有者；
- 对非所有者的 `PRIVATE` 资源，读写均返回 4040（不暴露其存在）；对 `PUBLIC` 资源非所有者执行写操作返回 4030。

### 4.1 创建知识库

`POST /api/v1/knowledge-bases`

请求体：

| 字段 | 类型 | 必填 | 校验/默认 |
|---|---|---|---|
| `name` | string | 是 | 非空白，≤64 字符；首尾空白会被 trim |
| `description` | string | 否 | ≤512 字符 |
| `visibility` | string | 否 | `PRIVATE`（默认）或 `PUBLIC` |

```bash
curl -s -X POST http://127.0.0.1:8080/api/v1/knowledge-bases \
  -H "Authorization: Bearer <token>" \
  -H "Content-Type: application/json" \
  -d '{"name":"后端面试资料","description":"Java 后端知识库","visibility":"PRIVATE"}'
```

成功响应 `data`（`KnowledgeBaseVO`）：

```json
{
  "id": 1,
  "name": "后端面试资料",
  "description": "Java 后端知识库",
  "visibility": "PRIVATE",
  "ownerId": 1,
  "documentCount": 0,
  "createdAt": "2026-12-29T19:31:12+08:00",
  "updatedAt": "2026-12-29T19:31:12+08:00"
}
```

错误：4001（名称为空/超长、描述超长）、4010（未登录）。

### 4.2 知识库列表

`GET /api/v1/knowledge-bases?page=1&size=20`

- `page` 默认 1，最小 1；`size` 默认 20，范围 1–100。
- 返回当前用户自己拥有的知识库 + 所有 `PUBLIC` 知识库；不包含其他人的 `PRIVATE`。
- `documentCount` 只统计状态不为 `DELETED` 的文档。

```bash
curl -s "http://127.0.0.1:8080/api/v1/knowledge-bases?page=1&size=20" \
  -H "Authorization: Bearer <token>"
```

响应 `data` 为 `PageResult<KnowledgeBaseVO>`，`records` 元素结构同 4.1。

### 4.3 知识库详情

`GET /api/v1/knowledge-bases/{kbId}`

- 需要读权限。不存在、或无权限的 PRIVATE 资源 → 4040。

成功响应的 `data` 同 4.1。

### 4.4 更新知识库

`PATCH /api/v1/knowledge-bases/{kbId}`

需要所有者权限（非所有者：PUBLIC→4030；PRIVATE→4040）。

请求体三个字段都可选，但**至少提供一个**：

| 字段 | 类型 | 校验 |
|---|---|---|
| `name` | string | 非空白，≤64 字符（trim 后判断） |
| `description` | string | ≤512 字符；注意 `null` 表示不修改，当前没有"清空描述"的专门语义 |
| `visibility` | string | `PRIVATE` / `PUBLIC` |

```bash
curl -s -X PATCH http://127.0.0.1:8080/api/v1/knowledge-bases/1 \
  -H "Authorization: Bearer <token>" \
  -H "Content-Type: application/json" \
  -d '{"visibility":"PUBLIC"}'
```

成功返回更新后的 `KnowledgeBaseVO`。无任何可更新字段 → 4001；名称为空/超长 → 4001。更新使用白名单字段 + 显式 `LambdaUpdateWrapper`，未传字段不会被覆盖。

### 4.5 删除知识库

`DELETE /api/v1/knowledge-bases/{kbId}`

需要所有者权限。只有该知识库下**没有任何非 DELETED 文档**时才允许删除，否则返回 4090。成功时：

```json
{"code": 0, "message": "success", "data": null, "traceId": "..."}
```

> Day 2 已提供文档删除接口（`DELETE /api/v1/documents/{documentId}`）。知识库下仍存在非 `DELETED` 文档时删除知识库会返回 4090；需要先删除其中的文档，再删除知识库。

## 5. 文档

Day 2 支持上传、查询、chunk 列表、重索引和删除。上传后由 RabbitMQ 异步入库，客户端的文档状态会经过 `PENDING → PARSING → CHUNKING → EMBEDDING → INDEXING → READY/FAILED`；当前没有检索、会话或 LLM 问答 API。

### 5.1 上传文档

`POST /api/v1/knowledge-bases/{kbId}/documents`

- 需要登录，且必须是该知识库所有者。
- `Content-Type: multipart/form-data`，文件字段名为 `file`。
- 支持扩展名：`pdf`、`docx`、`md`、`txt`（大小写不敏感，服务端转小写后判断）。
- 单文件最大 20 MB（服务层 20 MB；Spring multipart 配置单文件 20 MB/单请求 21 MB）。
- 清洗后的原始文件名长度最多 255 个字符。
- 返回文档与入库任务 ID，状态固定为 `PENDING`；**不会等待解析/索引**。文档与任务在同一数据库事务内写入，事务提交后发送 RabbitMQ 入库消息；消费者异步推进状态。

```bash
curl -s -X POST http://127.0.0.1:8080/api/v1/knowledge-bases/1/documents \
  -H "Authorization: Bearer <token>" \
  -F "file=@./docs/sample.pdf"
```

成功响应 `data`（`DocumentUploadResponse`）：

```json
{
  "documentId": 1,
  "taskId": 1,
  "fileName": "sample.pdf",
  "status": "PENDING"
}
```

校验/错误映射：

| code | 场景 |
|---|---|
| 4001 | 文件为空、缺少 `file` 字段、文件名过长（>255） |
| 4010 | 未登录/token 无效 |
| 4030/4040 | 无权上传该知识库（PUBLIC 非所有者 4030；PRIVATE 非所有者/不存在 4040） |
| 6001 | 扩展名不在白名单、文件超过 20 MB、上传请求解析失败 |
| 6002 | 本地文件保存失败（接口同步返回；后续事务异常时会清理已写文件） |
| 5000 | 未预期系统异常 |

> 保存细节：磁盘路径为 `./data/files/{kbId}/{uuid}.{ext}`（相对于启动目录）；`storage_key` 由服务端生成，原始文件名仅作展示和校验；服务端计算 SHA-256 并写入 `kb_document.file_sha256`。暂不做内容去重。

### 5.2 文档列表

`GET /api/v1/knowledge-bases/{kbId}/documents?page=1&size=20`

- 需要对应知识库的读权限。
- 排除 `DELETED` 文档，按创建时间/id 倒序。
- 响应 `PageResult<DocumentVO>`。

### 5.3 文档详情

`GET /api/v1/documents/{documentId}`

- 需要该文档所属知识库的读权限；文档不存在或状态为 `DELETED` → 4040；状态为 `DELETING` → 4090。
- 成功返回 `DocumentVO`（以下为 READY 示例）：

```json
{
  "id": 1,
  "kbId": 1,
  "fileName": "sample.md",
  "fileExt": "md",
  "mimeType": "text/markdown",
  "fileSize": 1234,
  "status": "READY",
  "errorMessage": null,
  "chunkCount": 3,
  "retryCount": 1,
  "createdAt": "2026-12-29T19:32:10+08:00",
  "updatedAt": "2026-12-29T19:32:12+08:00",
  "indexedAt": "2026-12-29T19:32:12+08:00"
}
```

状态枚举（Day 2 实际使用）：

| 状态 | 含义 |
|---|---|
| `PENDING` | 上传或重索引后等待消费；若消息未发出/未确认，任务会在恢复调度中重发 |
| `PARSING` | 消费者已认领任务，正在读取文件并解析文本 |
| `CHUNKING` | 正在按章节/页切块 |
| `EMBEDDING` | 正在调用 Embedding Provider（Day 2 验收使用 Mock） |
| `INDEXING` | 正在写 MySQL chunk 与 Elasticsearch |
| `READY` | 入库成功，`chunkCount` 与 `indexedAt` 已更新 |
| `FAILED` | 解析、切块、Embedding、ES 或写库失败；`errorMessage` 给出原因，可通过重索引重试 |
| `DELETING` | 删除事务内的中间状态；删除接口同步完成后即为 `DELETED` |
| `DELETED` | 已删除；详情返回 4040，列表不再包含 |

字段说明：

- `errorMessage`：最近一次失败的原因（最长 1000 字符）；成功时为 `null`。
- `chunkCount`：最近一次成功入库的 chunk 数；入库中或重索引后为 0，READY 后与 `/chunks` 的 `total` 一致。
- `retryCount`：最近一次入库任务的 `attempt`（首次处理成功后为 1，**不是**“重试次数”）；重索引后归零。
- `indexedAt`：成功入库时间；未成功或重索引后为 `null`。
- 状态由 RabbitMQ 消费者异步推进，客户端轮询详情即可；中间状态可能很快跳过。

### 5.4 文档 chunk 列表

`GET /api/v1/documents/{documentId}/chunks?page=1&size=20`

- 需要登录，且必须是该文档所属知识库的所有者。对非所有者：PRIVATE 知识库按 4040 隐藏；PUBLIC 知识库返回 4030。
- 文档不存在或状态为 `DELETED` → 4040。
- `page` 默认 1、最小 1；`size` 默认 20、范围 1–100；越界返回 4001。
- 按 `chunkIndex` 升序返回 `PageResult<ChunkVO>`。文档处理中或失败后通常返回空列表；失败任务的 chunk 会被清理。

`ChunkVO` 字段：

| 字段 | 类型 | 说明 |
|---|---|---|
| `id` | long | chunk 主键 |
| `chunkIndex` | int | 文档内从 0 开始的顺序号，在文档内唯一 |
| `content` | string | 切块文本；PDF 只抽取文本，不保留版面 |
| `tokenCount` | int | token 估算值，非精确模型 tokenizer 计数 |
| `sectionPath` | string/null | Markdown 标题路径（如 `秒杀系统 > 一致性与补偿`）；无章节信息时为 `null` |
| `pageNo` | int/null | PDF 页码（从 1 开始）；非 PDF 通常为 `null` |
| `createdAt` | string | 创建时间（ISO-8601，带时区） |

响应示例：

```json
{
  "page": 1,
  "size": 20,
  "total": 3,
  "records": [
    {
      "id": 10,
      "chunkIndex": 0,
      "content": "……",
      "tokenCount": 420,
      "sectionPath": "秒杀系统 > 一致性与补偿",
      "pageNo": null,
      "createdAt": "2026-12-29T19:32:12+08:00"
    }
  ]
}
```

### 5.5 重索引

`POST /api/v1/documents/{documentId}/reindex`

- 需要登录且必须是文档所属知识库的所有者；没有请求体。
- 只有 `READY` 或 `FAILED` 状态允许重索引；`PENDING`、`PARSING`、`CHUNKING`、`EMBEDDING`、`INDEXING`、`DELETING` → 4090（“当前文档状态不允许重建索引”）。
- 文档不存在或 `DELETED` → 4040；`DELETING` → 4090。
- 成功响应 `data` 为新的 `DocumentUploadResponse`，状态为 `PENDING`，`taskId` 是新任务 ID：

```json
{
  "documentId": 3,
  "taskId": 12,
  "fileName": "day2-acceptance.md",
  "status": "PENDING"
}
```

- 效果：文档状态重置为 `PENDING`，`errorMessage`/`indexedAt` 清空，`chunkCount`/`retryCount` 归零；删除 MySQL 中的旧 chunk；新建一条 `attempt=0, max_attempts=3` 的入库任务；事务提交后发送 RabbitMQ 消息。
- 旧入库任务记录保留，不会删除。旧的 Elasticsearch 文档会在新任务消费时按 `documentId` 删除后重建；在重新入库完成前，MySQL chunk 已清空，ES 中可能短暂保留旧文档，但状态不是 READY，检索侧只应索引/检索 READY 文档（Day 3）。
- 本接口也是耗尽重试后的手动重试入口：处理失败的任务不会自动重新消费，需先修复原因（例如替换磁盘文件、恢复 ES）再调用重索引；若磁盘文件被替换，重索引会处理新内容。
- 发布消息失败或长时间无确认时，任务仍是 `PENDING`，恢复调度会补发（见 5.7）；此时再次调用重索引会返回 4090。

### 5.6 删除文档

`DELETE /api/v1/documents/{documentId}`

- 需要登录且必须是文档所属知识库的所有者；没有请求体。
- 仅 `PENDING`、`READY`、`FAILED` 状态允许删除；处理中（`PARSING`/`CHUNKING`/`EMBEDDING`/`INDEXING`）或 `DELETING` → 4090；文档不存在或 `DELETED` → 4040。
- 处理流程（在一个数据库事务内）：先将状态改为 `DELETING`；若 ES 索引存在则按 `documentId` 删除旧文档；删除 MySQL 中该文档的全部 chunk 与入库任务；将状态改为 `DELETED`；事务提交后再删除本地文件。
- 成功返回 `Result`（`data=null`）。删除成功后：详情与 chunks 请求均返回 4040，文档列表不再包含该文档；之后可删除空知识库（见 4.5）。
- 若 Elasticsearch 删除失败，接口返回 6002（错误信息如“Elasticsearch 删除索引数据失败”/“Elasticsearch 连接失败”），数据库事务回滚，文档和本地文件保留，可稍后重试。若本地文件在事务提交后删除失败，可能留下孤儿文件；这不会让接口回滚失败。
- 删除是同步接口，不提供后台异步清理状态。重复删除同一文档会因已 `DELETED` 返回 4040（不是幂等成功）。

### 5.7 异步入库、失败与恢复（客户端视角）

- 上传接口只保证“文件已保存、文档与任务已落库、消息将在事务提交后发送”，返回 `PENDING`；不等待解析/索引。客户端轮询 `GET /documents/{documentId}`。
- 正常路径：`PENDING` → `PARSING` → `CHUNKING` → `EMBEDDING` → `INDEXING` → `READY`。
- 处理失败：文档和任务置 `FAILED`，`errorMessage` 记录原因，chunk 行清理，并尝试清理 ES 中该文档的数据。**文档级处理失败不会自动重新消费**，需要调用 5.5 重索引；Embedding Provider 自身对网络错误/429/5xx 有有限重试（由 `EMBEDDING_MAX_RETRIES` 等控制），减少偶发失败。
- 发布失败与卡住恢复：后台调度默认每 60 秒扫描。长时间 `PENDING` 的任务会重发消息，发布重试最多 3 次（独立于 attempt），耗尽后置 FAILED；卡在 `PROCESSING` 超过 600 秒的任务，若 `attempt<3` 会重置为 `PENDING` 并重新发布，否则置 FAILED。恢复消息的 traceId 为 `recovery-{taskId}`。
- 消费者使用 Spring AMQP 的默认自动确认（`default-requeue-rejected=false`），Processor 内部捕获处理失败并写 FAILED；正常业务失败不依赖 DLQ 重试。当前没有 Outbox/本地消息表，也没有任务进度查询 API。
- 当前没有真实第三方模型验收：Embedding 默认走 Mock Provider，OpenAI-compatible Provider 已实现但不在 Day 2 验收口径内。

## 6. 已知限制与 Day 3+ 计划接口

Day 2 **已经实现**认证、知识库、文档上传、异步解析/切块/Mock Embedding/MySQL chunk + ES 写入、文档/任务状态机、发布确认与恢复、chunk 列表、重索引和删除。

以下能力**尚未实现**，不要把它们当作当前可调用 API：

- 向量/混合检索 API、RRF 与 Rerank；
- 会话创建/列表、消息历史、带引用的流式 SSE 对话；
- 任务进度查询、文档内容预览/下载、知识库统计、管理端接口；
- 真实 Embedding/LLM Provider 的端到端验收（当前默认 Mock；OpenAI-compatible 客户端只完成实现，未纳入本日验收）；
- 文档级失败自动重试、Outbox、任务重放 API、后台异步删除。

按计划，Day 3 增加检索接口，Day 4 增加会话和流式对话接口；实际路径、请求/响应结构和 SSE 事件会在实现并通过验收后补充到本文件。

## 7. 错误处理补充

- 请求 JSON 语法错误、字段类型不匹配：返回 `code=4001`，错误信息为通用文案。
- 缺少查询参数：返回 4001，并给出缺失参数名；例如 `page` 不是数字时返回 4001。
- 缺少 `file` 字段：`MissingServletRequestPartException` → 4001。
- 上传超过 Spring multipart 限制：`MaxUploadSizeExceededException` → 6001。
- `Content-Type` 不支持或请求方法不支持：4001。
- 数据库完整性冲突（如并发注册同名用户）：`DataIntegrityViolationException` → 4090。
- 未预期异常：`code=5000`，完整堆栈只进服务端日志，不返回给客户端。

## 8. 快速调用流程

```text
1. POST /api/v1/auth/register  (username/password)
2. POST /api/v1/auth/login     → 取 data.token
3. POST /api/v1/knowledge-bases → 取 data.id 作为 kbId
4. POST /api/v1/knowledge-bases/{kbId}/documents (multipart file)
   → 拿到 documentId/taskId，状态 PENDING
5. GET  /api/v1/documents/{documentId} → 轮询，直到 READY 或 FAILED
6. GET  /api/v1/documents/{documentId}/chunks?page=1&size=20 → 查看切块
7. 失败时读取 errorMessage，修复后 POST /api/v1/documents/{documentId}/reindex
8. 不再需要时 DELETE /api/v1/documents/{documentId}
```

- `scripts/day1-acceptance-test.py`：覆盖 Day 1 基础流程、权限、校验、错误码、磁盘文件与 DB 状态，共 26 项；其中 HTTP 24 项可用 `--skip-db-check` 跳过 DB 校验（DB 校验依赖 `docker compose exec`，在无 Docker CLI 权限的环境中会失败）。
- `scripts/day2-acceptance-test.py`：覆盖 Day 2 异步入库、BOM/PDF 解析、ES 中文分词与向量字段、失败与重索引、重复消息幂等、删除清理和权限，共 35 项。详见 [day2-report.md](day2-report.md)。
