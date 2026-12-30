# Day 4 验收报告：对话会话、检索增强问答与 SSE 流式输出

> 日期：2026-12-29  
> 代码版本：`0.4.0`（day4）；代码提交 `3169ca5`（Day 3 与 Day 4 同一提交）  
> 当前结论：**Day 4 目标已完成并验证通过**（默认 Mock LLM；OpenAI 兼容流式客户端已实现但**未接真实 API 验证**；SSE 断连取消仅由单测覆盖，未做端到端断连测试）。Day 5 评测与真实模型验证未实现，见 [README](../README.md) §11.1。

> **后续变更（2026-12-30，代码与评测提交 `79687a5`）**：本报告记录 Day 4 当时状态（默认 Mock LLM、OpenAI 兼容客户端未真实验证）。后续已用 DeepSeek `deepseek-flash` 验证非流式/SSE、usage 与引用并重跑 27/27；OpenAI 兼容 ChatClient 补充 `stream_options.include_usage=true`。真实 Rerank、完整答案质量评估等仍未完成。历史正文保留不改。

## 1. Day 4 目标与验收标准

Day 4 在 Day 3 检索之上补齐“会话 + 提问 + 流式回答”，让 RAG 从“可检索”变成“可对话”：

1. **会话 / 消息 API**：
   - `POST /api/v1/knowledge-bases/{kbId}/chat-sessions`（`{title?}`）创建会话，`GET` 同路径按最近更新时间（`updated_at`）倒序分页列出（成功提问 / 拒答会刷新更新时间）；
   - `GET /api/v1/chat-sessions/{sessionId}/messages?page&size` 按消息 ID 升序（对话顺序）分页读取；
   - `POST /api/v1/chat-sessions/{sessionId}/messages`：默认或 `?stream=true` → SSE；`?stream=false` → JSON `Result<ChatAskResponse>`；请求体 `{question, topK?}`；
   - 会话仅所有者可读写；会话不存在 → `4040`，非本人 → `4030`；私有知识库非所有者创建 / 列出会话 → `4030`；
   - 标题缺省或空白 → `新对话`，trim 后不超过 255 字符；会话列表按 `updated_at` 倒序（同值按 `id` 倒序）、消息列表按 `id` 升序；分页 `page ≥ 1`、`size 1–100`（默认 1 / 20）。
2. **检索增强问答流程**：
   - 读取该会话最近 3 轮、估算 ≤ 800 token 的成功历史 → 先保存用户消息 → 检索（`HYBRID` + RRF，复用 Day 3）→ 判定是否有依据；
   - 无依据（`RetrievalOutcome.grounded=false`）：返回固定拒答 `知识库中没有足够依据`，**不调用 LLM**，`usage` 为 0/0、`model` 为 `null`，助手消息仍持久化；
   - 有依据：构造带来源编号的提示词调用 LLM；从回答中解析 `[n]` 引用并只保留有效 `refNo`；成功后才保存助手消息；
   - 失败时保留已保存的 `USER` 消息、不产生 `ASSISTANT`；同步失败按统一错误返回，流式中失败发送 SSE `error` 事件；
   - 客户端断开时取消上游 LLM 流、不再发送事件、不保存不完整回答。
3. **默认 Mock LLM，可切换 OpenAI 兼容流式客户端**：`LLM_PROVIDER=mock` 为默认；`LLM_PROVIDER=openai` 使用 `OpenAiCompatibleChatClient`；真实服务未验证。
4. **SSE 协议**：`Content-Type: text/event-stream`；事件 `delta{content}`、`citations{citations}`、`done{assistantMessageId, usage, latencyMs}`、`error{code, message, traceId}`；`citations` / `done` / `error` 最多出现一次且为终态；不发送 `[DONE]` 哨兵，流结束由连接关闭表示。
5. **数据与兼容**：复用既有 `kb_chat_session` / `kb_chat_message`（V1 已建表，**无新增迁移**）；`kb_retrieval_log` 仍不写入；`V3` 未添加。
6. **验证**：单元测试、Day 4 端到端验收（27 项）、Day 3 / Day 2 / Day 1 回归、文档更新。

**验收标准**：同一会话内完成两轮非流式问答与一轮默认 SSE 问答，回答含 `[1]` 且引用指向真实检索来源；历史按顺序持久化；空知识库拒答且不调用 LLM；非所有者访问与 SSE 同步拒绝返回 `4030`；`mvn test` 与既有验收回归通过。

