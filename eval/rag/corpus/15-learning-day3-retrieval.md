# Learning guide: Day 3 retrieval

## 7. Day 3 检索（已实现）

Day 3 把 Day 2 写进 `kb_chunks` 的内容真正用于查询：按 `kbId` 与 READY 文档过滤，BM25 取关键词候选、kNN 取向量候选，RRF 融合，可选 Rerank，最后返回带 `refNo`、`chunkId`、来源元数据的 chunk。Day 4 的问答复用同一套检索逻辑，只是额外拿到一个"是否有足够依据（grounded）"的内部判断。**Day 3 没有改 MySQL 表，也没有新增 Flyway 迁移；检索是只读路径。**

### 7.1 接口契约

```text
POST /api/v1/knowledge-bases/{kbId}/retrieval
Authorization: Bearer <token>
Content-Type: application/json

{"query":"秒杀系统如何防止超卖？","topK":5,"mode":"HYBRID","rerank":false}
```

| 字段 | 规则 | 默认 |
|---|---|---|
| `query` | `@NotBlank`、`@Size(max=2000)`；Service 还会 trim 后判空/长度 | 必填 |
| `topK` | 1–20 的整数；不传用 `app.retrieval.default-top-k` | 5 |
| `mode` | `VECTOR` 或 `HYBRID` | `HYBRID` |
| `rerank` | Boolean；不传时跟随 `app.rerank.enabled` | `false`（默认配置） |

响应（`data` 部分）：

```json
{
  "query": "秒杀系统如何防止超卖？",
  "mode": "HYBRID",
  "latencyMs": 42,
  "hits": [
    {
      "refNo": 1,
      "chunkId": "12:0",
      "documentId": 12,
      "documentName": "秒杀系统.md",
      "chunkIndex": 0,
      "sectionPath": "秒杀系统 > 一致性与补偿",
      "pageNo": null,
      "content": "...",
      "score": 0.0325224749
    }
  ]
}
```

- `refNo` 从 1 连续编号，后续对话引用 `[n]` 就是它；`chunkId` 是 `documentId:chunkIndex`（与 ES `_id` 一致），**不是** MySQL `kb_chunk.id`；MySQL 主键在 ES 里另有 `chunkId` 字段。
- `score` 的含义随模式变化：`VECTOR` 是 ES kNN 的 `_score`；`HYBRID` 是 RRF 融合分；开启 Rerank 后是 Rerank 返回分。**不同模式/不同查询的 score 不可直接比较**，只能看排序。
- 没有 `grounded` 字段：检索 API 只返回 hits，grounding 只在对话内部使用（见 7.5）；调用方无法从响应判断"这是不是足够证据"。
- 权限：不存在知识库 4040；`PRIVATE` 非所有者 4030（`requireReadableForRetrieval`）；`PUBLIC` 其他登录用户可读。注意这里与知识库详情接口的 4040 不同，原因见 7.2。
- 错误：参数错误 4001；未登录 4010；ES 不可用/查询失败 6004；查询向量生成失败、Rerank 未启用/调用失败、Rerank 无有效结果 6003。
- 检索不写 `kb_retrieval_log`，不落检索历史；日志里有 `检索完成 kbId=..., userId=..., mode=..., hits=..., topVectorScore=..., latencyMs=...`（不含 query 正文）。

### 7.2 检索链路

