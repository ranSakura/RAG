# Backend: validation, exceptions, traceId

## 6. 参数校验、异常与 traceId

### 6.1 Bean Validation

- DTO 的 `@NotBlank`、`@Size`、`@Pattern` 等是声明式规范；Controller 方法参数加 `@Valid` 触发。
- 多字段关系/业务规则（知识库从 PRIVATE 改 PUBLIC 是否允许、上传者是否所有者、文件是否超限、文档状态是否允许 reindex/delete、检索/对话的知识库与会话归属）在 Service 里校验并抛 `BizException`。
- 建议：错误 message 写用户可理解的字段提示；Validation 批量错误当前取第一条字段错误（满足简单 API 场景，后续可返回所有字段错误）。
- 异步入库的参数只有消息体：`IngestMessage` 的 `taskId` 为空会被处理器忽略/记录；消息格式错误属于"无法正常消费"，不在 Bean Validation 体系内，由监听容器的转换/异常处理兜底（见 11.1）。
- **Day 3/4 的参数规则**：`RetrievalRequest.query` 非空且 ≤2000 字符、`topK` 1..20（缺省 5）、`mode` 为 `VECTOR`/`HYBRID`（缺省 `HYBRID`）、`rerank` 可空；`ChatAskRequest.question` 非空 ≤2000 字符、`topK` 1..20；`ChatSessionCreateRequest.title` 可空但 ≤255 字符，缺省/空白标题服务端置为 `新对话`；`page` ≥1、`size` 1..100。`mode` 非法字符串在 JSON 反序列化时失败 → 4001，不会进入 Service。Service 里还会再兜一层（例如 `topK` 越界、`query` 空白、`page/size` 非法），保证单测直接调用 Service 时也不会绕过规则。
- **流式接口的校验时机**：提问的 `@Valid` 与 `requireAskable` 在建立 SSE 之前（请求线程）完成，失败返回 HTTP 200 + JSON；一旦 SSE 开始，参数/业务错误只能走 `event:error`。`@Valid` 不会在工作线程重跑，Service 里的业务校验仍要保留。

### 6.2 错误码设计

`ErrorCode` 枚举集中管理 code/message：0 成功；4001 通用参数；4010 未认证；4030 无权限；4040 不存在/隐藏；4090 冲突；4290（预留限流）；5000 系统；6xxx 文档/模型/检索：

- 6001 `DOCUMENT_UNSUPPORTED`：文档类型不支持或文件超出限制；
- 6002 `DOCUMENT_PROCESS_FAILED`：文档处理失败（文件读写、解析、切块、索引等）；
- 6003 `MODEL_PROVIDER_ERROR`：模型服务调用失败（Embedding 重试耗尽或配置错误；Day 3 起也用于查询向量生成失败、Rerank 未启用/调用失败；Day 4 用于 LLM 调用失败、未知 provider）；
- 6004 `RETRIEVAL_ERROR`：检索索引不可用（Day 3 起实际使用：ES 查询失败/连接失败/响应解析失败；Day 4 对话中的检索失败同样走 6004）；
- 6003/6004 在错误码层面不区分"必选/可选"/"检索/重排/生成"，具体原因看 `message` 和日志；不要只凭 code 判断是哪个模型/组件失败。

统一错误码的好处是客户端/脚本能可靠断言；**新增错误码应更新 api.md**。注意：入库失败时，同步接口并不会返回 6002，而是把失败写入 `kb_document.status=FAILED` 与 `errorMessage`（形如 `文档入库失败: 未能从文档中提取文本`，截断 1000 字符）；6002 也会在部分同步路径（如本地文件存储 IOException）出现，具体以异常处理器为准。检索/对话的 6003/6004 是同步或流内错误，不会落成文档状态；对话流内的错误详见 6.3、11.9。

### 6.3 全局异常处理