**明确不在 Day 4 范围**：真实 LLM 质量评估与稳定性、真实 Rerank、Day 5 评测集与指标、会话重命名 / 删除 / 重新生成、消息反馈、断点续传、多轮摘要、管理员 / 共享会话。

## 2. 环境与版本

| 项目 | 值 |
|---|---|
| 构建 / 运行 | JDK 17、Maven Wrapper、Spring Boot 3.2.5 |
| 单元测试 | JUnit 5 + Mockito（`mock-maker-subclass`），19 个测试类 / 86 个用例；Day 4 新增 5 个测试类 26 个用例 |
| MySQL | 8.0，本机 `3307 → 3306`，库 `rag_kb`；Flyway `V1` + `V2`，**Day 4 未新增迁移**；沿用 V1 的 `kb_chat_session` / `kb_chat_message` |
| Elasticsearch | 8.11.4 single-node，`9200`；`kb_chunks`；Day 4 未改检索实现与索引 |
| RabbitMQ | 3.13 management，`5672`（本机管理台 `15673`）；Day 4 验收仍需上传文档并完成入库，故依赖 RabbitMQ |
| 应用 | 8080，`/actuator/health` = `UP` |
| 模型 | 对话 = `mock`（默认，确定性模板 + 分片流式）；Embedding = `mock`；Rerank 关闭；**未接入真实 LLM / Embedding / Rerank** |
| 代码提交 | Day 2：`15ea9bb`；Day 3 + Day 4：`3169ca5` |

> 本地端口覆盖（`3307` / `15673`）沿用 [day2-report.md](day2-report.md) 的说明，不写死为项目默认值。

## 3. 交付物

| 交付项 | 位置 / 证据 |
|---|---|
| 会话 / 消息 API 与流式入口 | `chat/controller/ChatController.java`；`chat/dto/`（`ChatSessionCreateRequest`、`ChatSessionVO`、`ChatMessageVO`、`ChatAskRequest`、`ChatAskResponse`、`ChatCitation`、`ChatUsage`） |
| 会话与历史持久化 | `chat/entity/`（`ChatSession`、`ChatMessage`）、`chat/mapper/`（`ChatSessionMapper`、`ChatMessageMapper`）、`chat/service/ChatSessionService.java`、`chat/enums/ChatRole.java` |
| 问答编排 | `chat/service/ChatService.java`、`ChatPromptBuilder.java`、`CitationParser.java` |
| 流式输出与取消 | `chat/stream/`（`ChatStreamSink`、`SseChatStreamSink`、`ChatStreamSinkException`）、`chat/client/ChatStreamControl.java`、`AtomicChatStreamControl.java`；`config/ChatStreamConfig.java`（SSE 线程池） |
| 模型客户端 | `chat/client/ChatClient.java`、`ChatCompletionRequest.java`、`ChatCompletionResult.java`、`ChatTurn.java`、`MockChatClient.java`、`OpenAiCompatibleChatClient.java`；`config/ChatProperties.java`、`application.yml` 的 `app.chat.*`、`.env.example` 的 LLM / CHAT 变量 |
| 错误处理与安全修复 | `common/exception/GlobalExceptionHandler.java`（SSE 同步错误 JSON 内容协商）、`config/SecurityConfig.java`（`ASYNC` / `ERROR` 派发放行） |
| 自动化验收 | `scripts/day4-acceptance-test.py`（27 项） |
| 单元测试 | `ChatServiceTest`（9）、`ChatSessionServiceTest`（7）、`ChatPromptBuilderTest`（4）、`CitationParserTest`（2）、`MockChatClientTest`（4） |
| 文档 | 更新 README、[api.md](api.md)、[architecture.md](architecture.md)，新增本报告与 [day3-report.md](day3-report.md) |

## 4. 验收结果

### 4.1 单元测试

命令（在 `RAG/` 根目录执行，`JAVA_HOME` 指向 JDK 17）：

```powershell
.\mvnw.cmd -s ..\.tmp\mvn-settings.xml clean package
```

结果：**86 个用例，0 failures，0 errors，0 skipped**（19 个测试类；Day 4 新增部分如下）。

