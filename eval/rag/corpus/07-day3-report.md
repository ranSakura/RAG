# Day 3 验收报告：检索 API、BM25 + kNN、RRF 融合、Rerank 与检索权限

> 日期：2026-12-29  
> 代码版本：`0.4.0`（day4）；Day 3 与 Day 4 的代码都在提交 `3169ca5` 中，**没有单独的 Day 3 提交**  
> 当前结论：**Day 3 目标已完成并验证通过**（默认 Mock Embedding；Rerank 关闭、未接真实服务）。Day 4 的会话 / SSE 见 [day4-report.md](day4-report.md)；Day 5 评测与真实模型验证不在本报告范围内。

> **后续变更（2026-12-30，代码与评测提交 `79687a5`）**：本报告记录 Day 3 当时状态（默认 Mock Embedding、`content` 使用 cjk、未接真实 Rerank）。后续 cjk→IK 固定集 A/B 已完成（BM25 指标见 [评测报告](evaluation-report.md)），真实 BGE-M3/DeepSeek 验证完成并重跑 14/14；Rerank 仍未真实验证，完整答案质量评估未做。历史正文保留不改。

## 1. Day 3 目标与验收标准

Day 3 把 Day 2 写入 Elasticsearch 的 `kb_chunks` 变成可查询的检索能力，并作为 Day 4 对话的检索底座：

1. 新增 `POST /api/v1/knowledge-bases/{kbId}/retrieval`，支持 `VECTOR` / `HYBRID` 两种 `mode`、`topK`（1–20，默认 5）与可选 `rerank`；
2. 只检索 `READY` 文档：先从 MySQL 取就绪文档 ID，再以 `kbId` + `documentId` 集合过滤 ES；
3. `HYBRID`：BM25 Top 20 + kNN Top 20，应用层 RRF（`k=60`）融合后截断 `topK`；
4. 查询向量化失败 / Rerank 失败返回 `6003`；ES 检索 / 连接 / 解析失败返回 `6004`；入库阶段 Embedding 失败仍为 `6002`；
5. 可选 HTTP Rerank：`RERANK_ENABLED=false` 默认关闭；关闭时显式 `rerank=true` 返回 `6003`，不静默忽略、不静默降级；
6. 权限：知识库可读才可检索；私有库非所有者 `4030`、不存在 `4040`（与知识库详情等既有只读接口的 `4040` 防枚举策略区分）；
7. `kb_chunks` 索引由启动初始化器幂等创建（`cjk` 分析器），ES 暂不可用不阻塞启动；
8. 单元测试、Day 3 端到端验收、Day 1 / Day 2 回归与文档更新。

验收标准：**对一篇已 READY 的 Markdown 文档，`HYBRID` / `VECTOR` 检索返回该文档的相关分块，`refNo` 从 1 连续且不超过 `topK`；非法 `topK` 返回 `4001`；私有库非所有者返回 `4030`；`mvn test` 与 Day 2 / Day 1 回归通过。**

明确不在 Day 3 范围：会话 / LLM / SSE（Day 4）、Day 5 评测与真实模型验证。检索模式仅支持 `VECTOR` 与 `HYBRID`；没有纯 BM25 关键词模式（`mode` 枚举中不存在 `BM25`）。

## 2. 环境与版本

| 项目 | 值 |
|---|---|
| 构建 / 运行 | JDK 17、Maven Wrapper、Spring Boot 3.2.5 |
| 单元测试 | JUnit 5 + Mockito（19 个测试类，86 个用例；Day 3 新增 3 个类 14 个用例） |
| MySQL | 8.0，本机 `3307 → 3306`，库 `rag_kb`；Flyway `V1` + `V2__ingest_publish_attempts.sql`，**Day 3 未新增迁移** |
| Elasticsearch | 8.11.4 single-node，`9200`；索引 `kb_chunks`（`cjk` analyzer、1024 维 `dense_vector`、cosine）；Day 3 起由 `EsIndexInitializer` 在启动时幂等创建 |
| RabbitMQ | 3.13 management，`5672`（本机管理台 `15673`）；Day 3 未改消息链路，回归依赖 |
| 应用 | 8080，`/actuator/health` = `UP` |
| 模型 | Embedding = `mock`（确定性 1024 维）；Rerank 关闭（`RERANK_ENABLED=false`）；**未接入真实 Embedding / Rerank 服务** |
| 代码提交 | Day 2：`15ea9bb`；Day 3 + Day 4：`3169ca5` |

