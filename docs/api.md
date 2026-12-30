# RAG 知识库后端 API 文档（Day 1–Day 5，含真实模型、完整评测与集成测试）

> 适用版本：`0.4.0`（Day 5 里程碑，2026-12-30 更新）· 代码与评测提交：`ccb2e3a`（集成测试 + CI）、`e0cc302`（Day 5 评测资产）；真实模型与分词器提交 `79687a5`；Day 3/4 功能提交 `3169ca5` · 最后更新：2026-12-30
>
> 本文覆盖当前已实现的 **19 个业务接口**：认证 3、知识库 5、文档 6、检索 1、会话与消息 4。所有字段、错误码与行为均以当前源码为准；**尚未实现或未经真实验证的能力会明确标注**，不会把规划写成现成 API。分词器 A/B 与真实模型验证见 [evaluation-report.md](evaluation-report.md)；Day 5 固定 60 题检索/回答评测、真实 Rerank 检索对比与 12 个集成测试见 [day5-report.md](day5-report.md)。代码默认仍为 Mock 配置，本机 `.env` 使用过真实 SiliconFlow `BAAI/bge-m3`、DeepSeek `deepseek-flash` 与 `BAAI/bge-reranker-v2-m3`。

**目录**

1. [通用约定](#1-通用约定)
2. [认证接口](#2-认证接口)
3. [知识库接口](#3-知识库接口)
4. [文档接口](#4-文档接口)
5. [检索接口](#5-检索接口)
6. [会话与消息接口（含 SSE）](#6-会话与消息接口含-sse)
7. [权限矩阵](#7-权限矩阵)
8. [配置项与行为](#8-配置项与行为)
9. [已知边界](#9-已知边界)
10. [调用示例](#10-调用示例)
11. [测试与验收入口](#11-测试与验收入口)
12. [变更记录](#12-变更记录)

---

## 1. 通用约定

### 1.1 基地址与数据格式

| 项目 | 约定 |
| --- | --- |
| Base URL | `http://127.0.0.1:8080`（`SERVER_PORT` 可改） |
| 业务接口前缀 | `/api/v1` |
| 请求体 | `application/json`（上传为 `multipart/form-data`，SSE 提问仍为 JSON 请求体） |
| 响应体 | 除 SSE（`text/event-stream`）外，统一为 `Result<T>` JSON，UTF-8 |
| 字段命名 | camelCase |
| 时间格式 | ISO-8601 带时区偏移，例如 `2026-12-29T22:30:00+08:00` |
| 分页参数 | `page` 从 1 开始，默认 `1`；`size` 默认 `20`，范围 `1–100` |
| 单文件上传上限 | `20 MB`（`spring.servlet.multipart`，不可通过 `.env` 覆盖；超限 `6001`） |

### 1.2 统一响应体 `Result<T>`

```json
{
  "code": 0,
  "message": "success",
  "data": {},
  "traceId": "5f2c9a1b7d3e4f60a1b2c3d4e5f60718"
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `code` | int | `0` 表示成功；非 `0` 为业务错误码，见 [1.6](#16-错误码) |
| `message` | string | 成功固定 `"success"`；失败为可读中文说明 |
| `data` | any | 成功时的业务数据；失败为 `null`；无返回值的接口（删除等）成功时也为 `null` |
| `traceId` | string | 本次请求的追踪 ID，与响应头 `X-Trace-Id` 一致 |

**重要约定**：业务错误、参数校验失败、未登录、无权限、资源不存在、冲突等**一律返回 HTTP 200**，由 `code` 表达业务结果。不要依据 HTTP 状态码判断业务是否成功。仅当请求未进入业务处理（如网关 / 容器层错误、SSE 建立后的流内错误）时，才可能出现非 200 或 SSE `error` 事件。

### 1.3 TraceId

- 优先读取请求头 `X-Trace-Id`；合法格式为 `^[A-Za-z0-9_-]{8,64}$`，非法或缺失时由服务端生成 32 位十六进制 UUID。
- 响应头 `X-Trace-Id` 回传最终使用的值；响应体 `traceId` 与之相同。
- 日志通过 MDC 关联；异步入库消息也会携带 TraceId；SSE 的 `error` 事件同样带 `traceId`。

### 1.4 分页结构 `PageResult<T>`

```json
{
  "code": 0,
  "message": "success",
  "data": {
    "page": 1,
    "size": 20,
    "total": 2,
    "records": []
  },
  "traceId": "5f2c9a1b7d3e4f60a1b2c3d4e5f60718"
}
```

- `page < 1` → `4001`，消息 `page 必须大于等于 1`。
- `size < 1` → `4001`，消息 `size 必须大于等于 1`。
- `size > 100` → `4001`，消息 `size 不能超过 100`。
- 分页参数由控制器方法级校验（`@Validated` + `@Min` / `@Max`）处理，错误消息即注解中的文本。
- 所有列表接口只做 `LIMIT/OFFSET` 分页，无游标分页；数据量大时深分页性能未优化。

### 1.5 认证

- 除 `POST /api/v1/auth/register`、`POST /api/v1/auth/login` 以及 Actuator / OpenAPI / Knife4j 端点外，所有接口都需要：
  ```
  Authorization: Bearer <JWT>
  ```
- JWT 为 HS256，默认有效期 `24h`（`JWT_EXPIRE`），密钥来自 `JWT_SECRET`（至少 32 字节；上线前必须替换）。
- 未携带、格式错误、过期、签名不合法，或用户不存在 / 非 `ACTIVE`：`4010`，消息 `未登录或 token 已失效`（登录失败除外，见 2.2）。
- 当前无 refresh token、无登出 / 黑名单、无角色权限（注册用户固定为 `USER`；`ADMIN`、RBAC 未实现）。

### 1.6 错误码

| code | 枚举名 | HTTP | 默认含义与当前触发场景 |
| --- | --- | --- | --- |
| `0` | `SUCCESS` | 200 | 成功 |
| `4001` | `PARAM_ERROR` | 200 | 参数校验失败：Bean Validation、分页越界、枚举 / JSON 解析失败、缺少参数 / 上传字段、不支持的方法或 `Content-Type`；部分服务层校验（如 `query` 去空白后为空、`topK` 越界）也使用该码 |
| `4010` | `UNAUTHORIZED` | 200 | 未登录 / token 无效；登录用户名或密码错误；`/auth/me` 对应用户不可用 |
| `4030` | `FORBIDDEN` | 200 | 已登录但无权限：公开库非所有者的写操作、他人会话的读写 / 提问、私有库非所有者调用检索或会话接口、知识库被转为私有后非所有者继续提问 |
| `4040` | `NOT_FOUND` | 200 | 资源不存在或不可见：知识库 / 文档 / 会话不存在、文档已逻辑删除、私有库非所有者访问知识库详情 / 文档列表 / 上传 / 分块 / 重建 / 删除（防枚举，见 [7](#7-权限矩阵)） |
| `4090` | `CONFLICT` | 200 | 状态冲突：用户名已存在、知识库下仍有文档时删除、文档处于 `DELETING` 或非 `READY` / `FAILED` 时重建、文档状态已变化、删除状态冲突等 |
| `4290` | `TOO_MANY_REQUESTS` | — | **已预留但当前未使用**（无限流 / 配额） |
| `5000` | `SYSTEM_ERROR` | 200 | 未预期异常；SSE 流内未预期异常也使用该码 |
| `6001` | `DOCUMENT_UNSUPPORTED` | 200 | 上传文件为空、大小超过 20 MB、扩展名不在 `pdf / docx / md / txt` 内；`MultipartException` 也归入该码 |
| `6002` | `DOCUMENT_PROCESS_FAILED` | 200 | **入库阶段**失败：解析失败 / 未提取到文本、切块为空、Embedding 失败、ES 批量写入或清理失败等；文档被标记为 `FAILED`，`errorMessage` 记录原因 |
| `6003` | `MODEL_PROVIDER_ERROR` | 200 | 模型 / 检索模型服务错误：查询向量生成失败、Rerank 服务未启用 / 调用失败 / 返回空结果、LLM 调用失败或返回空内容、不支持的 `provider`（Day 2 入库阶段 Embedding 失败仍为 `6002`） |
| `6004` | `RETRIEVAL_ERROR` | 200 | Elasticsearch 检索失败：查询 / 连接 / 响应解析异常；或 ES 不可用导致检索无法完成 |

补充说明：

- 参数校验消息因处理器而异：
  - `@Valid` 请求体 → 第一条字段错误的默认消息，例如 `用户名长度需为 3-32 个字符`、`query 不能为空`、`topK 不能超过 20`；
  - 分页等控制器方法参数 → 注解消息，例如 `size 不能超过 100`；
  - 请求体无法解析（如 `mode` 传入未知枚举值）→ `4001`，消息 `请求体格式错误或字段类型不支持`；
  - 缺少 multipart 字段 → `4001`，消息 `缺少上传文件字段: file`。
- 请求方法不支持（如对只支持 `POST` 的路径发 `GET`）→ `4001`，消息 `请求方法不支持: GET`；不存在的路径 → `4040`，消息 `请求的资源不存在`。

### 1.7 错误响应示例

```json
{
  "code": 4030,
  "message": "无权限访问该知识库",
  "data": null,
  "traceId": "5f2c9a1b7d3e4f60a1b2c3d4e5f60718"
}
```

SSE 建立**之后**发生的错误不返回 `Result`，而是发送 `event: error`（结构见 [6.5](#65-sse-流式提问)）：

```
event:error
data:{"code":6003,"message":"模型服务调用失败","traceId":"5f2c9a1b7d3e4f60a1b2c3d4e5f60718"}
```

---

## 2. 认证接口

### 2.1 注册 `POST /api/v1/auth/register`

匿名可访问。

**请求体**

| 字段 | 类型 | 必填 | 约束 |
| --- | --- | --- | --- |
| `username` | string | 是 | 3–32 个字符，仅 `A-Z a-z 0-9 _`；首尾空白不会自动 trim（`@Pattern` 按原值校验），服务层注册时会 trim 后再查重 / 存储 |
| `password` | string | 是 | 8–64 个字符；BCrypt 哈希存储 |

```json
{ "username": "alice", "password": "password123" }
```

**响应**（`data` 为 `UserView`，**不返回 token**，注册后需调用登录）：

```json
{
  "code": 0,
  "message": "success",
  "data": {
    "id": 1,
    "username": "alice",
    "status": "ACTIVE",
    "createdAt": "2026-12-29T21:00:00+08:00"
  },
  "traceId": "5f2c9a1b7d3e4f60a1b2c3d4e5f60718"
}
```

**错误**

| code | 场景 | message |
| --- | --- | --- |
| `4001` | 用户名 / 密码不满足约束 | 例如 `用户名长度需为 3-32 个字符`、`用户名只能包含字母、数字和下划线`、`密码长度需为 8-64 个字符` |
| `4090` | 用户名已存在（并发下的唯一键冲突也归为 `4090`，消息可能为 `数据冲突或违反唯一约束`） | `用户名已存在` |

### 2.2 登录 `POST /api/v1/auth/login`

匿名可访问。

**请求体**：`{ "username": "alice", "password": "password123" }`（均 `@NotBlank`）。

**响应**：

```json
{
  "code": 0,
  "message": "success",
  "data": {
    "token": "eyJhbGciOiJIUzI1NiJ9...",
    "user": {
      "id": 1,
      "username": "alice",
      "status": "ACTIVE",
      "createdAt": "2026-12-29T21:00:00+08:00"
    }
  },
  "traceId": "5f2c9a1b7d3e4f60a1b2c3d4e5f60718"
}
```

**错误**

| code | 场景 | message |
| --- | --- | --- |
| `4001` | 用户名或密码为空 | `用户名不能为空` / `密码不能为空` |
| `4010` | 用户名不存在、密码错误或用户非 `ACTIVE`（不区分，避免枚举） | `用户名或密码错误` |

### 2.3 当前用户 `GET /api/v1/auth/me`

需要 `Authorization: Bearer <token>`。

**响应**：`data` 为 `UserView`（字段同 2.1）。

**错误**：`4010`，消息 `未登录或 token 已失效`（未携带 / 无效 token，或 token 对应用户已不存在 / 非 `ACTIVE`）。

---

## 3. 知识库接口

知识库字段（`KnowledgeBaseVO`）：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | long | 知识库 ID |
| `name` | string | 名称，1–64 字符（trim 后非空） |
| `description` | string \| null | 描述，≤512 字符，可为 `null` |
| `visibility` | string | `PRIVATE` 或 `PUBLIC`；**创建时省略默认 `PRIVATE`** |
| `ownerId` | long | 所有者用户 ID |
| `documentCount` | long | 未删除（状态 ≠ `DELETED`）的文档数；`DELETING` 文档仍计入 |
| `createdAt` / `updatedAt` | string | ISO-8601 时间 |

### 3.1 创建知识库 `POST /api/v1/knowledge-bases`

**请求体**

| 字段 | 类型 | 必填 | 约束 |
| --- | --- | --- | --- |
| `name` | string | 是 | `@NotBlank`、≤64 字符；服务层 trim 后为空 → `4001` `知识库名称不能为空` |
| `description` | string | 否 | ≤512 字符 |
| `visibility` | string | 否 | `PRIVATE` / `PUBLIC`；**省略或 `null` 时默认 `PRIVATE`**；未知值 → `4001` `请求体格式错误或字段类型不支持` |

```json
{ "name": "Redis 学习库", "description": "Redis 笔记", "visibility": "PRIVATE" }
```

**响应**：`data` 为 `KnowledgeBaseVO`（新建时 `documentCount = 0`，`ownerId` 为当前用户）。

**错误**：`4001`（字段校验失败）；`4010`。

### 3.2 知识库列表 `GET /api/v1/knowledge-bases?page=1&size=20`

**可见范围**：当前用户自己的知识库 + 所有 `PUBLIC` 知识库；按 `createdAt` 倒序、`id` 倒序。私有库不会出现在他人列表中。

**响应**：`data` 为 `PageResult<KnowledgeBaseVO>`。

**错误**：`4001`（分页越界）；`4010`。

### 3.3 知识库详情 `GET /api/v1/knowledge-bases/{kbId}`

**权限**：所有者或公开库；私有库非所有者返回 `4040`（`知识库不存在`，防枚举）；不存在同样 `4040`。

**响应**：`data` 为 `KnowledgeBaseVO`。

### 3.4 更新知识库 `PATCH /api/v1/knowledge-bases/{kbId}`

**权限**：仅所有者；私有库非所有者按 `4040`（防枚举）处理，公开库非所有者 `4030`（`只有知识库所有者可以执行该操作`）。

**请求体**（均可选，但至少传一个；只更新非 `null` 字段）

| 字段 | 类型 | 约束 |
| --- | --- | --- |
| `name` | string | ≤64 字符；`null` 表示不修改；非 `null` 但 trim 后为空 / 过长 → `4001` |
| `description` | string | ≤512 字符；`null` 表示不修改；传 `""` 可清空描述 |
| `visibility` | string | `PRIVATE` / `PUBLIC`；`null` 表示不修改 |

**错误**

| code | 场景 | message |
| --- | --- | --- |
| `4001` | 一个字段都没传 | `没有可更新的字段` |
| `4001` | 名称 / 描述不合法 | `知识库名称不能为空`、`知识库名称不能超过 64 个字符`、`知识库描述不能超过 512 个字符` |
| `4040` | 知识库不存在，或私有库非所有者 | `知识库不存在` |
| `4030` | 公开库非所有者 | `只有知识库所有者可以执行该操作` |

> 说明：当前允许把已有文档的知识库从 `PUBLIC` 改为 `PRIVATE`，不会拒绝；变更后非所有者的检索 / 会话 / 提问会在权限校验处被拒绝（既有会话的 `GET messages` 仍只校验会话归属与登录，见 [7](#7-权限矩阵)）。

### 3.5 删除知识库 `DELETE /api/v1/knowledge-bases/{kbId}`

**权限**：仅所有者（错误映射同 3.4）。

**行为**：若知识库下仍有未删除文档（含 `PENDING`、`READY`、`FAILED`、`DELETING`）→ `4090`，消息 `知识库下仍有文档，无法删除`；否则物理删除知识库行（不是逻辑删除）。

**响应**：`data = null`。

---

## 4. 文档接口

### 4.1 文档状态机

```text
上传 ──► PENDING ──► PARSING ──► CHUNKING ──► EMBEDDING ──► INDEXING ──► READY
              │           │            │             │            │
              └───────────┴────────────┴─────────────┴────────────┴──► FAILED
reindex: READY / FAILED ──► PENDING（重新走入库流水线）
delete : PENDING / READY / FAILED ──► DELETING ──► DELETED（逻辑删除）
```

- 入库成功前，MySQL 旧分块已清空、ES 旧数据在消费时先删后写；`READY` 之前文档不参与检索，分块接口也可能短暂为空。
- 上传后由 RabbitMQ 异步入库，**上传接口只保证事务提交后发出消息，不等待入库完成**。若消息发布失败或长时间卡住，任务保持 `PENDING`，由每 60s 的恢复调度重发；发布 / 超时重试达到 `max_attempts`（创建任务时固定为 3）后置 `FAILED`。
- 同一文件可以重复上传为不同文档；`file_sha256` 仅保存指纹，**没有内容去重 / 秒传**。
- 文档详情（`DocumentVO`）：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | long | 文档 ID |
| `kbId` | long | 所属知识库 ID |
| `fileName` | string | 原始文件名（清洗路径分隔符后保存） |
| `fileExt` | string | `md` / `txt` / `pdf` / `docx` |
| `mimeType` | string | 上传时的 MIME 类型（可为 `application/octet-stream`） |
| `fileSize` | long | 字节数 |
| `status` | string | 见状态机；`DELETED` 不会通过接口返回 |
| `errorMessage` | string \| null | 失败原因；成功后清空 |
| `chunkCount` | int | 分块数；`READY` 后与 `kb_chunk`、ES 文档数一致 |
| `retryCount` | int | 已消耗的入库尝试次数 |
| `createdAt` / `updatedAt` / `indexedAt` | string \| null | 时间；`indexedAt` 仅成功入库后有值 |

### 4.2 上传文档 `POST /api/v1/knowledge-bases/{kbId}/documents`

`Content-Type: multipart/form-data`，文件字段名必须为 `file`（缺少 → `4001` `缺少上传文件字段: file`）。

**权限**：仅知识库所有者；私有库非所有者 `4040`（防枚举），公开库非所有者 `4030`。

**约束**：扩展名必须为 `pdf` / `docx` / `md` / `txt`；空文件、超过 20 MB、不支持的扩展名 → `6001`；文件名过长 → `4001` `文件名不能超过 255 个字符`。

**响应**（同步返回 `PENDING`，不等待解析 / 入库）：

```json
{
  "code": 0,
  "message": "success",
  "data": {
    "documentId": 12,
    "taskId": 15,
    "fileName": "redis-notes.md",
    "status": "PENDING"
  },
  "traceId": "5f2c9a1b7d3e4f60a1b2c3d4e5f60718"
}
```

**错误**

| code | 场景 | message |
| --- | --- | --- |
| `4001` | 缺少文件字段、文件名为空 / 过长、非 multipart 请求 | 例如 `缺少上传文件字段: file`、`文件名不能超过 255 个字符`、`不支持的 Content-Type` |
| `4040` | 知识库不存在，或私有库非所有者 | `知识库不存在` |
| `4030` | 公开库非所有者 | `只有知识库所有者可以执行该操作` |
| `6001` | 空文件 / 超限 / 扩展名不支持 | `上传文件不能为空`、`文件大小超过 20 MB 限制`、`仅支持 pdf、docx、md、txt 文件` |
| `5000` | 文件落盘等未预期异常 | `系统异常，请稍后重试`（或 `6002` 之外的通用错误；以实际响应为准） |

> 上传接口不会因“入库失败”而失败：解析 / Embedding / ES 失败的文档会在异步入库阶段变为 `FAILED`，通过 `GET /documents/{id}` 查看 `errorMessage`。若发布消息失败，接口仍返回成功，任务由恢复调度补偿。

### 4.3 文档列表 `GET /api/v1/knowledge-bases/{kbId}/documents?page=1&size=20`

**权限**：知识库可读（所有者或公开库）；私有库非所有者 `4040`；不存在 `4040`。

**行为**：按 `createdAt` 倒序、`id` 倒序；**不返回 `DELETED`**（`DELETING` 会返回）。

**响应**：`data` 为 `PageResult<DocumentVO>`。

### 4.4 文档详情 `GET /api/v1/documents/{documentId}`

**权限 / 错误**：

| 场景 | 结果 |
| --- | --- |
| 文档不存在，或已 `DELETED` | `4040` `文档不存在` |
| 文档 `DELETING` | `4090` `文档正在删除` |
| 所属私有库非所有者 | `4040` `知识库不存在`（防枚举） |
| 所属公开库非所有者 | 允许查看详情 |

**响应**：`data` 为 `DocumentVO`。

### 4.5 文档分块 `GET /api/v1/documents/{documentId}/chunks?page=1&size=20`

**权限**：**仅所有者**（即使知识库公开）；私有库非所有者 `4040`，公开库非所有者 `4030`（`只有知识库所有者可以执行该操作`）；文档不存在 / 已删除 `4040`；`DELETING` 期间所有者仍可查询。

**行为**：按 `chunkIndex` 升序；`ChunkVO` 字段：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | long | 分块 ID |
| `chunkIndex` | int | 分块在该文档内的序号（从 0 开始，与 ES `_id` 中的 `chunkIndex`、检索 / 引用中的 `chunkId` 对应） |
| `content` | string | 分块文本（Markdown 已去 BOM，标题路径已提取） |
| `tokenCount` | int | 估算 token 数 |
| `sectionPath` | string \| null | 标题路径，例如 `Redis 预扣库存 > 防止超卖` |
| `pageNo` | int \| null | PDF 页码；Markdown / TXT / DOCX 为 `null` |
| `createdAt` | string | 创建时间 |

**响应**：`data` 为 `PageResult<ChunkVO>`（注意：不是 `List`）。**不包含 `documentId`**，调用方需结合路径参数使用。

### 4.6 重建索引 `POST /api/v1/documents/{documentId}/reindex`

**权限**：仅所有者；错误映射同 4.5 / 4.4（不存在 / 已删除 `4040`、`DELETING` `4090`、私有库非所有者 `4040`、公开库非所有者 `4030`）。

**状态要求**：只有 `READY` 或 `FAILED` 可以重建；`PENDING` / `PARSING` / `CHUNKING` / `EMBEDDING` / `INDEXING` → `4090` `当前文档状态不允许重建索引`。

**行为**：清空 MySQL 旧分块 → 状态重置 `PENDING` → 新建入库任务（旧任务保留）→ 事务提交后发布 MQ；消费时会先删除该文档的 ES 旧数据再写入新分块。旧分块在 `PENDING` 时即被清空，ES 旧数据可能短暂保留，直到消费 / 失败清理；期间文档非 `READY`，不参与检索。

**响应**：`data` 为 `DocumentUploadResponse`（`documentId`、`taskId`、`fileName`、`status:"PENDING"`）。

**错误**：`4090`（状态不允许）；`4040` / `4030`（权限 / 不存在）；`4010`。

### 4.7 删除文档 `DELETE /api/v1/documents/{documentId}`

**权限**：仅所有者；错误映射同 4.6。

**状态要求**：`PENDING` / `READY` / `FAILED` 可删除；`DELETING` → `4090` `当前文档状态不允许删除`；不存在 / 已 `DELETED` → `4040` `文档不存在`。

**行为**：状态置 `DELETING` → 同步删除 ES 中该文档的全部文档 → 删除 MySQL 分块与入库任务 → 状态置 `DELETED`（逻辑删除）→ 事务提交后删除本地文件。删除后文档从详情 / 列表 / 分块接口消失（详情与分块返回 `4040`）。

**响应**：`data = null`。

**错误**：`4090`（状态不允许 / 状态变化 / `删除文档失败`）；`4040` / `4030`；`6002`（ES 删除失败：`Elasticsearch 删除索引数据失败` / `Elasticsearch 连接失败` / `构造 ES 删除请求失败`）；`5000`（其他未预期异常）。删除在一个数据库事务内执行：ES 调用失败时事务回滚，文档状态**不会停留在 `DELETING`**，但 ES 中可能已部分删除；由于 ES 调用先于 MySQL 删除，回滚后可能短暂出现「MySQL 仍有分块、ES 已无数据」，重新调用删除或（对 `READY` / `FAILED` 文档）重建索引可恢复。本地文件仅在事务提交后删除。

---

## 5. 检索接口

### 5.1 `POST /api/v1/knowledge-bases/{kbId}/retrieval`

**权限**：知识库可读。不存在 → `4040` `知识库不存在`；私有库非所有者 → `4030` `无权限访问该知识库`（与知识库详情等接口的 `4040` 防枚举不同，检索接口明确返回 `4030`）。公开库任何登录用户可检索。

**请求体**

| 字段 | 类型 | 必填 | 默认 | 约束 / 说明 |
| --- | --- | --- | --- | --- |
| `query` | string | 是 | — | trim 后非空，≤2000 字符；空白 → `4001` `query 不能为空`；超长 → `4001` `query 不能超过 2000 个字符` |
| `topK` | int | 否 | `TOP_K`（默认 5） | 1–20；越界 → `4001`；未传时取 `app.retrieval.default-top-k` |
| `mode` | string | 否 | `HYBRID` | `HYBRID` / `VECTOR`；未知枚举（包括 `BM25`）→ `4001` `请求体格式错误或字段类型不支持` |
| `rerank` | boolean | 否 | 跟随 `RERANK_ENABLED`（默认 `false`） | `false` 强制关闭；`true` 显式要求重排；未启用时显式 `true` → `6003` `Rerank 服务未启用` |

**两种 `mode` 的真实行为（重要）**

| `mode` | 当前实现 | 候选与融合 | 说明 |
| --- | --- | --- | --- |
| `VECTOR` | 仅向量 kNN | ES kNN 取 `max(topK, candidateSize)` 个候选，按 ES `_score` 降序截断 `topK` | 不执行 BM25、不执行 RRF |
| `HYBRID`（默认） | BM25 + kNN 双路 | 两路各取 `max(topK, candidateSize)` 个候选 → 应用层 RRF（`k=60`）融合 → 截断 `topK` | 文档主推路径 |

- 候选数 `candidateSize` 默认 20（`RETRIEVAL_CANDIDATE_SIZE`），实际取 `max(topK, candidateSize)`。
- RRF 公式：每个候选的融合分 `score = Σ 1 / (k + rank)`，`rank` 从 1 开始，`k = 60`（`RETRIEVAL_RRF_K`）；同一路内按 `_id` 去重（重复项只占一个名次），跨路以同一 `_id` 合并累加；按融合分降序取 `candidateSize` 条，同分依赖稳定排序保持合并插入顺序（向量命中在前、仅 BM25 命中在后），没有额外的 `chunkId` 排序键。
- **只检索 `READY` 文档**：查询前先从 MySQL 取该知识库下 `READY` 文档 ID 集合，再以 `kbId` + `documentId` 集合过滤 ES；`PENDING` / `FAILED` / `DELETING` / 已删除文档不会命中。
- 若知识库下没有 `READY` 文档：直接返回空 `hits`，不生成查询向量、不访问 ES（`latencyMs` 仍返回）。
- 查询向量由 `EMBEDDING_PROVIDER` 生成（默认 Mock 确定性向量；2026-12-30 在本机 `.env` 中用真实 SiliconFlow `BAAI/bge-m3`（1024 维，batch 16）验证过入库与查询）；生成失败 / 返回空 → `6003` `查询向量生成失败`。
- ES 检索异常（连接失败、查询失败、响应解析失败）→ `6004`；不静默降级为 BM25-only。
- 检索是**同步**调用；无 Redis 缓存、无限流、无检索日志写入（`kb_retrieval_log` 仍未使用）。

**响应体**（`RetrievalResponse`）

```json
{
  "code": 0,
  "message": "success",
  "data": {
    "query": "Redis 预扣库存如何防止超卖",
    "mode": "HYBRID",
    "latencyMs": 37,
    "hits": [
      {
        "refNo": 1,
        "chunkId": "12:3",
        "documentId": 12,
        "documentName": "redis-notes.md",
        "chunkIndex": 3,
        "sectionPath": "Redis 预扣库存 > 防止超卖",
        "pageNo": null,
        "content": "……预扣库存……防止超卖……",
        "score": 0.03278688524590164
      }
    ]
  },
  "traceId": "5f2c9a1b7d3e4f60a1b2c3d4e5f60718"
}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `query` | string | 回显 trim 后的查询 |
| `mode` | string | 回显请求的 `mode`（缺省 `HYBRID`；仅支持 `VECTOR` / `HYBRID`） |
| `latencyMs` | long | 服务端处理耗时（毫秒） |
| `hits` | array | 按最终排序，最多 `topK` 条；可为空数组 |
| `hits[].refNo` | int | 从 1 开始的引用序号，与对话引用 `[n]` 对应 |
| `hits[].chunkId` | string | `documentId:chunkIndex`（应用层统一生成，不直接取 ES 中的 `chunkId`） |
| `hits[].documentId` | long | 文档 ID |
| `hits[].documentName` | string | 文档文件名 |
| `hits[].chunkIndex` | int | 分块序号 |
| `hits[].sectionPath` | string \| null | 标题路径，可为 `null` |
| `hits[].pageNo` | int \| null | PDF 页码，可为 `null` |
| `hits[].content` | string | 分块原文 |
| `hits[].score` | double | **分数的含义随模式 / Rerank 变化**：`VECTOR` = ES 向量相似度 `_score`；`HYBRID` = RRF 融合分（约 `1/(60+rank)` 量级，通常很小）；启用 Rerank 后 = Rerank 服务返回的相关性分数。**不要跨模式比较 `score` 大小** |

**可选 Rerank 行为**

- 默认 `RERANK_ENABLED=false`：不发起任何 Rerank 请求；请求显式 `"rerank": true` → `6003` `Rerank 服务未启用`。
- `RERANK_ENABLED=true`：请求 `"rerank": false` 可单次关闭；省略或 `true` 时，对**全部候选**（最多 `candidateSize` 个，默认 20）调用 `POST {RERANK_BASE_URL}/rerank`，请求 `top_n = min(topK, 候选数)`，按返回的相关性分数重排并截断 `topK`。HTTP 检索只要 `rerank=true` 且候选非空就重排，不额外检查 `grounded`；对话检索仅在 `grounded=true` 时重排。
- Rerank 调用失败、超时或返回空结果 → `6003`（`Rerank 服务调用失败` / `Rerank 服务未返回有效结果`），**不静默降级**。
- Rerank 客户端（`HttpRerankClient`）按常见 `/rerank` 契约实现（`model` / `query` / `documents` / `top_n` → `results[].index` + `relevance_score|score`）。2026-12-30 已用真实 SiliconFlow `BAAI/bge-reranker-v2-m3` 完成**检索侧**对比（HYBRID Hit@5 0.833333 → 0.904762，延迟约 280.62ms → 580.02ms，见 [day5-report.md](day5-report.md)），但未做带答案评测、未把 Rerank 纳入日常端到端验收，也没有失败/超时故障注入；`RetrievalServiceTest` 用 mock 覆盖启用后的排序、参数与关闭时 `6003`。

**“有依据”（grounding）与检索 API 的关系**

- 检索接口的响应**不包含** `grounded` 字段；grounding 仅用于 Day 4 对话拒答（见 [6.6](#66-对话流程拒答引用与历史)）。
- 规则：`VECTOR` → 最高向量相似度 ≥ `RETRIEVAL_MIN_VECTOR_SCORE`（默认 `0.75`）；`HYBRID` → BM25 有命中，或最高向量相似度 ≥ 阈值。
- 对检索 API 而言，grounding 只影响：开启 Rerank 时是否对候选重排（HTTP 检索在 `rerank` 为 true 且候选非空时执行，不额外检查 grounded；对话检索仅在 grounded 时重排）。在默认配置（Rerank 关闭）下，检索 API 的返回不受 grounding 影响。

**错误汇总**

| code | 场景 | message 示例 |
| --- | --- | --- |
| `4001` | `query` 为空 / 超长、`topK` 越界、`mode` 非法 | `query 不能为空`、`topK 必须在 1 到 20 之间`、`请求体格式错误或字段类型不支持` |
| `4010` | 未登录 / token 无效 | `未登录或 token 已失效` |
| `4030` | 私有库非所有者 | `无权限访问该知识库` |
| `4040` | 知识库不存在 | `知识库不存在` |
| `6003` | 查询向量生成失败、Rerank 未启用 / 调用失败 / 空结果 | `查询向量生成失败`、`Rerank 服务未启用`、`Rerank 服务调用失败`、`Rerank 服务未返回有效结果` |
| `6004` | ES 检索 / 连接 / 解析异常 | `检索索引查询失败`、`检索索引连接失败`、`检索请求或响应解析失败` |
| `5000` | 其他未预期异常 | `系统异常，请稍后重试` |

---

## 6. 会话与消息接口（含 SSE）

### 6.1 创建会话 `POST /api/v1/knowledge-bases/{kbId}/chat-sessions`

**权限**：知识库可读（与检索接口一致：不存在 `4040` `知识库不存在`；私有库非所有者 `4030` `无权限访问该知识库`；公开库任何登录用户可创建）。

**请求体**（可为空对象 `{}` 或省略字段）

| 字段 | 类型 | 必填 | 约束 |
| --- | --- | --- | --- |
| `title` | string | 否 | 默认 `新对话`；`null` / 空白 → `新对话`；`trim` 后 >255 字符 → `4001` `会话标题不能超过 255 个字符`；`@Size(max=255)` 先对未 trim 原值校验 |

```json
{ "title": "Redis 超卖问题" }
```

**响应**（`ChatSessionVO`）：

```json
{
  "code": 0,
  "message": "success",
  "data": {
    "id": 3,
    "kbId": 15,
    "title": "Redis 超卖问题",
    "createdAt": "2026-12-29T22:20:00+08:00",
    "updatedAt": "2026-12-29T22:20:00+08:00"
  },
  "traceId": "5f2c9a1b7d3e4f60a1b2c3d4e5f60718"
}
```

**错误**：`4001`（标题超长 / 请求体格式错误）；`4010`；`4030`；`4040`。

### 6.2 会话列表 `GET /api/v1/knowledge-bases/{kbId}/chat-sessions?page=1&size=20`

**权限**：知识库可读（错误同 6.1）。

**行为**：**只返回当前用户在该知识库下的会话**（即使是公开库，也看不到他人的会话）；按 `updatedAt` 倒序、`id` 倒序。成功回答或**无依据拒答**后 `touch` 会话（刷新 `updated_at`），因此提问过的会话会排到前面；失败轮次不刷新。

**响应**：`data` 为 `PageResult<ChatSessionVO>`。

**错误**：`4001`（分页）；`4010`；`4030`；`4040`。

### 6.3 消息列表 `GET /api/v1/chat-sessions/{sessionId}/messages?page=1&size=20`

**权限**：**仅会话所有者**；会话不存在 → `4040` `会话不存在`；他人会话 → `4030` `无权限访问该会话`。此接口**不重新校验知识库可见性**（知识库转为私有后，会话所有者仍可读取历史；非所有者本来也无法访问该会话）。

**行为**：按 `id` 升序（即对话顺序）；每条消息的 `citations` 从数据库 JSON 解析，损坏时降级为空数组。

**响应**：`data` 为 `PageResult<ChatMessageVO>`：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | long | 消息 ID |
| `role` | string | `USER` / `ASSISTANT` |
| `content` | string | 用户问题或助手回答（拒答时为固定文案） |
| `citations` | array | `USER` 消息恒为 `[]`；`ASSISTANT` 为引用列表（拒答 / 无有效引用时为 `[]`） |
| `promptTokens` | int \| null | `USER` 为 `null`；拒答 `ASSISTANT` 为 `0`；正常回答为模型 usage（Mock 为估算值） |
| `completionTokens` | int \| null | 同上 |
| `model` | string \| null | `USER` 为 `null`；拒答 `ASSISTANT` 为 `null`；正常回答为 `LLM_MODEL` 或 Mock 默认 `mock-chat` |
| `latencyMs` | int \| null | `USER` 为 `null`；`ASSISTANT` 为本次回答耗时（含拒答） |
| `createdAt` | string | ISO-8601 时间 |

`citations[]` 元素（`ChatCitation`）：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `refNo` | int | 引用序号，对应回答中的 `[n]` 与检索结果 `refNo` |
| `chunkId` | string | `documentId:chunkIndex` |
| `documentId` | long | 文档 ID |
| `documentName` | string | 文档文件名 |
| `sectionPath` | string \| null | 标题路径 |
| `pageNo` | int \| null | PDF 页码 |

> 引用对象**不包含** `content` / `score` / `chunkIndex`；需要原文时用检索接口或 `chunkId` 反查。

**错误**：`4001`（分页）；`4010`；`4030`；`4040`。

### 6.4 提问（非流式）`POST /api/v1/chat-sessions/{sessionId}/messages?stream=false`

**权限**：仅会话所有者；会话不存在 `4040` `会话不存在`；他人会话 `4030` `无权限访问该会话`。**提问过程中会再次校验知识库可读性**（见 6.6）。

**请求体**

| 字段 | 类型 | 必填 | 默认 | 约束 |
| --- | --- | --- | --- | --- |
| `question` | string | 是 | — | `@NotBlank`，≤2000 字符；trim 后为空 / 超长 → `4001` |
| `topK` | int | 否 | `TOP_K`（默认 5） | 1–20；越界 → `4001` `topK 必须大于等于 1` / `topK 不能超过 20`（Bean Validation 先拦截）或服务层 `topK 必须在 1 到 20 之间` |

```json
{ "question": "Redis 如何防止超卖？", "topK": 5 }
```

**响应**（`ChatAskResponse`）：

```json
{
  "code": 0,
  "message": "success",
  "data": {
    "userMessageId": 31,
    "assistantMessageId": 32,
    "answer": "根据知识库检索到的资料，相关信息见引用来源。[1]",
    "citations": [
      {
        "refNo": 1,
        "chunkId": "12:3",
        "documentId": 12,
        "documentName": "redis-notes.md",
        "sectionPath": "Redis 预扣库存 > 防止超卖",
        "pageNo": null
      }
    ],
    "usage": { "promptTokens": 312, "completionTokens": 14 },
    "latencyMs": 58,
    "model": "mock-chat"
  },
  "traceId": "5f2c9a1b7d3e4f60a1b2c3d4e5f60718"
}
```

> `answer` 为 Mock LLM 的默认回答模板；`usage` 为估算 / 服务返回的 token 数；`model` 为 `LLM_MODEL`（未配置时 Mock 返回 `mock-chat`）。**无依据拒答**时 `citations=[]`、`usage={"promptTokens":0,"completionTokens":0}`、`model=null`，`answer` 为 `CHAT_REFUSAL_TEXT`（默认 `知识库中没有足够依据`），`assistantMessageId` 仍有效（拒答已落库）。

**错误与消息持久化**

| 场景 | code | 消息落库 |
| --- | --- | --- |
| 参数校验失败（空白 / 超长 / `topK` 越界） | `4001` | 不保存任何消息 |
| 会话不存在 / 非本人 | `4040` / `4030` | 不保存任何消息 |
| 知识库不存在 / 变为不可读 | `4040` / `4030` | **USER 已保存**；不写 ASSISTANT |
| 查询向量生成 / Rerank 失败 | `6003` | 同上 |
| ES 检索失败 | `6004` | 同上 |
| LLM 调用失败 / 返回空 | `6003` | 同上 |
| 其他未预期异常 | `5000` | 同上（USER 可能已保存） |

- **USER 消息先保存，再检索**；任何检索 / 模型 / 系统失败都会保留 USER、不写 ASSISTANT，**不自动重试**。
- 助手消息只在回答成功后写入（拒答视为成功）。
- 错误仍以 HTTP 200 + 非 0 `code` 的 `Result` 返回。

### 6.5 SSE 流式提问

**请求**：`POST /api/v1/chat-sessions/{sessionId}/messages`（不带 `stream` 参数，默认 SSE）或 `?stream=true`；请求体、权限、校验与非流式完全一致。建议带 `Accept: text/event-stream`（服务端不强制）。

**响应头**：`Content-Type: text/event-stream`、`Cache-Control: no-cache`、`X-Accel-Buffering: no`、`X-Trace-Id`。

**事件协议**（无 `id`、无 `retry`、无注释心跳、无 `[DONE]` 哨兵；服务端发送 `done` 或 `error` 后结束流）

| 事件 | 顺序 | `data` 结构 | 说明 |
| --- | --- | --- | --- |
| `delta` | 0..n 次 | `{"content":"..."}` | 增量文本片段；拼接所有 `delta.content` 即完整回答（Mock 默认每次 8 字符、间隔 10ms） |
| `citations` | 1 次，在 `done` 之前 | `{"citations":[...]}` | 引用列表，结构同 6.3；无引用 / 拒答为 `[]` |
| `done` | 1 次，流正常结束 | `{"assistantMessageId":32,"usage":{"promptTokens":312,"completionTokens":14},"latencyMs":58}` | 助手消息已落库；**不包含 `model` 与 `answer`** |
| `error` | 0..1 次，终止事件 | `{"code":6003,"message":"模型服务调用失败","traceId":"..."}` | 检索 / 模型 / 未预期错误；发出后结束流 |

正常成功序列（Mock 25 字回答示例）：

```
event:delta
data:{"content":"根据知识库检索到的资料，"}

event:delta
data:{"content":"相关信息见引用来源。"}

event:delta
data:{"content":"[1]"}

event:citations
data:{"citations":[{"refNo":1,"chunkId":"12:3","documentId":12,"documentName":"redis-notes.md","sectionPath":"Redis 预扣库存 > 防止超卖","pageNo":null}]}

event:done
data:{"assistantMessageId":32,"usage":{"promptTokens":312,"completionTokens":14},"latencyMs":58}
```

无依据拒答序列（空知识库示例）：

```
event:delta
data:{"content":"知识库中没有足够依据"}

event:citations
data:{"citations":[]}

event:done
data:{"assistantMessageId":34,"usage":{"promptTokens":0,"completionTokens":0},"latencyMs":3}
```

**同步错误 vs 流内错误（关键）**

| 发生时机 | 场景 | 返回形式 |
| --- | --- | --- |
| **建立 SSE 之前**（控制器入参校验 / 会话归属校验） | 未登录 `4010`；`question` 空白 / 超长、`topK` 越界 `4001`；会话不存在 `4040`；他人会话 `4030` | **普通 JSON `Result`**，`Content-Type: application/json`（即使请求带 `Accept: text/event-stream`）；不会建立 SSE |
| **建立 SSE 之后** | 知识库不可读 `4030` / 不存在 `4040`；查询向量生成失败 `6003`；ES 失败 `6004`；LLM 失败 `6003`（`模型服务调用失败`）；未预期异常 `5000` | SSE `event: error`；之后流结束；不写 ASSISTANT；USER 已保存则保留 |
| 客户端断开 | 任意时刻 | 取消上游（Mock / OpenAI 流式调用收到取消）；不发送 `error`；不写 ASSISTANT；已保存的 USER 保留 |

> 设计原因：`@Valid` 与 `requireAskable` 在 `SseEmitter` 创建之前执行，由 `GlobalExceptionHandler` 统一转成 JSON；`GlobalExceptionHandler` 显式设置 `Content-Type: application/json`，修复了此前 `Accept: text/event-stream` 时同步错误无法按 JSON 返回的内容协商问题（Day 4 修复，见 [day4-report.md](day4-report.md)）。建立流之后的异常由 `ChatService.askStream` 捕获并发送 `error` 事件，**错误码与 JSON 模式一致**。

**错误码与 message**

| code | 场景 | message |
| --- | --- | --- |
| `4001` | 参数校验（同步） | 同 6.4 |
| `4030` | 他人会话（同步）；知识库变为不可读（流内） | `无权限访问该会话` / `无权限访问该知识库` |
| `4040` | 会话不存在（同步）；知识库不存在（流内） | `会话不存在` / `知识库不存在` |
| `6003` | 查询向量生成失败、Rerank 失败、LLM 失败 / 空内容、不支持的 provider | `查询向量生成失败`、`Rerank 服务未启用` / `Rerank 服务调用失败` / `Rerank 服务未返回有效结果`、`模型服务调用失败`、`模型服务未返回结果`、`模型服务未返回内容`、`不支持的对话 provider: x` |
| `6004` | ES 检索失败 | 以实际异常消息为准 |
| `5000` | 未预期异常 | `系统异常，请稍后重试` |

**其他行为**

- SSE 超时默认 `120000ms`（`CHAT_SSE_TIMEOUT_MS`）；超时 / 容器回调触发取消，不保证发出 `error`。
- 回答完整生成并成功落库后，才发送 `citations` 与 `done`；**流式过程中不会提前写入助手消息**。若客户端在 `done` 前断开，助手消息不落库（已发送的 `delta` 内容也不会保存）。
- `done.assistantMessageId` 对应随后 `GET messages` 中最后一条 `ASSISTANT` 记录；`citations` 事件内容与落库引用一致。
- 生成失败时不会回滚 USER 消息；如需“重试”，客户端需重新发起一次提问（会再写入一条 USER 消息）。
- 不自动重试、不切换降级模型、无断点续传、无 `Last-Event-ID` 重放。

### 6.6 对话流程、拒答、引用与历史

**完整流程（非流式与流式共用）**

1. 校验会话归属（`requireOwned`）→ 校验并 trim `question`、解析 `topK`。
2. **读取历史**：在保存当前问题之前，从该会话加载最近消息（最多 `historyRounds*2 + 4 = 10` 条 `SUCCESS` 消息，倒序查询后恢复时间顺序）；只保留完整的 `USER` + `ASSISTANT` 轮次（不完整 / 连续同角色 / 非 `SUCCESS` 消息被丢弃）；按轮从新到旧累加，超过 `LLM_HISTORY_MAX_TOKENS`（默认 800，估算口径：CJK 1 字符 ≈ 1 token，其他 4 字符 ≈ 1 token）时丢弃最旧完整轮；总轮数 ≤ `LLM_HISTORY_ROUNDS`（默认 3）。当前问题**不**包含在历史中。
3. **先保存 USER 消息**（`role=USER`、`content=trim 后的问题`、`status=SUCCESS`；`citations` 为空，token / model / latency 为 `null`）。
4. **检索**：`mode=HYBRID` 固定，`rerank` 跟随配置（不读取请求中的 `rerank`），`topK` 使用解析后的值；再次校验知识库可读（`4030` / `4040`）。检索结果同时计算 grounding。
5. **无依据拒答**：若 `grounded=false` 或 `hits` 为空 → **不调用 LLM**；保存 `ASSISTANT`（`content=CHAT_REFUSAL_TEXT` 默认 `知识库中没有足够依据`、`citations=[]`、`promptTokens=0`、`completionTokens=0`、`model=null`、`latencyMs` 为本次耗时）；非流式返回 `answer=拒答文案`、`model=null`、`usage=0/0`；流式发送 1 个 `delta`（拒答文案）、`citations`（`[]`）、`done`（`usage=0/0`）。
6. **构造 Prompt 并调用 LLM**：System 提示包含编号来源（`[1]`…`[n]`，含文档名 / 标题路径 / 页码 / 内容）与引用约束；历史按时间顺序；当前问题单独追加。Mock 客户端默认返回带 `[1]` 的固定模板答案；OpenAI 兼容客户端走 `/chat/completions` 流式（`stream=true` + `stream_options.include_usage=true`）。
7. **解析引用**：用正则 `\[(\d+)]` 从回答中提取，只保留 `refNo` 存在于本次检索 `hits` 的引用；按首次出现顺序去重；丢弃越界 / 非法引用。
8. **落库并返回**：成功后保存 `ASSISTANT`（`content` 为完整回答、`citations` JSON、usage、`model`、`latencyMs`），更新会话 `updatedAt`；非流式返回 `ChatAskResponse`；流式先 `citations` 再 `done`。

**要点**

- **拒答仅由检索 grounding 决定**，不做 LLM 二次判断；拒答文案固定（可通过 `CHAT_REFUSAL_TEXT` 配置）。
- **引用不保证答案事实正确**；仅做 `refNo` 合法性与顺序去重；`citations` 只含 `refNo` / `chunkId` / `documentId` / `documentName` / `sectionPath` / `pageNo`。
- **历史只含成功的完整轮次**；失败的 USER 消息（没有对应 ASSISTANT）不会进入后续历史。
- **失败语义**：USER 保留、ASSISTANT 不写；不自动重试；流式错误通过 `error` 事件；客户端断开取消上游。
- **Mock 模式**：默认 `LLM_PROVIDER=mock`，回答与引用为确定性输出，不代表真实生成质量；`LLM_MOCK_FAILURE_COUNT` 可在验收 / 测试中模拟前 N 次可重试失败（实际仍由请求返回 `6003`，不自动重试）。
- **真实模型**：`LLM_PROVIDER=openai` 时使用 `LLM_BASE_URL` / `LLM_API_KEY` / `LLM_MODEL`；OpenAI 兼容流式客户端已在 DeepSeek `deepseek-flash` 上完成真实接口冒烟和 Day 4 验收回归（含流式 SSE、usage 与取消路径的单测）；其他 OpenAI 兼容服务的流式格式/错误体仍可能存在差异。默认仍是 Mock。

---

## 7. 权限矩阵

图例：`✓` 允许；`4040` / `4030` / `4010` / `4090` 为返回错误码；“所有者”指当前登录用户是知识库 / 文档 / 会话的所有者。

| 接口 | 匿名 | 登录用户（公开库 / 公开资源） | 登录用户（私有库 / 私有资源，非所有者） | 资源不存在 / 已删除 |
| --- | --- | --- | --- | --- |
| `POST /auth/register`、`POST /auth/login` | ✓ | ✓ | ✓ | — |
| `GET /auth/me` | `4010` | ✓ | ✓ | `4010`（用户不可用） |
| `POST /knowledge-bases` | `4010` | ✓ | ✓ | — |
| `GET /knowledge-bases` | `4010` | ✓（仅自己的 + 公开） | ✓（仅自己的 + 公开） | — |
| `GET /knowledge-bases/{kbId}` | `4010` | ✓ | `4040`（防枚举） | `4040` |
| `PATCH /knowledge-bases/{kbId}`、`DELETE` | `4010` | `4030`（仅所有者） | `4040`（防枚举） | `4040` |
| `POST /knowledge-bases/{kbId}/documents`（上传） | `4010` | `4030`（仅所有者） | `4040`（防枚举） | `4040` |
| `GET /knowledge-bases/{kbId}/documents` | `4010` | ✓ | `4040`（防枚举） | `4040` |
| `GET /documents/{documentId}` | `4010` | ✓（`DELETING` 时 `4090`） | `4040`（私有库防枚举） | `4040`（已删除 `4040`） |
| `GET /documents/{documentId}/chunks` | `4010` | `4030`（仅所有者） | `4040`（防枚举） | `4040` |
| `POST /documents/{documentId}/reindex` | `4010` | `4030`（仅所有者） | `4040`（防枚举） | `4040`；`DELETING` → `4090` |
| `DELETE /documents/{documentId}` | `4010` | `4030`（仅所有者） | `4040`（防枚举） | `4040`；`DELETING` → `4090` |
| `POST /knowledge-bases/{kbId}/retrieval` | `4010` | ✓ | `4030`（**不是 4040**） | `4040` |
| `POST /knowledge-bases/{kbId}/chat-sessions` | `4010` | ✓ | `4030`（**不是 4040**） | `4040` |
| `GET /knowledge-bases/{kbId}/chat-sessions` | `4010` | ✓（只列自己的会话） | `4030`（**不是 4040**） | `4040` |
| `GET /chat-sessions/{sessionId}/messages` | `4010` | `4030`（他人会话） | `4030`（他人会话；私有库场景同） | `4040` |
| `POST /chat-sessions/{sessionId}/messages` | `4010` | `4030`（他人会话）；提问时若知识库不可读再按 `4030` / `4040` | `4030`（他人会话） | `4040` |

**规则说明**

- **所有者专属操作**：知识库更新 / 删除、上传、分块、重建、删除文档、会话与消息的读写。公开库只放开“读知识库详情 / 列表 / 文档详情 / 文档列表 / 检索 / 创建自己的会话”。
- **防枚举差异（有意保留）**：
  - 私有库的“知识库详情 / 文档列表 / 上传 / 分块 / 重建 / 删除”对非所有者返回 `4040`，不暴露资源存在；
  - Day 3 检索与 Day 4 会话创建 / 列表对私有库非所有者返回 `4030`（`无权限访问该知识库`），更直观；
  - 会话类接口对“他人的会话”返回 `4030`、对“不存在”返回 `4040`。
- **公开库的文档详情**可被任意登录用户查看（含状态、分块数、错误信息），但**分块内容仅所有者可读**（`GET chunks`）——检索是公开库内容的唯一使用入口。
- **会话归属优先于知识库权限**：`GET messages` 只校验会话归属；`POST` 提问在保存 USER 之后会再次校验知识库可读性，因此“会话创建后知识库被转为私有”会让原非所有者用户的后续提问失败（`4030`，USER 消息保留），但历史仍可读。
- 管理员角色、共享会话、团队空间、RBAC **均未实现**。

---

## 8. 配置项与行为

完整环境变量表见 [README §8](../README.md#8-配置项)；与 API 行为直接相关的项如下（均可通过 `.env` 覆盖，未列出的使用 `application.yml` 默认值）。

### 8.1 检索

| 变量 | 默认 | 影响 |
| --- | --- | --- |
| `TOP_K` | `5` | 检索 / 对话未传 `topK` 时的默认值；需在 1–20 内，否则服务层 `4001` |
| `RETRIEVAL_CANDIDATE_SIZE` | `20` | BM25 / kNN 每路候选数；实际候选 = `max(topK, candidateSize)` |
| `RETRIEVAL_RRF_K` | `60` | RRF 平滑常数 |
| `RETRIEVAL_MIN_VECTOR_SCORE` | `0.75` | 向量相似度“有依据”阈值；`VECTOR` 直接使用，`HYBRID` 仅作兜底 |
| `RERANK_ENABLED` | `false` | 是否启用 HTTP Rerank；`false` 时显式 `rerank=true` → `6003` |
| `RERANK_BASE_URL` / `RERANK_API_KEY` / `RERANK_MODEL` | 空 | Rerank 服务地址 / 鉴权 / 模型；`RERANK_ENABLED=true` 时需 `RERANK_BASE_URL` 与 `RERANK_MODEL` 有效（启动校验），否则无法正常重排 |
| `RERANK_TIMEOUT_SECONDS` | `10` | Rerank 请求超时 |

> 上限 `20` 当前写死在 `RetrievalRequest` / 服务常量中，**没有环境变量**；`topK=21` 返回 `4001`。

### 8.2 对话与 LLM

| 变量 | 默认 | 影响 |
| --- | --- | --- |
| `LLM_PROVIDER` | `mock` | `mock` 或 `openai`；其他值在提问时 → `6003` `不支持的对话 provider: x` |
| `LLM_BASE_URL` / `LLM_API_KEY` / `LLM_MODEL` | 空 | OpenAI 兼容 `/chat/completions` 配置；`provider=openai` 时启动校验必填 |
| `LLM_TEMPERATURE` | `0.2` | 采样温度 |
| `LLM_MAX_TOKENS` | `1024` | 单次回答最大 token |
| `LLM_TIMEOUT_SECONDS` | `60` | 模型请求超时 |
| `LLM_HISTORY_ROUNDS` | `3` | 携带的最近完整轮数；`0` 表示不带历史 |
| `LLM_HISTORY_MAX_TOKENS` | `800` | 历史估算 token 上限；超出丢最旧完整轮 |
| `CHAT_REFUSAL_TEXT` | `知识库中没有足够依据` | 无依据拒答文案（同时写入持久化消息） |
| `CHAT_SSE_TIMEOUT_MS` | `120000` | SSE 超时 |
| `LLM_MOCK_DELAY_MS` / `LLM_MOCK_CHUNK_CHARS` | `10` / `8` | Mock 流式分片延迟与字符数 |
| `LLM_MOCK_FAILURE_COUNT` | `0` | Mock 前 N 次调用模拟失败（返回 `6003`，不自动重试） |

### 8.3 其他相关

| 变量 | 默认 | 影响 |
| --- | --- | --- |
| `JWT_SECRET` / `JWT_EXPIRE` | 占位值 / `24h` | 认证 token 签名与有效期 |
| `EMBEDDING_PROVIDER` / `EMBEDDING_BASE_URL` / `EMBEDDING_API_KEY` / `EMBEDDING_MODEL` | `mock` / 空 | 检索查询向量与入库向量；本机已用真实 SiliconFlow `BAAI/bge-m3`（1024 维）验证 `/embeddings` 与批处理；默认仍为 Mock；真实向量下阈值未校准 |
| `APP_STORAGE_DIR` | `./data/files` | 上传文件存储目录（相对启动目录） |

---

## 9. 已知边界

**检索**

- 当前只支持 `VECTOR` / `HYBRID` 两种模式，没有纯 BM25 关键词模式；`mode=BM25` 会按未知枚举在请求解析阶段返回 `4001`。
- 只检索 `READY` 文档；无元数据过滤（仅 `kbId` + `READY` 文档 ID 集合）、无查询改写、无多轮查询重写、无分页、无融合权重、无更多召回路。
- `RETRIEVAL_MIN_VECTOR_SCORE=0.75` 是**未校准的启发式阈值**；`HYBRID` 只要 BM25 有命中就视为有依据，可能返回弱相关结果。当前 `cjk`→IK 的 A/B 也只测了检索指标，未校准该阈值或回答质量。
- `kb_retrieval_log` **未写入**；无检索审计 / 指标 / 缓存 / 限流。
- 默认 Mock Embedding 下，向量相似度不具备语义意义；不能据此评价召回质量。2026-12-30 在本机用真实 SiliconFlow `BAAI/bge-m3`（1024 维）完成了验收回归、分词器 A/B 与 Day 5 固定 60 题评测（详见 [evaluation-report.md](evaluation-report.md) 与 [day5-report.md](day5-report.md)）；评测为小规模合成集与单次运行，没有人工标注或统计显著性。
- Rerank 默认关闭；已用真实 `BAAI/bge-reranker-v2-m3` 做过检索侧对比，但未做带答案评测，也未纳入日常端到端验收；开启后的 HTTP 契约、失败/超时与排序由单测 mock 与 Day 5 脚本覆盖。
- `6004` 仅在 ES 检索 / 连接 / 解析异常时返回；ES 写入失败属于入库阶段，映射为 `6002`。

**对话与 SSE**

- 拒答只由检索 grounding 决定，不做 LLM 事实校验 / 二次判断；引用只做 `[n]` 与 `refNo` 校验，**不保证引用真实支撑回答**。
- 无重新生成 / 编辑 / 删除 / 重命名会话、无消息反馈、无流式中间内容落库、无断点续传 / `Last-Event-ID`、无并发提问锁。
- 失败不自动重试、不降级模型；失败时保留 USER、不写 ASSISTANT。
- 历史为最近 3 轮 / 估算 ≤800 token，估算非真实 tokenizer；仅取完整成功轮次。
- 客户端断开取消上游，但服务端无法保证已生成的部分内容落库（按设计不落库）；断开场景不发送 `error`。
- Mock LLM 的回答与引用是确定性模板，不代表真实生成质量；OpenAI 兼容流式客户端已在 DeepSeek `deepseek-flash` 上完成真实接口冒烟与 Day 4 验收回归，但其他服务、真实超时/断连与大并发仍未覆盖。
- 管理员、共享会话、RBAC、会话删除、消息删除、点赞 / 反馈均未实现。

**通用**

- 无 refresh token、登出 / 黑名单、限流、配额、审计日志、管理员后台；`4290` 未使用。
- 业务错误统一 HTTP 200；客户端必须以 `code` 判断结果。
- 没有 API 版本兼容承诺；`/api/v1` 为当前唯一前缀。
- 验收脚本会累积测试数据；无清理 API。
- 已实现分词器 A/B 评测（20 合成文档 × 30 固定查询，cjk 基线 vs IK 8.11.4，详见 [evaluation-report.md](evaluation-report.md)）与 Day 5 固定 60 题检索/回答评测（详见 [day5-report.md](day5-report.md)），并已跑通 12 个 Testcontainers 集成测试与 GitHub Actions 工作流（后者已实跑通过：run `52763375978`，commit `8943705`）。仍未实现：Rerank 带答案/成本评测、人工语义评测、并发/容量压测、`kb_retrieval_log` 写入、V3 迁移、覆盖率门槛。

---

## 10. 调用示例

以下示例假设服务运行在 `http://127.0.0.1:8080`，已注册用户 `alice / password123`；`jq` 仅用于提取字段。

```bash
BASE=http://127.0.0.1:8080

# 1) 登录
TOKEN=$(curl -s -X POST "$BASE/api/v1/auth/login" \
  -H "Content-Type: application/json" \
  -d '{"username":"alice","password":"password123"}' | jq -r '.data.token')

# 2) 创建私有知识库
KB=$(curl -s -X POST "$BASE/api/v1/knowledge-bases" \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"name":"Redis 学习库","description":"Redis 笔记"}' | jq -r '.data.id')

# 3) 上传 Markdown（等待异步入库，轮询文档详情直到 READY / FAILED）
DOC=$(curl -s -X POST "$BASE/api/v1/knowledge-bases/$KB/documents" \
  -H "Authorization: Bearer $TOKEN" \
  -F "file=@redis-notes.md" | jq -r '.data.documentId')
curl -s "$BASE/api/v1/documents/$DOC" -H "Authorization: Bearer $TOKEN" | jq '.data.status, .data.errorMessage'

# 4) 检索
curl -s -X POST "$BASE/api/v1/knowledge-bases/$KB/retrieval" \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"query":"Redis 预扣库存如何防止超卖","topK":5,"mode":"HYBRID"}' | jq

# 5) 创建会话
SESSION=$(curl -s -X POST "$BASE/api/v1/knowledge-bases/$KB/chat-sessions" \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"title":"Redis 超卖问题"}' | jq -r '.data.id')

# 6) 非流式提问
curl -s -X POST "$BASE/api/v1/chat-sessions/$SESSION/messages?stream=false" \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"question":"Redis 如何防止超卖？","topK":5}' | jq

# 7) 流式提问（默认即 SSE；-N 关闭 curl 缓冲）
curl -N -X POST "$BASE/api/v1/chat-sessions/$SESSION/messages" \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -H "Accept: text/event-stream" \
  -d '{"question":"Redis 如何防止超卖？"}'

# 8) 查看历史消息
curl -s "$BASE/api/v1/chat-sessions/$SESSION/messages?page=1&size=20" \
  -H "Authorization: Bearer $TOKEN" | jq '.data.records'
```

> 上述示例仅作调用示意；字段与错误语义以本文档正文为准。`curl` 的 `-F` 上传、SSE 的 `-N` 行为取决于本机 curl 版本。

---

## 11. 测试与验收入口

| 入口 | 命令（在 `RAG/` 根目录） | 覆盖 |
| --- | --- | --- |
| 单元测试 | `.\mvnw.cmd -s ..\.tmp\mvn-settings.xml test`（普通环境去掉 `-s`） | 88 个 JUnit 测试 / 21 个测试类；含 `RetrievalServiceTest`（9）、`RrfFusionTest`（3）、`EsRetrievalQueryBuilderTest`（2）、`EsChunkIndexerMappingTest`（1）、`ChatServiceTest`（9）、`ChatSessionServiceTest`（7）、`CitationParserTest`（2）、`ChatPromptBuilderTest`（4）、`MockChatClientTest`（4）、`OpenAiCompatibleChatClientTest`（1）等 |
| 集成测试 | `.\mvnw.cmd -s ..\.tmp\mvn-settings.xml verify -Pintegration`；Windows 本机需先设 `DOCKER_HOST=npipe:////./pipe/dockerDesktopLinuxEngine` | 12 个 Testcontainers 测试（2 类）：`IntegrationFlowIT` 10、`FailureRecoveryIT` 2；真实 MySQL / RabbitMQ / Elasticsearch，覆盖入库、检索、非流式/SSE 问答、拒答、reindex、删除、失败恢复与重复 MQ 幂等 |
| Day 3 验收 | `python -X utf8 scripts/day3-acceptance-test.py` | 14 项：HYBRID / VECTOR 检索、来源字段、`refNo` / `topK`、相关章节、非法 `topK`、私有库非所有者 `4030` |
| Day 4 验收 | `python -X utf8 scripts/day4-acceptance-test.py` | 27 项：会话、权限（同步 `4030` JSON、他人会话 `4030`）、空白问题 `4001`、非流式回答与引用、多轮历史、默认 SSE、显式 `stream=true`、SSE 事件与落库一致、空库拒答（非流式 + SSE） |
| 回归 | Day 1 / Day 2 脚本见 [README §6.2](../README.md#62-验收脚本) | Day 2 的入库 / 索引 / 删除是检索与对话的数据前提 |
| 分词器 A/B 评测 | `python -X utf8 scripts/eval_analyzer.py run --label ik`（需已有基线状态，详见 [evaluation-report.md](evaluation-report.md)） | 20 docs × 30 queries；BM25 / API HYBRID / API VECTOR 的 Hit@5 / Recall@5 / MRR；cjk 基线 vs IK 8.11.4（合成集，不测答案质量） |
| Day 5 固定集评测 | `python -X utf8 scripts/eval_rag.py run --mode VECTOR --label full-vector-v1`；另见 `HYBRID`、`HYBRID_RERANK` 与 `--with-answers` 命令 | 60 题（30 single / 12 multi / 14 unanswerable / 4 permission）；检索 Hit@5 / Recall@5 / MRR；带答案时 citation_precision、answerable coverage、拒答、延迟、usage；方法/限制见 [day5-report.md](day5-report.md) |

- Day 3 / Day 4 验收脚本**只覆盖 `HYBRID` 与 `VECTOR`**；Rerank 则在 Day 5 评测脚本中单独做了真实检索对比；SSE `error` 事件、客户端断连与 `6004` 故障注入仍未纳入日常端到端脚本；其中 `6003` 的若干分支由单元测试 mock 覆盖；SSE 断开取消由 `ChatServiceTest` 以 mock 验证。
- 2026-12-30 已在本机 `.env` 用真实 SiliconFlow `BAAI/bge-m3` + DeepSeek `deepseek-flash` 复跑 Day 2 / Day 3 / Day 4，结果 35/35、14/14、27/27；Day 5 另跑 60 题固定集、真实 Rerank 检索对比与 12 个 Testcontainers 集成测试（见 [day5-report.md](day5-report.md)）。Mock 配置仍用于单元测试和无密钥本地运行。
- 详细验证记录见 [evaluation-report.md](evaluation-report.md)、[day3-report.md](day3-report.md)、[day4-report.md](day4-report.md)、[day5-report.md](day5-report.md)；CI 工作流见 `.github/workflows/ci.yml`（已实跑通过：run `52763375978`，commit `8943705`）。

---

## 12. 变更记录

| 版本 / 日期 | 变更 |
| --- | --- |
| Day 1（0.1.0） | 认证（注册 / 登录 / 当前用户）、知识库 CRUD、文档上传（multipart、本地存储、SHA-256、PENDING + 事务后发 MQ）、统一响应 / 错误码 / TraceId、全局异常处理、OpenAPI / Knife4j、Actuator |
| Day 2（0.2.0） | 异步入库（RabbitMQ AUTO ACK + DLX/DLQ / 发布确认 / 任务幂等 / 恢复调度）、Markdown / TXT / PDF / DOCX 解析、600 / 80 切块、Mock / OpenAI 兼容 Embedding、ES `kb_chunks` 写入、文档详情 / 分块 / 重建 / 删除、Markdown BOM 与 ES bulk 中文乱码修复；新增 `6001` / `6002` 语义 |
| Day 3（0.3.0，未单独提交） | 检索接口 `POST /knowledge-bases/{kbId}/retrieval`：`VECTOR` / `HYBRID`（无纯 BM25 模式）、BM25 + kNN 各 20 候选、应用层 RRF `k=60`、`topK` 1–20、可选 HTTP Rerank（默认关闭）、READY 过滤、私有库 `4030`、ES 检索异常 `6004`、查询向量 / Rerank 失败 `6003`、`EsIndexInitializer` 启动初始化（`cjk` 分析器）；`kb_retrieval_log` 仍预留未写入 |
| Day 4（0.4.0，`3169ca5`） | 会话 / 消息接口、`kb_chat_session` / `kb_chat_message` 启用、Mock / OpenAI 兼容流式 LLM、多轮历史（3 轮 / 800 token）、无依据拒答、`[n]` 引用解析、非流式 JSON 与默认 SSE、SSE `delta` / `citations` / `done` / `error` 协议、会话归属与知识库复检、客户端断连取消；修复 SSE 同步错误内容协商与 ASYNC 派发 `AccessDeniedException`；`kb_retrieval_log` 仍未写入，未新增 V3 迁移 |
| 2026-12-30（`79687a5`） | 真实模型接入与验证：SiliconFlow `BAAI/bge-m3`（1024 维）Embedding + DeepSeek `deepseek-flash` LLM（`stream_options.include_usage`）；IK 8.11.4 替换 cjk（`ik_max_word` 索引 / `ik_smart` 检索）；新增 `EsChunkIndexerMappingTest`、`OpenAiCompatibleChatClientTest`；新增评测脚本与 [evaluation-report.md](evaluation-report.md)（20 docs×30 queries；BM25 Hit@5 .966667→1.0、Recall@5 .95→1.0、MRR .95→.983333；API HYBRID/VECTOR 饱和）；Day 2–4 真实模型验收回归 35/35、14/14、27/27；单测 88/21 |
| 2026-12-30 Day 5（`ccb2e3a` / `e0cc302`） | 固定 60 题评测（VECTOR/HYBRID/HYBRID_RERANK 检索、HYBRID + DeepSeek Flash 带答案评测）；真实 Rerank 检索侧对比；DeepSeek `deepseek-flash` 思考模式与 `LLM_MAX_TOKENS=1024` 导致空 content 的 3 轮诊断，评测改用 4096/timeout 120s 后 `chat_errors=0`；新增 12 个 Testcontainers 集成测试与 GitHub Actions CI（ES 测试用 cjk、关闭 security），GitHub Actions run 52763375978 通过；接口数量/契约未变；详见 [day5-report.md](day5-report.md) |

> 版本号：`pom.xml` 当前为 `0.4.0`；Day 3 与 Day 4 的代码都在提交 `3169ca5` 中，没有单独的 Day 3 提交；真实模型接入与分词器评测更新提交为 `79687a5`（2026-12-30）；Day 5 集成测试/CI 提交 `ccb2e3a`，评测资产提交 `e0cc302`。Day 3 / Day 4 / Day 5 的详细实现、验证与修复记录见 [day3-report.md](day3-report.md)、[day4-report.md](day4-report.md)、[day5-report.md](day5-report.md)；真实模型与 cjk→IK 评测见 [evaluation-report.md](evaluation-report.md)；架构与设计见 [architecture.md](architecture.md)；项目总览与配置见 [README](../README.md)。
