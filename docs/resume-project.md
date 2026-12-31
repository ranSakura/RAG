# 简历项目素材（RAG 知识库 · 历史版，Day 1–Day 5 完成时口径）

> **历史版本提示（2026-12-30 更新）**：本文档反映 `4c2b62b` 之前的简历素材口径，仍写有 88 单测、Rerank 未做答案评测、`kb_retrieval_log` 未写入等旧状态。最新的 Rerank/grounding 闭环、可观测性、100 单测 + 12 集成测试和面试问答请以 [project-overview-and-interview.md](project-overview-and-interview.md) 与 [README](../README.md) 为准；本文保留作为历史对照。

> 用途：把项目写进简历、准备 30 秒/90 秒自述和面试追问。  
> **当前完成到 Day 5（2026-12-30）**：Day 1 工程底座、JWT 认证、知识库与文档上传；Day 2 RabbitMQ 异步入库、Tika/PDFBox 解析、600/80 切块、Embedding、MySQL chunk + Elasticsearch 索引、发布/恢复补偿；Day 3 BM25 + kNN + RRF 混合检索（READY 过滤、可选 Rerank 接口默认关闭）；Day 4 会话/消息持久化、引用标注与无证据拒答、多轮历史、非流式与 SSE 流式回答；2026-12-30 完成真实模型接入、IK 8.11.4 分词器 A/B、固定 60 题 Day 5 评测、Testcontainers 集成测试 12 个和 CI 工作流。**仍不是生产级完整 RAG：人工语义评估、Rerank 答案评测、`kb_retrieval_log` 写入、并发/容量压测仍未完成。**  
> 仓库：<https://github.com/ranSakura/RAG>  
> 配套：[Day 5 评测与工程报告](day5-report.md)、[评测报告](evaluation-report.md)、[数据模型](data-model.md)、[学习手册](learning-guide.md)、[后端基础](backend-fundamentals.md)、[Day 1](day1-report.md)、[Day 2](day2-report.md)、[Day 3](day3-report.md)、[Day 4](day4-report.md) 验收报告、[README](../README.md)。  
> 当前版本 `0.4.0`；代码提交 `79687a5`（真实模型接入与 cjk→IK 评测）、`3169ca5`（Day 3/4 功能）、`ccb2e3a`（Testcontainers/CI 测试基础设施）、`8943705`（CI YAML 修复）、`e0cc302`（Day 5 评测资产）；文档提交以最终 git 历史为准。

## 1. 当前简历项目标题

```text
RAG 知识库后端（异步入库 / 混合检索 / 引用问答 / 评测与工程化）｜Java / Spring Boot / Spring Security / MySQL / RabbitMQ / Elasticsearch / SSE / Testcontainers / GitHub Actions｜2026.12
```

> 更准确的定位是“文档异步入库 + 混合检索 + 带引用与拒答的多轮问答的 RAG 后端”。已完成固定 60 题检索/回答评测与真实 Rerank 检索对比，但评测集是固定合成集，没有人工语义标注；Rerank 只做检索对比且最终默认关闭；默认配置仍是 Mock；CI 工作流已在 GitHub Actions 实跑通过（run 52763375978，commit 8943705）。

## 2. 当前可以写进简历的要点（截至 2026-12-30）