> 本地端口覆盖（如 `3307` / `15673`）沿用 [day2-report.md](day2-report.md) 的说明，不写死为项目默认值。

## 3. 交付物

| 交付项 | 位置 / 证据 |
|---|---|
| 检索接口 | `retrieval/controller/RetrievalController.java`；`retrieval/dto/`（`RetrievalRequest`、`RetrievalResponse`、`RetrievalHit`）；`retrieval/enums/RetrievalMode.java` |
| 检索编排与融合 | `retrieval/service/RetrievalService.java`、`RetrievalCandidate`、`RetrievalOutcome`、`RrfFusion.java` |
| ES 查询与索引初始化 | `search/EsRetrievalQueryBuilder.java`、`EsChunkSearcher.java`、`EsChunkHit.java`、`EsIndexInitializer.java`（启动 `ApplicationRunner`，幂等 `ensureIndex`） |
| Rerank | `retrieval/rerank/`（`RerankClient`、`HttpRerankClient`、`RerankResult`、`RerankException`） |
| 配置与错误码 | `config/RetrievalProperties.java`、`RerankProperties.java`；`application.yml` 的 `app.retrieval.*` / `app.rerank.*`；`ErrorCode` 新增 `6004`（`RETRIEVAL_ERROR`）；`.env.example` 增补检索 / Rerank 变量 |
| 自动化验收 | `scripts/day3-acceptance-test.py`（14 项） |
| 单元测试 | `RetrievalServiceTest`（9）、`RrfFusionTest`（3）、`EsRetrievalQueryBuilderTest`（2） |
| 文档 | 更新 README、[api.md](api.md)、[architecture.md](architecture.md)，新增本报告；Day 1 / Day 2 文档口径同步（`kb_retrieval_log` 仍预留、检索模式只有 `VECTOR` / `HYBRID` 等） |

## 4. 验收结果

### 4.1 单元测试

命令（在 `RAG/` 根目录执行，`JAVA_HOME` 指向 JDK 17）：

```powershell
.\mvnw.cmd -s ..\.tmp\mvn-settings.xml clean package
```

结果：**86 个用例，0 failures，0 errors，0 skipped**（19 个测试类；Day 3 新增部分如下）。

| 测试类 | 数量 | 覆盖点 |
|---|---:|---|
| `retrieval.service.RetrievalServiceTest` | 9 | `VECTOR` 命中与模式切换；BM25 + kNN 经 RRF 融合；私有库无权限 `4030`；无 READY 文档时不调用 Embedding；BM25 为空且向量低于阈值 → 无依据；BM25 有命中 → 有依据；启用 Rerank 时按重排分排序；显式 `rerank=true` 但未启用 → `6003`；查询向量化失败 → `6003` |
| `retrieval.service.RrfFusionTest` | 3 | 按名次而非原始分融合；单路去重与跨路合并；截断与空输入 |
| `search.EsRetrievalQueryBuilderTest` | 2 | BM25 查询带 `kbId` + READY 文档过滤；kNN 查询带向量与同样的过滤 |

> 测试限制：Rerank 启用后的重排排序由 `RetrievalServiceTest` 中的 mock `RerankClient` 覆盖，**`HttpRerankClient` 的真实 HTTP 调用没有单元测试、也没有真实服务验收**；`EsChunkSearcher` 的 `6004` 错误映射无单测、无故障注入。

### 4.2 Day 3 端到端验收

前置：应用运行在 8080，MySQL / Elasticsearch / RabbitMQ 可访问；默认 Mock Embedding、Rerank 关闭。命令：

```powershell
python -X utf8 scripts\day3-acceptance-test.py
```

