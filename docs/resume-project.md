# 简历项目素材（RAG 知识库 · Day 1–Day 2 版）

> 用途：把项目写进简历、准备 30 秒/90 秒自述和面试追问。  
> **当前完成到 Day 2**：工程底座、认证、知识库、文档上传、RabbitMQ 异步入库、解析/切块、Embedding Provider、MySQL chunk 与 Elasticsearch 索引、发布/恢复补偿、chunk 查询/重索引/删除。**检索问答、LLM、SSE、评测尚未实现**，本文把“现在能写”和“还不能写”分开，避免面试时包装过度。  
> 仓库：<https://github.com/ranSakura/RAG>  
> 配套：[学习手册](learning-guide.md)、[后端基础](backend-fundamentals.md)、[Day 1 验收报告](day1-report.md)、[Day 2 验收报告](day2-report.md)、[README](../README.md)。

## 1. 当前简历项目标题

```text
RAG 知识库后端（个人项目）｜Java / Spring Boot / Spring Security / MySQL / RabbitMQ / Elasticsearch / Docker｜2026.12
```

> 当前更准确的定位是“RAG 知识库的文档入库与索引底座”。不要在标题或正文中写成“已完成 RAG 问答/检索”；如果招聘岗位偏 AI 应用或后端，可以保留项目名，但面试时主动说明 Day 1–Day 2 的边界。

## 2. 当前可以写进简历的要点（Day 1–Day 2）

- **工程与数据底座**：基于 Java 17 + Spring Boot 3.2.5 + MyBatis-Plus + MySQL 8 搭建单体分层后端；使用 Flyway 编写 `V1__init.sql` 建立用户、知识库、文档、切片、入库任务、会话、消息、检索日志 8 张表，Day 2 追加 `V2__ingest_publish_attempts.sql`；使用 Docker Compose 编排 MySQL / Redis / RabbitMQ / Elasticsearch。
- **认证与权限**：Spring Security 6 + BCrypt + JWT（HS256）实现无状态认证；JWT 过滤器每次从数据库重载用户，确保禁用用户即时失效；知识库按 `PRIVATE/PUBLIC` 做所有权与可见性隔离，私有资源对非所有者按 4040 隐藏，公共资源违规写操作返回 4030；删除知识库前检查未删除文档。
- **异步文档入库**：实现 RabbitMQ 异步入库链路：上传事务提交后发送消息，生产者等待 publisher confirm（默认 5 秒）并检查 mandatory return；消费者通过 CAS `claim` 保证同一任务只有一个处理者，重复消息直接跳过；任务/文档状态按 `PENDING → PARSING → CHUNKING → EMBEDDING → INDEXING → READY/FAILED` 推进；失败或删除时清理 MySQL chunk 与 ES 数据。
- **解析、切块与索引**：基于 Apache Tika 2.9.2 / PDFBox 2.0.31 实现 PDF、DOCX 解析，并支持 Markdown 标题路径、TXT 解析（处理 UTF-8 BOM 与 fenced code）；TextChunker 默认 600 字符、80 字符重叠；Embedding Provider 抽象为 Mock 与 OpenAI-compatible 实现，批量 + 有限重试；将 chunk 写入 MySQL `kb_chunk` 并同步写入 Elasticsearch `kb_chunks`（`cjk` 分词、1024 维 `dense_vector`、cosine，bulk 请求以 UTF-8 字节发送）。
- **可靠性与恢复**：发布失败/超时由恢复调度对 60 秒前的 PENDING 任务重新发送；对超 600 秒的 PROCESSING 任务回收（重置 PENDING 或达到次数后置 FAILED）；用 V2 字段 `publish_attempts` 限制重新发布次数；失败文档通过 reindex 创建新任务重试；删除接口清理本地文件、MySQL chunk 与任务、ES 按文档删除。  
- **工程质量与证据**：统一 `Result`/错误码/参数校验/全局异常/traceId，traceId 随 RabbitMQ 消息传入消费线程并写入 MDC；编写 11 个测试类共 **46 个单元测试**，全部通过；Python 端到端脚本覆盖 Day 2 入库链路 **35 项验收**，全部通过；Day 1 回归脚本已适配异步入库。代码提交可追溯（Day 1 `6bbf720`、Day 2 `15ea9bb`）。

