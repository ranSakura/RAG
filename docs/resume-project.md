# 简历项目素材（RAG 知识库 · Day 1 版）

> 用途：把项目写进简历、准备 30 秒/90 秒自述和面试追问。  
> **当前只有 Day 1**：工程骨架、认证、知识库、上传与任务入库。检索、对话、评测都尚未实现；本文把"现在能写"和"还不能写"分开，避免面试时包装过度。  
> Day 2–7 完成后再把对应能力、数据与边界补进来，最终版见后续更新。  
> 仓库：<https://github.com/ranSakura/RAG>  
> 配套：[学习手册](learning-guide.md)、[后端基础](backend-fundamentals.md)、[Day 1 验收报告](day1-report.md)、[README](../README.md)。

## 1. 当前简历标题

```text
RAG 知识库后端（个人项目）｜Java / Spring Boot / Spring Security / MySQL / Flyway / Docker｜2026.12
```

> 如果招聘岗位偏 AI 应用/后端，可以保留"RAG 知识库后端"的项目名；必须在面试中主动说明当前处于 Day 1 阶段，不能把检索/LLM 说成已完成。

## 2. 当前可以写进简历的要点（Day 1）

- **工程与数据底座**：基于 Java 17 + Spring Boot 3.2.5 + MyBatis-Plus + MySQL 8 搭建单体分层后端；用 Flyway 以 `V1__init.sql` 一次建立用户、知识库、文档、切片、入库任务、会话、消息、检索日志 8 张业务表，配套 Docker Compose 编排 MySQL / Redis / RabbitMQ / Elasticsearch（健康检查全部通过）。
- **认证与权限**：使用 Spring Security 6 + BCrypt + JWT（HS256）实现无状态认证；请求过滤器每次从数据库重载用户状态，确保禁用用户即时失效；知识库按 `PRIVATE/PUBLIC` 做所有权与可见性隔离，私有资源对非所有者按 4040 隐藏、公共资源违规写操作返回 4030。
- **文档入库前置链路**：实现文档上传的 20 MB / 文件名 / 扩展名校验、服务端 UUID 存储路径与路径穿越防护、SHA-256 内容指纹；在同一事务中写入 `PENDING` 文档与 `PENDING` 入库任务（`attempt=0, max_attempts=3`），数据库失败时补偿删除已写文件，保证"上传成功即任务可见"。
- **工程质量**：统一 `Result`/错误码/全局异常处理/参数校验/`X-Trace-Id` MDC 日志、Actuator health/info、Knife4j + OpenAPI；编写 6 个测试类共 26 个 JUnit 5/Mockito 单元测试，以及 Python 端到端验收脚本（26 项全通过，覆盖鉴权、权限、上传与数据库状态）；提交记录可追溯（Day 1：`6bbf720`）。

> 如果简历空间有限，优先保留第 2、3、4 条；第一条可以压缩成一句技术栈。

## 3. 两行版（适合简历紧凑排版）

> 基于 Spring Boot 3 + Spring Security + MyBatis-Plus + MySQL/Flyway 设计 RAG 知识库后端底座，实现 JWT 认证、知识库权限隔离与文档上传→入库任务的事务化落库；通过 26 个单元测试与 26 项自动化验收验证认证、授权、上传与异常边界，仓库实现 Docker Compose 与 Flyway 环境，代码与文档均可追溯。

## 4. 更短版本（1 行）

> 用 Spring Boot 3 + Spring Security + MySQL/Flyway 搭建 RAG 知识库后端 Day 1 底座，完成 JWT 认证、知识库权限、文档上传及任务落库，26 个单测 + 26 项验收通过。

## 5. 30 秒 / 90 秒自述（当前版本）

### 5.1 30 秒

> 这是我最近在做的一个 RAG 知识库后端项目，目前完成第一阶段。我用 Java 17、Spring Boot 3 和 MyBatis-Plus 搭了分层骨架，用 Flyway 一次设计了用户、知识库、文档、切片、任务、会话等 8 张表；认证用 Spring Security 6 + JWT，权限上知识库有 PRIVATE/PUBLIC 隔离。上传文档后会校验格式和大小，生成安全的存储路径和 SHA-256，并在一个事务里写入文档和初始化为 PENDING 的入库任务，数据库失败会清理文件。目前 26 个单元测试和 26 项验收都通过。解析、向量化、检索和回答是后面几天要做的，我还没有把它们算成已完成。

### 5.2 90 秒