最终复跑（在 Day 3 最终修复后）：**`Day 3 acceptance: passed=14 failed=0`，退出码 0**；测试数据 `KB=17`（每次运行会变化），`HYBRID` 与 `VECTOR` 各返回 2 条命中。覆盖：

| 类别 | 验证项（摘） | 结果 |
|---|---|---|
| 基础 | Actuator health UP；OpenAPI 文档暴露 `/knowledge-bases/{kbId}/retrieval` | 通过 |
| 鉴权与数据准备 | 两个用户注册 / 登录；创建 `PRIVATE` 知识库；上传含 `Day3Marker` 的 Markdown 返回 `documentId`；轮询文档至 `READY` 且 `chunkCount ≥ 1` | 通过 |
| HYBRID | 返回非空 `hits` 且 `mode=HYBRID`；命中字段合法且全部来自上传文档（`documentId`、`chunkId` 前缀 `documentId:`、`chunkIndex`、`content`、`score`）；`refNo` 连续从 1 且 `len(hits) ≤ topK`；命中内容包含 “Redis” 与 “预扣库存” 的相关段落 | 通过 |
| VECTOR | `mode=VECTOR`、`topK=3` 可切换并返回该文档的命中 | 通过 |
| 校验与权限 | `topK=21` → `4001`；非所有者检索私有库 → `4030` | 通过 |

**未纳入 Day 3 端到端脚本的项**（避免把单测 / 代码审查当作端到端证据）：

- 未知 `mode` 值（如 `BM25`）：枚举只有 `VECTOR` / `HYBRID`，未知值在 JSON 解析阶段返回 `4001`，未纳入脚本；
- `rerank=true` 的 `6003`（关闭时拒绝）与启用后的真实 Rerank：分别由 `RetrievalServiceTest` 的 mock 覆盖 / 完全未验证；
- 私有库 `4040`（不存在）、空知识库返回空 `hits`、空白 / 超长 `query`、`6004`（ES 故障）、`4010`：未纳入脚本；其中空知识库 / 无 READY 不向量化、`4040`、`4030`、`6003` 部分分支由单测覆盖，`6004` 仅代码审查。

### 4.3 回归

- **Day 2**：`35 / 35`（`KB=18`，日志时间 22:24:27，在 Day 3 最终修复后重跑）；检索与 ES 启动初始化改动未影响入库、重建、删除与 ES 清理。
- **Day 1**：HTTP-only **24 / 24**；脚本共 26 项（24 HTTP + 2 DB / 文件），后 2 项需本机 Docker CLI 执行 MySQL / 文件检查，本沙箱不可用，未纳入最终回归（详见 [day2-report.md](day2-report.md) §4.3）。
- **JUnit**：86 / 86（含 Day 1–2 的 46 个用例）。
- 复跑顺序：Day 4（22:23:19，`KB=15`）→ Day 3（22:24:16，`KB=17`）→ Day 2（22:24:27，`KB=18`）；各脚本自建用户与知识库，互不依赖，测试数据保留在本地库 / ES。

## 5. 关键实现说明

### 5.1 请求校验、权限与检索流程

- **校验**：`RetrievalRequest` 使用 Bean Validation：`query` `@NotBlank`（`query 不能为空`）/ `@Size(max=2000)`（`query 不能超过 2000 个字符`）；`topK` `@Min(1)`（`topK 必须大于等于 1`）/ `@Max(20)`（`topK 不能超过 20`）；`mode` 枚举非法值在 JSON 反序列化阶段失败，统一映射 `4001 请求体格式错误或字段类型不支持`；`topK` 缺省取 `TOP_K`（默认 5）。`RetrievalService.resolveTopK` 另有兜底校验（`topK 必须在 1 到 20 之间`），供内部调用 / 对话链路使用。
- **权限**：`KnowledgeBaseService.requireReadableForRetrieval(kbId, userId)`：不存在 → `4040 知识库不存在`；私有库非所有者 → `4030 无权限访问该知识库`；公开库任何登录用户可检索。知识库详情 / 文档列表等既有读接口仍沿用 `requireReadable`（私有库非所有者按 `4040` 防枚举），未因 Day 3 改动而改变。
- **流程**（`RetrievalService.retrieve`）：校验 → 权限 → 查询 `READY` 文档 ID 集合 → 为空则**不调用 Embedding**，直接返回 `hits=[]`、`mode` 回显、实际耗时、`grounded=false` → 查询向量化（`embedAll(List.of(query))`，空 / 异常 → `6003 查询向量生成失败`）→ 按模式召回 → 可选 Rerank → 截断 `topK` 并组装命中。
- **响应**：`query`、`mode`（回显请求值或 `HYBRID` 默认）、`latencyMs`、`hits`；命中字段 `refNo`（1 起，按最终顺序）、`chunkId`（`documentId:chunkIndex`）、`documentId`、`documentName`、`chunkIndex`、`sectionPath`、`pageNo`、`content`、`score`。