> 如果简历空间有限，优先保留第 3、4 条（异步入库 + 可靠恢复）与第 2 条（认证/权限）；第一条可压缩成技术栈一行。

## 3. 两行版（适合简历紧凑排版）

> 基于 Spring Boot 3 + Spring Security + MyBatis-Plus + MySQL/Flyway 搭建 RAG 知识库后端：实现 JWT 认证与知识库权限隔离，并打通 RabbitMQ 异步入库、Tika/PDFBox 解析、600/80 切块、Embedding Provider、MySQL chunk + Elasticsearch 索引、发布/卡住任务恢复与重索引/删除链路；46 个单元测试与 35 项 Day 2 自动化验收通过。

## 4. 更短版本（1 行）

> 用 Spring Boot 3 + Spring Security + RabbitMQ + MySQL + Elasticsearch 构建 RAG 知识库的文档入库与索引底座，完成 JWT 认证、异步入库状态机、解析/切块/Embedding、索引写入与发布补偿；46 个单测 + 35 项验收通过。

## 5. 30 秒 / 90 秒自述（当前版本）

### 5.1 30 秒

> 这是我第二个后端项目——RAG 知识库后端，目前完成 Day 1–Day 2，做的是文档从上传到可检索索引的链路。技术上用 Spring Boot 3、Spring Security + JWT、MySQL/Flyway；上传后文档和 PENDING 任务在同一事务落库，事务提交后发 RabbitMQ 消息，消费者通过 CAS 认领任务，状态机推进解析、切块、Mock/OpenAI-compatible Embedding，再把 chunk 写 MySQL 和 Elasticsearch。消息发布有 confirm 和恢复补发，卡住的 PROCESSING 会被回收；当前 46 个单元测试、35 项 Day 2 验收通过。检索、LLM 问答和评测是后面阶段，还没有算进已完成能力。

### 5.2 90 秒

> 我第一个项目是秒杀系统，主要练写路径的一致性、MQ 和补偿；第二个项目想换到 AI 应用后端，所以选了 RAG 知识库。参考了 RAGFlow 和 LightRAG 的定位，但决定自己从零写一个轻量 Java 后端，而不是改开源代码。  
> 目前做到 Day 2：Day 1 完成工程底座、JWT 认证、知识库 CRUD、文档上传和 PENDING 任务；Day 2 把上传接到 RabbitMQ 消费者，做了解析、切块、Embedding 和 ES 索引。几个我在意的点：第一，上传事务提交后才发送 MQ 消息，避免消费者看到未提交数据；发送用 publisher confirm 和 mandatory return，失败后交给恢复调度补发，并用 `publish_attempts` 限制重发次数。第二，任务用带条件的 UPDATE 认领，重复消息会跳过；chunk 有 `(document_id, chunk_index)` 唯一约束。第三，失败处理不会无限重试：处理失败落 FAILED，由用户 reindex 创建新任务；卡住的 PROCESSING 超时后回到 PENDING；发布和认领两类计数分开。  
> 开发中踩过两个真实问题：Markdown 文件带 UTF-8 BOM 导致首标题丢失；ES bulk 用默认 String 编码把中文按 ISO-8859-1 发出，导致失败/乱码，改为 UTF-8 字节发送后恢复正常。另外 Day 1 验收脚本原来假设上传后仍为 PENDING，异步化后我把它改成轮询 READY 并一起调整了数据库检查。  
> 现在验收证据是 46 个单测、Day 2 35 项验收；检索、BM25/kNN、引用回答和评测还没做，我不会把它们算成成果。

## 6. 当前不能写 / 需要等实现后再写的部分

以下都**尚未实现**，不能放进当前版简历，也不要在面试中暗示自己做过：