> 为什么做这个项目：我之前的另一个项目是秒杀系统，主要练写路径的一致性和 MQ；第二个项目我想换一个方向，练检索质量、长任务状态机和 LLM 应用的后端边界。我参考了 RAGFlow 和 LightRAG 的定位，但决定自己从零写一个轻量的 Java 后端，把 RAGFlow 的文档解析/引用思路和 LightRAG 的图谱检索留作对照，而不是直接改开源项目。  
> 目前完成的是 Day 1：工程骨架、Compose 四个基础设施、Flyway 8 张表、Spring Security + JWT 注册/登录/当前用户、知识库 CRUD 和 PRIVATE/PUBLIC 权限、文档上传和入库任务落库。几个我在意的设计点：第一，JWT 不直接信任 token 里的用户 id，过滤器每次按用户名查库，用户被禁用会立即失效；第二，PRIVATE 资源对非所有者返回 4040 而不是 4030，避免泄露存在性；第三，上传的磁盘文件和 MySQL 不能进同一个事务，所以我在数据库失败时做补偿删除，并明确承认进程崩溃的孤儿文件窗口，而不是声称用了分布式事务。  
> Day 2 开始会把 RabbitMQ、解析、切块、Embedding 和 Elasticsearch 接上，再做检索、SSE 对话和评测。我现在不想把规划说成已完成：文档里把"当前实现"和"计划"分得很清楚，后续每一步都会用测试和验收补证据。

## 6. 当前不能写 / 需要等实现后再写的部分

以下都**还没有实现**，不能放进 Day 1 版简历，也不要在面试中暗示自己做过：

- 文档解析（Tika/PDFBox）、清洗、分块与 overlap 调参；
- Embedding、向量维度、批量调用、失败重试、成本；
- Elasticsearch 索引创建、BM25、kNN、RRF、Rerank、混合检索、权限过滤；
- LLM 调用、Prompt、上下文拼接、SSE、引用校验、拒答、多轮会话；
- 评测集、Hit@5/Recall@5/MRR/引用准确率/拒答正确率、评测报告；
- RabbitMQ 生产者/消费者实际业务链路、任务状态机 CAS/重试/死信/恢复；
- Redis 在业务中的使用、限流、缓存；
- RAGFlow / LightRAG 的代码二次开发、图检索/GraphRAG、Agent；
- 高并发、分布式事务、微服务、Seata、生产级可观测性/CI。

当前 Docker Compose 里启动的 Redis/RabbitMQ/ELasticsearch 只是"基础设施已编排并健康"，不能写成"项目使用了三大中间件做业务"。当前没有 CI，没有文档解析，没有评测数据。

## 7. Day 1 可讲的技术取舍与"坑"（面试素材）

### 7.1 认证边界：token 合法 ≠ 永远有效

- 设计：`JwtService` 用 HS256 签发 token，`sub=username`、`uid=userId`；`JwtAuthenticationFilter` 仍按用户名查库；只有用户 `ACTIVE` 才建立认证。
- 取舍：每次请求多一次 DB 查询，换来禁用用户立即失效。
- 坑：过滤器解析失败时**不直接写响应**，只是不设置 `SecurityContext`，否则公开接口带过期 token 会被误拦；受保护接口由入口点统一返回 4010，授权失败由 `AccessDeniedHandler` 返回 4030。
- 可改进：refresh token/登出黑名单、token 撤销、按需缓存用户状态。

### 7.2 上传文件与数据库：不能假装是一个事务

- 设计：`LocalFileStorage` 保存 UUID 命名的文件并流式计算 SHA-256；`DocumentService.upload` 在 `@Transactional` 中插文档与任务；若插入/事务异常，catch 后删除文件。
- 坑：文件在 DB 事务之外，最坏情况进程在写文件后、提交前崩溃，会留下孤儿文件；Day 1 没有清理任务。面试要主动讲清楚这个窗口，而不是宣称"文件和服务事务原子"。
- 可改进：定期孤儿文件清理、对象存储、先写临时文件 + 提交后移动、或本地消息表/清理补偿。

### 7.3 统一 HTTP 200 + 业务码

- 设计：所有业务错误（含 4010/4030/4040/6001/5000）都通过统一 `Result` 返回，HTTP 200。验收脚本和前端只处理一种格式。
- 代价：基于 HTTP 状态码的监控无法反映错误，需要依赖 `code`；严格的 REST 语义应当把认证/权限/冲突映射到 401/403/409 等；真实线上应对 5xx 单独告警。
- 这是主动取舍，不要把它说成"REST 最佳实践"。

### 7.4 测试基础设施踩坑

- 首次 `mvn test` 有 20 个 Mockito 初始化错误：`Could not initialize plugin: interface org.mockito.plugins.MockMaker`，原因是 JDK/Windows 下 inline mock maker self-attach 失败。
- 处理：在 `src/test/resources/mockito-extensions/org.mockito.plugins.MockMaker` 写入 `mock-maker-subclass`，26 个测试通过；这不是业务 bug，但能体现排查思路——先看异常根因是测试框架初始化而不是断言失败。

### 7.5 权限隐藏

- PRIVATE 知识库不对非所有者暴露存在性（4040）；PUBLIC 允许所有登录用户读，但写操作仍仅所有者（4030）。
- 实现方式：`requireReadable` / `requireOwned` 在 Service 层统一校验，不信任请求体里的 userId；删除前检查是否有未删除文档。

