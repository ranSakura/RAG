# 简历项目素材（RAG 知识库 · Day 1–Day 4 + 真实模型与分词器评测版）

> 用途：把项目写进简历、准备 30 秒/90 秒自述和面试追问。  
> **当前完成到 Day 4，并完成 2026-12-30 更新**：Day 1 工程底座、JWT 认证、知识库与文档上传；Day 2 RabbitMQ 异步入库、Tika/PDFBox 解析、600/80 切块、Embedding、MySQL chunk + Elasticsearch 索引、发布/恢复补偿；Day 3 BM25 + kNN + RRF 混合检索（READY 过滤、可选 Rerank 接口默认关闭）；Day 4 会话/消息持久化、引用标注与无证据拒答、多轮历史、非流式与 SSE 流式回答；2026-12-30 用真实 SiliconFlow `BAAI/bge-m3`（Embedding）与 DeepSeek `deepseek-flash`（LLM）完成轻量验证和 Day 2–4 验收回归，并把 ES 文本分析器从 `cjk` 换成 IK 8.11.4，做了 cjk→IK 检索 A/B。**完整答案质量评估、真实 Rerank 服务验证和 `kb_retrieval_log` 写入仍未完成**。  
> 仓库：<https://github.com/ranSakura/RAG>  
> 配套：[评测报告](evaluation-report.md)、[数据模型](data-model.md)、[学习手册](learning-guide.md)、[后端基础](backend-fundamentals.md)、[Day 1 验收报告](day1-report.md)、[Day 2 验收报告](day2-report.md)、[Day 3 验收报告](day3-report.md)、[Day 4 验收报告](day4-report.md)、[README](../README.md)。  
> 当前版本 `0.4.0`；当前代码提交 `79687a5`（真实模型接入与 cjk→IK 评测；Day 3/4 功能提交 `3169ca5`）。

## 1. 当前简历项目标题

```text
RAG 知识库后端（异步入库 / 混合检索 / 引用问答）｜Java / Spring Boot / Spring Security / MySQL / RabbitMQ / Elasticsearch / SSE｜2026.12
```

> 更准确的定位是“文档异步入库 + 混合检索 + 带引用与拒答的多轮问答的 RAG 后端”。本次用真实 `BAAI/bge-m3` + DeepSeek `deepseek-flash` 做过协议级验证和验收回归，也做了 cjk→IK 的分词器 A/B，但它们是轻量验证与合成检索评测，**不是生产级、不是完整答案质量评测**；Rerank 仍未接真实服务；默认配置仍是 Mock。

## 2. 当前可以写进简历的要点（截至 2026-12-30）

