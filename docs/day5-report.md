# Day 5 报告：完整评测与工程化验证

> 日期：2026-12-30 · 代码基线：`0.4.0` / `bb82b0e` · CI/集成测试提交：`ccb2e3a` · CI YAML 修复：`8943705` · 评测数据与脚本提交：`e0cc302`
> 范围：RAG 的 Day 5 完整评测（检索 + 回答质量 + 拒权/权限检查）与工程化（Testcontainers 集成测试 + GitHub Actions CI）。
> 本报告只记录已经执行过的验证；未执行的内容在“边界”中明确列出。

## 1. 结论摘要

1. **检索评测完成**：60 题评测集（42 道可回答、14 道不可回答、4 项权限检查），28 篇文档 / 333,573 字符 / 769 个 chunk。topK=5 时：
   - `VECTOR`：Hit@5 0.690476、Recall@5 0.607143、MRR 0.492857；
   - `HYBRID`（BM25 + kNN + RRF）：0.833333 / 0.761905 / 0.586905；
   - `HYBRID_RERANK`（真实 SiliconFlow `BAAI/bge-reranker-v2-m3`）：0.904762 / 0.797619 / 0.721032。
   在该合成集上，HYBRID 优于 VECTOR，启用 Rerank 后检索排序继续提升；但 Rerank 平均延迟从 280.62ms 增至 580.02ms，且样本量小，不能外推生产效果。
2. **回答质量评测完成（无 Rerank）**：`HYBRID` + DeepSeek `deepseek-flash` 最终轮 v4 共 56 次回答（42 可回答 + 14 不可回答），**chat_errors=0、chat_retries=1**；42/42 个可回答问题的回答均带引用；引用精确率 0.238994（38 个正确引用 / 159 个引用）、引用覆盖率 0.761905；14/14 不可回答问题均含拒答表达，其中 4 条在拒答时仍带引用；9 条可回答回答包含宽泛拒答措辞（多为解释拒答机制或部分回答，需人工复核）。
3. **发现并定位了真实模型稳定性问题**：DeepSeek `deepseek-flash` 默认思考模式的 reasoning token 会占用 `LLM_MAX_TOKENS`；在本机 `LLM_MAX_TOKENS=1024` 时，部分问题以空 `content` 结束，触发客户端 `6003`。最终评测使用 `.env` 的 `LLM_MAX_TOKENS=4096`、`LLM_TIMEOUT_SECONDS=120`，并在评测脚本中增加最多 2 次重试；v4 无需重试解决所有问题（仅 1 次重试、0 最终错误）。**这尚未改应用默认值 1024，属于已记录的限制。**
4. **工程化完成**：默认 `mvn test` 为 88 个单元测试；`-Pintegration` 新增 12 个真实依赖集成测试（`IntegrationFlowIT` 10 个 + `FailureRecoveryIT` 2 个），本机使用 Testcontainers 2.0.5 跑通（2 分 45 秒）。新增 GitHub Actions 工作流，执行单测与集成测试；GitHub Actions 已实跑通过（run `52763375978`，commit `8943705`：88 单测 + 12 集成测试）。
5. **仍未完成/未证明**：真实 Rerank 的带答案评测；人工语义正确性标注；高并发/容量压测；`kb_retrieval_log` 落库；生产级可观测性；IK 插件在集成测试容器内的验证（IT 使用 cjk，默认映射仍为 IK，由单测覆盖）。

## 2. 评测数据与固定条件