```text
POST /api/v1/knowledge-bases/{kbId}/retrieval
  → RetrievalController.retrieve（@Valid，取当前用户）
  → RetrievalService.retrieve（retrieveForChat 走同一 doRetrieve）
       1. 校验 query（trim 判空 / ≤2000）与 topK（1..20）
       2. 解析 mode（默认 HYBRID）与 rerank（null 跟随配置）
       3. rerank 请求开启但配置未启用 → 6003「Rerank 服务未启用」（在权限校验之前）
       4. knowledgeBaseService.requireReadableForRetrieval(kbId, userId)
            知识库不存在 → 4040；PRIVATE 非所有者 → 4030
       5. readyIds = DocumentMapper.selectReadyDocumentIds(kbId)
            readyIds 为空 → 返回空 hits（不 embed、不查 ES）
       6. queryVector = EmbeddingService.embedAll(List.of(query))（同一 Provider）
            失败/空 → 6003「查询向量生成失败」
       7. candidateSize = max(topK, max(1, candidate-size))
       8. 召回：
            VECTOR: knnHits = EsChunkSearcher.searchKnn(..., candidateSize)
                    候选 = knnHits 按 ES _score 降序；候选 score = ES score
            HYBRID: bm25Hits = searchBm25(..., candidateSize)
                    knnHits  = searchKnn(..., candidateSize)
                    候选 = RrfFusion.fuse(knnHits, bm25Hits, rrfK, candidateSize)
       9. grounding 判定（内部）：
            topVectorScore = knnHits 中的最大 ES score
            grounded = 候选非空 且
              VECTOR: topVectorScore >= min-vector-score
              HYBRID: bm25Hits 非空 或 topVectorScore >= min-vector-score
      10. 可选 Rerank：
            rerank 为真 且 候选非空 且（非对话 || grounded）
            → RerankClient.rerank(query, 候选 content 列表, min(topK, 候选数))
            → 按 RerankResult.score 排序；失败/无有效结果 → 6003
      11. hits = 取前 min(topK, 候选数) 个；refNo = i+1；chunkId = documentId:chunkIndex
      12. 记录「检索完成 ...」
  → Result<RetrievalResponse>
```

几个读代码时容易忽略的点：

- **参数校验/rerank 开关判断在权限之前，READY 文档过滤在检索之前**：非法 `topK` 即使对 PRIVATE 非所有者也会先得到 4001；`rerank=true` 在未启用配置时也是先得到 6003。权限校验通过后才会访问 Embedding 与 ES。
- **先查 MySQL 的 READY 文档 id，再用 `documentId` terms 过滤 ES**：这既保证只检索已完成入库的文档，也避免"ES 里还有但 MySQL 已删/重索引中"的旧文档被返回；`kbId` 过滤同时存在，防止跨知识库。ES 与 MySQL 之间仍有短暂窗口（见 7.10）。
- **`VECTOR` 模式只走 kNN，`HYBRID` 才走 BM25 + kNN**；`HYBRID` 的候选分数是 RRF 分，不是 kNN/BM25 原始分。`VECTOR` 下 `topVectorScore` 直接来自 ES score。
- **`candidateSize` 不是 `topK`**：BM25 与 kNN 各取 `max(topK, candidate-size)` 个（默认 20），RRF 也只保留这么多；`topK` 只是最终截取。`topK=20` 时 `candidateSize=20`；`topK=3` 时仍召回 20 个候选再融合/截断。
- **ES 查询超时/失败不会降级**：`EsChunkSearcher` 对连接失败、非 2xx、解析失败统一抛 6004；没有 fallback 到 BM25-only 或空结果。检索失败 ≠ 拒答。
- **`requireReadableForRetrieval` 故意返回 4030**：`KnowledgeBaseService` 的 javadoc 说明，检索/会话接口用 4030 便于验收区分"不存在（4040）"与"无权限（4030）"；知识库详情等既有接口仍用 4040 隐藏私有资源存在性。这是当前实现的取舍：对已登录用户，检索/创建会话会暴露 PRIVATE 知识库是否存在；不要把它说成"完全防枚举"。
- **`retrieve()` 与 `retrieveForChat()` 共用 `doRetrieve`**：后者返回 `RetrievalOutcome(response, grounded, topVectorScore, bm25HitCount)`，对话据此决定是否调用 LLM；检索 Controller 只暴露 response。

### 7.3 BM25 与 kNN 的查询形态

`EsChunkSearcher` 用 Spring `RestClient` 直接 `POST /{index}/_search`（连接超时 3000ms、读取超时 10000ms），请求体由 `EsRetrievalQueryBuilder` 生成：

