# Backend: authentication and security

## 5. 认证、授权与安全

### 5.1 Authentication vs Authorization

- **认证（4010）**：你是谁？用户是否登录、token 是否有效。
- **授权（4030）**：你能不能做这件事？即使登录了，也不能改别人的 PRIVATE 知识库、上传文件、重索引/删除别人的文档；Day 3/4 还有"访问私有知识库的检索/会话"与"访问别人的会话"。
- **资源隐藏（4040）**：对无权访问的私有资源返回"不存在"，避免泄露资源存在性。
- **两套可读校验的差异（Day 3 起）**：`requireReadable` 对 PRIVATE 非所有者仍返回 4040（知识库详情/列表沿用）；`requireReadableForRetrieval` 对"存在但私有且非所有者"返回 4030，只有不存在才 4040——这是为了检索/会话 API 能区分"资源不存在"与"资源存在但无权限"，是**有意打破资源隐藏原则的例外**。同一套权限在不同接口返回 4030/4040 的差异是面试常问点，见 5.7。

### 5.2 Spring Security 核心组件

- `SecurityFilterChain`：定义 URL 授权规则、异常处理、session 策略、filter 位置。
- `AuthenticationManager` + `DaoAuthenticationProvider`：登录时校验用户名/密码；`UserDetailsService.loadUserByUsername` 负责查库。
- `PasswordEncoder`（BCrypt）：注册加密、登录比对；不可逆。
- `SecurityContextHolder`：保存当前请求的认证信息；Controller 通过 `@AuthenticationPrincipal AuthUser` 拿当前用户。
- `AuthenticationEntryPoint`：未认证时处理（本项目写 200 + 4010）。
- `AccessDeniedHandler`：已认证但无权限时处理（本项目写 200 + 4030）。
- `SessionCreationPolicy.STATELESS`：不创建 session；JWT 每次请求认证。
- CSRF：API 无状态场景一般关闭；若未来使用 Cookie 会话，需重新评估。

### 5.3 JWT（JSON Web Token）

结构：`base64url(header).base64url(payload).signature`。Header 指明算法（HS256），payload 是 claims（本项目 `sub=username`、`uid=userId`、`iat`、`exp`），signature 用服务端密钥对前两段签名。

- **不是加密**，payload 可被读取，不能放敏感数据；
- **防篡改**：改 payload 后签名不匹配，校验失败；
- **HS256 对称签名**，服务端同一密钥签发和验证；密钥长度不足 32 字节会在 `JwtService` 构造时启动失败（防止弱密钥）。
- **无状态**：服务端不保存登录态，水平扩展容易；代价是撤销麻烦（无 refresh token/黑名单/登出即失效）；本项目通过"每次请求查库、用户禁用立即失效"缓解。
- **token 存哪里**：本项目只做后端，不规定客户端存储；如果未来有前端，需讨论 HttpOnly Cookie vs localStorage 的 XSS/CSRF 取舍（不在当前范围）。

### 5.4 为什么有了 JWT 还要每次请求查库？

JWT 只能证明"这个 token 曾经合法签发且未过期"，不能反映之后的用户禁用、改角色。本项目的过滤器仍然用 `sub` 查库：

- 用户存在且 `ACTIVE` → 建立 `AuthUser` 的认证上下文；
- 被禁用/删除 → 不认证，受保护资源最终 4010。

这是"**权限以数据库当前状态为准**"的取舍：多一次 DB 查询，换来即时生效。`uid` claim 在本项目中并未被过滤器使用，不要误说"用 token 里的 id 直接信任"。这也是一个可以改进/讨论的点：大流量下可缓存用户状态或使用短有效期 + 撤销机制。

### 5.5 过滤器失败语义

`JwtAuthenticationFilter` 校验失败时只是不设置 `SecurityContext`、继续 filter chain，不直接写响应。这样做的好处是：

- 公开接口（如 `/api/v1/auth/login`）即使携带过期 token 仍可访问；
- 受保护接口的拒绝由 `SecurityConfig` 的 `AuthenticationEntryPoint` 统一产生 4010；
- 授权失败由 `AccessDeniedHandler` 统一产生 4030。
- **Day 4 的异步分派坑**：`SseEmitter` 完成/超时时，Servlet 容器会做一次 `DispatcherType.ASYNC` 分派；异常可能触发 `ERROR` 分派到 `/error`。这两类分派同样经过 Security 过滤链，但 `JwtAuthenticationFilter` 是 `OncePerRequestFilter`，默认不处理异步分派，`SecurityContext` 也没有跨线程传播，于是 `anyRequest().authenticated()` 会把内部 ASYNC 分派当成匿名访问而拒绝，表现为流已经结束却抛 `AccessDeniedException`（或 403/500 日志）。修复是在 `SecurityConfig` 中 `dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()`（放在路径规则之前）。**安全性**：ASYNC/ERROR 是容器内部派发，不是外部请求改个 header 就能触发的；最初的 REQUEST 分派已经完整认证/授权过，因此放行内部派发不等于放开接口。这个 bug 在 Day 4 出现过并修复，见 10.3。