| 项目 | 值 |
| --- | --- |
| 文档语料 | 从 `bb82b0e` 的 README、架构/API/数据模型/学习文档、后端基础与技术文档中抽取 28 篇，共 333,573 字符，入库切分 769 个 chunk；保存于 `eval/rag/corpus/` |
| 问题集 | `eval/rag/dataset.jsonl`，60 条：`single_doc` 30、`multi_doc` 12、`unanswerable` 14、`permission` 4 |
| 标注 | 每条含 `relevant_chunk_ids`、`reference_answer`、`reference_answer_source`、`generated_at` 等；可回答题标注 1–2 个相关 chunk；参考答案由 DeepSeek Flash 生成，仅作为评测上下文，不是人工金标 |
| 数据集摘要 | 语料 SHA `25d5a0a…`、manifest SHA `8fb5c042…`、dataset SHA `8b024f6edfc9f06b0274c1a7b2404237532e9dbc94b41e146961bbc6078c4bf6` |
| 评测知识库 | KB id=24；文档 id=52–79（28 篇 READY）；状态保存在 `.tmp/rag-eval-state.json`（不入库） |
| Embedding | SiliconFlow `BAAI/bge-m3`，1024 维，batch=16 |
| LLM | DeepSeek `deepseek-flash`；最终答案评测本地 `.env` 设置 `LLM_MAX_TOKENS=4096`、`LLM_TIMEOUT_SECONDS=120` |
| Rerank | SiliconFlow `BAAI/bge-reranker-v2-m3`；真实探针返回 HTTP 200；仅用于 `HYBRID_RERANK` 检索对比；最终 `.env` 的 `RERANK_ENABLED=false` |
| 检索 | Elasticsearch 8.11.4，`kb_chunks`，IK Analyzer 8.11.4；topK=5；候选数 20；RRF k=60 |
| 评测脚本 | `RAG/scripts/eval_rag.py`（`ingest` / `reindex` / `run`）；结果在 `eval/rag/results/` |

## 3. 检索评测

### 3.1 方法

评测脚本对除权限题外的每条问题调用真实 API `POST /api/v1/knowledge-bases/{kbId}/retrieval`，分别运行 VECTOR、HYBRID 和 HYBRID_RERANK。指标定义：

- **Hit@5**：前 5 条命中至少一个相关 chunk 的问题占比；
- **Recall@5**：前 5 条命中的相关 chunk 数 / 该题标注的相关 chunk 数，按题平均；
- **MRR**：第一条相关结果的排名倒数，按题平均；
- **权限检查**：非所有者检索、创建会话、读消息、提问 4 项均须被拒绝（业务码 4030）。

延迟来自检索响应中的 `latencyMs`，单次运行、包含 56 次检索（14 道不可回答也执行检索）；不是压测吞吐或生产 P95。

### 3.2 结果

| 模式 | Hit@5 | Recall@5 | MRR | 延迟均值 / P50 / P95（ms） | 权限 |
| --- | ---: | ---: | ---: | ---: | ---: |
| VECTOR | 0.690476 | 0.607143 | 0.492857 | 311.18 / 311 / 425 | 4/4 |
| HYBRID | 0.833333 | 0.761905 | 0.586905 | 280.62 / 268 / 392 | 4/4 |
| HYBRID_RERANK | 0.904762 | 0.797619 | 0.721032 | 580.02 / 562 / 734 | 4/4 |

分组（回答数：单文档 30，多文档 12）：

| 模式 | 单文档 Hit/Recall/MRR | 多文档 Hit/Recall/MRR |
| --- | ---: | ---: |
| VECTOR | 0.700000 / 0.700000 / 0.506667 | 0.666667 / 0.375000 / 0.458333 |
| HYBRID | 0.866667 / 0.866667 / 0.620556 | 0.750000 / 0.500000 / 0.502778 |
| HYBRID_RERANK | 0.933333 / 0.933333 / 0.769444 | 0.833333 / 0.458333 / 0.600000 |

原始结果：[full-vector-v1.json](../eval/rag/results/full-vector-v1.json)、[full-hybrid-v1.json](../eval/rag/results/full-hybrid-v1.json)、[full-hybrid-rerank-v1.json](../eval/rag/results/full-hybrid-rerank-v1.json)。

### 3.3 解读

- HYBRID 相比 VECTOR 同时改善单文档和多文档检索，说明 BM25 补充了向量召回的不足；在这个 60 题小集上收益明显。
- Rerank 带来 Hit@5 +0.0714、MRR +0.134127，但多文档 Recall@5 从 0.500000 略降到 0.458333（12 题样本；Hit@5 仍从 0.75 提升到 0.833333）。这提示“重排提高首位命中”与“多相关文档的完整覆盖”不是同一个目标，样本小也可能是波动。
- HYBRID 仍有 7/42 道题 Top5 未命中相关 chunk；多文档召回只有 0.5。评测集和 1–2 个相关 chunk 的窄标注会放大误差，不能据此给出“生产召回可靠”的结论。
- Rerank 的 580ms 是单次运行，约为 HYBRID 的 2.1 倍；未做并发/冷启动/成本分析。

## 4. 回答质量评测（HYBRID + DeepSeek Flash，无 Rerank）

### 4.1 方法与最终轮口径