| 测试类 | 数量 | 覆盖点 |
|---|---:|---|
| `chat.service.ChatServiceTest` | 9 | 带检索 / 历史 / 引用的回答与持久化；无依据时不调 LLM 并拒答；LLM 失败 `6003` 且只保留 `USER`；非法 `topK` 在保存提问前拒绝；未知 provider `6003`；流式 `delta → citations → done`；流式拒答；流式 LLM 失败发送 `error` 事件；SSE 断连取消且不发送 `error` |
| `chat.service.ChatSessionServiceTest` | 7 | 创建会话（trim / 默认标题）；超长标题在插入前拒绝；会话列表分页；消息引用 JSON 解析；损坏的引用 JSON 退化为空列表；缺失 / 他人会话；非法分页参数在查库前拒绝 |
| `chat.service.ChatPromptBuilderTest` | 4 | 系统提示词 + 来源 + 按时间顺序的历史；仅保留最近轮次；超 token 预算丢弃最旧完整轮次；忽略未配对消息并裁剪超长会话 |
| `chat.service.CitationParserTest` | 2 | 仅保留有效 `refNo` 并按首次出现顺序去重；无引用 / 无来源时返回空列表 |
| `chat.client.MockChatClientTest` | 4 | 有来源时分片流式输出带 `[1]` 的确定性回答；无来源时返回拒答；失败计数只对前 N 次调用抛可重试的 `ModelProviderException`；首次 `delta` 前取消即停止 |

> 测试限制：**`OpenAiCompatibleChatClient` 没有任何单测，也没有真实 API 调用**；`SseChatStreamSink` 无独立测试；SSE 断连取消、流式错误事件由 `ChatServiceTest` 使用 mock sink / mock client 覆盖，没有真实网络断开或超时测试；`ChatController` 的 `SseEmitter` 生命周期、线程池与 `SecurityConfig` 的 `ASYNC` 放行由 Day 4 端到端验收间接覆盖。

### 4.2 Day 4 端到端验收

前置：应用运行在 8080，MySQL / Elasticsearch / RabbitMQ 可访问；默认 Mock LLM、Mock Embedding、Rerank 关闭。命令：

```powershell
python -X utf8 scripts\day4-acceptance-test.py
# 可选：--base-url http://127.0.0.1:8080 --timeout 45；脚本从 .env 读取 CHAT_REFUSAL_TEXT（缺省按“知识库中没有足够依据”）
```

最终结果（2026-12-29 22:23:19）：**`Day 4 acceptance: passed=27 failed=0`，退出码 0；`KB=15`；SSE 事件序列为 `delta × 4 → citations → done`**。覆盖：

| 类别 | 验证项（摘） | 结果 |
|---|---|---|
| 基础与准备 | Actuator health UP；OpenAPI 暴露两个会话端点与提问端点；两个用户注册 / 登录；创建一个 `PRIVATE` 知识库与一个空知识库（拒答用）；上传含检索标记的 Markdown 到 `READY` | 通过 |
| 会话 | 创建默认标题会话（`新对话`）；自定义标题会话（前后空白被 trim）；列表包含两个会话 | 通过 |
| 权限与校验 | 非所有者无法在私有库创建会话 → `4030`；非所有者读取他人消息 → `4030`；非所有者提问 → `4030`；非所有者 SSE 请求被**同步**拒绝并返回 `4030` 的 JSON（`Content-Type` 不是 `text/event-stream`）；空白问题（`"   "`）→ `4001` | 通过 |
| 非流式问答 | 回答非空且含 `[1]`；`userMessageId` / `assistantMessageId` 为整数；`latencyMs` 为整数；`usage` 含 `promptTokens` / `completionTokens` 且 > 0；`citations` 非空、`chunkId` 以 `documentId:` 开头、与本次检索命中匹配 | 通过 |
| 首轮持久化 | 消息总数 2；`USER` 内容 = 问题、ID 对应；`ASSISTANT` 内容 = 回答、ID 对应、引用与回答一致 | 通过 |
| 第二轮与顺序 | 同会话再问（`检索使用什么融合排序`）；消息总数 4；角色序列 `USER, ASSISTANT, USER, ASSISTANT`；后两条内容 / 引用对应；引用匹配当次检索 | 通过 |
| 默认 SSE | 不传 `stream` 参数：`Content-Type: text/event-stream`；事件 ≥ 3；末尾为 `citations`、`done`，之前全部为 `delta`，无 `error`；分片拼接 = 完整回答 | 通过 |
| 流式持久化 | 消息总数 6；末尾 `USER` / `ASSISTANT`；助手消息 ID = `done.assistantMessageId`；内容 = 流式拼接回答；引用 = 流式 `citations`；`done.usage.completionTokens > 0` | 通过 |
| 显式 `stream=true` | 自定义会话上按序收到 `delta → citations → done` | 通过 |
| 无依据拒答（非流式） | `answer` = `知识库中没有足够依据`；`citations=[]`；`usage={promptTokens:0, completionTokens:0}`；`model` 为 `null`；持久化 2 条且末条为拒答 | 通过 |
| 无依据拒答（SSE） | 事件名恰为 `["delta","citations","done"]`；delta 拼接 = 拒答文本；引用 `[]`；`done.usage` 为 0/0 | 通过 |

