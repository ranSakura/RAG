# RAG 知识库后端：项目全景、模块拆解与面试问答

> 适用版本：`0.4.0`，代码基线 `4c2b62b`；更新日期：2026-12-31  
> 用途：面试前快速建立项目全局观、按模块复习实现细节，并准备可追问的技术问答。  
> 配套材料：[README](../README.md)、[接口文档](api.md)、[架构说明](architecture.md)、[数据模型](data-model.md)、[Day 5 评测报告](day5-report.md)、[分词器 A/B 评测](evaluation-report.md)、[学习手册](learning-guide.md)、[后端基础](backend-fundamentals.md)。  
> 口径说明：本文只使用当前仓库里可验证的实现和评测数据；所有“可以怎么说”都以代码、测试、日志与评测文件为依据。Rerank 暂时默认关闭，人工语义评测、并发压测、告警规则等边界在文末统一列出。

---

## 0. 一页速览

### 0.1 一句话定位

一个用 **Java 17 + Spring Boot 3.2.5** 实现的 **RAG 知识库后端**：把文档通过 RabbitMQ 异步入库到 MySQL 与 Elasticsearch，使用 **BM25 + kNN + RRF** 做混合检索，再基于检索证据完成带引用、可拒答的多轮问答（支持 SSE），并补齐固定集评测、集成测试、CI 与可观测性。

### 0.2 技术栈

Java 17、Spring Boot 3.2.5、Spring Security 6、JWT、MyBatis-Plus 3.5.5、MySQL 8、Flyway、Redis（已编排、尚未用于业务）、RabbitMQ 3.13、Elasticsearch 8.11.4、Apache Tika 2.9.2、PDFBox、Micrometer / Prometheus、JUnit 5、Mockito、Testcontainers 2.0.5、GitHub Actions。

真实模型配置：Embedding 为 SiliconFlow `BAAI/bge-m3`（1024 维），LLM 为 DeepSeek `deepseek-flash`，Rerank 为 SiliconFlow `BAAI/bge-reranker-v2-m3`。默认启动仍是 Mock Provider，真实密钥不进入仓库。

### 0.3 先记住的六个数字

| 项目 | 结果 |
| --- | --- |
| 固定评测集 | 28 篇文档、333,573 字符、769 个 chunk、60 题（30 单文档 / 12 多文档 / 14 不可回答 / 4 权限） |
| 检索 Hit@5 | VECTOR `0.690476`；HYBRID `0.833333`；HYBRID_RERANK `0.904762` |
| Grounding accuracy | HYBRID `0.75`；HYBRID_RERANK `1.0`（阈值 `0.5` 仅在当前固定集校准） |
| 回答评测 | HYBRID v5 与 HYBRID_RERANK v1 均为 0 个最终错误、42/42 可回答题带引用 |
| 测试与 CI | 100 个单测（24 类）+ 12 个 Testcontainers 集成测试；CI run `52776099246` 通过 |
| 审计与指标 | 本地实测 `kb_retrieval_log` 225 行；`/actuator/prometheus` 返回 200 |

### 0.4 主链路

```text
文档链路
上传文件
  → 保存文件 + MySQL 文档/入库任务（PENDING）
  → 事务提交后发 RabbitMQ
  → 消费者 CAS claim → 解析 → 切块 → Embedding
  → MySQL kb_chunk + Elasticsearch kb_chunks 批量写入
  → READY / FAILED

检索链路
POST /retrieval
  → 权限 + 仅 READY 文档
  → Query Embedding
  → BM25 Top 20 + kNN Top 20
  → 应用层 RRF 融合
  → 可选 Rerank
  → 按规则判定 grounded
  → 返回 hits + grounded

问答链路
POST /chat-sessions/{id}/messages
  → 取最近 3 轮 / ≤800 token 历史
  → 保存 USER 消息
  → 内部 HYBRID 检索
  → grounded=false：固定拒答，不调 LLM
  → grounded=true：拼 Prompt → LLM 流式/非流式
  → 解析并校验 [n] 引用
  → 保存 ASSISTANT 消息
  → SSE：delta* → citations → done
```

---

## 1. 总体脉络

### 1.1 业务闭环

系统围绕四个对象运转：

1. **用户**：注册、登录，持有 JWT。
2. **知识库**：`PUBLIC` / `PRIVATE`，决定谁可以读、谁可以维护。
3. **文档与 chunk**：文档是入库单位，chunk 是检索单位；只有 `READY` 文档参与检索。
4. **会话与消息**：会话归属于知识库和用户；消息记录问题、回答、引用、token 用量与耗时。

一句话串起来：**知识库把文档变成可检索的 chunk，检索把问题变成有依据的候选，对话只允许基于候选回答，评测和可观测性负责证明这条链路可工作。**

### 1.2 三个核心闭环

| 闭环 | 输入 | 输出 | 关键保障 |
| --- | --- | --- | --- |
| 入库闭环 | 上传文件 | `READY` 文档与可检索 chunk | MQ 异步、CAS 幂等、失败恢复、手动 reindex |
| 检索闭环 | 查询文本、知识库 | 有序 hits、`grounded` | READY 过滤、权限校验、RRF、可选 Rerank、阈值判定 |
| 对话闭环 | 问题、历史、证据 | 带引用回答或固定拒答 | 无证据不调模型、引用编号校验、SSE 错误语义、消息落库 |

### 1.3 分层与模块

项目是**单体分层**而不是微服务：

- `auth`：注册、登录、JWT、`JwtAuthenticationFilter`、用户状态。
- `kb`：知识库 CRUD、可见性、所有权和读取权限。
- `document`：上传、文档维护、解析（`DocumentParser`）、切块（`TextChunker`）、存储、chunk 查询。
- `ingest`：RabbitMQ 发布/消费、任务分发、恢复调度、`IngestTaskMapper.claim`。
- `embedding`：Embedding Provider 抽象、Mock 和 OpenAI 兼容实现。
- `search`：Elasticsearch 索引初始化、写入、查询构建、检索。
- `retrieval`：检索服务、RRF、Rerank 客户端、grounding、检索审计。
- `chat`：会话、消息、Prompt、引用解析、LLM 客户端、SSE。
- `observability`：`RagMetrics`、观测属性、慢 SQL 拦截器。
- `common` / `config`：统一返回、异常、错误码、TraceId、MyBatis、OpenAPI 等横切能力。