## 8. 面试官可能追问（Day 1 版）

1. **你的项目到底做成 RAG 了吗？**  
   没有。目前是 RAG 知识库后端 Day 1：认证、知识库、上传和任务入库；检索/LLM 在做完并验收前不会写成已完成。
2. **为什么用 JWT，不用 Session？**  
   无状态、适合前后端分离/多实例；代价是撤销困难，所以当前每次请求查库保证禁用即时生效，但没有 refresh token/登出机制。
3. **JWT 里放了什么？会泄露吗？**  
   `sub`、`uid`、`iat`、`exp`；payload 只是 Base64URL 编码，不是加密，不放敏感信息；靠 HS256 签名防篡改。
4. **为什么每次请求都查数据库？性能怎么办？**  
   换权限/状态即时生效；当前项目不追求高并发。可优化点：短 TTL 缓存用户状态、token 版本号/黑名单、refresh token。
5. **密码为什么用 BCrypt？SHA-256 不行吗？**  
   BCrypt 是慢哈希+随机盐，适合密码；SHA-256 快、适合文件指纹，不适合密码。
6. **为什么返回 HTTP 200？401/403/404 呢？**  
   统一响应格式的取舍，业务错误在 `code`；风险是监控和 REST 语义，面试能说清约定与改进方向即可。
7. **上传成功后发生什么？**  
   文档 `PENDING`、任务 `PENDING`（attempt=0,max=3）同时落库；尚未发送 MQ 消息，解析/向量化/索引是 Day 2+。
8. **磁盘文件写成功但数据库失败怎么办？**  
   catch RuntimeException 后删除已保存文件；进程崩溃窗口仍可能留下孤儿文件，已知未解决，后续可用清理任务/Outbox；不是分布式事务。
9. **怎么防路径穿越？**  
   `LocalFileStorage` normalize 路径并校验仍在 baseDir 内；文件名服务端生成，展示名与物理存储名分离。
10. **为什么建 8 张表现在只用 4 张？**  
    数据模型先统一设计，减少后续反复迁移；文档明确当前只使用用户、知识库、文档、入库任务四表。
11. **索引怎么设计？**  
    按查询模式：用户名唯一；知识库 owner/visibility；文档 `kb_id + status` 等；联合索引遵守最左前缀；用唯一索引做并发兜底。详见 data-model.md。
12. **如何测试？**  
    6 个 JUnit5 测试类 26 个单元测试（Service/工具/JWT/过滤器）+ Python 端到端验收脚本 26 项（真实 HTTP、MySQL 状态和磁盘文件）；单元测试不覆盖真实 SQL/Security 链，所以需要两者结合。
13. **Flyway 和 ddl-auto 的区别？**  
    版本化迁移，可审计/可回放；修改表结构要追加迁移脚本，不能改已执行脚本。
14. **当前最难的挑战？**  
    诚实回答：Day 1 主要是工程约定和边界设计；真正的异步链路、ES 检索、LLM/评测还没开始。不要编造难点。

## 9. 证据索引

| 证据 | 在哪里 | 说明 |
|---|---|---|
| 仓库代码 | <https://github.com/ranSakura/RAG> | main 分支；Day 1 代码 commit `6bbf720` |
| 启动/环境 | [README](../README.md) | Compose、Flyway、本地端口说明 |
| 接口契约 | [api.md](api.md) | 11 个 Day 1 接口、错误码、示例 |
| 数据模型 | [data-model.md](data-model.md) | 8 张表、索引、状态枚举 |
| 学习笔记 | [learning-guide.md](learning-guide.md) | Day 1 全流程、20 道自测题、Day 2+ 规划 |
| 后端基础 | [backend-fundamentals.md](backend-fundamentals.md) | 基础与项目回扣 |
| 验收证据 | [day1-report.md](day1-report.md) | 26 单测、26 项验收、启动/Flyway 证据、问题修复 |
| 自动化脚本 | `scripts/day1-acceptance-test.py` | 可重复执行（会留下测试数据） |

**当天不写进简历但未来可补**：项目经历在 Day 2–5 完成解析/检索/对话/评测后，才配得上"RAG 知识库后端（含混合检索、引用回答、评测）"这样的完整标题；届时把对应数字和失败边界补进本文件。

## 10. 更新本文件的规则

每完成一天，只把"已验证、可复现、能解释边界"的内容写进第 2、6、9 节：

1. 新能力必须有对应接口/测试/验收证据；
2. 先写"当前限制"，再写"亮点"；
3. 数据必须是实测值，不把评测目标当结果、不把规划当成果；
4. 修改简历要点时同步更新 [learning-guide.md](learning-guide.md) 和 [backend-fundamentals.md](backend-fundamentals.md)，避免三份文档口径不一致。