- 检索 API、BM25/kNN/RRF 混合检索、Rerank、混合检索调参、索引别名/重建；
- 真实 LLM 调用、Prompt、上下文拼接、SSE 流式、引用校验、拒答、多轮会话；
- 评测集、Hit@5/Recall@5/MRR、引用准确率、拒答正确率、成本与延迟评测报告；
- 真实 Embedding 模型质量、向量召回效果、真实 OpenAI Key 的端到端验收（目前端到端只用 Mock）；
- Outbox/本地消息表、自动对账、DLQ 重放控制台、任务进度查询 API；
- Redis 在业务中的使用、限流、缓存；
- RAGFlow / LightRAG 的代码二次开发、GraphRAG、Agent、OCR/复杂版面解析；
- 高并发/生产级容量、CI、Prometheus 指标与完整跨服务可观测性。

当前 Docker Compose 中 Redis 只启动未使用；RabbitMQ 和 Elasticsearch 已经承载 Day 2 入库业务，不能再说“只编排未使用”。

## 7. Day 1–Day 2 可讲的技术取舍与“坑”（面试素材）

### 7.1 认证边界：token 合法 ≠ 永远有效

- 设计：HS256 签发 JWT，`sub=username`、`uid=userId`；过滤器每次按用户名查库，只有 ACTIVE 用户建立认证。
- 取舍：每次请求多一次 DB 查询，换取禁用用户即时失效；没有 refresh token/登出黑名单。
- 小坑：过滤器解析失败时只清空 SecurityContext、不直接写响应，否则公开接口带过期 token 会被误拦；受保护接口由入口点返回 4010。

### 7.2 上传与消息：afterCommit、confirm、恢复

- 上传事务先写文档/任务；`TransactionSynchronization.afterCommit()` 再发消息，避免“消息先到、事务未提交”。
- `IngestMessagePublisher` 等待 publisher confirm（默认 5 秒）且检查 mandatory return；失败只返回 false，任务保持 PENDING，由恢复调度按 60 秒阈值、batch 50 补发，`publish_attempts` 达到上限后置 FAILED。
- 主动说明：**没有 Outbox/本地消息表**，所以不是“DB 提交与消息发送绝对原子”；这个窗口由恢复调度兜底，文档和任务仍保留 PENDING。

### 7.3 文件与数据库不是同一事务

- 设计：`LocalFileStorage` 保存 `{kbId}/{uuid}.{ext}` 并流式计算 SHA-256；DB 事务失败时 catch 删除文件。
- 边界：进程在写盘后、提交前崩溃可能留下孤儿文件；删除文档时文件删除在事务提交后，也可能失败残留；面试要主动讲清，不要说成分布式事务。

### 7.4 消费幂等与失败处理

- 任务 `claim` 用 `status='PENDING' AND attempt < max_attempts` 条件更新；同一任务只有一个消费者成功推进，重复消息直接跳过。
- 解析/切块/ES 处理异常统一捕获并置文档/任务 FAILED，清理 MySQL chunk；ES 清理失败仅记日志。**处理失败不会自动重试**，要通过 reindex 创建新任务（attempt 重新从 0 开始）。
- Spring AMQP 默认 AUTO ack、`default-requeue-rejected=false`；正常处理失败在 `IngestProcessor` 内被捕获，通常不进入 DLQ；DLQ 主要接住监听器/消息转换层未捕获异常。当前没有 DLQ 重放控制台。

### 7.5 真实 Bug 1：Markdown BOM 导致首标题丢失

- 现象：带 UTF-8 BOM 的 Markdown 首行 `# 标题` 解析不到标题，`sectionPath` 为空。
- 原因：InputStreamReader 得到首字符 `\uFEFF`，标题正则不匹配。
- 修复：`DocumentParser.parseMarkdown` 在 Markdown 分支先去掉 BOM；增加 BOM 单测。TXT 分支原本已处理 BOM。

### 7.6 真实 Bug 2：ES bulk 中文请求被错误编码