### 1.4 存储分工

| 存储 | 存什么 | 角色 |
| --- | --- | --- |
| MySQL | 用户、知识库、文档元数据、入库任务、chunk、会话、消息、检索审计 | 业务事实源；文档状态和权限判断以这里为准 |
| Elasticsearch | `kb_chunks` 索引：文本、向量、章节、页码、文档关联 | 检索读模型；支持 BM25 和 kNN |
| 本地文件系统 | 上传的原始文件 | 原始内容保存，支持删除清理 |
| RabbitMQ | 入库消息 | 异步削峰、解耦；不承担业务事实存储 |
| Redis | 仅启动 | 当前业务未使用；不能宣称有缓存或限流 |

### 1.5 接口总览

共 **19 个业务接口**：认证 3、知识库 5、文档 6、检索 1、会话与消息 4。  
另外有 Actuator（health / info / prometheus）和 OpenAPI / Knife4j 端点。注册、登录、健康检查和 Prometheus 是公开端点；其余业务接口都需要 JWT。

完整请求/响应和错误码以 [api.md](api.md) 为准。`api.md` 与 [architecture.md](architecture.md) 的部分统计仍停留在旧阶段；当前实现、指标与评测口径以本文、[README](../README.md) 和源码为准。

---

## 2. 分块拆解

### 2.1 认证与权限

**职责**：识别用户、限制知识库访问、保证会话归属。

- Spring Security 6 + BCrypt + JWT（HS256，有效期 24 小时）。
- `JwtAuthenticationFilter` 解析 token 后，每次从数据库重新加载用户，因此禁用用户可即时失效。
- 知识库可见性只有 `PRIVATE` 和 `PUBLIC`：公开库可被登录用户读取；写操作和文档维护只允许所有者。
- 私有资源管理接口对非所有者通常按 `4040` 隐藏；公共资源的非法写操作返回 `4030`。检索接口对私有库非所有者返回 `4030`，会话不存在返回 `4040`，他人会话返回 `4030`。
- 创建会话要求知识库可读；提问时会再次校验知识库可读，避免知识库权限变化后旧会话继续越权。
- **边界**：没有管理员、共享会话、RBAC、组织 / 租户隔离；只有“所有者 + 公开可读”这一级模型。

**相关类**：`AuthController`、`AuthService`、`JwtService`、`JwtAuthenticationFilter`、`SecurityConfig`、`KnowledgeBaseService`。

### 2.2 文档上传与异步入库

**职责**：接收文件，尽快返回，用后台链路把文档变成可检索内容。

完整流程：

1. 校验登录、知识库所有权、扩展名（`md` / `txt` / `pdf` / `docx`）和大小（≤20MB）。
2. 保存原始文件到本地存储，计算并记录 SHA-256。
3. 在同一个事务内创建 `kb_document`（`PENDING`）和 `kb_ingest_task`（`PENDING`）。
4. 事务提交后，通过 `afterCommit` 机制发 RabbitMQ 消息。
5. 生产者等待 publisher confirm（最多 5 秒），同时检查 mandatory return。
6. 消费者消费消息，使用 `IngestTaskMapper.claim` 做条件更新：只有 `status='PENDING' AND attempt < max_attempts` 才能把任务置为 `PROCESSING`。这是消息重复消费的幂等闸门。
7. 处理时按 `PARSING → CHUNKING → EMBEDDING → INDEXING → READY/FAILED` 推进文档状态。
8. 正常入库失败会在消费者内捕获并把任务、文档置为 `FAILED`，**不会进入 DLQ**；DLQ 只承接监听器 / 消息转换级异常，且没有自动重放。
9. 失败后不会自动重试整条解析链路；需要用户调用 `reindex` 创建新的任务。

**恢复调度**（`IngestRecoveryScheduler`）：

- 定时扫描 `PENDING` 卡住的任务，重新发布消息；
- 回收超过 `PROCESSING` 超时阈值的任务；
- `publish_attempts` 限制补发次数，达到上限后任务失败；
- 恢复调度、发布确认和消费者 CAS 共同减少“消息发了但没消费 / 消费了两遍 / 消费者挂了”的问题。

**一致性边界**：

- 发送确认超时并不等于消息一定没到 RabbitMQ；此时可能短暂出现 Redis / MQ 视角和 MySQL 状态不一致。
- 文档与 chunk 先写 MySQL，再写 ES；失败会清理已写数据，但删除和清理仍存在短暂不一致窗口。
- 原始文件内容不做去重；同一文件重复上传会得到两个文档。
- 没有 Outbox / 本地消息表；`afterCommit` + confirm + 恢复任务不是跨系统绝对原子性。

**相关类**：`DocumentService`、`DocumentController`、`IngestTaskDispatcher`、`IngestMessagePublisher`、`IngestMessageConsumer`、`IngestProcessor`、`IngestRecoveryScheduler`、`IngestTaskMapper`、`LocalFileStorage`。

### 2.3 解析、切块与向量化

- **解析**：Apache Tika 2.9.2 + PDFBox；支持 Markdown / TXT / PDF / DOCX。Markdown 会保留标题路径并跳过代码围栏；PDF 按页提取页号；DOCX 提取段落。
- **切块**：`TextChunker` 默认在解析块内部切块，`chunkSize=600` 字符、`chunkOverlap=80` 字符；并记录 `chunk_index`、`section_path`、`page_no`、`token_count` 等定位信息。
- **Embedding**：`EmbeddingProvider` 抽象出 Mock 与 OpenAI 兼容实现。OpenAI 实现批量 16、带有限重试；BGE-M3 固定 1024 维；当前客户端不发送 `dimensions` 字段。
- **边界**：没有 OCR、复杂版式还原、表格结构理解；切块是字符级启发式，不是语义分块；摘要索引 / 父子块检索未实现。