**未纳入 Day 4 端到端脚本的项**：流式 `error` 事件（`6003` / `6004` / `5000`）、SSE 超时、真实客户端断开取消、并发 / 线程池排队、`4040`（会话不存在 / 非本人）、`question` 超 2000 字符、`topK` 越界、`size` 越界、会话列表分页、OpenAI 兼容客户端、真实 LLM。其中部分由单测覆盖（见 §4.1、§5），其余仅代码审查或完全未验证，不能按“已验收”对待。

### 4.3 回归

- **Day 3**：在最终修复后重跑 **`14 / 14`**（`KB=17`，22:24:16）；检索接口、RRF 与权限未因对话改动回归。
- **Day 2**：`35 / 35`（`KB=18`，22:24:27）；上传 / 入库 / 重建 / 删除与 ES 清理未回归。
- **Day 1**：HTTP-only **24 / 24**；脚本共 26 项（24 HTTP + 2 DB / 文件），后 2 项需本机 Docker CLI，沙箱不可用，未纳入最终回归。
- **JUnit**：86 / 86（含 Day 1–3 全部用例）。
- 复跑顺序：Day 4（22:23:19，`KB=15`）→ Day 3（22:24:16，`KB=17`）→ Day 2（22:24:27，`KB=18`）；各脚本自建用户与知识库，互不依赖；测试数据保留在本地库 / ES。

## 5. 关键实现说明

### 5.1 会话与消息 API

- **创建会话** `POST /api/v1/knowledge-bases/{kbId}/chat-sessions`：`requireReadableForRetrieval(kbId, userId)`（缺失 `4040`；私有库非所有者 `4030`）；`title` 可为空 / 省略 → `新对话`，否则 trim；trim 后 > 255 字符 → `4001 会话标题不能超过 255 个字符`。
- **会话列表** `GET /api/v1/knowledge-bases/{kbId}/chat-sessions`：同样的可读性校验；`page` 默认 1、`size` 默认 20（`@Min(1)`，`size @Max(100)`）；按 `updated_at DESC, id DESC`；返回 `Result<PageResult<ChatSessionVO>>`（`page`、`size`、`total`、`records`）。`ChatSessionService.touch` 在**成功回答与无依据拒答**后更新会话 `updated_at`，因此提问后会话会排到列表前面；失败轮次不 `touch`。
- **消息列表** `GET /api/v1/chat-sessions/{sessionId}/messages`：`requireOwned(sessionId, userId)`（不存在 → `4040 会话不存在`；非本人 → `4030 无权限访问该会话`），**不重新校验知识库可见性**（所有者仍可读历史）；分页默认同上；按消息主键升序；`citations` 从库内 JSON 解析，损坏时退化为 `[]`。
- **提问** `POST /api/v1/chat-sessions/{sessionId}/messages`：`stream=false` 返回 `Result<ChatAskResponse>`；`stream=true` 或不带 `stream` 返回 SSE；`question` `@NotBlank` + `@Size(max=2000)`，`topK` 可选（默认 5，范围 1–20，服务层 `resolveTopK` 兜底，越界 `4001`）。
- 消息角色仅 `USER` / `ASSISTANT`；`USER` 保存裁剪后的提问与 `SUCCESS` 状态；`ASSISTANT` 保存回答、引用 JSON、token 用量、模型名、延迟与 `SUCCESS` 状态；`ChatSessionService.touch` 更新会话 `updatedAt`。
- **分页与错误约定**：`PageResult` 字段为 `page`、`size`、`total`、`records`；参数校验失败按统一异常处理返回 `4001`（如 `page 必须大于等于 1`、`size 不能超过 100`）。

### 5.2 问答链路（非流式 `ask` 与流式 `askStream`）

