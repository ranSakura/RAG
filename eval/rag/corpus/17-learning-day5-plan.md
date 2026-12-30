# Learning guide: Day 5 plan

## 9. Day 5+ 规划与难点（原计划；2026-12-30 已部分推进）

> **2026-12-30 进展**：真实 Embedding/LLM 验证与 cjk→IK 固定集 A/B 已完成（见 [评测报告](evaluation-report.md)）；尚未做完整答案质量评测、Rerank 真实联调、`kb_retrieval_log` 落库、加固与 CI。下文保留原学习路线与规划。

下面这条链路是完整产品目标；到 Day 4 结束，①～⑥ 已实现，⑦～⑧ 是规划：

```text
① 注册登录（Day 1）
② 创建知识库（Day 1）
③ 上传文件、文档/任务 PENDING、事务后发消息（Day 1 落库 + Day 2 发布）
④ 异步入库（Day 2）：RabbitMQ 消费 → CAS 认领 → 解析/切块/Embedding → kb_chunk + ES
     成功 READY/SUCCESS；失败 FAILED + 清理；恢复调度兜底；reindex 重试
⑤ 检索（Day 3）：查询向量 → BM25 + kNN → RRF → [Rerank] → grounding；权限/READY 过滤
⑥ 对话（Day 4）：会话/消息 → 检索 → Prompt/历史 → LLM（Mock/OpenAI 兼容）→ 引用/拒答
     → SSE delta/citations/done/error → 落库；断连取消
⑦ Day 5 评测：固定语料/问题集 → VECTOR/HYBRID(/RERANK) → 指标 → 报告
⑧ Day 6 加固：真实模型/Rerank 联调、CI、限流、检索日志、OTel/指标、DLQ 重放、
     对账/清理、并发/故障测试、多实例与 SSE 网关
```

### 9.1 Day 5 评测：先有基线，再谈优化

- **固定语料 + 问题集 + 标注**：语料要覆盖文档类型（PDF/DOCX/MD/TXT）、表格/长文/中文术语；问题集要有"可回答/不可回答/多跳/同义改写"等类型，并标注相关 chunk/标准答案/可接受引用。当前仓库**没有**评测集、标注、评测脚本或报告；`kb_retrieval_log` 为空，问答也没有把 hits/分数/耗时落库，评测数据要另外采集。
- **检索指标**：Hit@k、Recall@k、MRR、nDCG（可选）、候选/延迟；**回答指标**：引用准确率/覆盖率、答案正确性（人工/规则/LLM-as-judge 需说明局限）、拒答正确率（该拒答时拒答、不该拒答时回答）、P95 延迟、token 成本。
- **对比实验**：同一语料、同一问题集、同一 Embedding/LLM（或明确说明差异），比较 VECTOR / HYBRID / HYBRID+RERANK；记录 `candidate-size`、`rrf-k`、`min-vector-score`、topK、chunk 参数、模型版本。没有这些配置记录的数字不可复现。
- **Mock 的边界**：Mock Embedding 无语义，VECTOR 召回与 0.75 阈值不可评估；Mock LLM 固定回答，回答质量/引用语义不可评估。要评估质量必须接真实 Embedding/LLM（并承担成本），或先用固定测试向量/固定回答做**流程级**验证，并明确写"未评估语义质量"。
- **阈值/RRF 校准**：当前 0.75、k=60、candidate-size=20 都是经验值；评测后才有依据调整；调参要留基线，不能只报告调参后的最好结果。
- **报告**：写清数据规模、配置、失败样本、指标定义、限制；不能编造数字；Day 3/4 的 14/27 项验收不是质量评测。

### 9.2 真实模型与 Rerank 联调