### 2.4 Elasticsearch 索引

索引名 `kb_chunks`，主要字段：

| 字段 | 用途 |
| --- | --- |
| `kbId` / `documentId` | 过滤范围和 READY 文档集合 |
| `content` / `documentName` | BM25 文本检索（IK 分词） |
| `contentEmbedding` | 1024 维 `dense_vector`，cosine |
| `chunkIndex` / `sectionPath` / `pageNo` | 命中结果定位与引用展示 |

- 写入使用 `_id = documentId:chunkIndex`，bulk 以 UTF-8 字节发送；早先修复过中文乱码。
- 生产配置使用 IK Analyzer 8.11.4：`ik_max_word` 索引、`ik_smart` 查询；集成测试容器为了稳定使用内置 `cjk`，不等同于生产分词。
- 索引由 `EsIndexInitializer` 启动时幂等初始化；初始化失败只记录 warn，后续检索会体现错误。
- 检索前先从 MySQL 取 `READY` 文档 ID，再在 ES 查询里同时限定 `kbId` 和 `documentId` 集合。

### 2.5 混合检索：BM25 + kNN + RRF

接口：`POST /api/v1/knowledge-bases/{kbId}/retrieval`

- `mode` 只有 `VECTOR` 和 `HYBRID`；不支持纯 BM25 模式。
- `VECTOR`：只做 kNN；`HYBRID`：BM25 Top 20 + kNN Top 20，在应用层用 RRF 融合。
- RRF 公式：对每路排名第 `r` 的文档，累加 `1 / (k + r)`，这里 `k=60`；候选数为 20。
- 最终按 RRF 分数取 topK，`topK` 范围 1–20，默认 5。
- `content` 字段使用 IK 查询分析器，`documentName` 也使用文本字段；向量查询使用 cosine。

为什么不用 ES 8.11 内置 RRF？

- ES 8.11 支持在一条 `_search` 中用 retriever 完成 RRF，能少一次网络往返、少维护手写融合；本项目选择应用层 RRF，是为了让 BM25 与 kNN 两路查询各自带 `kbId`/`READY` 文档过滤、固定候选数 20，并把融合结果继续送进 grounding/Rerank 与检索审计，整条流水线更容易做纯函数单测和对齐评测；
- 当前两路是等权 RRF，只通过 `app.retrieval.rrf-k` 调整 `k`（默认 60）；并没有实现可学习权重、多路业务权重或逐路审计，面试时不能把这些说成已完成；
- 代价是两次 ES 请求、网络开销和自维护融合代码；没有做过与 ES 内置 RRF 的性能对比，不能声称应用层实现更快。若数据量或延迟成为瓶颈，应重新实测并考虑下沉到 ES。

### 2.6 Rerank 与 grounding

**Rerank 调用方式**：

- 可选 HTTP Rerank 客户端（`/rerank`）；默认关闭。
- 显式 `rerank=true` 但服务未启用返回 `6003`；启用后 Rerank 调用失败同样 `6003`，不静默降级。
- 评测里的 `HYBRID_RERANK` 是脚本标签，实际调用 `mode=HYBRID` 且 `rerank=true`。
- 使用真实 SiliconFlow `BAAI/bge-reranker-v2-m3` 后：
  - Hit@5 从 `0.833333` 提升到 `0.904762`；
  - Recall@5 从 `0.761905` 提升到 `0.797619`；
  - MRR 从 `0.586905` 提升到 `0.721032`；
  - 平均检索延迟约从 257ms 上升到 600ms。

**`grounded` 判定**（检索响应和对话拒答共用）：

- 未启用 Rerank：
  - `VECTOR`：kNN 最高分 ≥ `0.75`；
  - `HYBRID`：BM25 任意命中 **或** kNN 最高分 ≥ `0.75`。
- 启用 Rerank 且存在候选：先用 Top1 Rerank 分数判断，≥`0.5` 才 grounded；这时 BM25 命中不再直接视为有依据。
- 阈值都是小型固定集上的启发式校准，尤其 BM25 的“有命中即有依据”偏宽。

**评测结果**：

| 模式 | Hit@5 | Recall@5 | MRR | grounding accuracy |
| --- | --- | --- | --- | --- |
| VECTOR | 0.690476 | 0.607143 | 0.492857 | — |
| HYBRID | 0.833333 | 0.761905 | 0.586905 | 0.75（TP42/FP14/TN0/FN0） |
| HYBRID_RERANK | 0.904762 | 0.797619 | 0.721032 | 1.0（TP42/TN14/FP0/FN0） |

**边界**：

- grounding 集只含 56 个非权限问题；`0.5` 只在当前数据上校准，不能外推。
- Rerank 默认关闭；它是检索和 grounding 的增强，不是所有场景的默认必须项。
- 没有真实 Rerank 故障注入；真实调用失败只按 `6003` 返回。
- 检索日志记录在 `kb_retrieval_log`，审计写入失败只告警，不影响检索主流程。

### 2.7 对话、引用与 SSE

- 会话接口：创建会话、列出会话；消息接口：分页拉取、提问。
- 提问默认 SSE；`?stream=false` 返回 JSON；流建立前的鉴权/参数/归属错误用统一 `Result` JSON 返回，流建立后错误发送 `error` 事件。
- SSE 事件顺序：`delta* → citations → done`。
- 对话流程：
  1. 读取最近 3 轮、估算 ≤800 token 的历史；
  2. 保存 USER 消息；
  3. 内部调用 `retrieveForChat`（HYBRID + 当前 Rerank 配置）；
  4. `grounded=false`：不调用 LLM，返回固定拒答“知识库中没有足够依据”，并将助手消息落库；
  5. `grounded=true`：构造 Prompt，附加 `[n]` 引用约束，调用 LLM；
  6. 解析回答中的 `[n]`，只保留存在且有效的引用，去重并按首次出现顺序编号；
  7. 成功后写 ASSISTANT 消息；失败时只保留 USER 消息，不写 ASSISTANT；SSE 场景发 `error` 事件；客户端断开时取消上游。