- **工程与数据底座**：基于 Java 17 + Spring Boot 3.2.5 + MyBatis-Plus + MySQL 8 搭建单体分层后端；Flyway 建 8 张表，实际写入 7 张，`kb_retrieval_log` 仍预留未用；Docker Compose 编排 MySQL / Redis / RabbitMQ / Elasticsearch（Redis 只启动，尚未用于业务）。统一错误码、参数校验、traceId；21 个测试类 88 个单元测试通过，另加 12 个 Testcontainers 集成测试与 CI 工作流。
- **认证与权限**：Spring Security 6 + BCrypt + JWT（HS256）无状态认证；JWT 过滤器每次从数据库重载用户，禁用用户即时失效；知识库按 `PRIVATE/PUBLIC` 做所有权与可见性隔离：私有资源管理类接口对非所有者按 4040 隐藏，公共资源违规写操作 4030；检索入口对私有知识库非所有者、会话入口对非所有者返回 4030；删除知识库前检查未删除文档。
- **异步文档入库**：上传事务提交后发 RabbitMQ 消息，生产者等待 publisher confirm（默认 5 秒）并检查 mandatory return；消费者用 CAS `claim` 保证同一任务只有一个处理者；任务/文档状态按 `PENDING → PARSING → CHUNKING → EMBEDDING → INDEXING → READY/FAILED` 推进；失败或删除时清理 MySQL chunk 与 ES 数据；恢复调度补发 PENDING / 回收超时 PROCESSING，`publish_attempts` 限制补发次数，失败后通过 reindex 创建新任务。
- **解析、切块与索引**：基于 Apache Tika 2.9.2 / PDFBox 2.0.31 实现 PDF、DOCX 解析，支持 Markdown 标题路径（忽略 fenced code）与 TXT 分段（UTF-8 BOM 处理）；TextChunker 默认 600 字符、80 字符重叠；Embedding Provider 抽象为 Mock 与 OpenAI-compatible 实现，批量 + 有限重试；chunk 写 MySQL `kb_chunk` 并同步写 Elasticsearch `kb_chunks`（IK Analyzer `ik_max_word` 索引 / `ik_smart` 检索、1024 维 `dense_vector`、cosine；bulk 以 UTF-8 字节发送）。
- **混合检索与 Day 5 指标**：BM25 + kNN 双路召回，应用层 RRF（`1/(k+rank)`，k=60，候选 20）融合，支持 `VECTOR`/`HYBRID` 与 topK 1–20；查询下推 `kbId` + READY `documentId` 过滤。固定 28 篇文档 / 769 chunks、60 题的 Day 5 检索评测：Hit@5 / Recall@5 / MRR = VECTOR .690476/.607143/.492857、HYBRID .833333/.761905/.586905、HYBRID_RERANK .904762/.797619/.721032；permission 4/4。Rerank 仅做检索对比，最终默认关闭。
- **引用问答与多轮会话**：会话/消息持久化（`role`、`content`、`citations` JSON、`prompt_tokens`、`completion_tokens`、`model`、`latency_ms`、`status`）；Prompt 注入检索资料与 `[n]` 引用约束；`CitationParser` 只保留回答中实际出现且命中存在的引用；无证据不调用模型，返回固定拒答并落库；多轮只回放最近 3 轮 / 800 token 完整对话；真实 DeepSeek `deepseek-flash` 已通过验收回归与 60 题答案评测（v4）。
- **Day 5 答案评测（v4，HYBRID）**：60 题中 42/42 可回答问题带引用，引用精确率 .238994、回答覆盖率 .761905；规则口径拒答正确率 1.0，但 4 条不可回答问题仍带引用、9 条可回答答案含宽泛拒答措辞（不是严格拒答），所以只能作为规则证据；chat_errors=0、chat_retries=1，延迟 avg 2985.04ms / P95 7371ms，usage 88945/27593。无人工语义评测。
- **SSE 与失败边界**：`POST /api/v1/chat-sessions/{sessionId}/messages` 默认 `stream=true` 走 SSE（`delta* → citations → done`），`stream=false` 返回 JSON；权限与参数校验在建立流之前同步完成；USER 消息先落库，只有成功或拒答才写 ASSISTANT；模型/检索失败或客户端取消只保留 USER，不持久化 FAILED/CANCELLED，也不发 error；取消状态由 `AtomicChatStreamControl` 控制；`done` 在 ASSISTANT 落库后发送。
- **真实模型验证与分词器 A/B**：Embedding 用 SiliconFlow `BAAI/bge-m3`（1024 维，batch 16），LLM 用 DeepSeek `deepseek-flash`，`stream_options.include_usage=true` 保证流式 usage 可采集；接入真实模型后复跑 Day 2/3/4 验收 35/14/27 项通过。IK 8.11.4 A/B 采用固定 20 篇合成文档、30 条查询（topK 5）：BM25 Hit@5 .966667→1.0、Recall@5 .95→1.0、MRR .95→.983333；API HYBRID/VECTOR 已饱和，不能据此证明 RRF 或端到端回答提升。
- **工程质量与证据**：88 个单元测试（21 类）+ 12 个 Testcontainers 2.0.5 集成测试（真实 MySQL 8 / RabbitMQ 3.13 / Elasticsearch 8.11.4，模型强制 Mock；`IntegrationFlowIT` 10 + `FailureRecoveryIT` 2）；GitHub Actions 工作流（Ubuntu + JDK 17，`mvnw test` + `mvnw verify -Pintegration`）已实跑通过（run 52763375978，commit 8943705）。Day 5 用真实模型时发现 DeepSeek 默认 thinking token 会吃满小预算：v3 有 3 个 `chat_errors`，v4 将本机 `LLM_MAX_TOKENS` 调为 4096 后 chat_errors=0、仅 1 次评测层重试。

> 如果简历空间有限，优先保留“异步入库与恢复”“混合检索/RRF”“引用问答/SSE”“Day 5 固定集评测与 Testcontainers/CI 工程化”“真实模型与 IK A/B”。不要把“默认 Mock / Rerank 未做答案评测且默认关闭 / 评测是固定合成集 / CI 只覆盖 Mock 与容器化依赖 / 没有人工语义评测”省掉。

## 3. 两行版（适合简历紧凑排版）

> 基于 Spring Boot 3 + Spring Security + MyBatis-Plus + MySQL + RabbitMQ + Elasticsearch 构建 RAG 知识库后端：打通 RabbitMQ 异步入库与 ES 索引、BM25 + kNN + RRF 混合检索（READY 过滤、可选 Rerank）、会话/消息持久化、引用标注与无证据拒答、多轮历史与 SSE 流式问答；接入真实 BGE-M3 + DeepSeek Flash，并完成固定 60 题检索/回答评测、真实 Rerank 检索对比、IK 分词器 A/B 与 Testcontainers/CI 工程化。88 个单元测试 + 12 个集成测试通过；得分：HYBRID 检索 Hit@5 .833333、真实 Rerank 后 .904762（仅检索）；回答 v4 有 42/42 带引用、引用精确率 .238994；默认 Mock、Rerank 默认关闭。

## 4. 更短版本（1 行）