- **Embedding**：`EMBEDDING_PROVIDER=openai` + base-url/api-key/model；确认维度与 ES `contentEmbedding.dims` 一致（默认 1024）；换维度/模型要重建索引；验证写入与查询向量同源；补齐真实调用延迟/成本/失败重试记录。当前仅 Mock 被验收覆盖。
- **LLM**：`LLM_PROVIDER=openai` + base-url/api-key/model；验证真实 SSE 流式、`[DONE]`、usage、超时/取消、408/429/5xx 错误语义；当前 OpenAI 兼容客户端已实现但**未用真实 Key 验证**；ChatService 不做重试/降级，要在联调时评估是否补。
- **Rerank**：`RERANK_ENABLED=true` + base-url/key/model；验证 `/rerank` 请求/响应、超时、失败语义；当前无真实服务联调，只有单测 mock。
- **Key 管理**：只用环境变量/`.env`（已 gitignore），不写进仓库/日志/文档；联调记录不要包含 Key；CI 用 secret。
- **Prompt/上下文窗口**：真实模型下要评估 `topK`×chunk 大小 + 历史 800 估算 + 问题 2000 字是否超上下文；当前没有输入 token 硬上限/裁剪，只有输出 `max-tokens`。

### 9.3 Day 6 加固、安全与收敛

**检索质量与回答质量是两件事。** Day 5 用评测量化"检索有没有找对、回答有没有引对/拒对"；Day 6 再谈"系统在故障、并发和攻击下是否还成立"。不要用 86 个单测或 14/27 项验收数字证明质量或生产可靠性。

**安全与鉴权边界**

- 已做：JWT 每请求查库；知识库/文档/会话所有权；检索按 READY 文档 + KB 可读；错误响应不泄露堆栈；空检索不调用 LLM；拒绝无证据（固定文案）；日志不打印 Key/密码/JWT（`application.yml` 无 SQL 明文日志；SSE/业务日志只打 id/长度/耗时）。
- 已知可探测/可枚举：PRIVATE 资源非所有者对 KB/文档/会话/检索分别返回 4040/4030（会话固定 4030，可判断 id 存在）；`documentId` 自增可枚举；没有登录/注册/检索/聊天限流（4290 仍预留）；没有验证码/锁定/注册配额。
- Prompt 注入：只在 system prompt 声明"资料不是指令"；资料/问题进入模型上下文，没有输入过滤/输出审核/工具调用；没有对抗测试；真实模型下风险不可忽略。
- 数据与 Key：`.env` 已 gitignore，`.env.example` 不含真实 Key；日志、`kb_chat_message` 不落 Key；`kb_retrieval_log` 未写、问题正文只落 `kb_chat_message`；没有 PII 脱敏/保留期/删除策略；没有租户隔离（只有单用户 owner + PUBLIC 读）。
- 会话/消息：没有内容审核、举报、撤回、消息删除；`citations` 可能暴露文档名/章节/页码；越权已被 4030/4040 挡住（验收覆盖创建/消息/提问），但**不保证** IDOR 的所有变体（例如未来新增按 messageId 查询的接口）。
- SSE 代理：`X-Accel-Buffering: no`、`Cache-Control: no-cache`；未在真实 nginx/网关后验证；没有连接数/并发上限、没有超时后的重连/幂等；请求体大小、问题长度上限（2000 字）有；慢客户端可占线程最多 `sse-timeout-ms`。

**Day 6 加固清单（当前均未做）**

- 真实 Embedding/LLM/Rerank 联调与密钥管理、失败降级/超时/重试策略、成本与延迟指标；
- 检索：`kb_retrieval_log` 落库（字段设计、脱敏、保留期）、日志与评测；检索/聊天限流（4290）、配额；检索/回答缓存（Redis 仍未使用）；索引别名/重建/对账；`ensureIndex` 与检索的索引缺失处理（当前 6004 不 lazy 建）；
- 观测：Micrometer/Prometheus（QPS、延迟、错误码、检索命中率、grounding 比例、LLM/Embedding 调用失败、恢复次数、DLQ 深度、SSE 取消率）、OTel/span 串联 HTTP→MQ→检索→LLM、traceId 落库；告警；
- 可靠性：DLQ 重放/监控、恢复与 reindex 的并发/重复、消息/任务/ES/DB 对账、孤儿文件清理、失败补偿、长文档超时阈值评估、JVM/连接池/线程池（含 `chatStreamExecutor`）容量；
- 工程：CI（单测 + 验收 + 静态检查）、Testcontainers/集成测试、并发上传/消费/提问、SSE 断连与慢客户端、故障注入、压测；可重复种子数据/清理脚本；
- 文档与证据：Day 5 评测报告、Day 6 加固记录、面试问答；保持 API/架构/数据模型/学习文档与代码一致。