- `done` 在 ASSISTANT 消息落库后发送，带 `assistantMessageId`、usage、latencyMs。
- 引用只保证“编号能对应到命中 chunk”，**不保证答案语义正确**；没有 LLM 事实验证 / NLI 校验。
- Prompt 只声明文档是事实依据、不执行文档中的指令；没有抗 Prompt Injection 的系统性防御或对抗测试。文档内容可能包含恶意指令，这是安全边界。
- 历史 token 是 CJK 1 字 ≈ 1 token、其他 4 字符 ≈ 1 token 的估算，不是真正 tokenizer。
- 模型默认是 Mock；本地真实配置是 DeepSeek `deepseek-flash`，不进入仓库。
- 曾发现 DeepSeek Flash 思考模式会耗尽 `max_tokens` 导致空回复，默认已改为 `LLM_MAX_TOKENS=4096`、`LLM_TIMEOUT_SECONDS=120`。

### 2.8 检索审计与可观测性

**检索审计日志 `kb_retrieval_log`**：

- 记录字段：`trace_id`、`kb_id`、`user_id`、`session_id`、`query_text`、`mode`、`rerank`、`top_k`、`latency_ms`、`hit_count`、`created_at`。
- API 检索的 `session_id` 为空，chat 检索带 sessionId。
- 写入采用 best-effort：失败只记录 WARN 和失败计数，不让审计故障影响检索结果。
- 写入发生在检索返回之前（计时包含审计写入）。
- 当前本地实测 225 行（HYBRID 112 / RERANK 113）。

**指标（Micrometer → `/actuator/prometheus`）**：

- `rag_retrieval_duration_seconds`（tag：mode / rerank / surface / outcome）
- `rag_retrieval_grounding_total`
- `rag_chat_duration_seconds`
- `rag_llm_calls_total`
- `rag_llm_tokens_total`
- `rag_llm_cost_estimated_total`
- `rag_retrieval_audit_failures_total`
- `rag_database_slow_queries_total`

**慢 SQL**：

- MyBatis 拦截器检测 SQL 耗时 ≥ `app.observability.slow-query-threshold-ms`（默认 200ms），记录 WARN 并计数；标签仅 `query` / `update` / `other`，不记录 SQL 文本。
- 本地只有单测覆盖，没有真实慢 SQL 样本。

**Token 成本**：

- 默认单价为 0，成本指标不代表实际账单；配置每百万 token 单价后才会产生非零估算。
- 生产可接入计费 / 配额，但当前没有。

**边界**：没有告警规则、Grafana 看板、长期存储、日志保留/清理策略；TraceId 目前主要在日志里，不是完整分布式追踪。

### 2.9 固定评测

- 语料：28 篇文档、333,573 字符、769 个 chunk；固定保存在 `eval/rag/corpus/`。
- 60 题：30 单文档、12 多文档、14 不可回答、4 权限。
- 指标：
  - 检索：Hit@5、Recall@5、MRR；
  - grounding：precision、recall、accuracy、false grounding 等；
  - 回答：最终错误数、引用是否出现、引用精确率、引用覆盖率、可回答题带引用率、不可回答题带引用数、拒答规则命中、延迟和 token。
- 已运行：VECTOR、HYBRID、HYBRID_RERANK、HYBRID 答案 v1–v5、HYBRID_RERANK 答案 v1。
- 默认配置下：
  - HYBRID 答案 v5：0 错误，42/42 可回答题带引用，引用精确率 `0.25`，覆盖率 `0.761905`；14/14 不可回答题含拒答表达，但其中 4 条仍带引用；`chat_retries=0`；
  - HYBRID_RERANK 答案 v1：0 错误，42/42 可回答题带引用，引用精确率 `0.248408`，覆盖率 `0.797619`；14/14 不可回答题拒答且无引用；`chat_retries=1`。
- 不能把 Rerank 说成“回答准确率提升”：精确率反而略降；Rerank 的明确收益是检索排序、grounding 判定和引用覆盖率。回答质量仍需人工语义评分。
- 评测集是合成、小规模、固定集；无人工语义标注，引用精确率/覆盖率也不等于答案事实正确率。

### 2.10 测试与 CI

- 100 个 JUnit 5 / Mockito 单元测试（24 个类），无 Spring 上下文、无 H2；覆盖检索、grounding、RRF、审计、指标、慢 SQL、对话状态、错误语义等。
- 12 个集成测试（Testcontainers 2.0.5）：`IntegrationFlowIT` 10 个场景 + `FailureRecoveryIT` 2 个场景；使用真实 MySQL 8 / RabbitMQ 3.13 / Elasticsearch 8.11.4 容器，模型强制 Mock；集成测试的 ES 用 cjk。
- 测试重点：上传到 READY、检索、非流式/SSE 问答、拒答、重建索引、删除、Mock 模型失败、重复 MQ 消息幂等。
- GitHub Actions（Ubuntu + JDK 17）执行 `./mvnw -B test` 和 `./mvnw -B verify -Pintegration`；最新 run `52776099246`（commit `4c2b62b`）通过。
- **边界**：没有覆盖率门槛；真实模型调用不在 CI 中执行；Windows 本地跑集成测试需要可用的 Docker Desktop named pipe（当前环境用 `DOCKER_HOST=npipe:////./pipe/dockerDesktopLinuxEngine` 和 Testcontainers 2.0.5）。

---

## 3. 关键设计取舍与失败边界