> Spring Boot 3 + RabbitMQ + MySQL + Elasticsearch 的 RAG 知识库：异步入库与恢复、BM25+kNN+RRF 混合检索、带引用/拒答的多轮会话、SSE 流式回答；完成 60 题固定集评测、真实 Rerank 检索对比与 12 个 Testcontainers 集成测试，88 单测；评测为合成集，默认 Mock，Rerank 默认关闭。

## 5. 30 秒 / 90 秒自述（当前版本）

### 5.1 30 秒

> 这是我第二个后端项目——RAG 知识库后端。上传文档后通过 RabbitMQ 异步入库，做解析、切块、Embedding、MySQL chunk 和 ES 索引；检索是 BM25 + kNN 加应用层 RRF，支持 VECTOR/HYBRID 和可选 Rerank；问答带引用校验、无证据拒答、多轮历史和 SSE 流式。Day 5 我做了固定 28 篇文档、60 题的检索与回答评测：HYBRID 检索 Hit@5 是 .833333，真实 Rerank 检索对比到 .904762；回答 v4 的 42 个可回答问题全部带引用，chat_errors=0。工程上用 Testcontainers 做了 12 个集成测试，GitHub Actions CI 也已实跑通过。评测是合成集，Rerank 只做了检索对比、最终默认关闭，CI 只覆盖 Mock 与容器化依赖。

### 5.2 90 秒

> 我第一个项目是秒杀系统，练的是写路径一致性、MQ 和补偿；第二个项目选 RAG，想练 AI 应用后端里的检索、证据和失败边界。我参考了 RAGFlow 和 LightRAG 的定位，但从零写了一个轻量 Java 单体后端。  
> Day 1–2 是底座和入库：JWT 认证与知识库权限隔离；上传文档和 PENDING 任务同事务落库，提交后发 RabbitMQ；消费者用 CAS 认领任务，解析、600/80 切块、Embedding，再写 MySQL chunk 和 ES 索引；发布用 confirm + 恢复调度补偿，并用 `publish_attempts` 限制补发次数。  
> Day 3–4 是检索和问答：BM25 和 kNN 双路召回，应用层 RRF 融合；查询侧只带 READY 文档 id；问答侧会话和消息落库，Prompt 注入检索资料并要求 `[n]` 引用，没有证据就不调模型并固定拒答；多轮只回放最近 3 轮、800 token；默认 SSE 按 delta → citations → done 发事件。  
> Day 5 我做了两件事。第一是完整评测：固定 28 篇文档、769 chunks、60 题，检索 Hit@5：VECTOR .690476、HYBRID .833333、真实 Rerank 后 .904762；回答 v4 的 42 个可回答问题全部带引用，引用精确率 .238994，但 4 条不可回答问题仍带引用，说明规则指标有局限。第二是工程化：Testcontainers 集成测试 12 个，加 GitHub Actions 工作流，本机与 GitHub Actions 上的 88 单测 + 12 集成测试全过。  
> 期间遇到并解决的真实问题包括 Markdown BOM 丢标题、ES bulk 中文编码、SSE 异常内容协商和 ASYNC 分派被 Security 拦截、流式 usage 缺失；Day 5 还定位到 DeepSeek 默认 thinking token 会吃满小预算，导致模型无内容返回，最终评测把 `LLM_MAX_TOKENS` 调到 4096 后才做到 0 个 chat_errors。CI 首次运行还因 workflow step name 中的冒号未加引号导致 0 jobs，修复后 GitHub Actions 上 88 单测 + 12 集成测试通过。  
> 现在能讲清楚的边界是：这是固定合成集上的评测，不是通用回答质量或生产容量；Rerank 只做了检索对比且默认关闭；`kb_retrieval_log` 仍为空；CI 仅覆盖 Mock 与容器化依赖。下一步我优先做人工语义评测、答案引用支持和关键参数/限流/对账。

## 6. 当前不能写 / 需要等实现或评测后再写的部分

以下**仍不能写成生产级或完整结论**，面试时也不要暗示自己做过：

- **人工答案质量与引用语义**：Day 5 完成的是规则口径的检索指标和回答指标；没有人工标注参考答案要点，不校验答案是否真正被引用片段支持，不能声称“回答准确率 X%”“引用准确率 X%”。引用精确率/覆盖率只是当前规则按 `relevant_chunk_ids` 计算的参考。
- **Rerank 的答案收益**：真实 SiliconFlow Rerank 只做了检索对比（Hit@5 .833333→.904762），且最终配置关闭；没有 Rerank 开启后的回答评测，不要把检索提升写成“Rerank 让回答更准”。
- **生产级真实 LLM 验证**：使用固定的 60 题、单机单实例和有限调用；没有大并发、成本、多供应商兼容性、生产 Prompt 调优或长期稳定性数据；真实模型结果不是生产容量承诺。
- **检索质量泛化**：28 篇/60 题是从本项目文档构建的固定合成集；未做人工语义标注、不同 Embedding 选型、阈值/权重参数搜索，0.75 阈值、RRF k=60、候选 20 没有系统调优。
- **完整检索可观测性**：`kb_retrieval_log` 仍未被写入，没有线上检索审计/监控；检索指标来自离线评测脚本。
- **CI 只覆盖 Mock 与容器化依赖**：GitHub Actions 已实跑通过（run 52763375978，commit 8943705），但工作流只用 Mock provider 与 Testcontainers 依赖，不验证真实 API、生产并发或故障注入，不能把“CI 已通过”写成“真实模型链路已通过”。
- **工程化能力**：Redis 未用于业务；没有应用内限流（4290 预留）、Outbox/本地消息表、自动对账、DLQ 重放控制台、会话清理/归档、消息幂等、LLM/Rerank 应用内重试降级、覆盖率门禁、Prometheus/OpenTelemetry。
- **对话与检索进阶**：无失败/取消消息行、无 SSE 断线重放、无会话标题修改/删除、无摘要压缩、无知识库删除级联清理会话；无 ES 索引别名/重建、无高亮/查询改写、无纯 BM25 API 模式。
- **RAGFlow / LightRAG 二次开发、GraphRAG、Agent、OCR/复杂版面解析**：没有做。

