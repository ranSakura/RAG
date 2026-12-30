# Learning guide: RAG map

## 2. RAG 最小知识地图（先建立框架，后面逐日填充）

RAG（Retrieval-Augmented Generation）的基本问题："模型不知道我的文档，所以先从文档里找出相关片段，再让模型基于这些片段回答。"

```text
离线阶段（入库）：
文档 → 解析 → 清洗/切块 → Embedding（向量化）→ 存索引（BM25 倒排 + 向量）

在线阶段（查询）：
用户问题 → 查询改写（可选）→ 检索候选（BM25 / 向量 / 混合）→ Rerank（可选）
       → 组装上下文 + Prompt → LLM 生成 → 引用 / 拒答 → 流式返回
```

- **Chunk**：切块。太小丢上下文，太大检索不准、费用高；本项目默认 600 字符 / 80 overlap，按解析块分别切，边界优先找标点/换行/空白（实现见 6.7）。`tokenCount` 只是估算值，不是模型真实 tokenizer。
- **Embedding**：把文本映射成向量；相似度常用余弦相似度。模型、维度、归一化方式必须匹配索引 mapping。本项目 Mock Provider 输出 1024 维、L2 归一化；OpenAI 兼容 Provider 已写好但**没有用真实 Key 联调**；Day 3 的查询向量也走同一个 Provider（默认 Mock）。
- **BM25**：基于词的倒排检索，擅长精确术语、编号；中文需要合适分词器。ES 的 `content` 字段已使用 `cjk` analyzer；Day 3 的 `EsRetrievalQueryBuilder` 对 `content` 做 `match` 查询，并叠加 `kbId` + READY `documentId` 过滤；没有字段加权、查询改写或多字段检索。
- **向量检索（kNN）**：擅长语义相近但词面不同的表达。ES 的 `contentEmbedding`（dense_vector，1024 维，cosine）在 Day 3 由 `EsChunkSearcher.searchKnn` 查询，`num_candidates = min(10000, max(100, size*5))`，`k` 为候选数（默认 20）。
- **混合检索（Hybrid）**：同时取两路候选，用 RRF 合并；RRF 的直觉是"两路都靠前的片段优先"。Day 3 已实现：BM25 top 20 + kNN top 20，RRF `score = Σ 1/(60 + rank)`；`VECTOR` 模式只走 kNN。
- **Rerank**：对少量候选做更精细的交叉编码打分，可选但增加延迟/成本。Day 3 已实现可选 HTTP Rerank（`RERANK_ENABLED=false` 默认关闭；启用需 base-url；未用真实服务验证）；未启用时显式 `rerank=true` 返回 6003，启用但缺 base-url / 调用失败也是 6003，没有降级。
- **引用**：回答中的 `[1]` 之类必须能对应到实际返回的 chunk；无效引用不能被模型伪造。Day 4 已实现：`CitationParser` 只保留 `1..K` 中存在的编号、按首次出现去重；无效/越界编号被丢弃并 warn；**不校验引用内容是否真的支持该句**。
- **拒答**：没有检索到足够证据时明确说"资料中没有找到"比胡编更重要。Day 4 已实现：检索无证据时不调用 LLM，直接固定拒答并落库（usage 0/0、model null）；但"有证据"只按 BM25 命中或向量阈值判定，不等于回答正确。
- **评测**：不能只凭主观"看起来不错"；要有固定问题集、标注、指标与可比实验。仍是 Day 5 规划；当前没有评测集/报告，检索与回答质量没有数据。

到 Day 4 结束，**离线阶段**的"解析 → 切块 → Embedding → 写 MySQL chunk 与 ES 索引"与**在线阶段**（检索 → Rerank（可选）→ grounding → Prompt → LLM（默认 Mock）→ 引用/拒答 → 会话/消息 → SSE）都已可以跑通；但 Embedding 与 LLM 默认是 Mock，Rerank 没有真实服务，**还没有离线评测**。面试中可以说"实现了异步文档入库 + 检索 + 引用问答的完整链路（默认 Mock 模型）"，不能说"接入了真实模型、检索/回答效果好"。
