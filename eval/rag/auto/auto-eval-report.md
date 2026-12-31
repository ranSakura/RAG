# RAG 自动评测报告

- 生成时间：2026-12-31T15:54:39.373008+00:00
- 被测服务：http://127.0.0.1:8080
- 知识库：auto-eval-final-1231235403f796
- 自动生成问题数：8（6 单文档 + 2 多文档）
- 文档数：6；切片配置：`default`=600/80/1200、`compact`=400/60/800
- 检索策略：VECTOR, HYBRID, HYBRID_RERANK；topK=5
- 评测方式：问题由 LLM 根据知识库中的文档自动生成；检索命中按来源文档是否全部出现在 topK 判定；答案由独立 LLM judge 按参考答案判 `correct/partial/wrong`。
- 成本：按输入 1 元/百万 token、输出 4 元/百万 token 估算，未计缓存折扣、Embedding/Rerank 费用和索引重建费用；实际账单以平台为准。

## 1. 文档与数据集

| 文档 | documentId | 初始 chunks |
|---|---:|---:|
| 14-learning-day2-ingest.md | 91 | 52 |
| 15-learning-day3-retrieval.md | 92 | 25 |
| 16-learning-day4-chat.md | 93 | 40 |
| 07-day3-report.md | 94 | 29 |
| 08-day4-report.md | 95 | 44 |
| 09-resume-project.md | 96 | 54 |

数据集生成 token：22753 input + 704 output。

| ID | 类型 | 问题 | 参考答案 | 来源文档 |
|---|---|---|---|---|
| s01 | single_doc | 文档上传后，如果消息发送失败，上传事务会回滚吗？文档和任务会处于什么状态？ | 不会回滚。发送发生在事务提交之后，发送失败只记录 error 日志，文档和任务已经提交并保持 PENDING 状态，由恢复调度负责补发。 | 14-learning-day2-ingest.md |
| s02 | single_doc | 在 Day 3 的检索接口中，如果请求的 rerank 为 true，但 Rerank 服务未启用，会在权限校验之前还是之后返回错误？返回什么错误码？ | 会在权限校验之前返回错误，错误码为 6003，提示“Rerank 服务未启用”。 | 15-learning-day3-retrieval.md |
| s03 | single_doc | 在 Day 4 的对话流程中，如果检索没有找到足够证据，系统会怎样处理？ | 系统不会调用 LLM，而是直接返回可配置的固定拒答文案（默认“知识库中没有足够依据”），citations 为空、usage 为 0/0、model 为 null，并照常将助手消息落库、推进会话。 | 16-learning-day4-chat.md |
| s04 | single_doc | 检索接口的 topK 参数允许的取值范围是多少，超出范围会返回什么错误码？ | topK 的取值范围是 1–20，默认值为 5；非法 topK（如 21）会返回错误码 4001。 | 07-day3-report.md |
| s05 | single_doc | 在 Day 4 的检索增强问答流程中，如果检索结果没有足够依据，系统会返回什么固定拒答内容？此时会调用 LLM 吗？ | 系统会返回固定拒答“知识库中没有足够依据”，并且不调用 LLM；usage 为 0/0、model 为 null，助手消息仍会持久化。 | 08-day4-report.md |
| s06 | single_doc | RAG 知识库后端在 cjk 与 IK 8.11.4 分词器的 A/B 评测中，BM25 的 Hit@5、Recall@5 和 MRR 分别从多少提升到多少？ | BM25 的 Hit@5 从 0.966667 提升到 1.0，Recall@5 从 0.95 提升到 1.0，MRR 从 0.95 提升到 0.983333。 | 09-resume-project.md |
| m01 | multi_doc | 在知识库检索接口中，如果某个文档刚上传、尚未完成异步入库，它会不会被检索到？请结合文档从上传到 READY 的入库流程和检索时的过滤条件说明。 | 不会。上传后文档先以 PENDING 状态写入，只有异步入库链路完成解析、切块、Embedding 和索引后，文档才会变为 READY；检索时会先查询该知识库的 READY 文档 ID，若没有 READY 文档则直接返回空 hits，不进行向量生成或 ES 查询。 | 14-learning-day2-ingest.md、15-learning-day3-retrieval.md |
| m02 | multi_doc | 在知识库问答中，如果检索没有找到足够依据，系统会怎样处理？此时返回的模型和 token 用量是什么？ | 检索接口本身不返回 grounded 字段，grounding 只在对话内部判断；无证据时不调用 LLM，直接固定拒答，citations 为空，并照常落库和推进会话。此时 model 为 null，usage 为 0/0。 | 15-learning-day3-retrieval.md、16-learning-day4-chat.md |

## 2. 切片配置对比

| 配置 | chunkSize | overlap | parentSize | 各文档 chunks |
|---|---:|---:|---:|---|
| default | 600 | 80 | 1200 | 91:52,92:25,93:40,94:29,95:44,96:54 |
| compact | 400 | 60 | 800 | 91:78,92:38,93:60,94:46,95:63,96:80 |

## 3. 检索策略与答案质量

| 配置 | 模式 | Hit@5 | 答案准确率 | correct/partial/wrong | 平均回答延迟(ms) | 回答 tokens | judge tokens | 估算成本(元) |
|---|---|---:|---:|---|---:|---|---:|---:|
| default | VECTOR | 0.750 | 0.875 | 7/1/0 | 2064.38 | 23673+3343 | 3555+50 | 0.0408 |
| default | HYBRID | 0.625 | 0.625 | 5/3/0 | 2538.62 | 24095+3166 | 3562+50 | 0.0405 |
| default | HYBRID_RERANK | 0.750 | 1.000 | 8/0/0 | 3111.88 | 24066+3713 | 3750+52 | 0.0429 |
| compact | VECTOR | 0.750 | 0.750 | 6/2/0 | 2249.5 | 18085+3795 | 3954+51 | 0.0374 |
| compact | HYBRID | 0.750 | 0.750 | 6/2/0 | 2263.25 | 17494+3274 | 3641+52 | 0.0344 |
| compact | HYBRID_RERANK | 0.875 | 1.000 | 8/0/0 | 2454.5 | 17880+2967 | 3425+51 | 0.0334 |

## 4. 解读与限制

- 这是自动生成的小样本回归评测，用于快速比较参数/策略，不能替代固定 60 题人工标注评测；生成问题、judge 和被测 LLM 都可能引入偏差。
- `default` 配置复用上传时的初始索引（600/80/1200）；其余配置通过 reindex 参数重建。重建索引本身也会调用 LLM 重新生成摘要，因此不在上表的回答 token 成本中。
- `HYBRID_RERANK` 需要服务启动时 `RERANK_ENABLED=true` 并配置 Rerank 服务。
- 最可靠的对比应固定数据集、重复运行并关注置信区间；当前结果适合做工程回归与面试说明。