- 最终结果文件：[full-hybrid-answers-v4.json](../eval/rag/results/full-hybrid-answers-v4.json)，对应 `generated_at` 2026-12-30T12:54:48Z。
- 60 条评测数据中除 4 条 permission 外，56 条调用真实问答 API（`stream=false`）：42 条可回答 + 14 条不可回答；每题独立会话，等待回答完成。
- 引用精确率 = 回答引用的 chunk 中命中标注相关 chunk 的比例（按全部回答的引用汇总）；引用覆盖率 = 每题相关 chunk 被正确引用的比例的均值（只统计可回答 42 题）；严格拒答（`system_refusal`）指返回固定拒答文本且无引用；`answerable_refusal_mentions` 是宽泛拒答短语命中计数，仅作观察项。

### 4.2 最终轮指标

| 指标 | 值 | 说明 |
| --- | ---: | --- |
| chat_errors / chat_retries | 0 / 1 | v4 仅 1 次重试（m03，attempt=2），无最终错误 |
| answered | 56 | 42 可回答 + 14 不可回答 |
| answerable_answered | 42/42 | 所有可回答题都返回非空回答 |
| answerable_with_citations | 42/42 | 所有可回答题均带引用 |
| citation_precision | 0.238994 | 159 个引用中 38 个命中标注相关 chunk |
| citation_coverage | 0.761905 | 可回答题的相关 chunk 被引用比例的均值 |
| refusal_accuracy | 1.000000 | 14/14 不可回答回答含拒答表达 |
| false_refusal_rate | 0.000000 | 按严格 `system_refusal` 统计，无完全拒答的可回答题 |
| answerable_refusal_mentions | 9 | s07/s08/s17/s28/m01/m03/m06/m07/m12；宽泛出现拒答措辞，需人工复核 |
| unanswerable_with_citations | 4 | u01/u10/u11/u14：拒答/部分回答同时引用背景资料 |
| 回答延迟均值 / P50 / P95（ms） | 2985.04 / 2007 / 7371 | 含 1 次重试；单次运行 |
| token 用量 | prompt 88,945 / completion 27,593 | 56 次回答合计；deepseek-flash |

分类别：单文档 citation_precision 0.250000、coverage 0.866667；多文档 precision 0.218182、coverage 0.500000。单文档引用覆盖率明显更好，多文档仍是薄弱项。

### 4.3 稳定性迭代与根因

| 轮次 | 结果文件 | chat_errors | 说明 |
| --- | --- | ---: | --- |
| v1 | `full-hybrid-answers-v1.json` | 7 | 模型调用返回空内容（6003）；无应用侧重试 |
| v2 | `full-hybrid-answers-v2.json` | 4 | 在评测脚本中加入重试后的早期尝试 |
| v3 | `full-hybrid-answers-v3.json` | 3 | 仍有 3 题在重试后失败 |
| v4 | `full-hybrid-answers-v4.json` | 0 | JSON 中直接探针确认 DeepSeek Flash 思考模式占满 1024 token，content 为空；本地 `.env` 提高 `LLM_MAX_TOKENS=4096` 后运行 v4 |

直接 API 探针（不经过本项目代码）曾观察到：`content` 为空、`reasoning` 约 2,000 token、`finish_reason=length`、completion_tokens=1024。因此根因不是检索失败，而是**模型输出预算 + thinking 模式**。评测脚本的重试只缓解故障；真正的修复是给模型足够预算或关闭 thinking（DeepSeek 文档的 `thinking.type=disabled` 选项，本项目未接入）。当前应用默认 `LLM_MAX_TOKENS=1024` 尚未修改，接 DeepSeek thinking 模型时必须显式提高，否则可能重复出现空回答。

### 4.4 怎么读这些数字

- **引用精确率不是事实正确率。** 规则只检查 `[n]` 是否落在标注的相关 chunk；回答为完整说明可能引用 5 个 chunk，而标注只有 1–2 个，precision 会偏低；反过来，引用命中也不保证结论正确。报告不使用“回答准确率 76%”这类说法。
- **42/42 带引用**只说明每个可回答回答至少包含一个编号引用，不代表每个引用都正确。
- **拒答指标不是全自动质量金标。** `refusal_accuracy=1.0` 基于拒答短语；拒答中引用背景资料（4 条）仍需人工判断是否礼貌、准确、没有自相矛盾；9 条可回答回答含宽泛拒答措辞（如 s08 讨论拒答机制本身、s17/m03 部分拒答）不等于系统在应回答时拒答。
- **评测结果没有经过人工逐题语义评分**，也没有多模型/多随机种子重复。所有数字只能作为当前小规模合成集的基线证据。