- **工程与数据底座**：基于 Java 17 + Spring Boot 3.2.5 + MyBatis-Plus + MySQL 8 搭建单体分层后端；Flyway `V1__init.sql` 建 8 张表（用户、知识库、文档、切片、入库任务、会话、消息、检索日志），`V2__ingest_publish_attempts.sql` 追加 `publish_attempts`；当前 7 张表实际使用，`kb_retrieval_log` 仍未写入；Docker Compose 编排 MySQL / Redis / RabbitMQ / Elasticsearch（Redis 只启动，尚未用于业务）。
- **认证与权限**：Spring Security 6 + BCrypt + JWT（HS256）无状态认证；JWT 过滤器每次从数据库重载用户，禁用用户即时失效；知识库按 `PRIVATE/PUBLIC` 做所有权与可见性隔离：私有资源管理类接口对非所有者按 4040 隐藏，公共资源违规写操作 4030；检索入口对私有知识库非所有者、会话入口对非所有者返回 4030；删除知识库前检查未删除文档。
- **异步文档入库**：上传事务提交后发 RabbitMQ 消息，生产者等待 publisher confirm（默认 5 秒）并检查 mandatory return；消费者用 CAS `claim` 保证同一任务只有一个处理者；任务/文档状态按 `PENDING → PARSING → CHUNKING → EMBEDDING → INDEXING → READY/FAILED` 推进；失败或删除时清理 MySQL chunk 与 ES 数据。
- **解析、切块与索引**：基于 Apache Tika 2.9.2 / PDFBox 2.0.31 实现 PDF、DOCX 解析，并支持 Markdown 标题路径（忽略 fenced code）与 TXT 分段（处理 UTF-8 BOM）；TextChunker 默认 600 字符、80 字符重叠；Embedding Provider 抽象为 Mock 与 OpenAI-compatible 实现，批量 + 有限重试；chunk 写 MySQL `kb_chunk` 并同步写 Elasticsearch `kb_chunks`（IK Analyzer `ik_max_word` 索引 / `ik_smart` 检索、1024 维 `dense_vector`、cosine；bulk 请求以 UTF-8 字节发送；启动时 `EsIndexInitializer` 幂等确保索引存在）。
- **可靠性与恢复**：恢复调度对 60 秒前的 PENDING 任务重新发布，对超 600 秒的 PROCESSING 任务回收（重置 PENDING 或达到次数后置 FAILED）；用 V2 字段 `publish_attempts` 限制重新发布次数；失败文档通过 reindex 创建新任务重试；删除接口清理本地文件、MySQL chunk 与任务、ES 按文档删除。
- **混合检索**：在 `kb_chunks` 上实现 BM25（`content`，IK Analyzer）与 kNN（1024 维 cosine）双路召回，应用层 RRF（`1/(k+rank)`，k=60，候选 20）融合，支持 `VECTOR`/`HYBRID` 与 topK 1–20；查询侧下推 `kbId` + READY `documentId` 过滤，只检索 READY 文档；响应返回 `refNo`、`chunkId`（`documentId:chunkIndex`）、`documentId`、`documentName`、`chunkIndex`、`sectionPath`、`pageNo`、`content`、`score`，以及 `query`、`mode`、`latencyMs`；Rerank 接口按 HTTP `/rerank` 预研实现，默认关闭且未接真实服务验收。
- **引用问答与多轮会话**：实现 `kb_chat_session` / `kb_chat_message` 持久化（会话默认标题“新对话”，消息记录 `role`、`content`、`citations` JSON、`prompt_tokens`、`completion_tokens`、`model`、`latency_ms`、`status`）；Prompt 注入检索资料与 `[n]` 引用约束；`CitationParser` 只保留回答中实际出现且命中存在的引用；无证据不调用模型，返回固定拒答并落库（`citations=[]`、`model=null`、usage 0/0）；多轮只回放最近 3 轮 / 800 token 完整对话；默认 Mock LLM，OpenAI 兼容客户端已在 DeepSeek `deepseek-flash` 上完成真实接口冒烟和 Day 4 验收回归（请求发送 `stream=true` + `stream_options.include_usage=true`）。
- **SSE 与失败边界**：`POST /api/v1/chat-sessions/{sessionId}/messages` 默认 `stream=true` 走 SSE（`delta* → citations → done`），`stream=false` 返回 JSON；权限与参数校验在建立流之前同步完成（非所有者带 `Accept: text/event-stream` 也得到 200 + JSON 4030，而非事件流）；USER 消息先落库，只有成功或拒答才写 ASSISTANT；模型/检索失败或客户端取消只保留 USER，不持久化 FAILED/CANCELLED，也不发 error；取消状态由 `AtomicChatStreamControl` 控制。
- **真实模型验证**：`BAAI/bge-m3`（SiliconFlow，1024 维，batch 16）作为真实 Embedding、DeepSeek `deepseek-flash` 作为真实 LLM；两者都只做轻量接口验证和 Day 2–4 验收回归（Day 4 一次真实回答带 `[1]` 引用，usage 840/253、耗时 1887ms），没有系统化的回答质量、成本、延迟或其它 provider 兼容性数据。
- **分词器 A/B 评测**：基于固定 20 篇合成文档、30 条固定查询（topK 5）对比 cjk 基线与 IK 8.11.4：BM25 Hit@5 0.966667→1.0、Recall@5 0.95→1.0、MRR 0.95→0.983333（只有 q21 由未命中变命中）；API HYBRID/VECTOR 均已饱和（Hit@5=1、Recall=1、MRR=.983333），延迟受本机影响，**不能据此证明 RRF 或端到端回答提升**；报告见 [evaluation-report.md](evaluation-report.md)。
- **工程质量与证据**：统一 `Result`/错误码/参数校验/全局异常/traceId，traceId 随 RabbitMQ 消息传入消费线程并写入 MDC；21 个测试类共 **88 个单元测试**全部通过（原有 46 + 检索 15 + 对话 27）；Python 端到端验收 Day 2 35 项、Day 3 14 项、Day 4 27 项通过（2026-12-30 用真实 BGE-M3 + DeepSeek 复跑）；Day 1 回归 HTTP-only 24/24（脚本共 26 项，另 2 项 DB/文件检查依赖 Docker CLI 未执行）；版本 `0.4.0`，代码提交 `79687a5`。

> 如果简历空间有限，优先保留“混合检索”“引用问答/SSE”“异步入库与恢复”“真实模型/分词器评测”；“工程与数据底座”可压缩成技术栈一行。不要把“Mock 仍是默认 / Rerank 默认关闭且未验证 / 完整答案评估未做 / 评测仅为合成集”省掉。

## 3. 两行版（适合简历紧凑排版）

> 基于 Spring Boot 3 + Spring Security + MyBatis-Plus + MySQL + RabbitMQ + Elasticsearch 构建 RAG 知识库后端：打通 RabbitMQ 异步入库与 ES 索引、BM25 + kNN + RRF 混合检索（READY 过滤、可选 Rerank 接口默认关闭）、会话/消息持久化、引用标注与无证据拒答、多轮历史与 SSE 流式问答；并用真实 SiliconFlow BGE-M3 + DeepSeek Flash 完成验收回归、以固定 20 文档×30 查询对比 cjk 与 IK 的检索效果；88 个单元测试、Day 2/3/4 验收 35/14/27 项通过（默认 Mock，评测为合成检索集）。

## 4. 更短版本（1 行）

> 用 Spring Boot 3 + RabbitMQ + MySQL + Elasticsearch 构建 RAG 知识库：异步入库与索引、BM25+kNN+RRF 混合检索、带引用与拒答的多轮会话、SSE 流式回答；接入真实 BGE-M3/DeepSeek Flash 做验收与 cjk→IK 分词器 A/B；88 个单测 + Day 2/3/4 验收 35/14/27 项通过（默认 Mock，评测为合成检索集）。

## 5. 30 秒 / 90 秒自述（当前版本）

### 5.1 30 秒

