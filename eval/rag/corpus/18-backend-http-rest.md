# Backend: HTTP, REST, Result

## 2. HTTP、REST 与统一响应

### 2.1 请求和响应

- 请求：方法（GET/POST/PATCH/DELETE）、URL、请求头（`Authorization`、`Content-Type`、`Accept`、`X-Trace-Id`）、请求体（JSON、multipart 或 SSE 请求的 JSON body）。
- 响应：状态码、响应头（含 `Content-Type`、`X-Trace-Id`、SSE 的 `Cache-Control`/`X-Accel-Buffering`）、响应体。
- 语义：
  - `GET` 查询，理论上幂等且无副作用（会话列表/消息列表/检索不走 GET）；
  - `POST` 创建或执行动作（注册、登录、上传、**重索引 `POST /documents/{id}/reindex`**、**检索 `POST /knowledge-bases/{kbId}/retrieval`**、**创建会话**、**提问 `POST /chat-sessions/{sessionId}/messages`**）；检索/提问是"动作型 POST"，不是 REST 资源创建；
  - `PATCH` 局部更新（本项目知识库 `name/description/visibility` 的白名单更新）；
  - `DELETE` 删除（**Day 2 文档删除**：状态置 `DELETING`→`DELETED`，清理 chunk/任务/ES，提交后删文件；知识库仍只允许删除没有未删除文档的库；会话/消息没有删除接口）。
- 查询参数用于过滤/分页（`page`、`size`），路径参数用于资源 id（`{kbId}`、`{documentId}`、`{sessionId}`），JSON body 用于结构化输入；文件上传必须用 `multipart/form-data`，不是 JSON。
- Day 2 新增的读取接口：`GET /documents/{documentId}`（轮询状态）、`GET /documents/{documentId}/chunks`（分页查看 chunk，仅所有者）。reindex 是"动作型 POST"，每次调用会创建新的入库任务；只有 `READY`/`FAILED` 状态允许，重复调用在 `PENDING` 后会返回 4090。
- Day 3 新增：`POST /api/v1/knowledge-bases/{kbId}/retrieval`，body `{query, topK?, mode?, rerank?}`；只读、不改数据，但没有做成 GET（查询体较长、语义是"执行一次检索"）。它可以返回 HTTP 200 + `Result<RetrievalResponse>`；同类的"无副作用"不自动等于 GET。
- Day 4 新增：`POST/GET /api/v1/knowledge-bases/{kbId}/chat-sessions`、`GET /api/v1/chat-sessions/{sessionId}/messages?page&size`、`POST /api/v1/chat-sessions/{sessionId}/messages`（body `{question, topK?}`）。提问接口**同时支持两种响应形态**：默认或 `stream=true` 返回 `text/event-stream`（SSE），`stream=false` 返回 JSON `Result<ChatAskResponse>`。流式与非流式共用同一 Service 逻辑，但 HTTP 契约、错误形态、落库时机不同，读代码/写客户端时要分开看。

### 2.2 为什么本项目"HTTP 状态码总是 200，业务码在 body 里"？

本项目的统一响应是：

```json
{"code": 0, "message": "success", "data": {}, "traceId": "..."}
```

错误使用 HTTP 200 + 非 0 `code`（例如 4010、4030、4040、4090、6001、6002）。这是**统一协议约定**，优点是前端和验收脚本只需处理一种响应格式，网关/客户端不因业务失败抛出传输层异常；缺点是：

- 仅看 HTTP 状态码的监控会漏掉 401/403/400 类错误，必须结合 `code`、日志或后续指标；
- 不符合严格的 REST/HTTP 语义（真正 REST 会把未认证映射到 401、无权限映射到 403、冲突映射到 409 等）。

这是项目有意做的取舍，**面试要主动说明**，不要说"HTTP 200 就代表成功"。`GlobalExceptionHandler` 对系统异常也只返回 HTTP 200 + 5000，真实线上应额外暴露 5xx 给监控或单独处理（可作为反问/改进点）。

**异步流程要特别解释**：上传返回 200 + `PENDING` 只表示"受理成功"，不表示解析/索引成功；后续失败不会改变已返回的 HTTP 响应，而是体现在文档 `status=FAILED` 与 `errorMessage` 上。调用方要轮询 `GET /documents/{id}`（或看 chunks），不能把上传接口的 200 当作入库完成。

**SSE 流程要特别解释（Day 4）**：`POST /chat-sessions/{sessionId}/messages` 的流式模式一旦开始，HTTP 状态就是 200、`Content-Type: text/event-stream`；之后的检索失败（6003/6004）、LLM 失败（6003）、未预期异常（5000）都通过 `event: error` 的 `data` 里 `code` 表达，**不会再改 HTTP 状态码，也没有业务 `Result` 包装**；而校验/归属错误发生在流开始之前，仍是 HTTP 200 + JSON `Result`（code 4001/4030/4040）。同一接口"错误长什么样"取决于失败发生在建立流之前还是之后——这是 SSE 与统一响应协议叠加时的真实边界，也是 Day 4 修过 bug 的地方（见 6.3 与 10.3）。

### 2.3 分页

`PageResult<T>` 包含 `page`（从 1 开始）、`size`（1..100）、`total`、`records`。先单独查总数，再查当前页数据（`LIMIT/OFFSET`）。这对正确性和实现难度最友好；大表深分页的优化（游标分页/延迟关联）是后续可扩展话题，当前没有做。Day 2 的 `GET /documents/{id}/chunks` 和 Day 4 的 `GET /chat-sessions/{sessionId}/messages` 都复用这套分页与参数校验（`page>=1`、`size<=100`）。消息列表按 `id ASC` 取（对话时间顺序），会话列表按 `updated_at DESC, id DESC` 取（最近活跃在前）；`total` 与 `records` 是两次查询，不是同一快照——并发写入下 `total` 可能和 `records` 不一致，当前没有用游标/事务快照解决。

### 2.4 接口文档

`springdoc` 自动读取 Controller 和 DTO 生成 OpenAPI JSON，Knife4j 提供 `/doc.html` 页面。注解是活文档，但**字段校验规则、业务异常与权限语义、SSE 事件契约**仍需要手写说明；[api.md](api.md) 就是人工维护的契约，修改接口时要同步。Day 2 新增的 chunks/reindex/delete、Day 3 的 retrieval、Day 4 的 chat-sessions/messages 与 SSE 事件以 Controller 与 `api.md` 为准；OpenAPI 能列出接口/DTO，但不会自动表达 "event: delta/citations/done/error" 的语义。Day 3/4 验收脚本都先检查 OpenAPI 中是否暴露对应接口，再跑功能断言。