- 现象：中文 Markdown 写入 ES 时 bulk 报错/中文变成 `?`；PDF 因此失败。
- 原因：Spring `RestClient` 的 String 转换器按默认字符集发送，UTF-8 中文被错误编码。
- 修复：`EsChunkIndexer.indexChunks` 改为 `.body(bulkBody.getBytes(StandardCharsets.UTF_8))`，并在 bulk errors 时打印前 3 条 `_id/type/reason`。修复后中文文档与 PDF 均可 READY，ES 中文字段正确。

### 7.7 真实 Bug/缺口 3：恢复调度没有重发上限

- 原设计会给永远无法修复的 PENDING 任务无限补发；修正为 V2 增加 `publish_attempts`，恢复调度在补发前检查/累加，达到 `max_attempts` 后 markFailed。
- `attempt`（消费者认领次数）与 `publish_attempts`（恢复调度补发次数）分开计数，避免语义混淆。

### 7.8 测试基础设施踩坑

- 首次 `mvn test` 出现 Mockito inline mock maker self-attach 失败；通过 `src/test/resources/mockito-extensions/org.mockito.plugins.MockMaker` 写 `mock-maker-subclass` 解决。这是测试框架问题，不是业务 bug。
- Day 1 验收脚本最初假设上传后固定 PENDING；Day 2 异步化后改为轮询 `GET /documents/{id}` 等 READY，再验证 chunk/ES，并同步调整 DB 行检查（SUCCESS/READY/attempt>0/publish_attempts）。

### 7.9 权限隐藏

- `PRIVATE` 知识库不对非所有者暴露存在性（4040）；`PUBLIC` 对所有登录用户可读，写操作仍仅所有者（4030）。
- 实现方式：`requireReadable` / `requireOwned` 在 Service 层校验；不信任请求体中的 userId；chunk 列表与 reindex/delete 都要求所有者。

## 8. 面试官可能追问（Day 1–Day 2 版）

1. **这个项目做成完整 RAG 了吗？**  
   没有。当前完成到文档异步入库与 ES 索引写入；检索、LLM、引用回答和评测尚未实现，不能写成完整 RAG。
2. **上传后完整流程是什么？**  
   校验→存文件→同事务写文档 PENDING 和任务 PENDING→afterCommit 发 RabbitMQ→confirm/return→消费者 CAS claim→解析→600/80 切块→Embedding→MySQL chunk→ES 索引→文档 READY、任务 SUCCESS。
3. **重复消息怎么处理？**  
   `claim` 条件更新只允许 PENDING→PROCESSING；重复消息 affect 0 行直接返回。chunk 唯一约束 + 替换写、ES 按 documentId 先删后写，作为第二层幂等。
4. **消息发送失败怎么办？**  
   上传仍返回 PENDING；恢复调度扫描 60 秒前的 PENDING 任务补发，使用 `publish_attempts` 限制重发；日志警告。没有 Outbox，不能保证 DB 与 MQ 绝对原子。
5. **处理失败会重试吗？失败怎么恢复？**  
   处理异常统一置 FAILED；`reindex` 创建新任务重试。嵌入/网络异常在 Provider 内部有限重试；卡住的 PROCESSING 超过 600 秒回收为 PENDING 或置 FAILED；正常业务失败不会无限自动重试。
6. **`attempt` 和 `publish_attempts` 区别？**  
   前者消费者认领次数（claim 时 +1），后者恢复调度重新发布次数（V2 新增）。两个上限目前都复用 `max_attempts=3`，但语义不同。
7. **为什么用 RabbitMQ 异步入库？**  
   上传接口不被解析/Embedding/ES 长耗时阻塞；MQ 削峰解耦，配合确认、状态机与恢复。代价是最终一致、重复消息、DLQ/监控等复杂度。
8. **ES 索引怎么设计？**  
   单索引 `kb_chunks`，`_id=documentId:chunkIndex`；`content`/`documentName` 用 `cjk`，`contentEmbedding` 为 1024 维 dense_vector（cosine），另有 kbId/documentId/chunkIndex/sectionPath/pageNo/tokenCount 过滤字段；bulk `refresh=true`。目前只写和删除，没有检索查询。