1. 会话归属校验（`requireOwned`）→ 规范化问题（trim；空 / 超长 `4001`）→ 解析 `topK`；
2. 读取历史：取最近 `rounds × 2 + 4` 条（默认 10）`status='SUCCESS'` 消息（`ORDER BY id DESC`），反转为时间顺序后交给 `ChatPromptBuilder`；历史包含成功轮次的 `USER` 与 `ASSISTANT`，失败轮次残留的 `USER` 因未配对而被提示词构造器忽略；
3. **先保存 `USER` 消息**（失败也保留）；
4. `retrievalService.retrieveForChat(kbId, userId, question, topK)`：固定 `HYBRID`，`rerank` 跟随配置，返回 `RetrievalOutcome`（`response`、`grounded`、`topVectorScore`、`bm25HitCount`）；检索阶段再次校验知识库可读性（如知识库被删除 / 改为私有，`4040` / `4030`；此时提问已保存）；
5. `grounded=false` 或 `hits` 为空（`hasEvidence=false`）：**不调用 LLM**，返回 / 流式发送固定拒答 `知识库中没有足够依据`，保存助手消息（`citations=[]`、`usage=0/0`、`model=null`）并 `touch` 会话；`latencyMs` 从进入 `ask` / `askStream` 起计（覆盖检索、LLM 调用（如有）、落库与 `touch`），非流式随响应返回、流式随 `done` 返回；
6. 有依据：`ChatPromptBuilder` 生成 `system`（规则 + 编号来源，含 `documentName` / `sectionPath` / `pageNo` / `content`）与历史 `user` / `assistant` + 当前 `user` 消息；解析 provider（未知 → `6003 不支持的对话 provider: <name>`）；调用 `ChatClient.stream`；
7. 最终回答为空 / 无结果 → `6003`（`模型服务未返回内容` / `模型服务未返回结果`）；否则 `CitationParser` 解析 `[n]` 并只保留有效 `refNo`；
8. 成功后保存 `ASSISTANT` 消息并 `touch`；非流式返回 `ChatAskResponse`，流式发送 `citations` → `done`；
9. 失败：`ModelProviderException` → 非流式 `6003 模型服务调用失败`，流式发送 `error{code:6003, message:"模型服务调用失败"}`；`BizException` 原样透传错误码；其他异常 → `5000`。**任何失败都不保存 `ASSISTANT`**，也不发送 `citations` / `done`。
10. 无自动重试、无降级回答、无部分回答落库。

### 5.3 SSE 协议与线程模型

- **默认流式**：`POST .../messages` 不带 `stream` 或 `stream=true` 即 SSE；带 `stream=false` 走 JSON。同步校验（会话归属、`@Valid` 参数等）在创建 `SseEmitter` 之前完成，校验失败按统一 JSON `Result` 返回，不建立 SSE。
- **响应**：`Content-Type: text/event-stream`；响应头 `Cache-Control: no-cache`、`X-Accel-Buffering: no`；超时 `CHAT_SSE_TIMEOUT_MS`（默认 120000 ms）。
- **事件**（`event: <name>\ndata: <json>\n\n`）：
  - `delta`：`{"content":"..."}`，可多次；
  - `citations`：`{"citations":[...]}`，有依据回答成功时一次；拒答时为空数组；
  - `done`：`{"assistantMessageId":..,"usage":{"promptTokens":..,"completionTokens":..},"latencyMs":..}`，成功终态；
  - `error`：`{"code":..,"message":"..","traceId":".."}`，失败终态（`traceId` 取自当前请求 MDC）；无 `[DONE]` 哨兵、无 `id` / `retry`。
- **执行模型**：`ChatController` 在独立线程池 `chatStreamExecutor`（core 2 / max 8 / queue 50，`chat-stream-` 前缀，优雅关闭等待 10s）中执行 `askStream`，避免阻塞 Servlet 线程；请求线程立即返回 `SseEmitter`。`SseChatStreamSink` 写入 `delta`，并在终态写 `citations` / `done` / `error`；写失败抛 `ChatStreamSinkException`。
- **取消与断开**：`emitter.onCompletion` / `onTimeout` / `onError` → `control.cancel()`；`onTimeout` 额外 complete 并记 `SSE 对话超时`；上游 `OpenAiCompatibleChatClient` 通过 `control.onCancel` 取消 HTTP future；`MockChatClient` 在分片间检查取消。客户端断开时 `ChatService` 捕获 `ChatStreamSinkException`，取消上游、不发送 `error`、不保存助手消息、不 `touch`。
- **错误**：`error` 事件写入后由控制器 `finally` 完成 emitter（`emitStreamError` 本身不调用 `cancel`；若发送 `error` 时连接已断开，捕获 `ChatStreamSinkException` 并 `cancel`）；流式阶段无法再改 HTTP 状态，统一以 SSE `error` 表达。