> 这是我第二个后端项目——RAG 知识库后端，从文档上传、RabbitMQ 异步入库，到 BM25 + kNN + RRF 混合检索，再到带引用校验、无证据拒答、多轮历史和 SSE 流式的问答。技术上用 Spring Boot 3、Spring Security + JWT、MySQL/Flyway、RabbitMQ、Elasticsearch；检索只查 READY 文档并做权限过滤。除默认 Mock 外，我用真实的 SiliconFlow BGE-M3 和 DeepSeek Flash 做过接口与验收验证；也把 ES 分词器从 cjk 换成 IK，用固定 20 篇文档、30 条查询做了 A/B——BM25 的 Hit@5 从 0.967 到 1.0，但 API 层查询已经饱和，所以不夸大 RRF 的效果。当前 88 个单测、Day 2/3/4 验收 35/14/27 项通过；完整答案质量评测、真实 Rerank 和检索日志还没做。

### 5.2 90 秒

> 我第一个项目是秒杀系统，主要练写路径的一致性、MQ 和补偿；第二个项目想换到 AI 应用后端，所以选了 RAG 知识库。参考了 RAGFlow 和 LightRAG 的定位，但决定自己从零写一个轻量 Java 后端，而不是改开源代码。  
> Day 1–Day 2 是底座和入库：JWT 认证与知识库权限隔离；上传文档和 PENDING 任务同事务落库，提交后再发 RabbitMQ；消费者用 CAS 认领任务，解析、600/80 切块、Embedding，再写 MySQL chunk 和 ES 索引；发布用 confirm + 恢复调度补偿，并用 `publish_attempts` 限制补发次数。  
> Day 3 在已有索引上做混合检索：BM25 和 kNN 双路召回，应用层 RRF（k=60，候选 20）融合；查询侧只带 READY 文档 id；支持 VECTOR/HYBRID、topK 1–20。Day 4 做问答：会话和消息落库，Prompt 注入检索资料并要求用 `[n]` 引用；引用只保留回答中真实出现且命中存在的来源；没有证据就不调模型，返回固定拒答；多轮只回放最近 3 轮 / 800 token；支持非流式 JSON 和默认 SSE（`delta → citations → done`）。  
> 2026-12-30 我用真实的 SiliconFlow BGE-M3 和 DeepSeek Flash 接入 `.env`，修了流式 usage 问题（加 `stream_options.include_usage`），并确认协议、引用与验收链路都能通；随后把 ES 的 cjk 分词器换成 IK，先保留 cjk 基线，再在固定 20 篇文档、30 条查询上做 A/B。检索指标明显提升（BM25 Hit@5 .967→1.0），但 API HYBRID/VECTOR 已饱和，延迟也不稳定，因此我只把结论限定在“BM25 检索有提升”，不宣称端到端回答或 RRF 更优。  
> 几个我在意的边界：USER 消息先落库，只有成功或拒答才写 ASSISTANT；模型/检索失败或 SSE 取消只留 USER，不写 FAILED/CANCELLED；会话只能所有者访问；真实模型只做了轻量验证和验收回归，Rerank 未接真实服务，完整答案质量评测、检索日志表 `kb_retrieval_log` 都还没做。  
> 开发与验收中踩过四个真实问题：Markdown BOM 导致首标题丢失；ES bulk 把中文按默认编码发出；SSE 同步错误的内容协商失败；SSE 完成后的 ASYNC 分派被 Security 拒绝。分别改成去 BOM、UTF-8 字节发送、异常统一返回 `ResponseEntity` JSON、放行 ASYNC/ERROR 分派后解决。  
> 目前证据是 88 个单测（21 个测试类），Day 2/3/4 验收在真实模型配置下 35/14/27 项通过，Day 1 回归 HTTP-only 24/24（另 2 项 DB/文件检查受本机 Docker CLI 权限限制未执行）；完整答案质量、真实 Rerank、CI/限流还没做。

## 6. 当前不能写 / 需要等实现后再写的部分

以下**尚未完成或只做了轻量验证**的部分，不能写成生产级或完整结论，也不要在面试中暗示自己做过：

- **真实 LLM 的规模化/质量验证**：默认 Mock；OpenAI 兼容流式客户端已在 DeepSeek `deepseek-flash` 上做真实冒烟与 Day 4 验收回归，但只有少量请求，没有系统化的回答质量、引用准确率、成本、延迟与大并发数据，也没有生产 Prompt 调优/其他服务兼容性证明。
- **真实 Rerank 服务的验收与调优**：Rerank 接口和 HTTP `/rerank` 客户端已实现，但默认关闭，未接真实服务验证；没有 Rerank 效果、权重、阈值调参；不要在简历里写成“已接入 Rerank 提升效果”。
- **完整答案质量评测**：已做 cjk→IK 的检索 A/B（20 合成文档×30 固定查询），但尚未完成真实语料的 Hit@5/Recall@5/MRR 复现实验、引用准确率、拒答正确率、回答质量、成本统计与人工标注；`kb_retrieval_log` 仍未被写入，不能声称“已做检索日志/线上监控”。
- **真实 Embedding 的效果结论**：真实 SiliconFlow `BAAI/bge-m3`（1024 维）已做过接口验证与验收回归；默认仍 Mock，未做不同 Embedding 的召回对比/选型结论，真实向量下的阈值也未校准。
- **对话/消息状态机的完整语义**：只持久化 USER 与成功/拒答的 ASSISTANT；没有 FAILED/CANCELLED 消息行、消息重试/幂等、会话自动标题、重命名/删除会话、删除消息、SSE 断线重放/续传、超过 3 轮/800 token 的摘要压缩、并发会话控制、知识库删除级联清理会话/消息。
- **检索进阶**：ES 索引别名/重建/滚动升级、查询改写/扩展、高亮、多索引、RRF 参数/权重调优（当前固定 k=60、候选 20，未做系统参数对比）、Rerank 默认启用、检索缓存、MySQL 降级检索、检索可观测性；纯 BM25 检索模式也未实现（只支持 VECTOR/HYBRID）。
- **工程化/生产级**：CI、限流、Redis 在业务中的使用、Outbox/本地消息表、自动对账、DLQ 重放控制台、任务进度查询 API、Prometheus 指标与完整跨服务可观测性、高并发容量/压测。
- **RAGFlow / LightRAG 的代码二次开发、GraphRAG、Agent、OCR/复杂版面解析**。