## 5. 工程化：集成测试与 CI

### 5.1 单元测试与集成测试

| 项目 | 结果 | 证据/说明 |
| --- | --- | --- |
| 默认单元测试 | **88 / 88**，21 个测试类 | 不启动 Spring 上下文；测试类数量或包名不变 |
| 集成测试 | **12 / 12** | `IntegrationFlowIT` 10 + `FailureRecoveryIT` 2；真实 MySQL 8.0 / RabbitMQ 3.13 / Elasticsearch 8.11.4 容器 |
| 集成测试启动方式 | Testcontainers 2.0.5 | 本机 Docker Desktop 需 `DOCKER_HOST=npipe:////./pipe/dockerDesktopLinuxEngine`；CI runner 使用默认 Docker |
| 命令 | `.\mvnw.cmd -B -s ..\.tmp\mvn-settings.xml verify -Pintegration` | 本地需 Docker 权限；最终本地运行 2 分 45 秒，BUILD SUCCESS |

集成测试覆盖：

- `IntegrationFlowIT`（10 个场景）：Flyway V1/V2、ES mapping（cjk 测试覆盖、dense_vector 1024）、认证与知识库权限、Markdown 上传到 READY、VECTOR/HYBRID 检索命中、非流式回答与引用/消息落库、无依据拒答、SSE 顺序（delta→citations→done）、SSE 拒答、reindex、删除清理（ES/chunk/task/文件）以及再次操作返回 4040。
- `FailureRecoveryIT`（2 个场景）：Mock 失败场景 → `FAILED` 无残留 → reindex 恢复成功；重复发送旧入库消息的幂等性（停 listener、重发、检查队列、恢复后 task 保持 SUCCESS 且 chunk/ES 不重复）。
- 测试容器通过动态属性强制 `EMBEDDING_PROVIDER=mock` / `LLM_PROVIDER=mock` 并清空 API key，不会读取 `.env` 的真实密钥；`RERANK_ENABLED=false`。ES 使用内置 `cjk`（标准镜像不带 IK 插件）；应用默认仍为 IK，由映射单测覆盖。

### 5.2 GitHub Actions

- 工作流：[RAG/.github/workflows/ci.yml](../.github/workflows/ci.yml)；触发 `push` main 分支与所有 `pull_request`；Ubuntu + Temurin JDK 17 + Maven 缓存；40 分钟超时；不包含任何真实密钥。
- 步骤：`./mvnw -B test` → `./mvnw -B verify -Pintegration`；始终上传 surefire/failsafe 报告。集成测试由 Testcontainers 在 runner 内置 Docker 上启动依赖。
- **状态**：GitHub Actions 已实跑通过：run `52763375978`（commit `8943705`，88 单测 + 12 集成测试）；首次 run `52762878813` 因工作流 step name 含冒号导致 YAML 解析失败、0 jobs，修复见 §5.3。

### 5.3 发现的工程问题与修复

1. **Testcontainers 版本**：Spring Boot 3.2.5 BOM 管理的 Testcontainers 1.19.7 在本机 Docker Desktop 29 的 named-pipe 握手上返回 HTTP 400，无法发现 Docker；升级到 2.0.5（显式覆盖版本）并调整模块坐标/包名后解决。
2. **ES 8 默认安全与 URL scheme**：Testcontainers 2.0.5 的 Elasticsearch 容器默认带安全配置，且 `getHttpHostAddress()` 返回 `host:port`；集成测试环境显式关闭 `xpack.security.enabled`，并把 URL 拼成 `http://host:port`。
3. **ES mapping 断言**：当 search_analyzer 与 analyzer 相同时 ES 会省略该字段；测试允许 field 缺失并回退到 analyzer 断言。
4. **failsafe 重复执行**：复用 Spring Boot parent 预设的 `default` execution，而不是再声明一份，避免集成测试跑两遍。
5. **模型空回复**：见 §4.3；通过 `.env` 预算与最大重试验证，应用默认配置未改。
6. **GitHub Actions 工作流 YAML**：首次推送后 run `52762878813`（commit `e4b1932`）立即失败且未创建 job；根因是两个 step name 含未加引号的冒号，导致 YAML 无法解析。给 step name 加引号并提交 `8943705` 后，run `52763375978` 的 88 个单测与 12 个集成测试全部通过。