## 7. 可讲的技术取舍与“坑”（面试素材）

### 7.1 认证边界：token 合法 ≠ 永远有效

- HS256 签发 JWT，`sub=username`、`uid=userId`；过滤器每次按用户名查库，只有 ACTIVE 用户建立认证。
- 取舍：每次请求多一次 DB 查询，换取禁用用户即时失效；没有 refresh token/登出黑名单。
- 小坑：过滤器解析失败时只清空 SecurityContext、不直接写响应，否则公开接口带过期 token 会被误拦；受保护接口由入口点返回 4010。

### 7.2 上传与消息：afterCommit、confirm、恢复

- 上传事务先写文档/任务，`TransactionSynchronization.afterCommit()` 再发消息，避免“消息先到、事务未提交”。
- 生产者等待 publisher confirm（默认 5 秒）且检查 mandatory return；失败只返回 false，任务保持 PENDING，由恢复调度按 60 秒阈值、batch 50 补发，`publish_attempts` 达到上限后置 FAILED。
- **没有 Outbox/本地消息表**，所以不是“DB 提交与消息发送绝对原子”；这个窗口由恢复调度兜底。

### 7.3 文件与数据库不是同一事务

- `LocalFileStorage` 保存 `{kbId}/{uuid}.{ext}` 并流式计算 SHA-256；DB 事务失败时 catch 删除文件。
- 边界：进程在写盘后、提交前崩溃可能留下孤儿文件；删除文档时文件删除在事务提交后，也可能失败残留；不要说成分布式事务。

### 7.4 消费幂等与失败处理

- `claim` 条件更新只允许 PENDING→PROCESSING；重复消息影响 0 行直接返回；chunk 唯一约束 + 替换写、ES 按 documentId 先删后写作为第二层幂等。
- 解析/切块/ES 处理异常统一捕获并置文档/任务 FAILED，清理 MySQL chunk；**处理失败不会自动重试**，通过 reindex 创建新任务（attempt 重新从 0 开始）；恢复调度处理卡住的 PROCESSING。
- Spring AMQP 默认 AUTO ack、`default-requeue-rejected=false`；业务失败在处理器内被捕获，DLQ 主要兜监听器/消息转换层异常；没有 DLQ 重放控制台。

### 7.5 混合检索：BM25 + kNN + RRF 与“证据”不是一回事

- 两路召回：BM25 查 `content`（IK Analyzer：`ik_max_word` 索引 / `ik_smart` 检索）；kNN 查 `contentEmbedding`（1024 维 cosine）。两边都下推 `kbId` 与 READY `documentId` 过滤，因此“只检索 READY 文档”在 ES 查询里就成立。
- 候选与融合：`candidateSize = max(topK, 20)`；kNN `num_candidates = min(10000, max(100, size*5))`；RRF 在应用层按 `_id` 合并并截到 topK。没有权重调参/学习排序，也没用 ES 原生 RRF，应用层融合便于单测和加证据门槛。
- 公开检索 API 返回 RRF 排序前 topK，**不按 min-vector-score 过滤**；对话链路的 `grounded` 门槛：VECTOR 要求 top vector ≥ 0.75，HYBRID 要求 BM25 有命中或 top vector ≥ 0.75。`0.75` 是配置值，不是评测结论。
- 分词器 A/B：cjk vs IK 8.11.4，20 篇合成文档×30 查询，BM25 Hit@5 .966667→1.0、Recall@5 .95→1.0、MRR .95→.983333（仅 q21 变化）；API HYBRID/VECTOR 饱和（1.0/1.0/.983333）。不能据此证明 RRF 或端到端回答更强。
- Day 5 真实 Rerank 检索对比：HYBRID Hit@5 .833333→.904762、MRR .586905→.721032（60 题固定集），但 Rerank 默认关闭、未做答案评测；不能把检索提升说成回答质量提升。

### 7.6 对话：持久化、引用与拒答

- 写入顺序：先校验会话所有权和问题，再写 USER；检索/生成成功后写 ASSISTANT 并 `touch` 会话；无证据时写一条固定拒答 ASSISTANT（`citations=[]`、usage 0/0、`model=null`）。
- 失败/取消只保留 USER，不写 ASSISTANT；`status` 目前恒为 `SUCCESS`，**没有 FAILED/CANCELLED 行**；`ChatService` 没有跨消息事务，没有消息幂等/并发控制。
- `citations` 是 JSON 数组，元素为 `{refNo, chunkId, documentId, documentName, sectionPath, pageNo}`；`chunkId` 是 `documentId:chunkIndex`，不是 MySQL 自增 id。引用只保留回答里实际出现且命中存在的 `refNo`，按首次出现顺序去重；**不校验回答语义是否正确**。
- 多轮历史只取最近 3 轮（读取 `3*2+4` 条后倒序，只保留完整 USER/ASSISTANT 对），并按 800 token 从旧到新丢弃整轮；数据库保留全部消息，没有摘要压缩。