- **BM25**：`bool.must` 里是 `match.content = query`；`filter` 是 `term.kbId` + `terms.documentId = readyIds`；`size = candidateSize`；`track_total_hits=false`；只取需要的 `_source` 字段。没有 `multi_match`、字段权重、`documentName` 加权、同义词或查询改写；`sectionPath` 是 keyword，不参与全文检索。
- **kNN**：`knn.field = contentEmbedding`、`k = candidateSize`、`num_candidates = min(10000, max(100, size*5))`、`query_vector = 查询向量`、相同的 `kbId`/`documentId` filter；`filter` 在 ES 8 的 kNN 里先过滤再近邻搜索，避免"先全局 topK 再按 kbId 过滤导致候选不足"。
- 两路各取 `candidateSize`（默认 20）个，即"BM25 top 20 + kNN top 20"；ES 返回 `_id`、`_score` 与 `_source`，`EsChunkSearcher` 解析成 `EsChunkHit`；如果 `_id` 缺失，用 `documentId:chunkIndex` 兜底。
- 索引不存在/ES 不可用：`EsIndexInitializer` 只在启动时和首次写入时 `ensureIndex`，**检索路径不建索引**；索引缺失或 ES 报错会变成 6004。索引名仍为 `kb_chunks`，mapping 与 Day 2 相同（见 6.8）。
- BM25 能否命中中文取决于 Day 2 的 `content` cjk analyzer 与 UTF-8 bulk 写入；这也是 Day 3 验收里检查"命中章节包含 `Redis` 与 `预扣库存`"的原因。

### 7.4 RRF 融合

`RrfFusion.fuse(vectorHits, bm25Hits, k, limit)`：

```text
score(candidate) = Σ 1 / (k + rank_i)     rank 从 1 开始
```

- 默认 `k = 60`（`app.retrieval.rrf-k`）；每个候选按 `_id` 去重，同一 chunk 在两路都出现时分数累加；按分数降序，最多保留 `limit` 个。
- 例：kNN 排名 `[10:0, 20:0]`、BM25 排名 `[20:0, 30:0]`，则 `20:0 = 1/62 + 1/61`、`10:0 = 1/61`、`30:0 = 1/62`，顺序是 `20:0 > 10:0 > 30:0`。`RrfFusionTest` 固定了"按排名而非原始分数"这一行为。
- RRF 的价值：BM25 与 kNN 的分数尺度完全不同（BM25 分数无上界、kNN 是 `(1+cos)/2`），直接相加/加权需要调参；RRF 只用排名，天然对尺度不敏感。代价是丢弃了原始分数信息，也无法表达"某一路更可信"；当前没有加权 RRF、没有多路召回。
- 同分时的顺序由排序实现决定，没有额外稳定排序规则；不要依赖并列名次的确定性。

### 7.5 grounding：什么算"有足够依据"

grounding 只在 `retrieveForChat` 中使用（`RetrievalOutcome`），规则写死在 `RetrievalService`：

| 模式 | `grounded` 条件 |
|---|---|
| `VECTOR` | 候选非空 且 `topVectorScore >= 0.75`（`app.retrieval.min-vector-score`） |
| `HYBRID` | 候选非空 且（`BM25 命中非空` 或 `topVectorScore >= 0.75`） |

- `topVectorScore` 是 kNN 返回结果中的最大 ES `_score`。按 `application.yml` 注释与 ES 的 cosine 归一化，kNN 分数约为 `(1 + cosine) / 2`，所以 `0.75` 大致对应 `cosine >= 0.5`。这是**经验阈值**，没有用评测集校准。
- **HYBRID 下只要 BM25 有一个命中就算 grounded**，不看 BM25 分数高低；因此"有依据"的门槛在 HYBRID 下相当低。`VECTOR` 下 `0.75` 是唯一门槛。
- 用 Mock Embedding 时，查询向量与文档向量都是 SHA-256 派生、没有语义，`topVectorScore` 基本是随机噪声：VECTOR 模式的 grounding 不可解释；HYBRID 模式通常由 BM25 命中决定。**Mock 下能验证的是"无证据→拒答"的分支，而不是"语义不相关→拒答"的能力**。
- grounded 只代表"检索层认为有候选证据"，不代表候选真的能回答问题、也不代表 LLM 回答正确。检索为空（如空知识库、全非 READY、BM25 无命中且向量低于阈值）时对话不调用 LLM，直接走固定拒答（见 8.3）。
- Rerank 不参与 grounding 判定：对话场景中只有 grounded 为真才会进入 Rerank；检索 API 不受 grounded 限制，候选非空且 rerank 开启时就会重排。
- 没有 BM25 分数阈值、没有 cross-encoder 门槛、没有让 LLM 自评"资料是否足够"；也没有把 `grounded` 暴露到 HTTP 响应。

### 7.6 可选 Rerank（HTTP，默认关闭）