### 5.2 召回与 RRF

- **BM25**：`match` 查询 `content` 字段（不检索 `documentName`），过滤条件为 `term kbId` + `terms documentId`（READY 集合），取 `candidateSize` 条。
- **kNN**：`contentEmbedding` 的 `knn` 查询，`k = candidateSize`、`num_candidates = min(10000, max(100, candidateSize * 5))`，过滤条件同上。
- **候选数**：`candidateSize = max(topK, max(1, RETRIEVAL_CANDIDATE_SIZE))`，默认 `20`；`topK` 上限固定 20（`app.retrieval.max-top-k: 20`，无环境变量）。
- **融合**：应用层 `RrfFusion`，`score = Σ 1 / (k + rank)`，`rank` 从 1 开始，`k = RETRIEVAL_RRF_K`（默认 60）；同一路内按 `_id` 去重（重复项只占一个名次），跨路以同一 `_id` 合并累加；按融合分降序、同分依赖稳定排序保持合并插入顺序（向量命中在前、仅 BM25 命中在后），**没有额外的 `chunkId` 排序键**；取前 `candidateSize` 条。
- **模式差异**：`VECTOR` 只走 kNN；`HYBRID` 走 BM25 + kNN + RRF；接口没有纯 BM25 模式（`RetrievalMode` 只有 `VECTOR` / `HYBRID`）。

### 5.3 “有依据”（grounding）与 VECTOR 阈值

`RETRIEVAL_MIN_VECTOR_SCORE`（默认 `0.75`）是 ES dense_vector cosine 得分阈值，**只用于判定“有依据”，不剔除命中**；`VECTOR` 的 `hits` 仍返回全部 kNN 候选，因此 `hits` 非空不代表 `grounded=true`。判定规则（`RetrievalService`）：

- `VECTOR`：`topVectorScore >= minVectorScore`（`topVectorScore` 为 kNN 最高分，无命中时为 0）；
- `HYBRID`：BM25 有命中，或 kNN 最高分 `>= minVectorScore`；
- 最终 `grounded = !candidates.isEmpty() && <上述条件>`。

`RetrievalService.retrieveForChat(kbId, userId, question, topK)` 供 Day 4 对话使用：固定 `HYBRID`、`rerank` 跟随配置、`topK` 由调用方解析，返回 `RetrievalOutcome`（含 `response`、`grounded`、`topVectorScore`、`bm25HitCount`）；对话据此决定是否拒答。HTTP 检索接口只返回 `RetrievalResponse`，不暴露 `grounded`。

### 5.4 Rerank

- `RERANK_ENABLED=false`（默认）：`HttpRerankClient` 不被调用；请求显式 `"rerank": true` → `6003 Rerank 服务未启用`；`"rerank": false` 或省略 → 不重排。
- `RERANK_ENABLED=true`：请求 `"rerank": false` 可单次关闭；省略或 `true` 时对**全部候选**（最多 `candidateSize` 个）调用 `POST {RERANK_BASE_URL}/rerank`，请求体 `{model, query, documents, top_n}`（`top_n = min(topK, 候选数)`），兼容 Cohere / Jina 风格 `results[{index, relevance_score}]`（也接受 `score`）；按返回分重排并截断 `topK`，重排分直接作为 `score`（不与 RRF 分归一化）。
- 错误：启用但 `baseUrl` / `model` 未配置、HTTP 非 2xx、连接失败、响应缺 `results` / 解析失败、无有效结果等 → 统一 `6003 Rerank 服务调用失败`（或 `Rerank 服务未返回有效结果`），**不静默降级为 RRF 结果**。
- HTTP 检索只要 `rerank=true` 且候选非空就重排（不检查 `grounded`）；对话检索仅在 `grounded=true` 时重排（Day 4）。
- **未验证**：`HttpRerankClient` 未对接真实 Rerank 服务，请求 / 响应格式按通用 Cohere / Jina 风格实现与单测 mock 假设，真实服务契约未经验证。