### 5.6 密码与输入安全

- BCrypt 是慢哈希 + 随机盐，适合密码；文件 SHA-256 是内容指纹，适合完整性/去重，**不能用来存密码**；
- 登录失败统一 4010，不区分用户名不存在/密码错误（降低账号枚举风险）；
- 参数校验用 Bean Validation；服务层仍要校验业务规则（如空文件、扩展名、20MB），不能只信前端；
- 错误响应不返回堆栈/数据库错误细节；未知异常记日志并返回 5000；
- 日志中不打印密码/JWT。

### 5.7 各接口的授权检查点（Day 2–Day 4）

文档相关接口的权限都以**数据库里的 `kb_id` 与当前用户**为准，不信任请求里可能携带的归属信息；先查文档、再对文档所属知识库做 `requireOwned`/`requireReadable`：

| 操作 | 入口 | 检查 |
|---|---|---|
| 上传 | `POST /knowledge-bases/{kbId}/documents` | `requireOwned(kbId)`：PRIVATE 非所有者 4040，PUBLIC 非所有者 4030 |
| 列表 / 详情 | `GET /knowledge-bases/{kbId}/documents`、`GET /documents/{id}` | 列表 `requireReadable(kb)`；详情先 `requireDocument(false)`（DELETED→4040、DELETING→4090）再 `requireReadable` |
| 查看 chunks | `GET /documents/{id}/chunks` | `requireDocument(true)`（DELETING 可读、DELETED→4040）+ **`requireOwned`**：仅所有者；PUBLIC 文档的非所有者同样 4030，PRIVATE 非所有者 4040 |
| 重索引 | `POST /documents/{id}/reindex` | `requireDocument(false)` + `requireOwned` + 状态必须 READY/FAILED；PENDING/中间态 4090，DELETING 4090，DELETED 4040 |
| 删除 | `DELETE /documents/{id}` | `requireDocument(false)` + `requireOwned` + 状态必须 PENDING/READY/FAILED；DELETING 4090，DELETED 4040 |
| 检索 | `POST /knowledge-bases/{kbId}/retrieval` | `requireReadableForRetrieval(kbId, userId)`：不存在 4040；PRIVATE 非所有者 **4030**；PUBLIC 非所有者可读；只查 `READY` 文档（MySQL ready id 集合 + ES 过滤） |
| 创建会话/会话列表 | `POST/GET /knowledge-bases/{kbId}/chat-sessions` | `requireReadableForRetrieval(kbId, userId)` 同上；列表只返回**当前用户**在该知识库下的会话（`user_id` 过滤），不是所有人的会话 |
| 消息列表/提问/SSE | `GET/POST /chat-sessions/{sessionId}/messages` | `requireOwned(sessionId, userId)`：会话不存在 4040；会话属于别人 **4030**（不管其知识库是 PUBLIC 还是 PRIVATE）；消息列表只读该会话 |
| 非所有者访问 PUBLIC 知识库的会话 | 同上 | 可以在 PUBLIC 知识库下**创建自己的**会话（可读校验通过），但不能读/问别人的会话（会话归属 4030） |

- 文档接口延续"资源隐藏"原则：猜 `documentId` 不能越权读私有文档的 chunks，也不能触发别人的 reindex/delete。
- **检索/会话的可读校验是例外**：`requireReadableForRetrieval` 对"私有且非所有者"返回 4030，"不存在"返回 4040。原因：检索/会话是独立功能入口，验收与客户端需要区分"知识库不存在"与"你没有权限"；代价是登录用户可以通过 4030/4040 差异探测某个 `kbId` 是否存在（若它是私有的）。这是已知的权衡，面试时应主动说明，而不是说"所有私有资源都 4040"。
- 会话归属与知识库权限是两层：先能读知识库（PUBLIC 或所有者），再要求会话属于当前用户；`kb_chat_session.user_id` 记录创建者，非创建者即使能读该知识库也不能使用这个会话。
- 消费者和恢复调度**不做用户权限判断**：它们只处理已经受理的任务；权限在受理时的 HTTP 层和查询接口层完成。任务消息里不带用户身份，也不需要。
- 检索/对话层仍以数据库为准，但只到"生成查询条件"这一层：`selectReadyDocumentIds` 在 MySQL 取 READY id 集合，ES 查询用 `terms documentId` 过滤这些 id；**命中后没有 DB 二次校验**，也没有 `selectByIdsAndKbIdAndStatus` 这样的方法。因此"宁可少召回也不返回非 READY chunk"并不成立：如果 ES 中还有刚被删/刚转非 READY 的 chunk、而它仍在本轮 ready 集合里，仍可能被返回（见 3.5 第 10 条、11.8）。