### 5.4 历史、提示词与引用

- **历史**：默认 3 轮、800 token（`LLM_HISTORY_ROUNDS` / `LLM_HISTORY_MAX_TOKENS`）；`ChatPromptBuilder` 仅保留成对的 `user` / `assistant` 轮次，超预算时从最旧完整轮次开始丢弃；系统提示词要求“仅根据来源回答、使用 `[n]` 引用、信息不足时明确说明”；来源按 `refNo` 编号列出 `documentName`、`sectionPath`、`pageNo`（如有）与 `content`。
- **Token 估算**：无真实 tokenizer；`TokenEstimator` 按 CJK 字符约 1 token、其他字符约 4 字符 / token 粗估，仅用于历史预算与 `usage` 兜底；真实 usage 优先采用客户端返回值（Mock 为估算）。
- **引用解析**：`CitationParser` 以 `\[(\d+)]` 匹配回答中的编号，只保留本次检索命中的 `refNo`，按首次出现顺序去重；回答文本保留 `[n]` 标记；`citations` 元素字段为 `refNo`、`chunkId`、`documentId`、`documentName`、`sectionPath`、`pageNo`；不支持 `[1,2]`、`[1-3]` 等写法，也不做事实核验。
- **拒答**：固定文案 `知识库中没有足够依据`（`CHAT_REFUSAL_TEXT` 可覆盖）；判定仅来自检索 grounding，不做二次 LLM 校验，不区分“未检索到”与“分数不足”的文案。

### 5.5 模型客户端

- **`MockChatClient`**（默认）：`provider=mock`；模型名缺省 `mock-chat`；有来源时生成确定性、带 `[1]` 的模板回答，无来源时返回拒答；按 `LLM_MOCK_CHUNK_CHARS`（8 字符）分片、`LLM_MOCK_DELAY_MS`（10 ms）间隔流式输出；`LLM_MOCK_FAILURE_COUNT` 可让前 N 次调用抛 `ModelProviderException("Mock 模型服务暂时不可用", true)`；取消后立即停止。仅用于联调 / 验收，不代表回答质量。
- **`OpenAiCompatibleChatClient`**（`provider=openai`）：POST `{LLM_BASE_URL}/chat/completions`，请求体 `{model, messages, temperature, max_tokens, stream:true}`，`Authorization: Bearer <LLM_API_KEY>`，`Accept: text/event-stream`；解析 SSE `data:` 行，读取 `choices[0].delta.content`、`usage.prompt_tokens` / `completion_tokens`、`model`，`[DONE]` 结束；非 2xx → `模型服务返回 HTTP <status>[: body]`（408 / 429 / 5xx 标记为可重试，但**没有重试实现**）；连接 / 整体超时 `LLM_TIMEOUT_SECONDS`（默认 60）→ `模型服务调用超时`，流读取超时 → `模型服务流读取超时`；配置不完整 → `OpenAI 兼容对话配置不完整`；**无单测、未接真实 API 验证**，SSE 字段与错误格式按 OpenAI 兼容约定实现。
- 配置：`app.chat.*`（`LLM_PROVIDER`、`LLM_BASE_URL`、`LLM_API_KEY`、`LLM_MODEL`、`LLM_TEMPERATURE` 0.2、`LLM_MAX_TOKENS` 1024、`LLM_TIMEOUT_SECONDS` 60、`LLM_HISTORY_ROUNDS` 3、`LLM_HISTORY_MAX_TOKENS` 800、`CHAT_REFUSAL_TEXT`、`CHAT_SSE_TIMEOUT_MS` 120000、`LLM_MOCK_DELAY_MS` 10、`LLM_MOCK_CHUNK_CHARS` 8、`LLM_MOCK_FAILURE_COUNT` 0）；完整环境变量见 `.env.example` 与 [README](../README.md) §8.4。

### 5.6 错误处理、安全与可观测性

