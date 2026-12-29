# 接口文档（Day 1）

> 当前只包含已经实现并验证过的 Day 1 接口：认证、知识库、文档上传与查询。  
> Day 2–4 的异步入库状态推进、检索、会话、SSE 对话尚未实现；其接口设计在实现后再补充，本文不会把规划当作现成 API。  
> 最后更新：2026-12-29（Day 1 完成时）。

## 1. 通用约定

### 1.1 地址与格式

- 默认地址：`http://127.0.0.1:8080`
- 除文件上传外，请求与响应体均为 `application/json; charset=UTF-8`。
- 文件上传使用 `multipart/form-data`，文件字段名为 `file`。
- 时间字段为带时区的 ISO-8601 字符串，例如 `2026-12-29T19:30:00+08:00`；业务时区固定为 `Asia/Shanghai`。
- 当前公开接口：`POST /api/v1/auth/register`、`POST /api/v1/auth/login`。其余业务接口需要 `Authorization: Bearer <token>`。

### 1.2 统一响应

除文件上传外，响应统一为：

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
- 列表按创建时间倒序、id 倒序稳定排序。

### 1.4 请求追踪

客户端可以发送 `X-Trace-Id`，格式需匹配 `[A-Za-z0-9_-]{8,64}`；不合法或缺失时由服务端生成 32 位 UUID。服务端在响应头回写 `X-Trace-Id`，并在日志 MDC 中使用同名 `traceId`。当前只在 HTTP 线程内传播，尚未跨 MQ/异步任务传播。

## 2. 错误码

| code | 枚举 | 含义 |
|---|---|---|
| 0 | `SUCCESS` | 成功 |
| 4001 | `PARAM_ERROR` | 参数校验失败、请求体/参数格式错误、缺少参数、请求方法/Content-Type 不支持 |
| 4010 | `UNAUTHORIZED` | 未登录、token 缺失/过期/签名错误、用户不存在或已禁用 |
| 4030 | `FORBIDDEN` | 已登录但无权访问（例如对 PUBLIC 知识库执行写操作） |
| 4040 | `NOT_FOUND` | 资源不存在；对非所有者的 PRIVATE 知识库也返回 4040，避免泄露资源存在性 |
| 4090 | `CONFLICT` | 唯一约束冲突（如用户名已存在）、当前状态不允许操作（如删除仍有文档的知识库） |
| 4290 | `TOO_MANY_REQUESTS` | 限流（错误码已预留，Day 1 没有限流实现） |
| 5000 | `SYSTEM_ERROR` | 未预期系统异常 |
| 6001 | `DOCUMENT_UNSUPPORTED` | 文档类型不支持、文件超出大小限制、multipart 解析失败 |
| 6002 | `DOCUMENT_PROCESS_FAILED` | 文档处理/存储失败（Day 1 本地存储异常会返回此码） |
| 6003 | `MODEL_PROVIDER_ERROR` | 模型服务调用失败（Day 2+ 预留，当前无模型调用） |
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

> 当前没有文档删除接口，因此上传过文档的知识库会被 4090 拒绝，这是 Day 1 的已知限制。

## 5. 文档

Day 1 只支持上传和查询；没有解析、切块、索引、删除或重建 API。

### 5.1 上传文档

`POST /api/v1/knowledge-bases/{kbId}/documents`

- 需要登录，且必须是该知识库所有者。
- `Content-Type: multipart/form-data`，文件字段名为 `file`。
- 支持扩展名：`pdf`、`docx`、`md`、`txt`（大小写不敏感，服务端转小写后判断）。
- 单文件最大 20 MB（服务层 20 MB；Spring multipart 配置单文件 20 MB/单请求 21 MB）。
- 清洗后的原始文件名长度最多 255 个字符。
- 返回文档与入库任务 ID，状态固定为 `PENDING`；**不会等待解析/索引**（这些功能 Day 2 才实现）。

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
| 6002 | 本地文件保存失败（当前会抛业务异常，写盘异常回滚） |
| 5000 | 未预期系统异常 |

> 保存细节：磁盘路径为 `./data/files/{kbId}/{uuid}.{ext}`（相对于启动目录）；`storage_key` 由服务端生成，原始文件名仅作展示和校验；服务端计算 SHA-256 并写入 `kb_document.file_sha256`。暂不做内容去重。

### 5.2 文档列表

`GET /api/v1/knowledge-bases/{kbId}/documents?page=1&size=20`

- 需要对应知识库的读权限。
- 排除 `DELETED` 文档，按创建时间/id 倒序。
- 响应 `PageResult<DocumentVO>`。

### 5.3 文档详情

`GET /api/v1/documents/{documentId}`

- 需要该文档所属知识库的读权限；文档不存在或状态为 `DELETED` → 4040。
- 成功返回 `DocumentVO`：

```json
{
  "id": 1,
  "kbId": 1,
  "fileName": "sample.pdf",
  "fileExt": "pdf",
  "mimeType": "application/pdf",
  "fileSize": 123456,
  "status": "PENDING",
  "errorMessage": null,
  "chunkCount": 0,
  "retryCount": 0,
  "createdAt": "2026-12-29T19:32:10+08:00",
  "updatedAt": "2026-12-29T19:32:10+08:00",
  "indexedAt": null
}
```

状态枚举（当前 Day 1 上传后只会出现 `PENDING`；其余为 Day 2+ 预留）：

`PENDING`、`PARSING`、`CHUNKING`、`EMBEDDING`、`INDEXING`、`READY`、`FAILED`、`DELETING`、`DELETED`。

`errorMessage`、`chunkCount`、`retryCount`、`indexedAt` 当前初始为 `null/0/0/null`；Day 2 才开始更新这些字段。

## 6. 已知限制与 Day 2+ 计划接口

Day 1 **没有**以下接口/能力，不要把它们当作当前可调用 API：

- 文档的异步入库进度轮询、删除、重索引、chunk 列表；
- 向量/混合检索 API 与 Rerank；
- 会话创建/列表、消息历史、SSE 对话；
- 知识库统计、文档内容预览/下载、管理端接口。

按计划，Day 2 实现异步入库链路，Day 3 增加检索接口，Day 4 增加会话和流式对话接口；实际路径、请求/响应结构和 SSE 事件会在实现并通过验收后补充到本文件。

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
5. GET  /api/v1/documents/{documentId} → 检查文档状态/任务已入库
```

`scripts/day1-acceptance-test.py` 按该流程自动验证，并额外覆盖权限、校验、错误码、磁盘文件与 DB 行状态，共 26 项。