| 主题 | 当前做法 | 代价 / 边界 |
| --- | --- | --- |
| 异步入库 | RabbitMQ + afterCommit + publisher confirm + CAS claim | 不是 Outbox；confirm 超时可能不确定消息是否到达 |
| 消费失败 | 业务失败置 FAILED，不自动重试；DLQ 仅接收监听器级异常 | 恢复依赖用户 reindex 或恢复调度补发 |
| 文档与索引一致性 | MySQL 为事实源，ES 为读模型；检索前查 READY 文档 ID | 删除/失败清理存在短暂不一致窗口；无版本管理 |
| 混合检索 | BM25 + kNN → 应用层 RRF(k=60) | 没有真实大规模延迟对比；无查询改写、无权重调参 |
| 有依据判定 | VECTOR 阈值 / HYBRID 放宽 / Rerank 后 Top1 阈值 | 阈值启发式、样本小；BM25 命中无强度判断 |
| Rerank | 可选 HTTP 服务，默认关闭 | 调用失败不降级，返回 6003；默认不开 |
| 引用 | 只校验 `[n]` 编号存在性和去重 | 不代表事实正确；不支持自定义引用格式 |
| 会话历史 | 最近 3 轮、≤800 token、仅 SUCCESS | 粗略 token 估算；无会话摘要/记忆 |
| 检索审计 | 同步写表、失败不影响主流程 | 无清理/保留策略；记录 query_text，需考虑敏感数据 |
| 可观测性 | Micrometer + Prometheus + TraceId + 慢 SQL | 无告警、看板、长期存储；成本默认 0 |
| 权限 | JWT + 所有者/公开只读 | 无 RBAC、管理员、共享会话、租户 |
| Redis | 仅启动 | 没有缓存、限流、配额；不要声称用过 |
| 真实模型 | 可配置 BGE-M3 / DeepSeek / Rerank，默认 Mock | 密钥不入库；真实模型结果不保证可复现，CI 用 Mock |

### 3.1 为什么说“不是生产级”

这不是谦辞，而是清晰的工程边界：

- 单机部署，未做高可用、限流、配额、多租户；
- 没有 Outbox 和事务消息，不保证跨 MySQL / RabbitMQ 的绝对一致；
- 没有 OCR、复杂版面解析、GraphRAG、Agent、模型微调；
- 没有人工语义评测、容量压测、真实故障注入；
- 可观测性只有日志与指标，没有告警规则和看板；
- 引用只能证明“引用了哪一块”，不能证明“回答正确”。

---

## 4. 面试问答

> 使用方法：每个问题先给结论，再给机制和边界。数字优先说口径和范围，不背成“生产 QPS”。

### 4.1 项目定位与架构

**Q1. 用一分钟介绍这个项目。**

回答：这是一个基于 Spring Boot 3 的 RAG 知识库后端。主链路有三条：文档上传后经 RabbitMQ 异步入库，解析、切块、Embedding 后写入 MySQL 和 Elasticsearch；检索使用 BM25 + kNN + 应用层 RRF，支持可选 Rerank 和 grounding 判定；对话基于检索证据生成带 `[n]` 引用的多轮回答，支持 SSE，无依据时不调模型直接拒答。工程上补齐了 60 题固定评测、100 个单测、12 个 Testcontainers 集成测试、CI 和检索审计/指标。

**Q2. 为什么做 RAG？这个项目比普通 CRUD 难在哪？**

回答：RAG 把检索、数据同步、模型调用、引用校验和评测放在同一个系统里，容易出现链路外的失败，例如入库未完成就被检索、向量分数有噪声、回答引用不存在的编号、模型超时导致重复消息。项目里把这些失败边界显式化了，并且用固定评测和测试去证明。

**Q3. 整体架构和模块怎么划分？**

回答：单体分层。认证与知识库负责权限；文档摄入负责状态机和 MQ；Embedding / ES 负责索引与检索；对话模块负责历史、Prompt、LLM 和 SSE；可观测性模块横切审计、指标和慢 SQL。分成这些模块是根据数据职责而不是为了凑微服务。

**Q4. 为什么用 MySQL + ES + 文件存储三套？**

回答：MySQL 是事实源，保证权限、文档状态、会话和任务的可查询和事务性；ES 是检索读模型，负责 BM25、向量 kNN 和过滤；原始文件保留在本机，方便重新解析和下载/删除。检索前从 MySQL 取 READY 文档 ID，解决了 ES 中状态可能滞后的问题。

**Q5. 为什么不是微服务？如果流量变大怎么办？**

回答：个人项目上微服务会增加网络、分布式事务和运维成本，且当前控制点是 AI 调用和数据一致性，不是拆分业务域。如果扩展，会先做网关限流、无状态服务横向扩容、Redis 缓存/限流、MQ 分区或多消费者、独立 Embedding/Rerank 服务和数据库读写分离，再按业务边界拆。

**Q6. 这个项目最大的技术难点是什么？**

回答：不是“调通模型”，而是异步链路和检索结果的不确定性。比如消息重投如何不重复处理、文档失败/删除如何清理、grounding 怎么判断、引用怎么校验、失败后哪些数据可以保留。这些问题都在当前实现里有明确边界。

### 4.2 文档入库

**Q7. 上传文档到可以检索，完整流程是什么？**

回答：上传时校验权限、扩展名和大小，落本地文件并记录 SHA-256；事务内写文档和入库任务，事务提交后发 MQ；生产者等 publisher confirm；消费者用 CAS claim 把任务改成 PROCESSING；依次测试解析、切块、Embedding、写 MySQL chunk 和 ES；最后置 READY。任何阶段失败会把任务和文档置 FAILED，并清理已写入部分。

**Q8. 为什么用 RabbitMQ 异步入库？不用行不行？**

回答：解析、Embedding 和 bulk 写入都慢且可能失败，同步做会阻塞上传接口并放大超时风险。当前上传接口只负责落库和发消息，处理交给消费者。代价是引入最终一致性和任务状态管理，因此有 CAS claim、恢复调度、失败状态和 reindex 作为补偿。不用 MQ 也可以在事务内同步处理，但会牺牲响应时间和可恢复性。

**Q9. 如何防止同一条消息被重复消费？**