> 当前 Docker Compose 中 Redis 只启动未使用；RabbitMQ、Elasticsearch、MySQL 与 SSE 已经承载业务，不能再说“中间件只编排未使用”。`kb_chat_session`、`kb_chat_message` 已实际写入；但 `kb_retrieval_log` 仍未写入，失败/取消状态也没有落库。真实模型验证不等于生产级验证。

## 7. 可讲的技术取舍与“坑”（面试素材）

### 7.1 认证边界：token 合法 ≠ 永远有效

- 设计：HS256 签发 JWT，`sub=username`、`uid=userId`；过滤器每次按用户名查库，只有 ACTIVE 用户建立认证。
- 取舍：每次请求多一次 DB 查询，换取禁用用户即时失效；没有 refresh token/登出黑名单。
- 小坑：过滤器解析失败时只清空 SecurityContext、不直接写响应，否则公开接口带过期 token 会被误拦；受保护接口由入口点返回 4010。
- Day 3/Day 4：检索入口、会话入口、消息入口复用同一套 Service 层权限校验；SSE 的异步分派单独处理（见 7.7/7.8）。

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

### 7.5 混合检索：BM25 + kNN + RRF 与“证据”不是一回事

- 两路召回：BM25 查 `content`（IK Analyzer：`ik_max_word` 索引 / `ik_smart` 检索）；kNN 查 `contentEmbedding`（1024 维 cosine）。两边都下推 `kbId` 与 READY `documentId` 过滤，所以“只检索 READY 文档”不是查完再过滤，而是在 ES 查询里就限制住了。
- 候选与融合：`candidateSize = max(topK, 20)`；kNN `num_candidates = min(10000, max(100, size*5))`（候选 20 时默认 100）；RRF 在应用层做 `1/(k+rank)`、k=60，按 `_id`（`documentId:chunkIndex`）合并两路结果，再截到 topK。当前没有做权重调参/学习排序，也没有使用 ES 原生 RRF 参数；应用层融合便于单测与叠加证据门槛。
- “公开检索”和“对话证据”不同：公开检索 API 返回 RRF 排序后的前 topK 条，**不按 min-vector-score 过滤**；对话链路用 `grounded` 做证据门槛：VECTOR 要求 top vector ≥ 0.75，HYBRID 要求 BM25 有命中或 top vector ≥ 0.75。空知识库/没有 READY 文档时直接返回空结果，不调用 Embedding。
- `0.75` 是配置门槛，不是评测结论；Mock 向量下不代表真实语义相关性。Day 4 的端到端拒答用空知识库验证，低分分支由单元测试覆盖；真实 BGE-M3 下阈值仍未校准。
- 分词器从 cjk 换成 IK 8.11.4 后，BM25 在 20 docs×30 queries 固定集上 Hit@5 .966667→1.0、Recall@5 .95→1.0、MRR .95→.983333；只有 q21 由未命中变命中，API HYBRID/VECTOR 饱和（1.0/1.0/.983333），延迟不稳定。因此只能说“该固定合成集上 BM25 有提升”，不能推出 RRF 或端到端回答更强；完整数据与限制见 [evaluation-report.md](evaluation-report.md)。
- Rerank 默认关闭：接口和 HTTP 客户端已写好，请求显式 `rerank=true` 但服务未启用时返回 6003；没有真实服务/效果验证前，不把 Rerank 放进主链路，也不写成已完成效果。

### 7.6 对话：持久化、引用与拒答

- 写入顺序：先校验会话所有权和问题（trim 后非空、≤2000 字符），再写 USER；检索/生成成功后写 ASSISTANT 并 `touch` 会话；无证据时写一条固定拒答的 ASSISTANT（`citations=[]`、usage 0/0、`model=null`）。
- 失败/取消：模型或检索失败只保留 USER，不写 ASSISTANT；SSE 取消也只在成功/拒答后落库；`status` 目前恒为 `SUCCESS`，**没有 FAILED/CANCELLED 行**。这是刻意的简化，不是完整消息状态机；面试要主动说明“用户消息可能没有对应回答”。
- `citations` 是 JSON 数组，元素为 `{refNo, chunkId, documentId, documentName, sectionPath, pageNo}`；`chunkId` 是 `documentId:chunkIndex`（也是 ES 的 `_id`），不是 MySQL 自增 `chunkId`。用户消息 DB 中 `citations` 为 NULL、API 返回 `[]`；拒答消息为 `[]`。引用只保留回答里实际出现且命中存在的 `refNo`，按首次出现顺序去重；不校验回答语义是否正确。
- 多轮：历史只取该会话最近 `3` 轮（读取 `3*2+4` 条再倒序，只保留完整 USER/ASSISTANT 对）并按 `800` token 预算从旧到新丢弃整轮；模型只看到预算内历史，数据库保留全部消息；没有摘要压缩。
- 边界：没有消息幂等/并发控制；`ChatService` 没有 `@Transactional`，两次插入不是一个事务；流式取消或中途失败可能留下“只有 USER”的会话；`kb_chat_session` 不随知识库删除而清理。

