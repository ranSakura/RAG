# 分词器 A/B 评测报告（cjk vs IK Analyzer）

> 日期：2026-12-30 · 代码提交：`79687a5` · 范围：**仅检索侧的分词器 A/B 评测与真实 Embedding / LLM 接入验证**。
> 本文保留 cjk → IK 的 A/B 实验与接入验证记录；**完整 Day 5 评测（60 题检索/回答质量、真实 Rerank 检索对比、集成测试与 CI）见 [day5-report.md](day5-report.md)**。本文不包含答案质量评测，也不把 Rerank 作为已验证结论。

## 1. 结论

1. 固定 20 篇语料、30 条问题、topK=5，先用 ES 内置 `cjk` 跑出基线，再切换 `IK Analyzer 8.11.4`（索引 `ik_max_word` / 检索 `ik_smart`），用**同一份**问题、语料、BGE-M3 向量和参数重跑。
2. 变化只发生在直接 BM25 路：`Hit@5` `0.966667 → 1.000000`，`Recall@5` `0.950000 → 1.000000`，`MRR` `0.950000 → 0.983333`。此前唯一 Top5 未命中的 q21（“Embedding 服务如何分批和重试？”）在 IK 下排第 1。
3. API `HYBRID` 与 `VECTOR` 的 Hit@5 / Recall@5 / MRR 在切换前后相同：测试集很小，HYBRID 本来就已饱和；VECTOR 不经过文本分析器，也不应变化。因此**不能**声称“IK 提升了整个 RRF 混合检索效果”，只能说“在这个小规模合成测试集上，IK 修复了一个纯 BM25 的漏召回”。
4. 这是**小型合成语料上的 A/B 证据**，不是生产容量结论，也不代表在真实业务语料上一定更好。

## 2. 测试环境与固定条件

| 项目 | 值 |
| --- | --- |
| 应用 | Spring Boot 3.2.5 / JDK 17，`rag-knowledge-base.jar`（`0.4.0`，代码提交 `79687a5`） |
| Elasticsearch | 8.11.4 single-node，容器 `rag-elasticsearch` |
| IK 插件 | `analysis-ik` 8.11.4，容器内安装并重启后生效 |
| Embedding | 硅基流动（SiliconFlow）`BAAI/bge-m3`，1024 维，OpenAI 兼容 `/embeddings`，batch=16 |
| LLM | DeepSeek `deepseek-flash`（仅用于真实模型接入与问答冒烟，本报告主指标为检索指标） |
| 检索 | `topK=5`；`HYBRID` = BM25 与 kNN 各召回 20 候选后应用层 RRF（k=60）；`VECTOR` 为对照 |
| 语料 | `eval/analyzer/corpus/` 下 20 篇中文 Markdown，每篇 1 个切块（164–315 字符正文） |
| 问题集 | `eval/analyzer/queries.json` 中 30 条，q01–q27 单相关文档，q28–q30 多相关文档；标注以文件名给出 |
| 状态 | KB id=19，文档 id=27–46；评测脚本把本地用户/KB 状态放在 `.tmp/analyzer-eval-state.json`（不入库，含临时用户口令） |
| 配置 | `.env` 中 `EMBEDDING_PROVIDER=openai`、`LLM_PROVIDER=openai`；密钥不入库，本文不记录 |

固定输入摘要（SHA-256）：

- queries：`59b27a55112b4ffb5fe749d9371722938aced4afdd77133b66e1101d68b1dc9f`
- corpus：`9563bea3610108574d19c9cb57cdaeab754d2b420e3d1c6e549cbb6aab7097f2`

## 3. 评测方法

1. `scripts/eval_analyzer.py ingest`：注册评测用户、创建 PRIVATE 知识库、上传 20 篇 Markdown 并等待 `READY`。
2. 基线阶段索引 mapping 为 `content/documentName: cjk`，`python -X utf8 scripts/eval_analyzer.py run --label cjk-baseline`。脚本对每条问题分别调用：
   - 应用 `POST /api/v1/knowledge-bases/{kbId}/retrieval`：`mode=HYBRID`；
   - 同一接口：`mode=VECTOR`（对照；不经过文本分析器）；
   - ES 直查 `POST /kb_chunks/_search`：`match content` + `filter term kbId`，作为纯 BM25 路。
3. 删除 `kb_chunks` 索引；安装 IK 8.11.4，应用以 `ik_max_word`（索引）+ `ik_smart`（检索）重建索引；`reindex` 同一批文档，再以同一问题集、同一脚本跑 `--label ik`。
4. 指标：`Hit@5`（前 5 条至少命中一条相关文档）、`Recall@5`（多相关文档时前 5 条命中的相关文档占比）、`MRR`（第一条相关结果的排名倒数）；按 30 条问题取平均。每条问题按文件名匹配标注文档。

## 4. 结果

### 4.1 总览