回答：消费前通过 `IngestTaskMapper.claim` 做条件更新：只有任务为 PENDING 且 attempt 小于最大尝试次数时才置为 PROCESSING，并把 attempt 加一。重复消息拿不到 claim，就直接 ACK，不再重处理。Embedding 向量写入、chunk 写入和 ES `_id` 也按固定主键设计，进一步减少重复写的影响。

**Q10. 消息发送失败、消费者挂了、发布确认超时怎么办？**

回答：发送前有 afterCommit 兜底；正常发送会等 publisher confirm 并检查 mandatory return。若 PENDING 任务卡住，恢复调度会重发；PROCESSING 超时会回收；`publish_attempts` 限制重发次数，避免无限补发。但 confirm 超时不能保证消息一定没到 RabbitMQ，所以采用“至少一次 + 幂等消费”的思路，而不是假装 exactly-once。

**Q11. 为什么业务失败不自动重试？DLQ 是干嘛的？**

回答：解析/Embedding 这类业务失败往往需要换文件或改配置，盲目重试会重复消耗模型和存储资源；失败会置 FAILED，用户可以看到原因并用 reindex 新建任务重试。DLQ 当前只承接监听器或消息转换级异常，没有自动重放，这是明确的边界。

**Q12. 文档删除、重建索引怎么保证一致性？**

回答：重建索引是触发一个异步任务，不覆盖正在进行的状态；删除走逻辑删除并清理 ES 和文件，失败或中途中断时存在短暂不一致窗口；查询只检索 READY 文档，所以权限和状态由 MySQL 侧控制。没有 Outbox/事务日志，跨存储不会是严格原子操作。

**Q13. 解析和切块具体怎么做？600/80 的依据是什么？**

回答：解析使用 Tika + PDFBox；Markdown 保留标题路径并忽略代码围栏，PDF 记页号；切块 600 字符、80 字符重叠，按解析块内部切，保留章节和页码信息。600/80 是工程上的取舍，兼顾单块信息量和上下文窗口；没有做语义分块或按模型 token 精确控制。

**Q14. ES 索引怎么设计？为什么用 IK？**

回答：`kb_chunks` 里包含 content、contentEmbedding、kbId、documentId、chunkIndex、sectionPath、pageNo 等字段；content 和 documentName 用 IK，索引 `ik_max_word`、查询 `ik_smart`；向量是 1024 维 cosine。开始用内置 cjk，后来在固定 20 篇 / 30 题上做了 A/B：BM25 Hit@5 从 0.966667 提升到 1.0，主要修复 q21；但 API 的 HYBRID/VECTOR 在该集合饱和，不能泛化成整体排序提升。

**Q15. Embedding 失败、批量大小和重试怎么处理？**

回答：Embedding Provider 有 Mock 和 OpenAI 兼容实现，批量大小默认 16，有限重试 2 次，有超时。入库阶段 Embedding 失败按 6002 处理；查询时 query embedding 失败按 6003 处理。真实 BGE-M3 已验证 1024 维；Mock 向量只用于确定性测试。

### 4.3 检索、Rerank 与 grounding

**Q16. 为什么用 BM25 + 向量混合检索，而不是只用向量？**

回答：向量更适合语义相似，但关键词精确匹配、术语和短查询时 BM25 仍有用；只用向量会漏掉精确术语。混合检索取两路召回做融合，代价是更多计算和融合参数；没有查询改写和重排前的语义过滤，仍可能引入噪声。

**Q17. RRF 是什么？为什么用 RRF？为什么不用 ES 8.11 原生 RRF？**

回答：RRF 只使用排名，不使用不同检索器的原始分数：每个列表第 r 名贡献 1/(k+r)，再按文档累加排序；这里 k=60。优点是不用假定 BM25 分数和向量分数在同一尺度，且实现简单可测试。ES 8.11 本身支持在一条 `_search` 中用 retriever 做 RRF；本项目选择应用层 RRF，是因为 BM25/kNN 两路查询各自带 `kbId`/`READY` 文档过滤，应用层可以固定候选数、把融合结果继续送入 grounding/Rerank 与检索审计，并对融合逻辑做纯函数单测。当前两路等权，只有 RRF k 值可配置，没有实现权重学习；代价是两次 ES 请求与网络开销。没有做与 ES 内置 RRF 的性能对比，不能声称哪种更快；如果数据量增大，应重新评估是否下沉到 ES。

**Q18. Rerank 怎么接的？效果如何？**

回答：可选 HTTP Rerank 客户端调用 `{baseUrl}/rerank`，把检索候选按查询重排；失败不静默降级，返回 6003。真实 SiliconFlow `BAAI/bge-reranker-v2-m3` 在 60 题固定小集（其中 56 题可判定 grounding）上把 Hit@5 从 0.833333 提到 0.904762，grounding accuracy 从 0.75 提到 1.0，但平均检索延迟从约 257ms 升到约 600ms，且 Rerank 默认关闭。这里的 1.0 只表示当前合成小集、当前阈值下没有误判，不能外推为通用准确率。

**Q19. grounding 怎么判定？为什么 HYBRID 的 accuracy 只有 0.75？**

回答：无 Rerank 时 VECTOR 看 kNN 最高分是否 ≥0.75，HYBRID 是 BM25 有命中或向量最高分 ≥0.75；启用 Rerank 后用 Top1 Rerank 分数 ≥0.5。HYBRID 的问题就在于 BM25 命中即视为有依据，不做相关性强度判断，所以 14 个不可回答题被判为 grounded（FP14）。Rerank 后在这 56 个问题上达到 TP42/TN14、0 FP；这个阈值只在当前集上校准，不能外推。

**Q20. 阈值 0.75 / 0.5 怎么来的？怎么验证？**

回答：0.75 是初始向量阈值；0.5 是 Rerank 分数在当前 60 题固定集上校准的结果。验证方式是把可回答/不可回答标注作为 ground truth，统计 TP/FP/TN/FN 和 accuracy。局限是样本是合成小集、同一批数据用于校准和报告、没有跨数据集验证，所以不能称为生产阈值。