### 7.7 SSE：事件顺序、取消与错误

- 默认/`stream=true` 走 SSE，`stream=false` 返回 JSON；权限和问题校验在建立流之前同步执行；非所有者带 `Accept: text/event-stream` 得到 HTTP 200 + JSON 4030（非事件流）。
- 事件顺序 `delta* → citations → done`；`done` 在 ASSISTANT 落库后发送；模型失败在流内发 `error` 且不写 ASSISTANT；取消不发 error、不写 ASSISTANT。
- `AtomicChatStreamControl` 在 completion/timeout/error 回调标记取消；生成中检查取消点；客户端断开后无法续传/重放。
- SSE 完成时容器做 `ASYNC` 分派；SecurityConfig 放行 `ASYNC`/`ERROR`，初次 `REQUEST` 仍需认证；放行分派不能替代 Service 层同步权限校验。

### 7.8 六个真实 Bug 与修复

1. **Markdown BOM 导致首标题丢失**：`InputStreamReader` 首字符为 `\uFEFF`，标题正则不匹配；在 Markdown 分支先去掉 BOM。  
2. **ES bulk 中文被错误编码**：Spring `RestClient` 的 String 转换器按默认字符集发送；改为 UTF-8 字节发送。  
3. **SSE 同步错误被内容协商成异常**：异常处理器返回 `Result` 按 `Accept: text/event-stream` 协商不到 JSON；改为返回 `ResponseEntity<Result<Void>>` 并显式 `application/json`。  
4. **SSE 完成后的 ASYNC 分派触发 `AccessDeniedException`**：异步分派不继承 SecurityContext；放行 `DispatcherType.ASYNC/ERROR`，同时在 Service 层保留同步权限校验。  
5. **真实流式 usage 缺失**：流式请求增加 `stream_options.include_usage=true`，并解析空 choices 的 usage chunk。  
6. **DeepSeek thinking token 吃满预算**：Day 5 的 v1/v2/v3 分别有 7/4/3 个 `chat_errors`（`模型服务未返回内容`）；`deepseek-flash` 默认思考模式在较难问题上把 `max_tokens=1024` 用满，`delta.content` 为空。把本机 `LLM_MAX_TOKENS` 设为 4096 后 v4 `chat_errors=0`（仍保留 1 次评测层重试），说明“请求成功”与“有可用答案”是两件事。

### 7.9 恢复调度与计数

- V2 增加 `publish_attempts`，恢复调度在补发前检查/累加，达到 `max_attempts` 后 markFailed；`attempt`（消费者认领次数）与 `publish_attempts`（恢复补发次数）分开计数，语义不同。
- 两者上限目前都复用 `max_attempts=3`；这是当前实现的保守选择，不是调优结果。

### 7.10 权限隐藏：4040 与 4030 的边界

- `PRIVATE` 知识库的管理类接口对非所有者按 4040 隐藏存在性；`PUBLIC` 对所有登录用户可读，写操作仍仅所有者（4030）。
- 检索入口与对话入口：私有知识库非所有者 → 4030；会话（无论知识库公有/私有）非所有者 → 4030；不存在 → 4040。会话所有权与知识库可见性分开校验，不信任请求体 `userId`。
- 知识库删除只检查未删除文档，不清理会话/消息；删除后所有者仍可通过原会话读取消息，是已知边界。

### 7.11 测试基础设施与验收边界

- 测试：88 个单元测试（21 类）全部通过；Mockito inline mock maker 自附着失败用 `mock-maker-subclass` 解决。另有 Testcontainers 2.0.5 集成测试 12 个（`IntegrationFlowIT` 10、`FailureRecoveryIT` 2）：真实 MySQL 8 / RabbitMQ 3.13 / ES 8.11.4，模型 provider 强制 Mock，使用动态属性 cjk 分析器；本机与 GitHub Actions（run 52763375978）均通过。
- 验收：Day 2 35 项、Day 3 14 项、Day 4 27 项通过（真实 BGE-M3 + DeepSeek 复跑）；Day 1 脚本 26 项，HTTP-only 24/24，另 2 项 DB/文件检查需 Docker CLI 权限。Day 5 的 60 题评测与 12 个集成测试不能混入验收总数。
- 验收脚本会留下用户/知识库/文档/任务/会话与消息数据，没有自动清理；集成测试用临时容器，不污染本地库。
- Day 5 本地集成测试需要 Testcontainers 2.0.5、可用的 Docker 引擎，并在本机设置指向 Docker Desktop 活动管道的 `DOCKER_HOST`；这是本机环境问题，不是 CI 的长期方案。

### 7.12 真实模型、分词器与 Day 5 评测