- 配置：`app.rerank.enabled=false`（`RERANK_ENABLED`）、`base-url`、`api-key`、`model`、`timeout-seconds=10`；`HttpRerankClient` 调 `POST {baseUrl}/rerank`，请求体 `{model, query, documents, top_n}`，响应解析 `results[{index, relevance_score|score}]`。
- 只有 `rerank` 为真且候选非空且（非对话或 grounded）才调用；`documents` 是候选 content 列表，`top_n = min(topK, 候选数)`。返回后按 Rerank 分数降序、取前 `min(topK, 候选数)`；越界/重复 index 忽略；结果为空或无有效项 → 6003「Rerank 服务未返回有效结果」；调用异常 → 6003「Rerank 服务调用失败」。
- **启用方式**：`RERANK_ENABLED=true` 并配置 `RERANK_BASE_URL`（以及服务需要的 key/model）。请求体传 `rerank=true` 但配置未启用 → 6003「Rerank 服务未启用」；配置已启用但缺 base-url 时，调用会失败并返回 6003「Rerank 服务调用失败」。默认关闭，不会访问任何外部 Rerank 服务。
- `rerank` 请求字段是 Boolean：`null` 跟随全局开关；显式 `true` 在关闭时直接 6003（不会静默忽略）；显式 `false` 即使全局开启也不重排。
- **未验证**：没有可用的真实 Rerank 服务，没有联调记录；没有评测证明"重排后更准"；没有重排结果缓存、超时降级或回退到原顺序——失败就是 6003。

### 7.7 关键配置（Day 3 新增）

| 配置 | 默认值 | 说明 |
|---|---|---|
| `app.retrieval.default-top-k` / `TOP_K` | 5 | 请求不传 `topK` 时使用 |
| `app.retrieval.max-top-k` | 20 | 代码上限，`topK` 最大 20（`application.yml` 中固定） |
| `app.retrieval.candidate-size` / `RETRIEVAL_CANDIDATE_SIZE` | 20 | BM25/kNN 候选数与 RRF 上限；实际取 `max(topK, candidate-size)` |
| `app.retrieval.rrf-k` / `RETRIEVAL_RRF_K` | 60 | RRF 公式中的 k |
| `app.retrieval.min-vector-score` / `RETRIEVAL_MIN_VECTOR_SCORE` | 0.75 | kNN 归一化分数阈值；仅 grounding 使用 |
| `app.rerank.enabled` / `RERANK_ENABLED` | false | Rerank 总开关 |
| `app.rerank.base-url` / `RERANK_BASE_URL` | 空 | `/rerank` 服务地址；启用时必填 |
| `app.rerank.api-key` / `RERANK_API_KEY` | 空 | 可选 Bearer |
| `app.rerank.model` / `RERANK_MODEL` | 空 | 传给 Rerank 服务的 model |
| `app.rerank.timeout-seconds` / `RERANK_TIMEOUT_SECONDS` | 10 | Rerank HTTP 超时 |
| `app.elasticsearch.url` / `index` | 同 Day 2 | `kb_chunks` |

- 候选数与 topK 的关系：`candidateSize = max(topK, candidate-size)`，再由 `topK` 截断；调大 `candidate-size` 会增加 ES 召回与 RRF 开销，不改变返回数量。
- 阈值/参数都没有评测依据：`0.75`、`RRF k=60`、`candidate-size=20` 是工程起点；面试时要说"可配置、待评测校准"，不能说"经过调优最优"。

### 7.8 测试与验收

- 单测 3 类 14 个（见 5.1）：`RrfFusionTest`（排名融合/去重/limit）、`EsRetrievalQueryBuilderTest`（BM25/kNN 查询形态与过滤）、`RetrievalServiceTest`（9 个分支：VECTOR、HYBRID、权限 4030、无 READY、grounding 边界、Rerank、rerank 未启用 6003、查询向量失败 6003）。
- 验收 `scripts/day3-acceptance-test.py`：**14/14 通过**。覆盖：health/OpenAPI；两个用户；PRIVATE KB；上传 Markdown→READY；HYBRID 返回 `mode=HYBRID`、`hits` 来源属于本次上传文档、`refNo` 连续且不超 `topK`、命中章节包含 `Redis` 与 `预扣库存`；VECTOR + `topK=3` 返回 hits；`topK=21` 返回 4001；非所有者检索 PRIVATE KB 返回 4030。
- 这些测试/验收能证明：检索 API 的契约与权限、READY/`kbId` 过滤、BM25 中文命中、kNN 调用、RRF 融合顺序、grounding 的分支、Rerank 开关语义与 6003 错误映射。**不能证明**：真实语义召回、阈值是否合理、Rerank 是否提升、检索/回答质量。验收没有真实 Rerank 服务，Embedding 仍为 Mock。
- Day 3 目前没有独立的验收报告；证据在 `scripts/day3-acceptance-test.py`、单测与本节。