**Q21. 为什么 Rerank 默认关闭？如果上线会打开吗？**

回答：它提高检索排序和 grounding，但增加延迟和外部依赖，且默认开启需要更充分的阈值校准和故障策略。当前默认关闭是保守选择；上线前会评估是否开启、超时/熔断、降级、缓存、成本与阈值标定，而不是直接打开。

**Q22. 检索评测指标怎么定义？为什么 Hit@5 不是越高就说明回答越准？**

回答：Hit@5 看相关 chunk 是否出现在前 5，Recall 看覆盖的相关 chunk 比例，MRR 看第一个相关结果的排名倒数；它们衡量检索位置，不衡量 LLM 是否忠实使用证据。引用精确率/覆盖率基于标注相关 chunk；也没有人工语义正确率，因此不能把检索指标等同于回答质量。

**Q23. 权限如何在检索时生效？**

回答：接口先验证知识库可读权限；然后从 MySQL 读取该知识库 READY 文档 ID，ES 查询同时带 kbId 和 documentId 过滤。这样可以避免检索到刚删除/处理中/无权限的文档。限制是新文档 READY 之前有短暂延迟，没有字段级或 chunk 级权限。

### 4.4 对话、引用与 SSE

**Q24. Prompt 怎么拼？无依据为什么直接拒答？**

回答：系统提示要求模型只依据检索资料回答并用 `[n]` 引用；检索证据为空或 grounded=false 时直接返回固定拒答“知识库中没有足够依据”，不调用 LLM。原因是降低模型自由发挥和无效成本；缺点是 grounding 阈值过严时可能误拒答。

**Q25. SSE 的流程和错误处理？**

回答：流式事件顺序是 delta → citations → done；鉴权、参数、归属等同步错误在建立流之前返回统一 JSON；流建立后的模型/检索异常发送 error 事件。USER 消息先保存，成功或拒答才写 ASSISTANT；失败或客户端断开只保留 USER。SSE 完成时 ASYNC 派发曾被 Spring Security 拦截，后来放行 ASYNC/ERROR dispatcherType 解决。

**Q26. 引用 `[n]` 怎么解析和校验？会不会引用造假？**

回答：解析回答中出现的 `[n]`，只保留命中存在且有效的 chunk，去重并按首次出现顺序重编号。它只能保证“这个编号在当前检索命中的 chunk 中存在”，不能保证答案事实正确；模型仍可能错误使用证据或语义上没有支持却引用了某 chunk。当前没有人工 NLI 校验，这是边界。

**Q27. 多轮历史怎么控制？**

回答：只取最近 3 轮、估算不超过 800 token 的历史完整轮次，超出就丢最旧轮；历史 token 用 CJK 1 字符 ≈1 token、其他 4 字符 ≈1 token 估算，不是精确 tokenizer。无摘要和长期记忆。

**Q28. 真实模型调用遇到过什么问题？**

回答：DeepSeek Flash 的思考模式会把 reasoning token 计入 max_tokens；默认 1024 时出现过只输出思考、没有正文的空回复，最终 v3 有 3 个 chat_errors。将默认 `LLM_MAX_TOKENS` 调整为 4096、超时 120 秒后，v4/v5 最终错误降为 0；评测脚本还加了重试，但根因是配置，不是重试。模型用量通过 `stream_options.include_usage` 采集。

**Q29. 为什么有 chat_retries=1 但错误是 0？**

回答：评测脚本可以在失败时重试一次；HYBRID_RERANK 答案 v1 中有一次调用重试后成功，所以最终 `chat_errors=0`，但上层仍记录了 `chat_retries=1`。应用业务代码没有自动重试；评测层重试是为了提高稳定性，面试时要说明这个口径，不能把重试抹掉说成一次成功。

### 4.5 工程、安全与运维

**Q30. JWT 认证流程是什么？有没有 RBAC？**

回答：注册用 BCrypt 存密码，登录返回 HS256 JWT（24h）；`JwtAuthenticationFilter` 解析 token 后从 DB 重载用户，因此禁用用户即时生效。知识库按 PRIVATE/PUBLIC 和所有者做隔离。没有管理员、RBAC、共享会话和租户；这是一个明确限制。

**Q31. 统一异常、TraceId 和参数校验怎么做的？**

回答：Controller 参数用 Bean Validation；统一 `Result` 和错误码，`GlobalExceptionHandler` 处理业务异常、参数错误、404/405 等；`TraceIdFilter` 为请求生成/透传 traceId 写 MDC 和响应。业务错误当前仍返回 HTTP 200 + code，这是为了简化前端/验收，不是最 RESTful 的语义；SSE 的同步错误需要专门做 JSON 内容协商。

**Q32. 检索审计和指标具体做了什么？**

回答：检索成功时写 `kb_retrieval_log`，记录 trace、用户、知识库、session、query、mode/rerank/topK、耗时、命中数；写入失败只增加审计失败计数、不让检索失败。Micrometer 指标覆盖检索耗时、grounding、对话耗时、LLM 调用、token 和估算成本、慢 SQL。当前本地观测到 225 行日志和 Prometheus 指标；没有清理策略、告警规则和看板。

**Q33. 慢 SQL 和 token 成本怎么统计？有什么局限？**

回答：MyBatis 拦截器记录 ≥200ms 的 SQL，打 WARN 并计数，标签只有 query/update/other，不记录 SQL 文本；本地没有真实慢 SQL 样本，只有单测覆盖。LLM 成本按提示/补全 token × 配置单价估算，默认单价为 0，所以默认指标为 0；这不是账单。没有真实的配额和限流。

**Q34. 测试体系包含哪些？CI 怎么做的？**