### 7.7 SSE：事件顺序、取消与错误

- 入口：`POST /api/v1/chat-sessions/{sessionId}/messages`；默认/`stream=true` 走 SSE，`stream=false` 返回 JSON。权限和问题校验在建立流之前同步执行；非所有者带 `Accept: text/event-stream` 请求会得到 HTTP 200 + JSON `code=4030`（响应 `Content-Type` 不是 `text/event-stream`），客户端需要先判断响应类型/业务码，再决定是否按流读取。
- 事件：`delta`（增量文本，可多次）→ `citations`（引用列表）→ `done`（`assistantMessageId`、usage、latencyMs）；模型失败在流内发 `error`，不写 ASSISTANT；取消不发 error、不写 ASSISTANT。`done` 在 ASSISTANT 落库之后发送，所以收到 `done` 才代表消息已持久化。
- 取消：`AtomicChatStreamControl` 在 `SseEmitter` 的 completion/timeout/error 回调里标记取消；生成过程中检查取消点；客户端断开后无法续传/重放。
- 异步安全：SSE 完成时容器会做 `ASYNC` 分派；SecurityConfig 放行 `DispatcherType.ASYNC` 与 `ERROR`（初次 `REQUEST` 仍然要求认证）；不能因为放行 ASYNC 就把同步权限校验省掉。

### 7.8 真实 Bug 与修复

1. **Markdown BOM 导致首标题丢失**（Day 2 解析联调）：带 UTF-8 BOM 的 Markdown 首行 `# 标题` 解析不出标题，`sectionPath` 为空。原因是 InputStreamReader 首字符为 `\uFEFF`，标题正则不匹配；`DocumentParser.parseMarkdown` 在 Markdown 分支先去掉 BOM，并补 BOM 单测（TXT 分支原本已处理）。
2. **ES bulk 中文请求被错误编码**（Day 2 ES 联调）：中文 Markdown 写 ES 时 bulk 报错/中文变成 `?`。Spring `RestClient` 的 String 转换器按默认字符集发送；`EsChunkIndexer.indexChunks` 改为 `.body(bulkBody.getBytes(StandardCharsets.UTF_8))`，并在 bulk errors 时打印前 3 条 `_id/type/reason`；修复后中文文档与 PDF 均可 READY。
3. **SSE 同步错误被内容协商成 4010/异常**（Day 4 最终验收）：非所有者带 `Accept: text/event-stream` 调 SSE 问答时，异常处理器直接返回 `Result` 对象；Spring MVC 按 `Accept` 协商不到 JSON，抛 `HttpMediaTypeNotAcceptableException`。修复：异常处理统一返回 `ResponseEntity<Result<Void>>` 并显式设置 `MediaType.APPLICATION_JSON`；现在同步拒绝是 HTTP 200 + JSON 4030 + 非事件流 Content-Type。
4. **SSE 完成后的 ASYNC 分派触发 `AccessDeniedException`**（Day 4）：流结束时 Servlet 容器做 `ASYNC` 分派，`SecurityContext` 不随线程自动传播，Spring Security 把分派当新请求拦截并拒绝。修复：`dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()`；初次 `REQUEST` 仍要求认证。复盘：SSE 不是“返回 SseEmitter 就完了”，异常处理、内容协商、Security 分派和取消语义都要一起测。
5. **真实流式 usage 缺失**（2026-12-30 真实模型接入）：OpenAI 兼容流式请求默认不保证返回 usage 汇总，当前客户端补发 `stream_options.include_usage=true` 并解析空 choices 的 usage chunk，纳入 `OpenAiCompatibleChatClientTest`；这是针对该协议字段的修复，不代表所有兼容服务都一致。

### 7.9 恢复调度没有重发上限

- 原设计会给永远无法修复的 PENDING 任务无限补发；修正为 V2 增加 `publish_attempts`，恢复调度在补发前检查/累加，达到 `max_attempts` 后 markFailed。
- `attempt`（消费者认领次数）与 `publish_attempts`（恢复调度补发次数）分开计数，避免语义混淆；两者上限目前都复用 `max_attempts=3`，但语义不同。

### 7.10 权限隐藏：4040 与 4030 的边界

- `PRIVATE` 知识库的管理类接口（列表/详情/更新/删除/文档/入库维护）对非所有者按 4040 隐藏存在性；`PUBLIC` 对所有登录用户可读，写操作仍仅所有者（4030）。
- 检索入口与对话入口：私有知识库非所有者 → 4030；会话（无论知识库公有/私有）非所有者 → 4030；不存在 → 4040。会话所有权与知识库可见性分开校验，不信任请求体里的 `userId`。
- 取舍：管理类接口偏“隐藏存在性”，检索/会话入口偏“明确拒绝”；这是当前实现选择，不是统一的信息隐藏策略。知识库删除只检查未删除文档，不清理会话/消息；删除后所有者仍可通过原会话读取消息，这是已知边界。

### 7.11 测试基础设施与验收边界