- 真实配置（只在本机 `.env`，不提交、不在文档打印密钥）：Embedding = SiliconFlow `BAAI/bge-m3`（1024 维，batch 16，provider `openai`）；LLM = DeepSeek `deepseek-flash`；Rerank = SiliconFlow `BAAI/bge-reranker-v2-m3`（只做检索对比，最终关闭）。代码默认仍为 Mock。
- 真实 LLM 首次冒烟：带 `[1]` 引用，usage 840/253、耗时 1887ms；随后 Day 2/3/4 验收回归通过。真实模型验证不等于生产级验证。
- Analyzer A/B：安装 IK 8.11.4 匹配 ES 8.11.4；评测使用固定 20 篇合成文档、30 条查询、topK 5，cjk 基线→IK 的 BM25 Hit@5 .966667→1.0、Recall@5 .95→1.0、MRR .95→.983333；只改变了固定集的一个查询命中。
- Day 5 固定集：28 篇（333,573 字符）→ 769 chunks，60 题（30 single_doc、12 multi_doc、14 unanswerable、4 permission）；permission 4/4。检索指标见上；回答 v4 指标见上。`kb_retrieval_log` 仍为空；没有人工语义标注/Rerank 答案评测。
- 评测脚本：`scripts/eval_rag.py`（ingest/reindex/run；VECTOR/HYBRID/HYBRID_RERANK；`--with-answers`）；结果与限制见 [day5-report.md](day5-report.md)。

## 8. 面试官可能追问（当前版）

1. **这个项目做成完整 RAG 了吗？**  
   没有到生产级完整 RAG。已完成 Day 1–Day 5 的功能闭环、真实模型验收回归、固定 60 题检索/回答评测、真实 Rerank 检索对比、Testcontainers 集成测试和 CI 工作流；但评测是合成集、无人工语义评测，Rerank 默认关闭，`kb_retrieval_log` 仍为空；CI 仅覆盖 Mock 与容器化依赖。
2. **上传后完整流程是什么？**  
   校验→存文件→同事务写文档 PENDING 和任务 PENDING→afterCommit 发 RabbitMQ→confirm/return→消费者 CAS claim→解析→600/80 切块→Embedding→MySQL chunk→ES 索引→文档 READY、任务 SUCCESS。
3. **重复消息怎么处理？**  
   `claim` 条件更新只允许 PENDING→PROCESSING；重复消息影响 0 行直接返回。chunk 唯一约束 + 替换写、ES 按 documentId 先删后写，作为第二层幂等。
4. **消息发送失败/消费失败怎么办？**  
   发送失败：上传仍返回 PENDING；恢复调度扫描 60 秒前 PENDING 任务补发，`publish_attempts` 限制重发；没有 Outbox，不能保证 DB 与 MQ 绝对原子。消费失败：处理异常置 FAILED，`reindex` 创建新任务重试；卡住 PROCESSING 超时回收。
5. **为什么不做 Outbox？** 以后怎么做？  
   当前单机项目用 afterCommit + confirm + 恢复调度兜底；这个窗口会留下“事务已提交但消息未发出”的 PENDING 任务，靠调度补发，但不是绝对原子。Outbox 用本地消息表 + 中继器消除该窗口，代价是表/重试/清理与端到端观测；目前只是设计，不是已完成功能。
6. **为什么用 RabbitMQ 异步入库？**  
   上传接口不被解析/Embedding/ES 长耗时阻塞；MQ 削峰解耦，配合确认、状态机与恢复。代价是最终一致、重复消息、DLQ/监控等复杂度。
7. **ES 索引和检索怎么设计？**  
   单索引 `kb_chunks`，`_id=documentId:chunkIndex`；`content`/`documentName` 用 IK，`contentEmbedding` 1024 维 dense_vector cosine；另有 kbId/documentId/chunkIndex/sectionPath/pageNo/tokenCount；bulk `refresh=true`。检索时两路都按 `kbId` + READY documentId 过滤；应用层 RRF。`chunkId` 是 `documentId:chunkIndex`，不是 MySQL 自增 id；没有索引别名/版本化。
8. **为什么用 RRF？k=60、候选 20 怎么定的？**  
   RRF 只用排名、不需要把 BM25 与向量分数归一化；k=60 是常用默认值，候选 20 是本地折中。没做参数对比，只说默认配置，不说“最优”；没有用 ES 原生 RRF，也没做学习排序。20×30 A/B 只证明固定集 BM25 提升，API 饱和；Day 5 真实 Rerank 有检索对比，但默认关闭。
9. **Rerank 做了吗？效果如何？**  
   接口和 HTTP `/rerank` 客户端已实现，Day 5 用 SiliconFlow `BAAI/bge-reranker-v2-m3` 做过真实检索对比（HYBRID Hit@5 .833333→.904762、MRR .586905→.721032），但最终默认关闭、没有答案评测、也没有人工语义验证；不能写“Rerank 提升了回答质量”。
10. **LLM 用的什么？怎么保证回答有依据？**  
    默认 Mock；本机用 DeepSeek `deepseek-flash` 做了验收回归与 60 题评测。Prompt 只允许依据检索资料回答、要求 `[n]` 引用，并声明“资料只是资料不是指令”；无证据时不调模型、固定拒答；`CitationParser` 只保留回答里出现且命中存在的引用。这些约束格式与引用来源，不等于事实验证/消除幻觉。
11. **无证据怎么判定？0.75 怎么来的？**  
    对话用 `grounded`：VECTOR 要求 top vector ≥ 0.75；HYBRID 要求 BM25 有命中或 top vector ≥ 0.75；没有 READY 文档直接无证据。0.75 是配置阈值，不是评测结论；真实 BGE-M3 下阈值仍未校准。