- `BizException` 保留自己的 ErrorCode；
- `MethodArgumentNotValidException`/`BindException`/`ConstraintViolationException`、JSON 解析、请求方法/类型错误、缺失参数统一 4001；
- 上传相关：`MaxUploadSizeExceededException`/`MultipartException` → 6001；`MissingServletRequestPartException` → 4001；
- `NoResourceFoundException`（未匹配静态资源/路径）→ 4040；
- `DataIntegrityViolationException` → 4090；
- 兜底 `Exception` → 5000 并记录完整堆栈。
- **Day 4 修复：响应必须是 JSON**。之前所有异常处理器直接返回 `Result<Void>`，内容协商由 `Accept` 决定。问题出现在"带 `Accept: text/event-stream` 的请求在建立 SSE 之前就失败"（如会话不属于当前用户 4030、参数校验 4001）——SSE 请求的 `Accept` 是 `text/event-stream`，异常处理返回 `Result` 时没有可用的 `HttpMessageConverter`，Spring 抛 `HttpMediaTypeNotAcceptableException`，客户端拿到的是 500/空响应而不是 4030/4001 的 `Result`，验收里表现为"非所有者 SSE 请求没有返回 4030"。修复：`GlobalExceptionHandler` 的处理器统一返回 `ResponseEntity<Result<Void>>`，并显式 `contentType(MediaType.APPLICATION_JSON)`；这样无论请求的 `Accept` 是什么，异常都返回 JSON 错误体。**边界**：这只解决"流建立前"的错误；流建立后的错误仍是 `event:error`，不会再经过 `GlobalExceptionHandler`。
- **Day 2 的边界**：`@RestControllerAdvice` 只覆盖同步 HTTP 请求。消费者里的异常由 `IngestProcessor` 自己 try/catch 并落 FAILED，不会变成 HTTP 响应；恢复调度里的异常也不经过全局异常处理器；监听容器层面的异常走 RabbitMQ 的拒绝/死信机制。排查异步失败要看应用日志、文档 `errorMessage`、任务表状态与 DLQ，而不是看 HTTP 响应。
- **Day 3/4 的边界**：检索的 6003/6004、会话归属 4030/4040、参数 4001 走统一异常处理（HTTP 200 + JSON）；对话流式模式下，检索/LLM 失败由 `ChatService`/`ChatController` 捕获后转 `event:error`，**不会**经过 `@RestControllerAdvice`；非流式仍走统一异常处理。客户端要按"流是否已经开始"选择解析方式。

### 6.4 traceId 与 MDC

`TraceIdFilter` 在请求最前面生成/采纳 traceId，放入 SLF4J 的 MDC（`traceId`），响应头 `X-Trace-Id` 返回，请求结束清理。日志 pattern 包含 `%X{traceId}` 后，同一请求的多行日志可以串起来。

Day 2 的传播方式：

- 上传线程的 `TraceContext.currentTraceId()` 被放进 `IngestMessage.traceId`；`afterCommit` 发送时也会临时把该 traceId 放进 MDC（发送完恢复原值）；
- 消费者从消息取 `traceId` 写入 MDC，处理结束恢复；`IngestProcessor` 的成功/失败日志与上传请求共享同一个 traceId；
- 恢复调度重发的消息 traceId 是 `recovery-{taskId}`，不是原始上传请求的 traceId；
- **不是自动传播**：MDC 不会跨线程/消息自动继承，项目是手动传值；没有 OpenTelemetry span、没有 trace 存储；恢复重发无法自动关联最初上传请求；DLQ 消息只在消息体里保留 traceId，没有额外 header。Day 6 计划补全。
- **Day 3 检索**：同步请求，`TraceIdFilter` 直接覆盖；`RetrievalService` 日志"检索完成 kbId=... mode=... hits=... latencyMs=..."可按 traceId 关联。
- **Day 4 对话与 SSE**：请求线程从 MDC 取 traceId 交给 `chatStreamExecutor` 任务，工作线程开头 `MDC.put("traceId", traceId)`、结束时 `remove`；因此检索/LLM/保存 assistant 的日志能和原 HTTP 请求串起来。`event:error` 的 `data` 里携带 `traceId`（`SseChatStreamSink` 从 `TraceContext.currentTraceId()` 取；拿不到时为空串），便于客户端报障时给出关联 ID。`JwtAuthenticationFilter` 的认证信息没有跨线程传播（见 3.3/5.5），traceId 是手动传的，二者不要混淆。LLM Provider 的 HTTP 调用没有自动注入 `X-Trace-Id`/traceparent，第三方服务侧无法直接关联。
- 不要把 traceId 当权限/幂等键——它只是可观测关联 ID。