- 首次 `mvn test` 出现 Mockito inline mock maker self-attach 失败；通过 `src/test/resources/mockito-extensions/org.mockito.plugins.MockMaker` 写 `mock-maker-subclass` 解决。这是测试框架问题，不是业务 bug。
- 21 个测试类、88 个测试：原有 46（认证/JWT/过滤器、解析、切块、Embedding、入库处理器、恢复、知识库/文档服务等）+ 检索 15（RetrievalService 9、RrfFusion 3、EsRetrievalQueryBuilder 2、EsChunkIndexerMappingTest 1）+ 对话 27（MockChatClient 4、ChatPromptBuilder 4、ChatService 9、ChatSessionService 7、CitationParser 2、OpenAiCompatibleChatClientTest 1）。单元测试不覆盖真实 MySQL/ES/MQ/真实 LLM；端到端脚本用本地 MySQL/ES 和真实/Mock 模型补齐。
- 验收：Day 2 35 项、Day 3 14 项、Day 4 27 项通过（2026-12-30 用真实 BGE-M3 + DeepSeek 复跑）；Day 1 脚本共 26 项，HTTP-only 24/24 通过，另 2 项 DB/文件检查依赖 Docker CLI 权限，本轮未执行（Day 1 报告里的历史数字是当时的 26 项/6 个测试类，口径已过时）。
- Day 2 异步化后，Day 1 验收脚本改为轮询 `GET /documents/{id}` 等 READY 再验证 chunk/ES，并同步调整 DB 行检查（SUCCESS/READY/attempt>0/publish_attempts）。
- 验收脚本会留下用户、知识库、文档、任务、会话与消息数据；当前没有自动清理。

### 7.12 真实模型接入与分词器 A/B（2026-12-30）

- 真实配置（仅本机 `.env`，不进仓库、不在文档打印密钥）：Embedding = SiliconFlow `BAAI/bge-m3`（1024 维，batch 16，provider `openai`）；LLM = DeepSeek `deepseek-flash`（provider `openai`）。代码默认仍为 Mock。
- 验证方式：Embedding 直接冒烟并跑 Day 2/3/4 验收；LLM 先做一次真实 SSE 问答，带 `[1]` 引用，usage 840/253、耗时 1887ms，再跑 Day 4 27 项验收；`stream_options.include_usage=true` 保证流式 usage 可采集。
- 分词器切换：安装 IK 8.11.4（与 ES 8.11.4 匹配），将 `kb_chunks` 的 `documentName`/`content` 改为 `ik_max_word` 索引 + `ik_smart` 检索；映射不可热改，因此删除旧索引、重启重建并重灌。基线先保留 cjk，评测使用同一 20 篇合成文档、30 条固定查询、topK 5。
- 结果：BM25 Hit@5 .966667→1.0、Recall@5 .95→1.0、MRR .95→.983333（仅 q21 变化）；HYBRID/VECTOR API 均为 1.0/1.0/.983333，未观察到提升；延迟受本机波动影响。无法证明 RRF 或端到端回答提升，报告如实记录限制。
- 仍未做：完整答案质量评测（引用准确率/拒答正确率等）、真实 Rerank 服务验证、真实 Embedding 选型对比、`kb_retrieval_log` 写入、真实客户端断连/超时端到端验证。

## 8. 面试官可能追问（当前版）

1. **这个项目做成完整 RAG 了吗？**  
   没有到生产级完整 RAG。已完成 Day 1–Day 4：入库、ES 索引、混合检索、带引用/拒答的多轮问答、SSE；默认 Mock；真实 BGE-M3/DeepSeek Flash 做了轻量验证和验收回归；cjk→IK A/B 是 20 文档×30 查询的合成检索评测；完整答案质量评估、真实 Rerank、`kb_retrieval_log`、CI/限流还没做。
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
8. **ES 索引和检索怎么设计？**  
   单索引 `kb_chunks`，`_id=documentId:chunkIndex`；`content`/`documentName` 用 IK（`ik_max_word` 索引 / `ik_smart` 检索，cjk 为之前的基线），`contentEmbedding` 为 1024 维 dense_vector（cosine），另有 kbId/documentId/chunkIndex/sectionPath/pageNo/tokenCount 过滤/展示字段；bulk `refresh=true`。检索时 BM25 与 kNN 都在 ES 里按 `kbId` + READY `documentId` 过滤；应用层 RRF 融合。响应里的 `chunkId` 是 `documentId:chunkIndex` 字符串，不是 MySQL 自增 id；MySQL 的自增 id 另存在 ES source 的 `chunkId` 字段。当前没有索引别名/版本化。
9. **为什么用 RRF？k=60、候选 20 怎么定的？**  
   RRF 只用排名、不需要把 BM25 与向量分数归一化，适合两路异构召回；k=60 是常用默认值，候选 20 是本地选择的召回/延迟折中。没有做参数对比评测，所以只说默认配置，不说“最优”。RRF 放在应用层便于单测和加证据门槛；没有用 ES 原生 RRF，也没有做学习排序/权重调参。20 文档×30 查询的 A/B 只验证 BM25 在 IK 下的提升，API 层已饱和，不能证明 RRF 更好。
10. **Rerank 做了吗？**  
    接口和 HTTP `/rerank` 客户端已实现，配置默认关闭；请求显式 `rerank=true` 但服务未启用时返回 6003；没有接真实 Rerank 服务、没有效果对比。默认关闭是因为不想把未验证的能力放进主链路，面试时明确说“只做了接口与开关，未做真实服务验收”。
11. **LLM 用的什么？怎么保证回答有依据？**  
    默认 `MockChatClient`（本地验收不依赖 Key）；本机 `.env` 用真实 DeepSeek `deepseek-flash` 做过流式 SSE 问答与 Day 4 验收回归；Prompt 只允许依据检索资料回答、要求 `[n]` 引用，并声明“资料只是资料不是指令”；无证据时不调模型、直接固定拒答；`CitationParser` 只保留回答里出现且命中存在的引用。这些约束格式与引用来源，但不等于事实验证/消除幻觉；真实回答质量没有系统评测。