| 系统 | 指标 | cjk 基线 | IK | 变化 |
| --- | --- | ---: | ---: | --- |
| API `HYBRID` | Hit@5 | 1.000000 | 1.000000 | 不变 |
| API `HYBRID` | Recall@5 | 1.000000 | 1.000000 | 不变 |
| API `HYBRID` | MRR | 0.983333 | 0.983333 | 不变 |
| API `HYBRID` | 平均延迟 | 248.00 ms | 232.10 ms | 单次测量，不能当性能结论 |
| API `HYBRID` | P95 延迟 | 481 ms | 449 ms | 单次测量，不能当性能结论 |
| API `VECTOR`（对照） | Hit@5 | 1.000000 | 1.000000 | 不变（不涉及文本分析器） |
| API `VECTOR`（对照） | Recall@5 | 1.000000 | 1.000000 | 不变 |
| API `VECTOR`（对照） | MRR | 0.983333 | 0.983333 | 不变 |
| API `VECTOR`（对照） | 平均延迟 | 223.33 ms | 197.47 ms | 单次测量，噪声 |
| ES 直接 BM25 | Hit@5 | 0.966667 | 1.000000 | **+0.033333** |
| ES 直接 BM25 | Recall@5 | 0.950000 | 1.000000 | **+0.050000** |
| ES 直接 BM25 | MRR | 0.950000 | 0.983333 | **+0.033333** |
| ES 直接 BM25 | 平均延迟 | 24.96 ms | 22.52 ms | 单次测量，不能当性能结论 |
| ES 直接 BM25 | P95 延迟 | 34.42 ms | 36.11 ms | 单次测量，不能当性能结论 |

原始结果：[cjk-baseline.json](../eval/analyzer/results/cjk-baseline.json)、[ik.json](../eval/analyzer/results/ik.json)。

### 4.2 差异定位

- 逐条对比后，`api_hybrid`、`api_vector` 的 `first_relevant_rank` 在两次运行中完全一致；唯一变化是 `es_bm25` 的 **q21**：
  - q21：`Embedding 服务如何分批和重试？`
  - cjk：Top5 未命中（`first_relevant_rank = None`）
  - IK：第 1 名命中
- 不变的 Top5 非完美项：`api_hybrid` 的 q29（第 2 名命中），`api_vector` 的 q15（第 2 名命中），`es_bm25` 的 q29（第 2 名命中）。这些来自 RRF/排序本身，不是分词器导致。

### 4.3 分词观察

对“中华人民共和国国歌”：

| 分析器 | 切分 |
| --- | --- |
| `cjk` | 中华 / 华人 / 人民 / 民共 / 共和 / 和国 / 国国 / 国歌 |
| `ik_smart` | 中华人民共和国 / 国歌 |
| `ik_max_word` | 中华人民共和国 / 中华人民 / 中华 / 华人 / 人民共和国 / 人民 / 共和国 / 共和 / 国 / 国歌 |

IK 的词边界更接近中文词语，这是本次 q21 改善的合理机制；但 `ik_max_word` 索引词项更多，索引体积与查询匹配面也更大。结论应保持为“本数据集上 BM25 漏召回减少”，而不是“普遍更优”。

## 5. 真实 Embedding / LLM 接入验证

- Embedding：硅基流动 `BAAI/bge-m3` 返回 1024 维向量；实测 q01 的 `VECTOR` API 返回命中（`score` 为归一化相似度）。应用侧 `EmbeddingService` 校验维度 1024。
- LLM：DeepSeek `deepseek-flash` 已通过真实非流式问答与 SSE 路径验证。`OpenAiCompatibleChatClient` 请求新增 `stream_options.include_usage=true`，可拿到 usage。
- 真实 RAG 非流式冒烟（KB 19，q01）：回答正确引用 `[1]`，citation 指向 `27:0`（`01-bm25-basics.md` 的 BM25 基础段），usage = prompt 840 / completion 253，`latencyMs=1887`，`model=deepseek-flash`。原始记录在工作区 `.tmp/rag-real-chat-smoke.json`（不入库）。
- 使用真实 BGE-M3 + DeepSeek 配置后，Day 2 / Day 3 / Day 4 验收脚本分别重跑：`35/35`、`14/14`、`27/27`。
- **本报告 A/B 阶段 Rerank 未启用**；后续 Day 5 已用真实 SiliconFlow `BAAI/bge-reranker-v2-m3` 做过检索对比（检索 Hit@5 0.833333 → 0.904762），但未做带答案评测，最终本地配置保持 `RERANK_ENABLED=false`。详见 [day5-report.md](day5-report.md)。

## 6. 复现命令

在 `RAG/` 目录、应用已启动且真实模型 `.env` 已生效时：

```powershell
# 1) 基线（cjk 索引时）
python -X utf8 scripts/eval_analyzer.py ingest
python -X utf8 scripts/eval_analyzer.py run --label cjk-baseline

# 2) 切换 IK：安装 analysis-ik 8.11.4，更新 mapping 为 ik_max_word/ik_smart 并重建索引后
python -X utf8 scripts/eval_analyzer.py reindex
python -X utf8 scripts/eval_analyzer.py run --label ik

# 3) 单元测试
.\mvnw.cmd -s ..\.tmp\mvn-settings.xml clean package
```

IK 插件不属于仓库依赖，需按 ES 版本单独安装（本机 ES 8.11.4 → analysis-ik 8.11.4）。

## 7. 限制

- 语料和问题都是为本次分词器 A/B 合成的小规模数据，**不是用户真实语料**；每条问题只有一个或两个标注文档，指标方差大。
- 只改了分词器，BM25 的 k1/b、候选数、RRF k、topK、grounding 阈值 0.75 均未调参；`api_hybrid` 已饱和，无法体现排序差异。
- 只做单次运行；延迟变化包含机器负载噪声（本机 Docker/ES 与应用同机），不能作为性能提升证据。
- 本报告不做答案质量、引用准确率、拒答正确率或 LLM 成本评测；这些已由 [day5-report.md](day5-report.md) 的固定 60 题实验覆盖，但仍为小规模合成集与规则指标。
- `kb_retrieval_log` 仍未写入；脚本把每次运行的 hits、分数与延迟保存在结果 JSON 中，未写数据库。