9. **为什么用 Mock Embedding？**  
   本地验收不依赖外部 Key、可重复；Provider 抽象允许切换 OpenAI-compatible；代价是向量没有语义质量，真实模型质量未验收，面试不能声称已做检索效果。
10. **解析有什么边界？**  
    PDF 用 PDFBox 按页抽文本（pageNo 从 1），DOCX 用 Tika 全文、Markdown 保留标题路径并忽略 fenced code、TXT 分段；无 OCR、表格/版面恢复；空文本或纯空白按失败处理。
11. **为什么不用 Redis？**  
   Day 2 入库链路用 MySQL 做权威状态、RabbitMQ 做异步、ES 做检索索引；Redis 尚未有可靠需求。接入前需要说明缓存/限流/会话场景和失效策略，不能为了“用了中间件”而用。
12. **删除文档的边界？**  
   允许 PENDING/READY/FAILED → DELETING，删除 ES、chunk 行、任务行、置 DELETED，提交后删文件；ES 删除失败会抛 6002 并回滚 DB 事务，文件不删。跨存储无法完全原子，这是明确的限制。
13. **怎么测试？**  
   46 个单元测试（Service/JWT/过滤器/解析/切块/Embedding/Processor/恢复等）+ Python 端到端验收（Day 2 35 项，覆盖 BOM Markdown、PDF、失败重索引、重复消息、删除清理与权限）。单元测试不覆盖真实 SQL/ES/MQ，所以需要端到端脚本组合。
14. **当前最大难点/收获？**  
   收货是跨 DB/MQ/ES 的状态机、幂等和恢复，以及两个真实编码/格式 Bug 的排查：不把发布确认当成可靠性的全部，不把 Mock 向量当成真实 RAG 检索质量。
15. **下一个阶段做什么？**  
   Day 3：在现有索引上加检索（BM25/kNN/RRF）和权限过滤；Day 4：会话、LLM 与引用；Day 5：评测。没有完成前仍以当前证据为准。

## 9. 证据索引

| 证据 | 在哪里 | 说明 |
|---|---|---|
| 仓库代码 | <https://github.com/ranSakura/RAG> | main 分支；Day 1 `6bbf720`、Day 2 `15ea9bb` |
| 启动/环境 | [README](../README.md) | Compose、Flyway、本地端口、验收命令 |
| 接口契约 | [api.md](api.md) | 认证/KB/文档/入库维护接口、错误码、示例 |
| 数据模型 | [data-model.md](data-model.md) | 8 张表、V2 `publish_attempts`、索引、状态机 |
| 架构说明 | [architecture.md](architecture.md) | 模块、流程、边界与设计取舍 |
| 学习文档 | [learning-guide.md](learning-guide.md)、[backend-fundamentals.md](backend-fundamentals.md) | Day 1–Day 2 全流程、核心内容与基础 |
| 验收证据 | [day1-report.md](day1-report.md)、[day2-report.md](day2-report.md) | 26 项 Day1 历史验收、46 单测、Day2 35 项验收、Bug 修复 |
| 自动化脚本 | `scripts/day1-acceptance-test.py`、`scripts/day2-acceptance-test.py` | 可重复执行（会留下测试数据；Day1 完整模式需要 Docker CLI） |
| 文档导航 | `README.md` 的文档表 | 与本文同步维护 |

**当前不写但未来可补**：检索、引用问答、SSE、评测、真实模型效果、Outbox/对账、限流、CI 等，等对应实现和验收后再补数字与证据。

## 10. 重写/更新简历时的规则

1. 只写已经实现并有可复现证据的内容；当前边界是“文档入库与索引”，不是完整 RAG。
2. 先写清限制再写亮点；不把设计稿、Mock、计划中的能力写成已实现。
3. 数据必须是实测值：46 个单测、Day 2 验收 35 项、代码提交 `15ea9bb`、Day 1 验收 HTTP-only 24/24（完整 DB 检查受本机 Docker CLI 权限限制需另行复跑）。
4. 修改本文件时同步更新 [learning-guide.md](learning-guide.md)、[backend-fundamentals.md](backend-fundamentals.md) 与 [architecture.md](architecture.md)，避免口径不一致。