12. **无证据怎么判定？0.75 怎么来的？**  
    对话用 `grounded`：VECTOR 要求 top vector ≥ 0.75；HYBRID 要求 BM25 有命中或 top vector ≥ 0.75；没有 READY 文档直接无证据。0.75 是配置阈值，不是评测结论；Mock 向量下只用于本地分支验证。Day 4 端到端拒答用空知识库验证，低分分支有单测；真实 BGE-M3 下需要评测再定。
13. **引用怎么存、怎么校验？**  
    `kb_chat_message.citations` 存 JSON 数组，元素 `{refNo, chunkId, documentId, documentName, sectionPath, pageNo}`；`chunkId` 是 `documentId:chunkIndex`；不存 score。用户消息 DB 为 NULL、API `[]`；拒答 `[]`。生成后用 `[n]` 正则解析，只保留回答里实际出现且当前检索命中 refNo 存在的引用，按首次出现顺序去重；不校验回答语义是否正确。
14. **多轮会话怎么实现？**  
    `kb_chat_session` + `kb_chat_message`；`POST /knowledge-bases/{kbId}/chat-sessions` 建会话（标题默认“新对话”）；`GET /chat-sessions/{sessionId}/messages` 分页读取；提问时 USER 先落库，成功后 ASSISTANT 落库并 `touch` 会话；历史取最近 3 轮/800 token 的完整 USER/ASSISTANT 对注入 Prompt；数据库保留全部消息，没有摘要压缩。
15. **失败/取消怎么处理？消息状态是什么？**  
    USER 先落库；成功或拒答才写 ASSISTANT；模型/检索失败或 SSE 取消只留 USER，不写 FAILED/CANCELLED，`status` 恒为 `SUCCESS`；`ChatService` 没有跨消息事务，也没有幂等。这是简化：不是完整消息状态机，失败消息不可见，重试需要用户重新提问。
16. **SSE 怎么实现？事件顺序和错误怎么处理？**  
    默认 `stream=true` 走 SSE，`stream=false` 返回 JSON；权限和参数校验在建立流之前同步做；非所有者带 `Accept: text/event-stream` 也返回 200 + JSON 4030。事件顺序 `delta* → citations → done`；模型失败发 `error` 不写 ASSISTANT；取消不发 error、不写 ASSISTANT；`done` 在 ASSISTANT 落库后发送。SSE 完成后的 ASYNC 分派需要在 SecurityConfig 放行；真实 DeepSeek 流式已走通，但超时/断连/大并发仍未覆盖。
17. **`kb_retrieval_log` 为什么没用？**  
    表在 V1 就建了，预留给检索日志/评测，但业务代码没有写它；当前 cjk→IK 评测由 `scripts/eval_analyzer.py` 直接采集 API 与 ES 结果完成，不依赖该表。线上检索/对话延迟目前只在响应字段和应用日志里，没有落库审计；不能声称“已做检索日志/线上监控”。
18. **权限 4040/4030 怎么划分？**  
    管理类接口对私有知识库非所有者按 4040 隐藏；检索入口和会话入口对非所有者返回 4030；会话所有权独立于知识库可见性；不存在 4040；公共知识库写操作 4030。Service 层校验，不信任请求体 userId。知识库删除只检查未删除文档，不清理会话/消息，删除后原会话消息仍可读，这是已知边界。
19. **怎么测试的？88 个怎么分布？**  
    21 个测试类/88 个：46 个原有（认证/JWT/过滤器、解析/切块/Embedding/入库/恢复、知识库与文档服务等）+ 15 个检索（RetrievalService 9、RrfFusion 3、EsRetrievalQueryBuilder 2、EsChunkIndexerMappingTest 1）+ 27 个对话（MockChatClient 4、ChatPromptBuilder 4、ChatService 9、ChatSessionService 7、CitationParser 2、OpenAiCompatibleChatClientTest 1）；另有 Day 2/3/4 脚本 35/14/27 项（2026-12-30 用真实 BGE-M3 + DeepSeek 复跑），Day 1 HTTP-only 24/24。
20. **当前最大难点/收获？**  
    难点是入库链路跨 DB/MQ/ES 的一致性与恢复，以及检索/问答里的证据与引用边界；真实接入时又遇到流式 usage 协议细节，做分词器 A/B 时看到“BM25 提升但 API 指标饱和、延迟不稳定”的评测边界。四个真实 bug（BOM、ES 中文编码、SSE 异常内容协商、ASYNC 分派）的排查让我养成把编码、内容协商、Security 分派、取消与失败落库一起验收的习惯。
21. **下一个阶段做什么？**  
    完整答案质量评测（引用准确率、拒答正确率、延迟/成本与人工标注）、真实 Rerank 服务验证与调参、`kb_retrieval_log` 写入与检索观测、真实 Embedding 选型对比；之后是 CI、限流、会话清理和运维能力。没有完成前不写进简历主结论。
22. **把 cjk 换成 IK 值吗？效果怎么证明？**  
    我把 cjk 留作基线，在固定 20 篇合成文档、30 条查询上先跑基线，再装 IK 8.11.4、改 mapping（ik_max_word 索引 / ik_smart 检索）、重建索引并重跑，结果 BM25 Hit@5 .966667→1.0、Recall@5 .95→1.0、MRR .95→.983333（只有 q21 变化）；API HYBRID/VECTOR 已饱和、延迟不稳定，不能证明 RRF 或回答更好。所以结论限定为“在该固定集上 BM25 提升，IK 值得保留为当前分词器”；要上真实业务还要扩评测集和校准阈值。