### 5.5 ES 索引初始化与错误映射

- `EsIndexInitializer` 实现 `ApplicationRunner`，启动时调用 `EsChunkIndexer.ensureIndex()` 幂等创建 `kb_chunks`（映射：`content` 使用 `cjk` 分析器、`contentEmbedding` dense_vector；`_id` = `documentId:chunkIndex`）；ES 暂不可用时只记 warn、不阻塞启动，首次入库 / 检索会再次懒初始化。
- 错误映射：`EsChunkSearcher` 的查询 / 连接 / 解析异常统一抛 `RETRIEVAL_ERROR`（`6004`：`检索索引查询失败` / `检索索引连接失败` / `检索请求或响应解析失败`）；查询向量化、Rerank、LLM 等模型服务失败 → `6003`；入库阶段 Embedding 失败仍为 `6002`。

## 6. 问题、调整与修复记录

1. **检索错误码语义拆分（核心修复）**：检索链路中 ES 后端故障与模型服务故障需要区分。最终语义：ES 查询 / 连接 / 解析失败 → `6004`（`RETRIEVAL_ERROR`）；查询向量生成失败、Rerank 失败（含显式请求但未启用）、LLM 失败 → `6003`；入库阶段 Embedding 失败保持 `6002`。`EsChunkSearcher`、`RetrievalService`、`HttpRerankClient` 与 `ErrorCode` 同步调整；`RetrievalServiceTest` 的 `shouldMapEmbeddingFailureToModelProviderError`、`shouldRejectExplicitRerankWhenRerankIsDisabled` 锁定 `6003` 分支。
2. **私有库检索权限：`4030` 而非 `4040`**：Day 3 要求检索对私有库非所有者明确返回 `4030`，但既有知识库详情 / 文档读取依赖 `4040` 防枚举。没有直接修改既有 `requireReadable`，而是新增 `requireReadableForRetrieval` 供检索接口（以及 Day 4 的会话创建 / 列表、提问检索阶段）使用，避免回归既有接口与测试；Day 3 脚本断言非所有者检索返回 `4030`。
3. **显式 Rerank 不再被静默忽略**：`RERANK_ENABLED=false` 时若请求 `"rerank": true`，返回 `6003 Rerank 服务未启用`，而不是按 RRF 结果照常返回；启用后失败同样 `6003`，不降级。这样调用方能明确区分“已重排”与“未重排 / 重排失败”。
4. **验收后校准文档与实现口径**：Day 3 验收后核对源码，明确并写入 `api.md` / `architecture.md` 的易误解点：检索 `mode` 只有 `VECTOR` / `HYBRID` 两种；`VECTOR` 阈值仅参与 `grounded` 判定、不过滤命中；RRF 同分无额外 `chunkId` 排序键；Rerank 的 HTTP 检索与对话触发条件不同。此前这些点在文档中表述不准确。

5. **承接 Day 2 的真实缺陷修复**：Day 2 修复的两个数据正确性问题直接决定 Day 3 的检索输入质量，已在 [day2-report.md](day2-report.md) §6 记录，Day 3 未回退——① Markdown 首个标题前带 UTF-8 BOM 时标题匹配失败、`sectionPath` 为空，修复为解析前剥离 BOM，并在 `DocumentParserTest` 增加 BOM 标题用例、验收断言 chunk 无 BOM 且首个 `sectionPath` 正确；② ES bulk 请求体若按默认 ISO-8859-1 编码会导致中文乱码 / 批量失败，修复为以 UTF-8 `byte[]` 发送，验收断言 ES 中文内容与 `cjk` analyzer。Day 3 检索验收中 “命中内容包含 Redis / 预扣库存” 与 `HYBRID` / `VECTOR` 命中即依赖这两项修复。