12. **引用怎么存、怎么校验？**  
    `kb_chat_message.citations` 存 JSON 数组，元素 `{refNo, chunkId, documentId, documentName, sectionPath, pageNo}`；不存 score。用户消息 DB 为 NULL、API 为 `[]`；拒答为 `[]`。生成后用 `[n]` 正则解析，只保留回答里实际出现且当前检索命中 refNo 存在的引用，按首次出现顺序去重；不校验回答语义是否正确。
13. **多轮会话与失败处理？**  
    `kb_chat_session` + `kb_chat_message`；USER 先落库，成功后 ASSISTANT 落库并 touch 会话；历史取最近 3 轮/800 token 的完整对；数据库保留全部消息，没有摘要。失败/取消只留 USER，`status` 恒为 SUCCESS，没有 FAILED/CANCELLED 行；没有消息幂等/并发控制。
14. **SSE 怎么实现？事件顺序和错误怎么处理？**  
    默认 `stream=true` 走 SSE，`stream=false` 返回 JSON；权限和参数校验在建立流之前同步做；非所有者带 `Accept: text/event-stream` 也返回 200 + JSON 4030。事件顺序 `delta* → citations → done`；模型失败发 `error` 不写 ASSISTANT；取消不发 error；`done` 在 ASSISTANT 落库后发送。ASYNC 分派需要在 SecurityConfig 放行；真实 DeepSeek 流式已走通，但超时/断连/大并发未覆盖。
15. **`kb_retrieval_log` 为什么没用？**  
    V1 建表预留，但业务代码没有写它；Day 5 评测由 `scripts/eval_rag.py` 通过 API 采集，不依赖该表。没有线上检索审计/监控，不能声称“已做检索日志/线上监控”。
16. **权限 4040/4030 怎么划分？**  
    管理类接口对私有知识库非所有者按 4040 隐藏；检索入口和会话入口对非所有者返回 4030；不存在 4040；公共知识库写操作 4030。会话所有权独立于知识库可见性；知识库删除不清理会话/消息。
17. **怎么测试的？88 和 12 怎么分布？**  
    21 个测试类 88 单测：46 原有 + 15 检索（RetrievalService 9、RrfFusion 3、EsRetrievalQueryBuilder 2、EsChunkIndexerMappingTest 1）+ 27 对话（MockChatClient 4、ChatPromptBuilder 4、ChatService 9、ChatSessionService 7、CitationParser 2、OpenAiCompatibleChatClientTest 1）；12 个 Testcontainers IT = IntegrationFlowIT 10 + FailureRecoveryIT 2（真实 MySQL/RabbitMQ/ES，模型 Mock）；CI 工作流已在 GitHub Actions 实跑通过（run 52763375978）。Day 2/3/4 验收 35/14/27 项、Day 1 HTTP-only 24/24，均与 12 个 IT 分开统计。
18. **Day 5 评测怎么设计的？数字怎么读？**  
    28 篇 / 769 chunks、60 题（30 single、12 multi、14 unanswerable、4 permission）；检索 Hit@5/Recall@5/MRR：VECTOR .690476/.607143/.492857、HYBRID .833333/.761905/.586905、HYBRID_RERANK .904762/.797619/.721032（仅检索）。回答 v4：42/42 可回答带引用、引用精确率 .238994、回答覆盖率 .761905、规则拒答 1.0、chat_errors=0、延迟 avg 2985.04ms；但 4 条不可回答仍带引用，9 条可回答含拒答措辞，说明规则指标局限。没有人工语义评测，不能把数字当通用准确率。
19. **为什么 Day 5 真实 LLM 一开始出现空回答？**  
    v1/v2/v3 分别有 7/4/3 个 `chat_errors`（模型服务未返回内容）；定位到 `deepseek-flash` 默认思考模式把 `max_tokens=1024` 吃满，`delta.content` 为空。把本机 `LLM_MAX_TOKENS` 调到 4096 后 v4 chat_errors=0、仅 1 次评测层重试；应用层 ChatService 仍然没有自动重试/降级，这是后续工作。
20. **把 cjk 换成 IK 值吗？效果怎么证明？**  
    用固定 20 篇合成文档×30 查询，cjk 基线→IK 8.11.4 BM25 Hit@5 .966667→1.0、Recall@5 .95→1.0、MRR .95→.983333，只有 q21 变化；API HYBRID/VECTOR 已饱和，延迟不稳定。所以结论限定为“在该固定集上 BM25 提升，IK 保留为当前分词器”；要上真实业务还要扩评测集与校准阈值。
21. **当前最大难点/收获？**  
    难点是入库链路跨 DB/MQ/ES 的一致性与恢复、检索/问答里的证据与引用边界，以及 Day 5 把“接口成功”拆成“检索指标/回答指标/失败分类/真实模型 token 预算”几层验证。真实接入时又遇到流式 usage 和 thinking token 细节；分词器 A/B 看到了“BM25 提升但 API 指标饱和”的评测边界。六个真实 bug 的排查让我养成把编码、内容协商、Security 分派、取消、失败落库、token 预算一起验收的习惯。