## 6. 复现

### 6.1 单元测试与集成测试

```powershell
# RAG/ 目录，JDK 17
.\mvnw.cmd -B test
# Windows 本机 Docker Desktop：
$env:DOCKER_HOST='npipe:////./pipe/dockerDesktopLinuxEngine'
.\mvnw.cmd -B verify -Pintegration
# Linux / GitHub Actions：
./mvnw -B verify -Pintegration
```

Testcontainers 需要可连接 Docker daemon 并能拉取 MySQL 8.0、RabbitMQ 3.13、Elasticsearch 8.11.4 镜像；首次运行会拉镜像，耗时更长。

### 6.2 评测

应用以真实 `.env` 启动后，在 `RAG/` 下：

```powershell
python -X utf8 scripts\eval_rag.py ingest
python -X utf8 scripts\eval_rag.py run --mode VECTOR --label full-vector-v1
python -X utf8 scripts\eval_rag.py run --mode HYBRID --label full-hybrid-v1
# 启用真实 Rerank 配置并重启应用后：
python -X utf8 scripts\eval_rag.py run --mode HYBRID_RERANK --label full-hybrid-rerank-v1
# 关闭 Rerank，保证 LLM_MAX_TOKENS 足够：
python -X utf8 scripts\eval_rag.py run --mode HYBRID --with-answers --label full-hybrid-answers-v4
```

脚本需要外部创建的评测用户/KB 状态与仓库评测语料；`.env` 密钥不入库。评测脚本与数据集在提交 `e0cc302`，应用功能代码基线在 `bb82b0e`，CI/集成测试在 `ccb2e3a`（CI YAML 修复 `8943705`）。

## 7. 限制与后续

- **样本小且为合成集**：60 题、28 篇文档，标注 1–2 个相关 chunk，参考答案由 LLM 生成；single/multi 分组样本更小；结果方差和标注误差未量化。
- **只做了单次运行**：延迟受本机负载、模型服务和单机部署影响，不是生产容量或 SLA。
- **Rerank 未纳入回答质量评测**；真实 Rerank 服务只用于检索对比，当前 `.env` 最终关闭；不能声称 Rerank 提升了回答质量。
- **没有人工语义评测**：引用 precision/coverage 和拒答准确率都是规则指标；4 条 unanswerable 带引用、9 条 answerable 含宽泛拒答措辞未人工裁决。
- **没有改应用 LLM 默认配置**：`LLM_MAX_TOKENS` 默认仍为 1024；DeepSeek thinking 模式下的空回复风险在生产配置中仍需处理（例如按模型设置足够预算或关闭 thinking）。
- **CI 已实跑通过（run `52763375978`，commit `8943705`）**；工作流没有真实 API 集成测试，仅 Mock provider + 容器化依赖。
- **集成测试仅用 cjk**：未在容器中安装 IK 插件；IK 默认 mapping 由单测覆盖，真实 IK 检索评测见 [评测报告](evaluation-report.md)。
- **未完成**：`kb_retrieval_log` 落库、并发/容量压测、真实 Rerank 全链路失败注入、外部服务限流/熔断、长期监控；不把本次结果表述为生产可靠性或回答准确率。

## 8. 相关文件

| 文件 | 说明 |
| --- | --- |
| [scripts/eval_rag.py](../scripts/eval_rag.py) | 评测数据入库与 VECTOR/HYBRID/HYBRID_RERANK 运行脚本 |
| [eval/rag/dataset.jsonl](../eval/rag/dataset.jsonl) | 60 条固定问题集与标注 |
| [eval/rag/corpus/](../eval/rag/corpus/) | 28 篇评测语料 |
| [eval/rag/results/](../eval/rag/results/) | 三种检索模式与 v1–v4 回答质量原始结果 |
| [.github/workflows/ci.yml](../.github/workflows/ci.yml) | CI 工作流 |
| [src/test/java/io/github/ransakura/rag/integration/](../src/test/java/io/github/ransakura/rag/integration/) | 集成测试与 Testcontainers 环境 |
| [docs/evaluation-report.md](evaluation-report.md) | 分词器 A/B 与真实模型接入评测（补充实验） |
| [docs/learning-guide.md](learning-guide.md) / [docs/resume-project.md](resume-project.md) | 学习手册与面试素材（已同步 Day 5 口径） |