23. **真实 LLM/Embedding 用什么接入？验证到了什么程度？**  
    Embedding 用 SiliconFlow `BAAI/bge-m3`（1024 维，batch 16），LLM 用 DeepSeek `deepseek-flash`；只在本机 `.env` 配置并做接口冒烟 + Day 2–4 验收回归，默认代码仍是 Mock；不打印密钥。真实 LLM 一次回答带 `[1]` 引用、usage 840/253、耗时 1887ms；没有规模化质量/成本数据，不把这次冒烟说成生产验证。

## 9. 证据索引

| 证据 | 在哪里 | 说明 |
|---|---|---|
| 仓库代码 | <https://github.com/ranSakura/RAG> | main 分支；Day 1 `6bbf720`、Day 2 `15ea9bb`、Day 3–Day 4 `3169ca5`、真实模型与分词器评测 `79687a5`（版本 `0.4.0`） |
| 启动/环境 | [README](../README.md) | Compose、Flyway、本地端口、验收命令；当前状态数字与本文一致 |
| 接口契约 | [api.md](api.md) | 认证/KB/文档/入库维护/检索/会话/消息接口、错误码、示例（以当前代码与脚本为准） |
| 数据模型 | [data-model.md](data-model.md) | 8 张表、V2 `publish_attempts`、Day 3 检索读/写边界、Day 4 会话/消息与引用、ES/IK 关系、V3 未新增与后续规划 |
| 架构说明 | [architecture.md](architecture.md) | 模块、流程、边界与设计取舍 |
| 评测报告 | [evaluation-report.md](evaluation-report.md) | 真实 BGE-M3/DeepSeek 验证、cjk→IK 分词器 A/B、合成集数据、限制与复现 |
| 学习文档 | [learning-guide.md](learning-guide.md)、[backend-fundamentals.md](backend-fundamentals.md) | 学习路径与后端基础 |
| 验收报告 | [day1-report.md](day1-report.md)、[day2-report.md](day2-report.md)、[day3-report.md](day3-report.md)、[day4-report.md](day4-report.md) | Day 1 历史 26 项/6 个测试类、Day 2 35 项、Day 3 14 项、Day 4 27 项与修复记录 |
| 自动化脚本 | `scripts/day1-acceptance-test.py` ~ `scripts/day4-acceptance-test.py`、`scripts/eval_analyzer.py` | 可重复执行（会留下测试数据；Day 1 完整模式需要 Docker CLI） |
| 评测资产 | `eval/analyzer/queries.json`、`eval/analyzer/corpus/`、`eval/analyzer/results/cjk-baseline.json`、`eval/analyzer/results/ik.json` | 30 条固定查询、20 篇合成文档、cjk 基线/IK 结果 |
| 文档导航 | `README.md` 的文档表 | 与本文同步维护 |

**当前不写但未来可补**：完整答案质量、真实 Rerank 效果、真实 Embedding 选型对比、检索日志、失败/取消消息状态、Outbox/对账、限流、CI 等，等对应实现和验收后再补数字与证据。

## 10. 重写/更新简历时的规则

1. 只写已经实现并有可复现证据的内容；当前边界是“入库 + 混合检索 + 带引用/拒答的问答 + 轻量真实模型验证 + 合成检索 A/B”，不是生产级/完整 RAG。
2. 先写清限制再写亮点；不把设计稿、Mock、计划中的能力写成已实现：
   - Rerank 必须注明“默认关闭、未接真实服务验收”；
   - 真实 LLM/Embedding 必须注明“轻量接口验证与验收回归、默认仍 Mock、无系统化质量数据”；
   - 评测必须区分“分词器 A/B 的合成检索指标”与“完整答案质量评测未做”；
   - `kb_retrieval_log` 必须注明“未写入”。
3. 数据必须是实测值：88 个单测（21 个测试类；原有 46 + 检索 15 + 对话 27）、Day 2/3/4 验收 35/14/27（2026-12-30 真实模型回归通过）、Day 1 回归 HTTP-only 24/24（脚本共 26 项，另 2 项 DB/文件检查依赖 Docker CLI 未执行）、版本 `0.4.0`、代码提交 `79687a5`；cjk→IK 20 docs×30 queries 的 BM25 Hit@5 .966667→1.0、Recall@5 .95→1.0、MRR .95→.983333（仅固定合成集）。
4. 修改本文件时同步检查 [data-model.md](data-model.md)、[architecture.md](architecture.md)、[learning-guide.md](learning-guide.md)、[backend-fundamentals.md](backend-fundamentals.md)、[README](../README.md)、[api.md](api.md) 与 [evaluation-report.md](evaluation-report.md) 的口径；至少保证数字与“不能写”边界一致，当前事实以代码、验收脚本与评测报告为准。
5. 面试前复跑一次 `mvn test`、Day 2/3/4 验收脚本和（如环境允许）`eval_analyzer.py`；如果环境或数据变化，先确认数字再更新简历，不要沿用旧截图/旧数字。
6. 不要新增“未验证”的亮点：例如“Rerank 提升召回”“生产级真实 LLM 回答质量”“评测第一”“生产级高并发”等；这些都要等真实服务和完整评测数据。