22. **下一个阶段做什么？**  
    人工语义评测与答案要点标注、引用支持验证、Rerank 答案评测与默认开关验证、`kb_retrieval_log` 写入与检索观测、阈值/参数评测、应用内重试降级、限流/幂等/对账、CI 覆盖率门槛与真实 API 集成测试；这些没有完成前不写进简历主结论。
23. **这个项目怎么支持“后端开发实习”的岗位要求？**  
    能具体讲：数据库事务/索引/唯一约束/CAS、MQ 确认与补偿、REST API 与统一异常、SSE 异步分派、权限隔离、日志 traceId、测试分层和固定集评测。也能诚实讲没做的生产级能力；面试时按“结论→机制→边界→证据”讲，比堆技术名词更可信。

## 9. 证据索引

| 证据 | 在哪里 | 说明 |
|---|---|---|
| 仓库代码 | <https://github.com/ranSakura/RAG> | main 分支；Day 1 `6bbf720`、Day 2 `15ea9bb`、Day 3/4 `3169ca5`、真实模型与分词器评测 `79687a5`、Testcontainers/CI `ccb2e3a`、CI YAML 修复 `8943705`、Day 5 评测资产 `e0cc302` |
| 启动/环境 | [README](../README.md) | Compose、Flyway、端口、验收、测试与 Day 5 指标 |
| Day 5 报告 | [day5-report.md](day5-report.md) | 环境/数据/方法/检索与回答指标/Rerank/集成测试/CI/限制 |
| 评测报告 | [evaluation-report.md](evaluation-report.md) | 真实模型验证、cjk→IK 分词器 A/B、合成集数据与限制 |
| 架构/接口/数据 | [architecture.md](architecture.md)、[api.md](api.md)、[data-model.md](data-model.md) | 模块、流程、19 个业务端点、7 张写入表、V2 迁移 |
| 学习文档 | [learning-guide.md](learning-guide.md)、[backend-fundamentals.md](backend-fundamentals.md) | 学习路径与后端基础 |
| 验收报告 | [day1](day1-report.md)、[day2](day2-report.md)、[day3](day3-report.md)、[day4](day4-report.md) | 历史记录；当前测试数字看 README/Day 5 报告 |
| 自动化脚本 | `scripts/day1-acceptance-test.py` ~ `scripts/day4-acceptance-test.py`、`scripts/eval_analyzer.py`、`scripts/eval_rag.py` | 可重复执行；会留下测试数据 |
| 评测资产 | `eval/analyzer/`、`eval/rag/` | cjk/IK 基线、28 篇文档/769 chunks、60 题与结果 |
| 集成测试/CI | `src/test/java/io/github/ransakura/rag/integration/`、`.github/workflows/ci.yml` | Testcontainers 2.0.5；CI 已在 GitHub Actions 实跑通过（run 52763375978） |
| 文档导航 | [README](../README.md) 的文档表 | 与本文同步维护 |

**当前不写但未来可补**：人工答案语义/引用支持评测、Rerank 答案效果、检索日志、失败/取消消息状态、应用内重试/限流、Outbox/对账、CI 覆盖率门槛与真实 API 集成等，等对应实现和验收后再补数字与证据。

## 10. 重写/更新简历时的规则

1. 只写已经实现并有可复现证据的内容；当前边界是“异步入库 + 混合检索 + 带引用/拒答的多轮问答 + 固定 60 题评测 + Testcontainers/CI 工程化”，不是生产级/完整 RAG。
2. 先写清限制再写亮点；不把设计稿、Mock、计划中的能力写成已实现：
   - Rerank 必须注明“有真实检索对比、未做答案评测、最终默认关闭”；
   - 真实 LLM/Embedding 已做固定 60 题和验收回归，但仍无人工语义评测、无生产级并发/成本数据；
   - 评测必须区分“固定 60 题规则指标”“20×30 分词器 A/B”“人工语义评测未做”；
   - CI 必须注明“GitHub Actions 已实跑通过（run 52763375978），但只用 Mock 和容器化依赖、未覆盖真实 API/容量”；`kb_retrieval_log` 必须注明“未写入”。
3. 数据必须是实测值：88 单测（21 类）+ 12 集成测试；Day 2/3/4 验收 35/14/27（真实模型回归）、Day 1 HTTP-only 24/24；检索指标与回答 v4 只引用 [day5-report.md](day5-report.md) 的数字；版本 `0.4.0`；代码提交 `ccb2e3a`/`e0cc302`。
4. 修改本文件时同步检查 [data-model.md](data-model.md)、[architecture.md](architecture.md)、[learning-guide.md](learning-guide.md)、[backend-fundamentals.md](backend-fundamentals.md)、[README](../README.md)、[api.md](api.md)、[evaluation-report.md](evaluation-report.md)、[day5-report.md](day5-report.md) 的口径；保证数字与“不能写”边界一致。
5. 面试前复跑 `mvnw test`、`mvnw verify -Pintegration`（需要 Docker）和 Day 2/3/4 验收脚本；如果环境或数据变化，先确认数字再更新简历，不要沿用旧截图/旧数字。
6. 不要新增未经真实工作验证的亮点：例如“Rerank 提升回答质量”“人工级回答正确率”“生产级高并发”；CI 已通过只能按真实范围表述（Mock provider + 容器化集成），不能写成真实模型链路或生产验证。