- **统一错误体**：`GlobalExceptionHandler` 所有分支返回 `ResponseEntity<Result<Void>>` 且显式 `Content-Type: application/json`；`BizException` 透传 `code` / `message`；参数校验 / 绑定 / 反序列化 / 缺参 / 方法或媒体类型不支持 → `4001`；上传超限 → `6001`；未知资源 → `4040`；数据完整性冲突 → `4090`；未预期异常 → `5000`。校验错误取第一条字段消息。
- **权限**：`/api/v1/auth/**`、`/actuator/health`、`/v3/api-docs/**`、`/swagger-ui/**`、`/swagger-ui.html` 放行；其余需 JWT。未认证 → `4010 未登录或 token 已失效`；拒绝访问 → `4030 无权限访问该资源`；`ASYNC` / `ERROR` 派发放行仅用于已授权请求的异步完成与错误再派发，初始 `REQUEST` 仍要求认证与控制器内归属校验。
- **Trace**：`TraceIdFilter` 读取 / 生成 `X-Trace-Id`（合法格式 `^[A-Za-z0-9_-]{8,64}$`，缺失 / 非法时生成 32 位十六进制 UUID），写入 MDC 与响应头；响应体 `traceId`、SSE `error.traceId` 与响应头一致；SSE 工作线程从请求线程继承 `traceId` 并在任务结束时清理。
- **无**限流、无审计日志、无 `kb_retrieval_log` 写入、无消息级指标或链路追踪后端；Mock 场景 `usage` 为估算值。

## 6. 问题与修复记录

1. **SSE 同步错误内容协商失败（真实缺陷）**：提问 SSE 请求带 `Accept: text/event-stream`，当同步校验失败（如非本人 `4030`、参数 `4001`）时，原 `GlobalExceptionHandler` 直接返回 `Result<Void>`，Spring MVC 按 `Accept` 协商找不到可写 `text/event-stream` 的转换器，错误响应无法以 JSON 返回。修复：所有异常处理方法改为 `ResponseEntity<Result<Void>>` 并显式 `contentType(application/json)`，使 `Accept: text/event-stream` 下同步错误仍返回 JSON 错误体；流已建立后的失败仍走 SSE `error` 事件。验证：Day 4 脚本 “Non-owner SSE request is rejected synchronously with 4030 JSON” 断言响应体 `code=4030` 且 `Content-Type` 不是 `text/event-stream`；空白问题 `4001` 用 `stream=false` 验证同步错误路径。
2. **SSE 完成触发 ASYNC 派发时 `AccessDeniedException`（真实缺陷）**：`SseEmitter` 完成 / 出错时容器对同一请求做 `ASYNC` 再派发；该派发不携带原始认证上下文，被 Spring Security 当作未认证 / 无权访问而抛出 `AccessDeniedException`（此时响应已提交，表现为错误日志或连接异常收尾）。修复：`SecurityConfig` 增加 `.dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()`，仅放行异步完成与错误再派发；初始请求仍走 JWT 认证与控制器 / 服务层权限校验。验证：Day 4 默认 SSE、显式 `stream=true`、拒答 SSE 三类流式用例全部通过（修复后回归通过）。
3. **`SseEmitter` 生命周期与取消**：为 `onCompletion` / `onTimeout` / `onError` 统一注册 `control.cancel()`，超时主动 `complete` 并记录 `SSE 对话超时`；`ChatStreamSinkException` 视为客户端断开，取消上游且不发送 `error`、不保存 `ASSISTANT`。验证：`ChatServiceTest` 的流式 / 取消用例；真实断连未做端到端验证。
4. **承接 Day 2 / Day 3 修复**：Day 2 的 Markdown BOM 与 ES bulk UTF-8 修复（见 [day2-report.md](day2-report.md) §6）保证检索命中内容 / `sectionPath` 正确，Day 4 的引用与来源列表依赖于此；Day 3 的 `requireReadableForRetrieval`、显式 Rerank `6003` 与 RRF 融合（见 [day3-report.md](day3-report.md) §6）直接复用于对话检索，未回退。
5. **设计取舍**：先保存 `USER` 再检索 / 调用 LLM，失败时保留用户提问但无助手回答（对应脚本与单测断言）；无依据拒答也落库，保证会话历史完整；SSE 不发送 `[DONE]`，以连接关闭和 `done` / `error` 终态事件界定结束；`done` 中 `usage` 优先真实值，Mock 为估算。

## 7. 已知限制