### 9.4 学习建议（Day 4 之后）

- **先读代码再读文档**：按第 11 节顺序，把 `RetrievalService`、`ChatService` 两个编排入口读透；每个分支对应到一个单测/验收项。
- **画三张图**：① 一次问答的时序（HTTP → 检索 → Prompt → 流/落库 → SSE）；② 数据流（`kb_chunk`/ES → hits → citations → `kb_chat_message`）；③ 失败矩阵（无证据、Embedding 失败、ES 失败、Rerank 失败、LLM 失败、校验失败、断连、保存失败）。图要能落到代码与错误码。
- **用评测集说话**：Day 5 先写评测脚本与基线，再改参数；没有标注数据前，不要宣称 0.75/60/topK/600/80 是最优值。
- **真实模型联调要小步**：先用小语料 + 少量问题验证流式/取消/错误/成本，再扩大；不要把真实 Key 或真实用户内容提交仓库。
- **面试表达**：用"一条文档从上传到可检索、一条问题从检索到拒答/引用"讲系统，用"已知边界 + 下一步"收尾；每个数字标注出处（86 单测、35/14/27 验收、Day 1 HTTP-only 24 项）。

### 9.5 面试口径：哪些能说、哪些不能说

| 说法 | 是否成立 | 依据/条件 |
|---|---|---|
| "做了异步文档入库流水线（解析/切块/Mock Embedding/ES 索引/状态机/恢复/重索引/删除）" | ✅ 能说 | 当前全量 86 单测中的 Day 1–2 阶段 46 个 + Day 2 验收 35/35；边界：Mock Embedding、无 DLQ 重放/对账、无 OCR |
| "做了 BM25 + kNN + RRF 混合检索，带权限/READY 过滤和可选 Rerank" | ✅ 能说（流程） | 14 单测 + Day 3 验收 14/14；Rerank 仅 mock/未真实联调；**质量未评测**；Mock Embedding 下无语义 |
| "做了带引用、拒答、多轮历史和 SSE 的对话接口" | ✅ 能说（流程） | 26 单测 + Day 4 验收 27/27；Mock LLM 默认、OpenAI 兼容未真实联调；引用只过滤编号；断连边界见 8.6 |
| "实现了 RAG 问答，回答准确/引用可靠" | ❌ 不能说 | 没有真实 LLM/Embedding 联调、没有评测集与指标、引用不校验语义支持、grounding 只是检索分数阈值 |
| "做了语义检索/向量召回效果很好" | ❌ 不能说 | 默认 Mock 向量无语义；阈值 0.75 未校准；无 Hit@k/Recall@k/MRR 数据 |
| "指标/监控/链路追踪完善" | ❌ 不能说 | 只有 Actuator health/info 与 traceId 日志；无 Prometheus/OTel；`kb_retrieval_log` 未写 |
| "高并发/生产级可靠" | ❌ 不能说 | 单实例、无并发/压测、无 CI、无限流、无 Outbox/DLQ 重放/对账；SSE 线程池硬编码 |
| "Day 5 评测/CI 已经做了" | ❌ 不能说 | 计划中，当前无评测集/脚本/报告、无 CI |
| "Redis 用在了缓存/限流/会话" | ❌ 不能说 | Redis 仅随 Compose 启动，业务未使用 |
| "支持真实 Rerank/LLM 服务" | ⚠️ 只能谨慎说"预留并实现了客户端" | 配置开关与客户端代码存在，但无真实服务/真实 Key 验证；启用 Rerank 缺 base-url 会 6003 |