### 7.9 面试问答（Day 3）

1. **检索一条请求怎么走？** 校验参数 → `requireReadableForRetrieval` → 查 READY 文档 id → 查询向量 → kNN/BM25 各取候选 → RRF（或 VECTOR 直接排序）→ grounding → 可选 Rerank → 截 topK、编 refNo/`chunkId`。
2. **为什么先查 MySQL READY 文档，再让 ES 按 documentId 过滤？** 只返回已成功入库的文档，避免 PENDING/FAILED 或已删除/重索引中的残留 ES 文档；`kbId` + `documentId` 双过滤防止跨库。MySQL 与 ES 仍有短暂窗口，不是强一致。
3. **BM25 与 kNN 各取多少？RRF 为什么用排名？** 默认各取 20，RRF 最多保留 20；RRF 只用排名，避免 BM25 与 kNN 分数尺度不一致时要调权重；k=60 是常用起点，`RrfFusionTest` 固定了行为。
4. **score 是什么？能跨模式比较吗？** VECTOR 是 ES kNN `_score`；HYBRID 是 RRF 分；Rerank 后是 Rerank 分；含义不同，不能直接比大小，只看排序。
5. **grounded 怎么判？为什么 HYBRID 有 BM25 命中就算有依据？** VECTOR 看最大 kNN 分数 ≥0.75；HYBRID 看 BM25 非空或最大 kNN 分数 ≥0.75；这是工程上的折中，HYBRID 门槛较低，阈值未评测校准。grounding 只内部使用，检索 API 不返回。
6. **检索权限为什么是 4030 而不是 4040？** `requireReadableForRetrieval` 为便于验收区分不存在与无权限用 4030；知识库详情仍 4040；代价是已登录用户可探测 PRIVATE KB 是否存在。会话创建/列表也走同一方法。
7. **Rerank 怎么开？失败会降级吗？** `RERANK_ENABLED=true` + base-url（+key/model）；`rerank` 请求字段为 null 时跟随开关；显式 `true` 而开关关闭 → 6003「Rerank 服务未启用」；启用但缺 base-url/调用失败 → 6003「Rerank 服务调用失败」；没有降级/回退。真实服务未联调。
8. **检索失败和"无证据"有什么区别？** 检索失败（ES 不可用 6004、查询向量失败 6003）是错误，HTTP 200 + 业务码或流式 `error`；无证据是检索成功但 grounded=false，对话走固定拒答、不调用 LLM。不要混为一谈。
9. **为什么没有做 query 改写、时间过滤、字段加权？** 当前只做最小可用检索；mapping 无 `createdAt`，`sectionPath` 是 keyword；这些属于后续优化，需要评测数据支撑，不能先声称有效。
10. **Day 3 的 14 项验收能证明什么？** 证明接口/权限/过滤/BM25 中文命中/RRF 顺序/grounding 分支/Rerank 开关；不能证明检索质量、真实 Embedding/Rerank、回答正确性。

### 7.10 Day 3 边界（别夸大）

- 已实现：检索 API、READY/`kbId` 过滤、BM25 + kNN、RRF、可选 HTTP Rerank（默认关闭）、grounding 内部判定、权限、单测 14、验收 14/14。
- 未实现/未验证：真实 Embedding 联调（查询向量仍是 Mock 语义）、真实 Rerank 服务、评测集/Hit@k/Recall@k/MRR、阈值校准、查询改写/多路召回/字段权重、时间过滤、`kb_retrieval_log` 落库、检索缓存、ES 故障降级、别名/重建、ES-MySQL 对账、限流、指标。
- `score`、`grounded` 不外露/不可跨模式比较；`0.75` 与 `k=60` 未调优；HYBRID grounding 宽松（BM25 任一命中）；空知识库直接空 hits；索引缺失报 6004（检索不建索引）。