- **真实 LLM 未验证**：默认 Mock；`OpenAiCompatibleChatClient` 无单测、无真实 API 调用，SSE 解析、错误格式、usage、超时与取消行为仅按 OpenAI 兼容约定实现；真实模型的质量、延迟、限流、费用、上下文窗口均未评估。
- **无重试 / 降级 / 熔断**：LLM 失败直接 `6003`；可重试标记未使用；无备用模型、无缓存、无降级回答；`error` 事件后客户端需自行重试。
- **断连取消未做端到端**：仅有 `ChatServiceTest` mock 用例；真实网络断开、代理缓冲、浏览器 EventSource 行为未验证；无心跳 / 注释保活，长耗时回答可能受代理空闲超时影响。
- **SSE 协议简化**：无 `[DONE]`、无事件 `id`、无 `Last-Event-ID` 断点续传、无 `retry`、无并发流配额；单条 `delta` 为字符片段（Mock 8 字符），真实客户端分片取决于上游。
- **历史控制粗粒度**：仅 3 轮 / 800 token 估算；无真实 tokenizer；超长单条消息 / 超长来源可能挤占上下文；不做摘要、不保留更早轮次；未配对消息被忽略但失败轮次的 `USER` 仍留在会话中。
- **无依据判定简单**：仅依赖检索 grounding（`VECTOR` 阈值仅用于此）；固定拒答文本；不区分原因；不做 LLM 事实核验、不检测幻觉；回答中的 `[n]` 只校验是否在本次命中集合内，不校验语义正确性。
- **引用解析简化**：仅 `[n]` 形式；不支持 `[1,2]`、`[1-3]`、脚注或其他标记；回答文本不剔除 `[n]`；引用不跨轮次；`citations` 不包含 `content`。
- **会话能力有限**：无重命名 / 删除 / 归档、无重新生成 / 编辑、无消息反馈、无置顶 / 搜索、无共享；仅所有者可访问；无管理员视图；会话列表与消息仅本库 / 本会话；提问时重新校验知识库可读性，但读取历史不重新校验（所有者仍可读历史）。
- **并发与资源**：SSE 线程池 core 2 / max 8 / queue 50，队列满时 `execute` 拒绝会落到统一 `5000` JSON（未单独处理为友好错误）；无每用户并发限制；超时 120s；长连接期间占用线程。
- **数据与兼容**：无 V3 迁移；`kb_chat_session` / `kb_chat_message` 沿用 V1；`kb_retrieval_log` 仍未写入；`usage` 在 Mock 下为估算值，`model` 默认 `mock-chat`（`LLM_MODEL` 为空时）；`latencyMs` 为端到端耗时（检索 + LLM（如有）+ 落库 + `touch`），不单列 LLM 延迟。
- **验收覆盖**：Day 4 脚本为 Mock 正常路径 + 拒答 + 权限 / 校验；未覆盖流式 `error`、SSE 超时、真实断连、并发、`4040`、超长问题、`topK` / 分页越界、OpenAI 客户端；见 §4.2。

## 8. 复现命令

```powershell
# 1) 在 RAG 根目录准备 .env（默认 LLM_PROVIDER=mock、Embedding=mock、Rerank 关闭）；
#    确保 MySQL / Elasticsearch / RabbitMQ 可用（本地验证可用 3307 / 15673 等端口覆盖）

# 2) 单测（JAVA_HOME 指向 JDK 17）
.\mvnw.cmd -s ..\.tmp\mvn-settings.xml clean package

# 3) 启动应用（从 RAG 仓库根目录启动，以便加载 .env）
.\mvnw.cmd -s ..\.tmp\mvn-settings.xml spring-boot:run

# 4) 另开终端执行验收（脚本自建用户、知识库、会话与文档）
python -X utf8 scripts\day4-acceptance-test.py
python -X utf8 scripts\day3-acceptance-test.py
python -X utf8 scripts\day2-acceptance-test.py
python -X utf8 scripts\day1-acceptance-test.py --skip-db-check
```

## 9. 证据索引

- 单元测试：`mvn clean package`，86 tests，0 failures / 0 errors / 0 skipped；Day 4 新增 5 个测试类 26 个用例（`ChatServiceTest` 9、`ChatSessionServiceTest` 7、`ChatPromptBuilderTest` 4、`CitationParserTest` 2、`MockChatClientTest` 4）。
- Day 4 验收：`Day 4 acceptance: passed=27 failed=0`，退出码 0，`KB=15`，SSE `delta × 4 → citations → done`。
- 回归：Day 3 `14/14`（`KB=17`，最终修复后回跑）；Day 2 `35/35`（`KB=18`）；Day 1 HTTP-only `24/24`（完整 26 项需 Docker CLI）。
- 代码版本：Day 3 + Day 4 同在提交 `3169ca5`；项目版本 `0.4.0`。
- 相关文档：[README](../README.md)、[架构说明](architecture.md)、[接口文档](api.md)、[Day 3 报告](day3-report.md)、[Day 2 报告](day2-report.md)、[Day 1 报告](day1-report.md)、[数据模型](data-model.md)。