> 说明：本地调试日志保存在未提交的 `.tmp/` 下，不作为仓库证据；可复现证据以代码、测试、验收脚本与本文档为准。

## 7. 已知限制

- **仍不是完整 RAG**：Day 3 只有检索 API 与 grounding 判定；会话 / LLM / SSE 在 Day 4，评测在 Day 5（未实现）。
- **没有纯 BM25 模式**：`mode` 枚举只有 `VECTOR` / `HYBRID`；`BM25` 仅作为 `HYBRID` 内部的文本召回路径，不是合法枚举值（`mode=BM25` → `4001`）。
- **Mock 向量**：默认 Embedding 为确定性伪随机向量，不具备语义相关性；`0.75` 阈值是未校准的经验值，不能据此评价召回质量。
- **Rerank 未验证**：默认关闭；HTTP 客户端未接真实服务；`HttpRerankClient` 无单测；Rerank 未纳入端到端验收。
- **RRF 局限**：仅两路召回、每路候选上限 20、固定 `k=60`、无字段权重 / 查询改写 / 同义词 / 停用词 / 多样性；同分无显式 tie-break；融合分与 Rerank 分不归一化。
- **VECTOR 不过滤低分命中**：`hits` 可能包含低于阈值的结果；阈值只影响对话是否拒答；HTTP 调用方若需阈值过滤需自行处理。
- **权限策略不一致**：检索 / 会话入口对私有库非所有者返回 `4030`（会暴露资源存在性），而详情 / 文档读取按 `4040` 防枚举；这是为满足检索明确拒绝语义的取舍。
- **可观测性 / 运维**：`kb_retrieval_log` 仍未写入；无检索指标、无缓存、无限流；ES 单节点，无别名 / 索引重建；ES 故障（`6004`）无端到端故障注入。
- **验收覆盖**：Day 3 脚本只验证 `HYBRID` 与 `VECTOR` 的正常路径、`topK` 越界与私有库 `4030`；其余分支见 §4.2 与 §4.3。

## 8. 复现命令

```powershell
# 1) 在 RAG 根目录准备 .env（本地验证可用 3307 / 15673 等端口覆盖）；确保 MySQL / Elasticsearch / RabbitMQ 可用

# 2) 单测（JAVA_HOME 指向 JDK 17）
.\mvnw.cmd -s ..\.tmp\mvn-settings.xml clean package

# 3) 启动应用（从 RAG 仓库根目录启动，以便加载 .env；默认 Mock Embedding / Rerank 关闭）
.\mvnw.cmd -s ..\.tmp\mvn-settings.xml spring-boot:run

# 4) 另开终端执行验收
python -X utf8 scripts\day3-acceptance-test.py
python -X utf8 scripts\day2-acceptance-test.py
python -X utf8 scripts\day1-acceptance-test.py --skip-db-check
```

## 9. 证据索引

- 单元测试：`mvn clean package`，86 tests，0 failures / 0 errors / 0 skipped；Day 3 新增 3 个测试类 14 个用例（`RetrievalServiceTest` 9、`RrfFusionTest` 3、`EsRetrievalQueryBuilderTest` 2）。
- Day 3 验收：`Day 3 acceptance: passed=14 failed=0`，退出码 0，`KB=17`，`HYBRID` / `VECTOR` 各 2 条命中。
- 回归：Day 2 `35/35`（`KB=18`）；Day 1 HTTP-only `24/24`（完整 26 项需 Docker CLI）。
- 代码版本：Day 3 + Day 4 同在提交 `3169ca5`；项目版本 `0.4.0`。
- 相关文档：[README](../README.md)、[架构说明](architecture.md)、[接口文档](api.md)、[Day 4 报告](day4-report.md)、[Day 2 报告](day2-report.md)、[Day 1 报告](day1-report.md)、[数据模型](data-model.md)。