回答：100 个单测（24 类，覆盖服务层和工具逻辑，无 Spring 上下文），12 个 Testcontainers 集成测试（真实 MySQL/RabbitMQ/ES，模型 Mock），CI 在 Ubuntu + JDK17 执行 `./mvnw test` 和 `verify -Pintegration`。本地 Windows 跑集成测试需要 Docker Desktop named pipe 环境变量和 Testcontainers 2.0.5，容器用 cjk 以稳定测试，生产默认是 IK。CI 不计真实模型费用。

**Q35. 如果让你继续做，优先补哪些？**

回答：优先补可靠性和评测：① Outbox/本地消息表、真正的幂等键和失败重试策略；② 人工语义评测与跨数据集 grounding 校准；③ Redis 限流/配额和 LLM 超时/降级/熔断；④ 多租户 RBAC 与知识库权限；⑤ 告警、日志清理、Grafana、真实慢 SQL 与容量压测；⑥ Prompt Injection 防护与对抗测试。顺序取决于产品目标，但当前最缺的是可靠的业务 SLA 和人工质量评测，而不是再加一个功能。

---

## 5. 简历 STAR 对应与快速背诵

### 5.1 RAG 项目 STAR（与当前简历一致）

**项目定位**：多用户知识库 RAG 后端（个人项目，独立完成 **19 个业务接口、8 张表**的设计与实现），覆盖文档异步入库、混合检索与带引用 SSE 问答，采用 Spring Boot 分层单体 + MySQL/RabbitMQ/Elasticsearch 架构。

- 将文档入库链路改造为 **RabbitMQ 异步 + MySQL 状态机/CAS 与定时恢复**，结合 **Tika/PDFBox**、600/80 切块、**BGE-M3** 与 **ES 批量写入**；支持 PDF/DOCX/MD/TXT 4 类文档的可重试、可重建、可删除入库。
- 设计 **ES BM25+kNN+应用层 RRF（k=60）** 与 **BGE Rerank** 检索链路，Rerank 模式下以 **Top1 阈值判定 grounding**；无依据时不调用 LLM，回答按 **[n] 引用并校验**。
- 建立 **60 题固定小集评测**：**Hit@5 0.690→0.833**（Rerank 后 **0.905**），**42/42** 可回答题带引用、不可回答题引用 **4→0**；并接入 **100 单测 + 12 Testcontainers 集成测试 + GitHub Actions CI** 与检索审计、**Prometheus** 指标。

> 说明：以上项目定位与 3 条 bullet 与当前简历一致。项目定位承担 STAR 中的情境/任务，3 条 bullet 各自包含行动与结果；真实面试时再按 STAR 展开为 60–90 秒叙述。Rerank 默认关闭、阈值只在固定小集上校准、没有人工语义评测要主动说；不要把这套小集结果说成通用准确率。

### 5.2 十秒版（电梯陈述）

> 我做了一个自研 RAG 知识库后端：Spring Boot + MySQL + RabbitMQ + Elasticsearch，支持异步入库、BM25+kNN+RRF 混合检索、Rerank/grounding、带引用和拒答的多轮 SSE 问答；用 60 题固定集做检索和回答评测，并补了 100 个单测、12 个 Testcontainers 集成测试、CI 和 Prometheus 指标。

### 5.3 证据索引

| 结论 | 证据 |
| --- | --- |
| 100 单测 / 12 集成测试 / CI | `README.md` §9；`pom.xml`；`.github/workflows/ci.yml` |
| 60 题评测和检索/answer 结果 | [Day 5 评测报告](day5-report.md)、`eval/rag/results/`、`scripts/eval_rag.py` |
| Rerank / grounding 结果 | `README.md` §2 Day 5；`eval/rag/results/full-hybrid-rerank-v1.json`、`full-hybrid-rerank-answers-v1.json` |
| 检索审计、指标、慢 SQL | `README.md` §8.5；`RagMetrics.java`、`RetrievalLog.java`、`SlowQueryInterceptor.java` |
| 索引设计 | `EsChunkIndexer.java`、`EsRetrievalQueryBuilder.java`、`V1__init.sql`、`data-model.md` |
| 入库状态机与恢复 | `IngestTaskMapper.claim`、`IngestRecoveryScheduler.java`、`IngestProcessor.java` |
| Prompt / SSE / 引用 | `ChatService.java`、`ChatPromptBuilder.java`、`CitationParser.java`、`SseChatStreamSink.java` |

### 5.4 三句“不能说过头”的话

- 不能把 Rerank 的结果说成“回答准确率提升”；准确率需要人工语义评测，本项目只有检索命中/grounding/引用覆盖率等规则口径。
- 不能把 0.5 阈值说成通用最优阈值；它只在这 56 个非权限问题上校准。
- 不能说系统有 Redis 缓存/限流、生产级高可用、Outbox、Prompt Injection 防护或完整告警；这些都没有实现。

---

## 6. 面试前十分钟检查清单

- [ ] 能不看稿画出：上传 → MQ → CAS → 解析/切块/Embedding → MySQL/ES → READY；问题 → Query Embedding → BM25+kNN → RRF → Rerank/grounding → LLM → 引用。
- [ ] 能解释 `afterCommit`、publisher confirm、CAS claim 分别解决什么问题，以及各自边界。
- [ ] 能报出 3 个数字：100 单测 / 12 集成测试；Hit@5 0.833→0.905；grounding accuracy 0.75→1.0；知道它们的口径。
- [ ] 能讲清楚 grounding 规则：HYBRID 的 BM25 任意命中为什么导致 FP14，Rerank 后如何变成 TP42/TN14。
- [ ] 能说明 `LLM_MAX_TOKENS=1024` 导致空回复的 bug 和 4096 修复，以及 `chat_errors=0` 与 `chat_retries=1` 的区别。
- [ ] 能说出至少三条真实边界：Rerank 默认关闭、评测是合成固定集、无人工语义评测、无告警、无 Outbox、无 RBAC。
- [ ] 能对应简历上的每条 STAR 描述找到代码或日志证据；不会把“设计过”说成“已完成”。
- [ ] 准备一个问题反问面试官：团队如何评测 RAG/LLM 线上效果，以及后端在可观测性上承担什么职责？
