# RAG 知识库后端（Java / Spring Boot）

> 面向求职展示与 RAG 工程学习的 Java 后端项目：把文档异步入库，用 BM25 + kNN + RRF 做混合检索，再基于检索证据进行带引用的多轮对话（支持 SSE 流式）。

**当前版本：`0.4.0`（阶段一至阶段五 + 真实模型接入 + Rerank/grounding 闭环与可观测性）**

**验证状态（最新回归）**

- `100 / 100` 个 JUnit 单元测试通过（24 个测试类，0 failure / 0 error / 0 skipped；含新增检索审计 / 指标 / 慢 SQL / 默认配置测试）
- `12 / 12` 个集成测试通过（`IntegrationFlowIT` 10 + `FailureRecoveryIT` 2，Testcontainers 2.0.5 + 真实 MySQL / RabbitMQ / Elasticsearch 容器）
- 阶段二验收 `35 / 35`；阶段三验收 `14 / 14`；阶段四验收 `27 / 27`（均在真实 SiliconFlow BGE-M3 + DeepSeek Flash 配置下重跑）
- 阶段一验收 `24 / 24`（HTTP-only 回归；脚本共 26 项，其余 2 项为 DB / 文件检查，依赖 Docker CLI，未纳入本轮最终回归）
- 阶段五检索与 grounding（60 题固定集，topK=5）：检索 Hit@5 / Recall@5 / MRR 为 `VECTOR` 0.690476 / 0.607143 / 0.492857、`HYBRID` 0.833333 / 0.761905 / 0.586905、`HYBRID_RERANK` 0.904762 / 0.797619 / 0.721032；grounding 在 56 个可回答 / 不可回答问题上 `HYBRID` accuracy 0.75 → `HYBRID_RERANK` 1.0（HYBRID 有 14 个不可回答题被判为有依据，Rerank 为 0）。
- 阶段五回答质量：HYBRID 基线 v5 / HYBRID_RERANK v1 均 `chat_errors=0`、42/42 可回答题带引用；引用精确率 `0.25 / 0.248408`，覆盖率 `0.761905 / 0.797619`；Rerank 下 14/14 不可回答题拒答且无引用（基线有 4 条带引用）；原始结果在 [eval/rag/results](eval/rag/results)。

> 说明：阶段三、阶段四功能代码在 `3169ca5`；真实模型、IK 映射与分词器 A/B 在 `79687a5`；阶段五集成测试与 CI 在 `ccb2e3a`（CI YAML 修复 `8943705`），阶段五评测数据与脚本在 `e0cc302`；本轮 Rerank/grounding 闭环、可观测性与测试在 `4c2b62b`（100 单测 + 12 集成测试）。应用默认仍关闭 Rerank；LLM 默认 `LLM_MAX_TOKENS=4096`、`LLM_TIMEOUT_SECONDS=120`。GitHub Actions 最新 run `52776099246`（commit `4c2b62b`，100 单测 + 12 集成测试）已通过；此前 `52763375978`（commit `8943705`，88 单测 + 12 集成测试）也通过。Rerank 已用真实 SiliconFlow 服务完成检索、grounding 与带答案对比。

> 文档同步说明：项目全景、模块拆解与面试问答见 [docs/project-overview-and-interview.md](docs/project-overview-and-interview.md)；`docs/` 下的阶段报告与旧版素材保留此前版本，其中“Rerank 未做带答案评测 / `kb_retrieval_log` 未写入 / 默认 `LLM_MAX_TOKENS=1024`”等描述已不代表当前实现。最新数字与边界以本 README、[project-overview-and-interview.md](docs/project-overview-and-interview.md) 和 [eval/rag/results](eval/rag/results) 为准；阶段五报告保留评测阶段口径。

---

## 1. 项目定位

这是一个**自研 RAG 主链路**的后端工程，目标不是做一个“套壳问答”，而是把 RAG 的每个工程环节跑通、讲清楚、可验证：

- **文档链路**：上传 → 解析（Markdown / TXT / PDF / DOCX）→ 切块 → Embedding → 写入 Elasticsearch → 可检索
- **检索链路**：BM25 与向量 kNN 各自召回 Top 20 → 应用层 RRF（k=60）融合 → 可选 Rerank → 返回带来源定位的命中
- **对话链路**：会话 / 消息持久化 → 取最近 3 轮（≤800 token）历史 → 检索 → 无依据拒答 → 拼 Prompt → 流式生成 → 解析 `[n]` 引用 → 落库
- **工程链路**：JWT 鉴权、知识库权限、统一错误码、TraceId、幂等入库、失败恢复、验收脚本、单元测试
- **可观测性**：检索审计日志 `kb_retrieval_log`、Micrometer/Prometheus 指标、慢 SQL 日志与计数

**明确不做**：不直接封装 RAGFlow / LightRAG 作为核心；不覆盖 OCR、复杂版面还原、GraphRAG、Agent 编排、模型微调；不追求生产级高可用与多租户。

## 2. 已实现能力

### 阶段一：工程骨架与认证 / 知识库 / 上传

- Spring Boot 3.2.5 + JDK 17；MySQL 8 + Flyway 迁移；MyBatis-Plus；Spring Security + JWT；Redis 容器已编排但**未使用**
- 统一响应 `Result<T>`、错误码、TraceId 过滤、全局异常处理、Knife4j / OpenAPI 文档
- 注册 / 登录 / 当前用户；知识库 CRUD（PUBLIC / PRIVATE 权限，创建时默认 `PRIVATE`）；文档上传（计算并保存 SHA-256、PENDING 落库、本地文件存储、事务提交后发 MQ；**暂不做内容去重**）
- Flyway 迁移、RabbitMQ 队列/交换机声明；`.env` 通过 `spring.config.import` 可选加载，**没有集中的启动配置校验**（OpenAI / Rerank 等缺配置在实际调用时失败）；ES 索引由 `EsIndexInitializer` 在启动时幂等初始化（阶段三起，失败只记 warn）

### 阶段二：异步入库与索引

- RabbitMQ 异步入库：AUTO ACK + DLX/DLQ、发布确认、任务幂等（状态 CAS + `attempt` 计数）、失败补偿（正常入库失败在消费端捕获并置 `FAILED`，不进 DLQ；DLQ 仅承接监听器/消息转换级异常，无自动重放）
- Markdown / TXT / PDF / DOCX 解析（Tika + PDFBox 逐页）；600 字切块 / 80 字重叠；标题路径 `sectionPath`；Markdown BOM 兼容
- Embedding：Mock 确定性向量（1024 维）与 OpenAI 兼容 `/embeddings` 客户端；批量 16、重试 2 次；本轮已用真实 SiliconFlow `BAAI/bge-m3` 验证 1024 维入库/查询
- ES 单索引 `kb_chunks`：`content` + `contentEmbedding`（dense_vector，cosine），`documentId:chunkIndex` 作为 `_id`；批量写入使用 UTF-8 字节（修复中文乱码）
- 任务恢复：60s 扫描，处理 `publish_attempts` 超限、`PENDING` 卡住、`PROCESSING` 超时；文档详情 / 分块 / 重建索引 / 删除
- 修复：Markdown BOM 导致标题识别失败；ES bulk 中文乱码

### 阶段三：检索 API（`POST /api/v1/knowledge-bases/{kbId}/retrieval`）

- 两种模式：`VECTOR`（仅 kNN；`RETRIEVAL_MIN_VECTOR_SCORE=0.75` **仅用于“有依据”判定，不剔除命中**）、`HYBRID`（默认；BM25 Top 20 + kNN Top 20 → 应用层 RRF `k=60`）。当前不支持纯 BM25 模式，`mode` 枚举只有 `VECTOR` / `HYBRID`。
- “有依据”（`grounded`，检索响应字段与对话拒答共用）：无 Rerank 时，`VECTOR` 看 kNN 最高分是否 ≥ `RETRIEVAL_MIN_VECTOR_SCORE`；`HYBRID` 为 BM25 有命中或 kNN 最高分 ≥ 该阈值。当请求启用 Rerank 且存在候选时，先 Rerank，再用 Top1 Rerank 分数 ≥ `RETRIEVAL_MIN_RERANK_SCORE`（默认 0.5）判断；此时 BM25 命中不再直接视为有依据。
- 只检索 `READY` 文档；支持 `topK`（1–20，默认 5）、`rerank`（默认跟随配置）
- 命中字段：`refNo`、`chunkId`（`documentId:chunkIndex`）、`documentId`、`documentName`、`chunkIndex`、`sectionPath`、`pageNo`、`content`、`score`；响应对象另含 `grounded`（布尔）
- 可选 HTTP Rerank（`/rerank`，默认关闭）；关闭时显式 `"rerank": true` 返回 `6003`；启用后调用失败同样按 `6003` 返回（不静默降级）
- 权限：检索接口对私有库非所有者返回 `4030`、不存在 `4040`（知识库详情等既有接口仍用 `4040` 防枚举）；ES 检索异常 `6004`；查询向量生成失败 / Rerank 失败 `6003`
- ES `kb_chunks` 索引在启动时由 `EsIndexInitializer` 初始化（当前 `content` / `documentName` 使用 IK Analyzer：`ik_max_word` 索引、`ik_smart` 检索）；检索前从 MySQL 取 `READY` 文档 ID，查询按 `kbId` + `documentId` 集合过滤
- 修复：检索异常错误码语义（ES 检索异常 → `6004`；查询向量生成 / Rerank 失败 → `6003`；入库阶段 Embedding 失败仍为 `6002`）

### 阶段四：多轮对话与 SSE 流式

- 会话：`POST /api/v1/knowledge-bases/{kbId}/chat-sessions`（`title` 可选，默认 `新对话`，≤255 字符）；`GET` 同路径按最近更新时间倒序分页（成功提问 / 拒答会刷新 `updated_at`）
- 消息：`GET /api/v1/chat-sessions/{sessionId}/messages?page&size` 按消息顺序升序；`POST` 提问默认 SSE，`?stream=false` 返回 JSON，`?stream=true` 显式 SSE
- SSE 事件：`delta{content}` → `citations{citations}` → `done{assistantMessageId, usage, latencyMs}`；流建立后的错误为 `error{code, message, traceId}`；建立流之前的同步错误（鉴权、校验、归属）即使带 `Accept: text/event-stream` 也返回统一 `Result` JSON
- 对话流程：读取最近 3 轮 / 800 token 历史 → 保存用户消息 → 检索（`topK` 可覆盖，1–20）→ 无依据时固定拒答 `知识库中没有足够依据`（不调用 LLM，`usage` 为 0/0，`model=null`，助手消息照常落库）→ Prompt 拼接 → 生成 → 解析 `[n]` 并保留有效引用 → 成功后落库助手消息
- 失败语义：检索 / 模型失败保留 USER 消息、不写 ASSISTANT；SSE 场景发送 `error` 事件；客户端断开取消上游；不自动重试
- 会话归属：仅会话所有者可读写；不存在 `4040`，他人会话 `4030`；创建会话要求知识库可读；提问时检索阶段会再次校验知识库可读（知识库转为不可读后，非所有者提问会被拒绝）
- 存储：`kb_chat_session` / `kb_chat_message` 已启用；`kb_retrieval_log` 自本轮起写入检索审计（traceId、kbId、userId、sessionId、query、mode、rerank、topK、latencyMs、hitCount）；未新增 V3 迁移
- 修复：SSE 错误内容协商（`GlobalExceptionHandler` 统一返回 `ResponseEntity<Result<Void>>`，`Accept: text/event-stream` 的同步错误仍得到 JSON）；SSE 完成时 ASYNC 派发被 Spring Security 二次拦截导致 `AccessDeniedException`（`dispatcherTypeMatchers(ASYNC, ERROR).permitAll()`）
- Mock LLM 默认启用；OpenAI 兼容流式客户端已实现，并用真实 DeepSeek `deepseek-flash` 验证了非流式与 SSE（含 `stream_options.include_usage` 的 usage 解析）

### 阶段五：完整评测与工程化

- **固定评测集**：60 题（30 单文档 / 12 多文档 / 14 不可回答 / 4 权限检查），28 篇评测文档共 333,573 字符、769 个 chunk；语料、清单、脚本与结果全部纳入仓库（`eval/rag/`、`scripts/eval_rag.py`）
- **检索与 grounding 对比**（topK=5）：`VECTOR` Hit@5 / Recall@5 / MRR = `0.690476 / 0.607143 / 0.492857`；`HYBRID` = `0.833333 / 0.761905 / 0.586905`；真实 SiliconFlow `BAAI/bge-reranker-v2-m3` 的 `HYBRID_RERANK` = `0.904762 / 0.797619 / 0.721032`，平均检索延迟约 600ms。grounding 在 56 个可回答 / 不可回答问题（权限题另计）上：HYBRID precision / recall / accuracy = 0.75 / 1.0 / 0.75（TP42/FP14/FN0/TN0），HYBRID_RERANK = 1.0 / 1.0 / 1.0（TP42/TN14/FP0/FN0）。阈值 0.5 仅在本次固定集上校准。
- **回答质量**：HYBRID 基线 v5 与 HYBRID_RERANK v1 各 56 次回答，均 0 个最终错误、42/42 可回答题带引用；基线 v5 引用精确率 0.25、覆盖率 0.761905，14/14 不可回答题含拒答表达但其中 4 条带引用；Rerank v1（1 次重试）引用精确率 0.248408、覆盖率 0.797619，14/14 不可回答题拒答且无引用。引用指标按相关 chunk 标注计算，不等同于人工事实校验；宽泛拒答措辞在两组中分别有 5 / 7 条可回答回答，仍需人工复核。
- **真实模型稳定性**：定位到 DeepSeek Flash 思考模式可能耗尽 `max_tokens` 导致空回复；应用默认已改为 `LLM_MAX_TOKENS=4096`、`LLM_TIMEOUT_SECONDS=120`（`.env.example` 同步），本轮评测与该默认值一致。
- **可观测性与审计**：`kb_retrieval_log` 已写入（本轮 225 行：HYBRID 112 / RERANK 113；chat 带 sessionId，API 为空）；`/actuator/prometheus` 实测 200，可见检索 / grounding / 对话耗时、LLM token、调用与成本指标；审计写入失败不影响检索；慢 SQL 由 MyBatis 拦截器记录 WARN 并计数（本轮无真实慢样本，相关逻辑由单测覆盖）。
- **集成测试**：Testcontainers 2.0.5 启动 MySQL 8.0 / RabbitMQ 3.13 / Elasticsearch 8.11.4，12 个场景覆盖上传到 READY、检索、非流式/SSE 问答、拒答、重建、删除、Mock 失败与重索引、重复 MQ 消息幂等；测试强制 Mock provider 并清空真实 key；ES 用 cjk 测试覆盖，生产默认映射仍为 IK
- **CI**：`.github/workflows/ci.yml` 在 Ubuntu + JDK 17 上执行 `./mvnw -B test` 与 `./mvnw -B verify -Pintegration`；最新 run `52776099246`（commit `4c2b62b`，100 单测 + 12 集成测试）已通过，上一版 run `52763375978` 也已通过。
- **仍未做**：人工语义评分、并发 / 容量压测、真实 Rerank 故障注入、Prometheus 告警与可视化面板、检索日志清理 / 保留策略、真实慢 SQL 注入、Rerank 默认开启；历史阶段报告与口径见 [docs/day5-report.md](docs/day5-report.md)（不含本轮新增项）

## 3. 技术栈

| 类别 | 选型 |
| --- | --- |
| 语言 / 构建 | Java 17、Maven Wrapper（`mvnw` / `mvnw.cmd`）、Spring Boot 3.2.5 |
| 数据 | MySQL 8.0（Flyway V1 + V2，8 张表）、MyBatis-Plus 3.5.5 |
| 检索 | Elasticsearch 8.11.4（`kb_chunks`：BM25 + dense_vector cosine）、应用层 RRF；当前分词器为 IK Analyzer 8.11.4（基线为内置 `cjk`） |
| 消息 | RabbitMQ 3.13（单消费者、AUTO ACK + DLX/DLQ、发布确认） |
| 安全 | Spring Security 6 + jjwt 0.12（HS256、24h）、BCrypt |
| 解析 | Apache Tika 2.9.2、PDFBox 3.0.2 |
| API 文档 | springdoc-openapi 2.3.0 + Knife4j 4.4.0 |
| 可观测性 | Spring Boot Actuator（health / info / prometheus）、Micrometer 指标、检索审计日志 `kb_retrieval_log`、慢 SQL 日志与计数、TraceId 过滤 + MDC |
| 测试 | JUnit 5 + Mockito（100 个单元测试 / 24 个测试类，无 Spring 上下文 / 无 H2）；Testcontainers 2.0.5（12 个集成测试，真实 MySQL / RabbitMQ / Elasticsearch）；`mock-maker-subclass`（Windows / JDK17 兼容） |
| CI | GitHub Actions（Ubuntu + Temurin JDK 17）：`./mvnw -B test` 与 `./mvnw -B verify -Pintegration` |

## 4. 目录结构

```text
RAG/
├── README.md                     # 本文档
├── pom.xml                       # 版本 0.4.0
├── docker-compose.yml            # MySQL / Redis / RabbitMQ / Elasticsearch
├── .env.example                  # 环境变量样例（复制为 .env）
├── scripts/
│   ├── day1-acceptance-test.py   # 阶段一验收（26 项：24 HTTP + 2 DB/文件）
│   ├── day2-acceptance-test.py   # 阶段二验收（35 项；按 IK 索引校验）
│   ├── day3-acceptance-test.py   # 阶段三验收（14 项）
│   ├── day4-acceptance-test.py   # 阶段四验收（27 项）
│   ├── eval_rag.py               # 阶段五完整评测（ingest / reindex / run；VECTOR/HYBRID/HYBRID_RERANK）
│   ├── eval_analyzer.py          # cjk / IK A/B 评测脚本（ingest / reindex / run）
│   └── init_db.sql               # 手工初始化参考（日常使用 Flyway）
├── eval/
│   ├── analyzer/                 # 阶段四分词器 A/B：20 篇语料 / 30 条查询 / 结果
│   └── rag/                      # 阶段五固定评测：corpus、manifest、dataset.jsonl、results
├── .github/workflows/
│   └── ci.yml                    # GitHub Actions：单元测试 + 集成测试
├── docs/
│   ├── api.md                    # 完整接口文档（阶段一至阶段四）
│   ├── architecture.md           # 架构与设计说明
│   ├── evaluation-report.md      # cjk → IK 分词器 A/B 与真实模型接入验证
│   ├── day5-report.md            # 阶段五完整评测、集成测试与 CI 报告
│   ├── day1-report.md            # 阶段一验收报告
│   ├── day2-report.md            # 阶段二验收报告
│   ├── day3-report.md            # 阶段三验收报告（检索）
│   ├── day4-report.md            # 阶段四验收报告（对话 / SSE）
│   ├── data-model.md             # 数据模型
│   ├── learning-guide.md         # 学习手册
│   ├── backend-fundamentals.md   # 后端基础笔记
│   ├── project-overview-and-interview.md # 项目全景、模块拆解与面试问答（当前最新）
│   └── resume-project.md         # 简历 / 面试素材（旧版，见顶部历史说明）
└── src/
    ├── main/java/io/github/ransakura/rag/
    │   ├── auth/                 # 注册、登录、JWT、当前用户
    │   ├── kb/                   # 知识库 CRUD 与权限
    │   ├── document/             # 文档上传、维护 API、解析 / 切块 / 存储
    │   ├── ingest/               # MQ 生产者 / 消费者、任务恢复、生命周期
    │   ├── embedding/            # Embedding 客户端（Mock / OpenAI 兼容）
    │   ├── retrieval/            # 检索服务、RRF、ES 查询、Rerank、检索日志（已写入）
    │   ├── observability/        # Micrometer 指标、慢 SQL 拦截、LLM 成本估算
    │   ├── chat/                 # 会话、消息、Prompt、引用解析、SSE、LLM 客户端
    │   ├── search/               # EsIndexInitializer、ES 索引与文档访问
    │   ├── common/               # Result、错误码、异常、TraceId、分页
    │   └── config/               # 属性绑定、安全、OpenAPI、MyBatis-Plus、线程池
    └── test/java/io/github/ransakura/rag/   # 24 个单元测试类，100 个测试
        └── integration/                     # TestEnvironment/IntegrationTestBase + 2 个 IT（12 个场景）
```

## 5. 快速开始

### 5.1 前置条件

- JDK 17（`JAVA_HOME` 或 `java -version` 指向 17；项目使用 Maven Wrapper，无需单独安装 Maven）
- Docker（用于 `docker-compose.yml` 拉起 MySQL / Redis / RabbitMQ / Elasticsearch）
- Python 3（仅运行验收脚本时需要；脚本只用标准库）

> 以下命令除特别说明外，均在 **`RAG/` 仓库根目录**执行。

### 5.2 启动依赖与初始化

```powershell
# 1. 准备环境变量（Windows 用 copy；Unix 用 cp）
copy .env.example .env

# 2. 拉起基础设施
docker compose up -d
docker compose ps
```

`.env.example` 中已给出默认端口、账号、`JWT_SECRET`、Embedding / Rerank / LLM 相关变量。**端口冲突时**（例如本机 3306 已被占用），修改 `.env` 的 `MYSQL_PORT`、`ES_PORT`、`REDIS_PORT`、`RABBITMQ_PORT` 等即可；本地验收环境使用 `MYSQL_PORT=3307`，不影响默认值。**上线前务必替换 `JWT_SECRET`**。

### 5.3 构建与运行

```powershell
# 构建并运行全部测试（在 RAG/ 目录执行）
.\mvnw.cmd -s ..\.tmp\mvn-settings.xml clean package

# 启动（二选一）
java -jar target\rag-knowledge-base.jar
# 或
.\mvnw.cmd -s ..\.tmp\mvn-settings.xml spring-boot:run
```

- `-s ..\.tmp\mvn-settings.xml` 是本开发环境使用的 Maven 镜像配置，**不在仓库内**；普通环境请去掉 `-s` 参数（即 `.\mvnw.cmd clean package`）。Linux / macOS 下改用 `./mvnw`。
- 也可直接使用本机 `mvn`（需指向 JDK 17）。
- 应用从**当前工作目录**读取 `.env`，因此请在 `RAG/` 目录启动。
- 启动后：
  - 健康检查：`http://127.0.0.1:8080/actuator/health`
  - Prometheus 指标：`http://127.0.0.1:8080/actuator/prometheus`（公开 GET；仅暴露 health / info / prometheus）
  - 接口文档：`http://127.0.0.1:8080/doc.html`（Knife4j）或 `/swagger-ui.html`
  - 检索索引：`EsIndexInitializer` 在启动时确保 `kb_chunks` 存在（IK Analyzer：`ik_max_word` / `ik_smart`；cjk 基线见评测报告）
- 数据库由 Flyway 自动迁移（V1 建表、V2 增加 `publish_attempts`），无需手工执行 `scripts/init_db.sql`。

## 6. 测试与验收

### 6.1 单元测试与集成测试

```powershell
# 单元测试（100 个，24 个测试类，不启动 Spring 上下文）
.\mvnw.cmd -s ..\.tmp\mvn-settings.xml test
# 集成测试（12 个，Testcontainers 启动真实 MySQL / RabbitMQ / ES）
.\mvnw.cmd -s ..\.tmp\mvn-settings.xml verify -Pintegration
```

- 单元测试覆盖认证 / 知识库 / 文档 / 入库 / 解析切块 / Embedding / ES 映射（IK）/ OpenAI 兼容客户端（含 `stream_options`）/ 检索 / RRF / Rerank / 会话 / 引用解析 / Prompt / SSE / 权限 / 异常处理 / 检索审计 / 指标与成本估算 / 慢 SQL 拦截 / 配置默认值等。
- 集成测试位于 `src/test/java/io/github/ransakura/rag/integration/`，共 12 个场景：`IntegrationFlowIT`（10）覆盖 Flyway、ES mapping、上传→READY、VECTOR/HYBRID 检索、非流式/SSE 问答、拒绝无依据、重建、删除清理；`FailureRecoveryIT`（2）覆盖 Mock 失败→FAILED→重建恢复、旧 MQ 消息重复投递幂等。
- 集成测试通过 `@DynamicPropertySource` 强制使用 Mock Embedding / Mock Chat，并清空 API Key（不读取 `.env`）；ES 使用标准镜像内置 `cjk`，IK 默认映射由单元测试覆盖。运行需要 Docker daemon；Windows Docker Desktop 本机曾需设置 `DOCKER_HOST=npipe:////./pipe/dockerDesktopLinuxEngine`（CI runner 使用默认 Docker）。
- GitHub Actions 配置在 `.github/workflows/ci.yml`，执行 `./mvnw -B test` 与 `./mvnw -B verify -Pintegration`；**最新 run `52776099246`（commit `4c2b62b`，100 单测 + 12 集成测试）与上一 run `52763375978`（commit `8943705`，88 单测 + 12 集成测试）均已通过**。

### 6.2 验收脚本

先启动应用（`.env.example` 默认 Mock，本轮也在真实模型配置下跑通；Rerank 关闭），再在 `RAG/` 下执行：

```powershell
python -X utf8 scripts/day1-acceptance-test.py --skip-db-check   # 24 项 HTTP（跳过 2 项 DB/文件）
python -X utf8 scripts/day2-acceptance-test.py                   # 35 项：异步入库 / 重试 / 索引 / 维护
python -X utf8 scripts/day3-acceptance-test.py                   # 14 项：检索 / 权限 / 参数
python -X utf8 scripts/day4-acceptance-test.py                   # 27 项：会话 / 非流式 / SSE / 拒答 / 权限
```

- 默认 `--base-url http://127.0.0.1:8080`。
- 验收脚本会真实创建知识库、文档、会话等数据，**不会自动清理**；可重复运行，但会累积测试数据。
- 阶段二/三/四验收依赖 RabbitMQ 与 Elasticsearch 可用（文档需要异步入库到 `READY`）；脚本兼容 Mock 与真实 OpenAI 兼容 LLM，本轮在真实 DeepSeek 配置下重跑通过；Rerank 默认关闭，**未纳入端到端验收**。
- `--skip-db-check` 仅影响 阶段一的两项 DB / 文件检查；完整模式需要本机 Docker CLI，受限沙箱中可能无法执行。
- 评测脚本：`scripts/eval_rag.py` 支持 `ingest` / `run` / `export-chunks`；`run` 使用 `--label <label>`、`--mode VECTOR|HYBRID|HYBRID_RERANK`、`--with-answers`，结果写入 `eval/rag/results/<label>.json`；先 `ingest` 或提供已有 state，完整参数见 `python -X utf8 scripts/eval_rag.py run --help`。Rerank 模式下应用端需设置 `RERANK_ENABLED=true`；本轮提交的结果标签为 `full-hybrid-answers-v5` 与 `full-hybrid-rerank-answers-v1`。

### 6.3 本轮验证结果

| 验证项 | 结果 | 说明 |
| --- | --- | --- |
| 单元测试 | **100 / 100** | 24 个测试类，surefire 0 failure / 0 error / 0 skipped |
| 集成测试 | **12 / 12** | Testcontainers 2.0.5；`IntegrationFlowIT` 10 + `FailureRecoveryIT` 2，failsafe 0 failure / 0 error；本机最近一次全量 `verify -Pintegration` 约 2 分 26 秒 |
| 阶段一验收 | **24 / 24**（HTTP-only） | 本轮未重跑；脚本共 26 项（24 HTTP + 2 DB/文件） |
| 阶段二验收 | **35 / 35** | 真实 BGE-M3 / DeepSeek + IK 配置下重跑；覆盖异步入库、中文、重试、重建、删除等 |
| 阶段三验收 | **14 / 14** | 真实模型配置下重跑；HYBRID / VECTOR、来源正确性、权限、参数校验 |
| 阶段四验收 | **27 / 27** | 真实模型下重跑；会话、非流式、默认/显式 SSE、拒答、引用、权限 |
| 阶段五检索与 grounding | 见 `eval/rag/results` | 60 题固定集；检索 Hit@5 / Recall@5 / MRR 见 §2；grounding 56 题 HYBRID accuracy 0.75 → HYBRID_RERANK 1.0（TP42/FN0；FP 14 → 0） |
| 阶段五回答评测 | 见 `eval/rag/results` | HYBRID v5 / HYBRID_RERANK v1 均 0 错误；42/42 带引用；引用精确率 0.25 / 0.248408，覆盖率 0.761905 / 0.797619；Rerank 下 14/14 不可回答题无引用 |
| 可观测性与审计 | 实测通过 | `kb_retrieval_log` 225 行；`/actuator/prometheus` 200；检索 / grounding / 对话 / LLM token 指标可见；无真实慢 SQL 样本 |
| 真实模型接入 | 通过 | SiliconFlow `BAAI/bge-m3`（1024 维）与 DeepSeek `deepseek-flash`；Rerank 已完成检索、grounding 与带答案评测，结果见 `eval/rag/results` |
| 分词器 A/B | 见报告 | cjk 基线 → IK：BM25 Hit@5 `0.966667 → 1.0`；HYBRID / VECTOR 已饱和不变 |
| 代码与评测提交 | 已提交 | 功能代码 `3169ca5`；真实模型 + IK + 分词器评测 `79687a5`；集成测试 + CI `ccb2e3a`；阶段五评测资产 `e0cc302`；Rerank/grounding 与可观测性 `4c2b62b` |

更细的验证命令、日志与问题记录见 [docs/day5-report.md](docs/day5-report.md)、[docs/day3-report.md](docs/day3-report.md)、[docs/day4-report.md](docs/day4-report.md)；分词器 A/B 见 [docs/evaluation-report.md](docs/evaluation-report.md)。

## 7. 接口一览

共 **19 个业务接口**：认证 3、知识库 5、文档 6、检索 1、会话与消息 4。完整请求 / 响应、错误码、SSE 协议与权限矩阵见 **[docs/api.md](docs/api.md)**。

| 模块 | 方法 | 路径 | 说明 |
| --- | --- | --- | --- |
| 认证 | POST | `/api/v1/auth/register` | 注册（`username` / `password`），默认 `USER` 角色 |
| 认证 | POST | `/api/v1/auth/login` | 登录，返回 JWT（24h） |
| 认证 | GET | `/api/v1/auth/me` | 当前用户信息 |
| 知识库 | POST | `/api/v1/knowledge-bases` | 创建知识库（`visibility` 默认 `PRIVATE`） |
| 知识库 | GET | `/api/v1/knowledge-bases` | 分页列出自己的 + 公开的（创建时间倒序） |
| 知识库 | GET | `/api/v1/knowledge-bases/{kbId}` | 知识库详情（可读校验） |
| 知识库 | PATCH | `/api/v1/knowledge-bases/{kbId}` | 更新名称 / 描述 / 可见性（仅所有者） |
| 知识库 | DELETE | `/api/v1/knowledge-bases/{kbId}` | 删除知识库（仅所有者；存在未删除文档时 `4090`） |
| 文档 | POST | `/api/v1/knowledge-bases/{kbId}/documents` | 上传文档（multipart `file`），保存 SHA-256、异步入库（不做内容去重） |
| 文档 | GET | `/api/v1/knowledge-bases/{kbId}/documents` | 文档分页列表 |
| 文档 | GET | `/api/v1/documents/{documentId}` | 文档详情（含状态、分块数、失败原因等） |
| 文档 | GET | `/api/v1/documents/{documentId}/chunks` | 文档分块列表（仅所有者） |
| 文档 | POST | `/api/v1/documents/{documentId}/reindex` | 重建索引（仅所有者；`READY` / `FAILED` 可重建） |
| 文档 | DELETE | `/api/v1/documents/{documentId}` | 删除文档（逻辑删除、清 ES、清文件） |
| 检索 | POST | `/api/v1/knowledge-bases/{kbId}/retrieval` | 检索（VECTOR / HYBRID，可选 Rerank） |
| 会话 | POST | `/api/v1/knowledge-bases/{kbId}/chat-sessions` | 创建会话（`title` 可选，默认 `新对话`） |
| 会话 | GET | `/api/v1/knowledge-bases/{kbId}/chat-sessions` | 会话分页列表（按最近更新时间倒序） |
| 消息 | GET | `/api/v1/chat-sessions/{sessionId}/messages` | 消息分页列表（时间升序，含引用） |
| 消息 | POST | `/api/v1/chat-sessions/{sessionId}/messages` | 提问：默认 SSE；`?stream=false` 返回 JSON；`?stream=true` 显式 SSE |

另有 Actuator（`/actuator/health`、`/actuator/info`、`/actuator/prometheus`）与 OpenAPI / Knife4j 文档端点；除注册 / 登录 / 健康检查 / Prometheus 指标外，没有公开的匿名业务接口。

### 最小联调示例（检索 + 对话）

```bash
# 登录后取 token（假设已注册）
TOKEN=$(curl -s -X POST http://127.0.0.1:8080/api/v1/auth/login \
  -H "Content-Type: application/json" \
  -d '{"username":"alice","password":"password123"}' | jq -r '.data.token')

# 检索
curl -s -X POST http://127.0.0.1:8080/api/v1/knowledge-bases/1/retrieval \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"query":"Redis 预扣库存","topK":5,"mode":"HYBRID"}'

# 非流式对话
curl -s -X POST "http://127.0.0.1:8080/api/v1/chat-sessions/1/messages?stream=false" \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"question":"Redis 如何防止超卖？","topK":5}'

# 流式对话（默认即 SSE；要求 Accept: text/event-stream）
curl -N -X POST "http://127.0.0.1:8080/api/v1/chat-sessions/1/messages" \
  -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -H "Accept: text/event-stream" -d '{"question":"Redis 如何防止超卖？"}'
```

> 需要 `jq`；没有时可手工复制 token。`curl` 示例仅作调用示意，实际响应以 [docs/api.md](docs/api.md) 为准。

## 8. 配置项

配置来源：`.env`（由 `application.yml` 通过 `${VAR:default}` 读取）。常用项如下，**未在 `.env.example` 出现的项使用 `application.yml` 默认值**，需要时自行写入 `.env`。

### 8.1 基础设施与安全

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `SERVER_PORT` | `8080` | HTTP 端口 |
| `MYSQL_HOST` / `MYSQL_PORT` | `127.0.0.1` / `3306` | MySQL 地址与端口（本地验收用 `3307`） |
| `MYSQL_DATABASE` | `rag_kb` | 数据库名 |
| `MYSQL_USER` / `MYSQL_PASSWORD` | `rag` / `rag123456` | 应用连接账号 |
| `REDIS_HOST` / `REDIS_PORT` | `127.0.0.1` / `6379` | 当前**未使用**，仅为后续预留 |
| `RABBITMQ_HOST` / `RABBITMQ_PORT` | `127.0.0.1` / `5672` | RabbitMQ 地址 |
| `RABBITMQ_USER` / `RABBITMQ_PASSWORD` | `rag` / `rag123456` | RabbitMQ 账号 |
| `ES_URL` | `http://127.0.0.1:9200` | Elasticsearch 地址 |
| `ES_INDEX` | `kb_chunks` | ES 索引名（一般不改） |
| `JWT_SECRET` | `.env.example` 中的占位值 | HS256 密钥，至少 32 字节；**上线前必须替换** |
| `JWT_EXPIRE` | `24h` | JWT 有效期（Spring Duration 格式，如 `24h`） |
| `APP_STORAGE_DIR` | `./data/files` | 上传文件落盘目录（相对启动目录） |

> `REDIS_*` 为后续预留，本版本**未使用**，不要把 Redis 当作必需依赖。单文件上传上限 20MB（`spring.servlet.multipart`），不可通过 `.env` 覆盖。

### 8.2 入库与切块

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `EMBEDDING_PROVIDER` | `mock` | `mock` 或 `openai` |
| `EMBEDDING_DIM` | `1024` | 向量维度；修改后需重建索引与文档 |
| `EMBEDDING_BATCH_SIZE` | `16` | Embedding 批大小 |
| `EMBEDDING_MAX_RETRIES` | `2` | Embedding 重试次数 |
| `EMBEDDING_RETRY_BACKOFF_MS` | `300` | 重试退避基数（毫秒） |
| `EMBEDDING_TIMEOUT_SECONDS` | `30` | Embedding 请求超时（秒） |
| `EMBEDDING_MOCK_FAILURE_COUNT` | `0` | Mock 前 N 次调用模拟失败（测试 / 验收用） |
| `EMBEDDING_BASE_URL` / `EMBEDDING_API_KEY` / `EMBEDDING_MODEL` | 空 | OpenAI 兼容 `/embeddings` 配置；`provider=openai` 时必填 |
| `CHUNK_SIZE` / `CHUNK_OVERLAP` | `600` / `80` | 切块长度与重叠（字符，按解析块内） |
| `INGEST_PUBLISH_TIMEOUT_SECONDS` | `5` | 上传后同步等待发布确认的超时（秒） |
| `INGEST_PUBLISH_RETRY_DELAY_SECONDS` | `60` | 恢复调度对 `PENDING` 任务的重发等待（秒） |
| `INGEST_PROCESSING_TIMEOUT_SECONDS` | `600` | `PROCESSING` 超时阈值（秒） |
| `INGEST_RECOVERY_INTERVAL_MS` | `60000` | 恢复扫描间隔（毫秒） |
| `INGEST_RECOVERY_BATCH_SIZE` | `50` | 恢复扫描批量 |

> 任务最大尝试次数 `max_attempts` 在创建入库任务时写入（默认 3，首次 + 2 次重试），没有对应环境变量；入库消费者并发数未暴露配置（单消费者）。
>
> 本轮真实验证的本地配置（不写入仓库）：`EMBEDDING_PROVIDER=openai`、`EMBEDDING_BASE_URL=https://api.siliconflow.cn/v1`、`EMBEDDING_MODEL=BAAI/bge-m3`、`EMBEDDING_DIM=1024`、`EMBEDDING_BATCH_SIZE=16`；`LLM_PROVIDER=openai`、`LLM_BASE_URL=https://api.deepseek.com`、`LLM_MODEL=deepseek-flash`。SiliconFlow 的 `BAAI/bge-m3` 固定 1024 维、单次最多 32 条输入，当前客户端不发送 `dimensions` 字段。


### 8.3 检索与 Rerank

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `TOP_K` | `5` | 未传 `topK` 时的默认值（`app.retrieval.default-top-k`） |
| —（固定） | `20` | `topK` 上限写死为 20，没有环境变量；超过返回 `4001` |
| `RETRIEVAL_CANDIDATE_SIZE` | `20` | BM25 / kNN 各路候选数（取 `max(topK, candidateSize)`） |
| `RETRIEVAL_RRF_K` | `60` | RRF 平滑常数 |
| `RETRIEVAL_MIN_VECTOR_SCORE` | `0.75` | 无 Rerank 时 VECTOR 的“有依据”阈值；HYBRID 中作为兜底 |
| `RETRIEVAL_MIN_RERANK_SCORE` | `0.5` | 启用 Rerank 且存在候选时，Top1 Rerank 分数达到该值才判定 grounded；仅在本轮固定集上校准 |
| `RERANK_ENABLED` | `false` | 是否启用 HTTP Rerank |
| `RERANK_BASE_URL` / `RERANK_API_KEY` / `RERANK_MODEL` | 空 | Rerank 服务配置（`{baseUrl}/rerank`） |
| `RERANK_TIMEOUT_SECONDS` | `10` | Rerank 超时 |

### 8.4 对话与 LLM

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `LLM_PROVIDER` | `mock` | `mock` 或 `openai` |
| `LLM_BASE_URL` / `LLM_API_KEY` / `LLM_MODEL` | 空 | OpenAI 兼容 `/chat/completions`（流式）配置；`provider=openai` 时必填 |
| `LLM_TEMPERATURE` | `0.2` | 采样温度 |
| `LLM_MAX_TOKENS` | `4096` | 单次回答最大 token（含思考模型 reasoning token） |
| `LLM_TIMEOUT_SECONDS` | `120` | 模型请求超时（秒） |
| `LLM_HISTORY_ROUNDS` | `3` | 携带的最近历史轮数 |
| `LLM_HISTORY_MAX_TOKENS` | `800` | 历史 token 估算上限，超出丢最旧完整轮 |
| `CHAT_REFUSAL_TEXT` | `知识库中没有足够依据` | 无依据时的固定拒答文案 |
| `CHAT_SSE_TIMEOUT_MS` | `120000` | SSE 连接超时（毫秒） |
| `LLM_MOCK_DELAY_MS` | `10` | Mock 流式每段延迟（毫秒，测试可调 0） |
| `LLM_MOCK_CHUNK_CHARS` | `8` | Mock 流式分片字符数 |
| `LLM_MOCK_FAILURE_COUNT` | `0` | Mock 前 N 次调用模拟可重试失败（验收 / 测试用） |

> `LLM_MOCK_*`、`CHAT_REFUSAL_TEXT`、`CHAT_SSE_TIMEOUT_MS`、`INGEST_*`、`RETRIEVAL_*` 等未在 `.env.example` 中逐项列出时，使用上表默认值。
>
> OpenAI 兼容聊天客户端会发送 `stream_options.include_usage=true`，从最终的 usage chunk 读取 prompt / completion token；Mock 客户端仍用估算 token。DeepSeek Flash 等思考模型会把 reasoning token 计入最大输出预算，`max_tokens` 过小可能在返回正文前截断；本轮已将默认值调整为 4096 / 120 秒。

### 8.5 可观测性

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `OBSERVABILITY_SLOW_QUERY_THRESHOLD_MS` | `200` | MyBatis SQL 耗时 ≥ 该值时记录 WARN 并计数（不记录 SQL 文本） |
| `OBSERVABILITY_LLM_PROMPT_COST_PER_MILLION` | `0` | 每百万输入 token 的估算单价；默认 0 表示不计价 |
| `OBSERVABILITY_LLM_COMPLETION_COST_PER_MILLION` | `0` | 每百万输出 token 的估算单价；默认 0 |

> Micrometer 指标通过 `/actuator/prometheus` 暴露（`rag_retrieval_duration_seconds`、`rag_retrieval_grounding_total`、`rag_chat_duration_seconds`、`rag_llm_tokens_total`、`rag_llm_calls_total`、`rag_llm_cost_estimated_total` 等）。检索审计写入 `kb_retrieval_log`；审计写入失败只记录 WARN 与失败计数，不影响检索结果。慢 SQL 标签仅包含 query / update / other。LLM 成本只有在配置单价后才有非零值，默认 0 为“未计价”。


## 9. 验证记录

| 项目 | 结果 | 证据 |
| --- | --- | --- |
| JUnit 单元测试 | **100 / 100** | `.\mvnw.cmd -s ..\.tmp\mvn-settings.xml test`；24 个测试类 |
| 集成测试 | **12 / 12** | `.\mvnw.cmd -s ..\.tmp\mvn-settings.xml verify -Pintegration`；Testcontainers 2.0.5；本机最近一次全量约 2 分 26 秒 |
| 阶段二验收 | **35 / 35** | 真实 BGE-M3 / DeepSeek + IK 配置下重跑（工作区 `.tmp/day2-acceptance-test-post-ik.log`） |
| 阶段三验收 | **14 / 14** | 真实模型配置下重跑（`.tmp/day3-acceptance-test-post-ik.log`） |
| 阶段四验收 | **27 / 27** | 真实 DeepSeek 下重跑；SSE 事件序列 `delta×4 → citations → done`（`.tmp/day4-acceptance-test-post-ik.log`） |
| 阶段一验收 | **24 / 24**（HTTP-only） | 本轮未重跑；脚本共 26 项（24 HTTP + 2 DB/文件） |
| 阶段五检索与 grounding | 见 `eval/rag/results` | 固定 60 题：检索 Hit@5 / Recall@5 / MRR 见 §2；grounding 56 题 HYBRID accuracy 0.75 → HYBRID_RERANK 1.0 |
| 阶段五回答评测 | 见 `eval/rag/results` | HYBRID v5 / HYBRID_RERANK v1 均 0 错误、42/42 带引用；引用精确率 `0.25 / 0.248408`、覆盖率 `0.761905 / 0.797619` |
| 可观测性与审计 | 实测通过 | 审计日志 225 行；`/actuator/prometheus` 200；检索 / grounding / 对话 / LLM token 与成本指标可见 |
| 真实模型接入 | 通过 | BGE-M3（SiliconFlow）1024 维；DeepSeek Flash；Rerank 已完成检索、grounding 与带答案评测 |
| 分词器 A/B | 见报告 | cjk 基线 → IK：BM25 Hit@5 `0.966667 → 1.0`；HYBRID / VECTOR 饱和不变 |
| 代码与评测提交 | 已提交 | 功能代码 `3169ca5`；真实模型 + IK + 分词器评测 `79687a5`；集成测试 + CI `ccb2e3a`；阶段五评测资产 `e0cc302`；Rerank/grounding 与可观测性 `4c2b62b` |

> 验收数据会保留在本地数据库与 ES 中；`KB` 数量随运行次数累积，属正常现象。阶段一完整 26 项模式在具备 Docker CLI 的机器上可执行（`--skip-db-check` 不加即可）。

## 10. 文档导航

| 文档 | 内容 |
| --- | --- |
| [docs/api.md](docs/api.md) | **完整接口文档**：19 个端点、统一响应、错误码、权限矩阵、检索与对话 / SSE 协议、测试与限制 |
| [docs/architecture.md](docs/architecture.md) | **架构与设计说明**：目标 / 当前架构、模块、数据流、数据模型、取舍、测试矩阵、边界 |
| [docs/project-overview-and-interview.md](docs/project-overview-and-interview.md) | **项目全景与面试准备（当前最新）**：总体脉络、模块拆解、关键取舍、当前指标、约 35 个面试问答与 STAR 证据索引 |
| [docs/day5-report.md](docs/day5-report.md) | **阶段五完整评测与工程化**：60 题检索/回答评测、真实模型稳定性问题、12 个集成测试、CI 与限制 |
| [docs/evaluation-report.md](docs/evaluation-report.md) | **分词器 A/B 评测**：cjk 基线 → IK Analyzer、指标与差异定位、真实 BGE-M3 / DeepSeek 接入验证 |
| [docs/day1-report.md](docs/day1-report.md) | 阶段一验收报告：工程骨架、认证、知识库、上传、问题与修复 |
| [docs/day2-report.md](docs/day2-report.md) | 阶段二验收报告：异步入库、解析 / 切块 / ES、恢复、BOM / 中文乱码修复 |
| [docs/day3-report.md](docs/day3-report.md) | **阶段三报告**：检索 API、RRF、Rerank、权限、修复与验证 |
| [docs/day4-report.md](docs/day4-report.md) | **阶段四报告**：会话 / 消息、SSE 流式、拒答、引用、安全 / 错误协商修复 |
| [docs/data-model.md](docs/data-model.md) | 数据表与 ES 映射（文档停留在上一阶段；`kb_retrieval_log` 已在当前实现中写入） |
| [docs/learning-guide.md](docs/learning-guide.md) | 学习路线、源码阅读顺序与 阶段五完整业务学习 |
| [docs/backend-fundamentals.md](docs/backend-fundamentals.md) | 后端基础笔记与项目回扣（认证、事务、消息队列、检索与对话等） |
| [docs/resume-project.md](docs/resume-project.md) | 旧版简历 / 面试素材（部分口径已被 4c2b62b 后的 Rerank/grounding 与可观测性更新；最新请用 project-overview-and-interview.md） |

> `project-overview-and-interview.md` 是当前面向面试与项目总览的首选入口；`api.md` 与 `architecture.md` 是接口 / 架构的详细说明（其中部分统计停留在旧阶段，最新实现/数据以本 README、项目全景文档与源码为准）；阶段五的完整评测、限制与工程化记录见 [docs/day5-report.md](docs/day5-report.md)；阶段三、阶段四的实现细节见对应报告；分词器 A/B 与真实模型验证见 [docs/evaluation-report.md](docs/evaluation-report.md)。`eval/rag/corpus/` 是 阶段五评测的冻结快照，保留当时文档内容用于可复现实验，不代表最新项目状态。

## 11. 已知边界与未完成事项

### 11.1 评测与真实模型（当前已完成 vs 未完成）

- **已完成**：
  - 真实 SiliconFlow `BAAI/bge-m3`（1024 维）与 DeepSeek `deepseek-flash` 接入，阶段二/三/四验收在真实配置下重跑通过。
  - 固定 20 篇语料 × 30 条查询上完成 `cjk → IK Analyzer` A/B：BM25 Hit@5 `0.966667 → 1.0`、Recall@5 `0.95 → 1.0`、MRR `0.95 → 0.983333`；q21 从 Top5 未命中变为第 1。API `HYBRID` / `VECTOR` 在该小集上饱和，指标不变。详见 [docs/evaluation-report.md](docs/evaluation-report.md)。
  - 阶段五固定 60 题完整评测：检索（VECTOR / HYBRID / 真实 HYBRID_RERANK）、grounding 与带答案对比均完成；`HYBRID_RERANK` 的 Hit@5 从 `0.833333` 提升到 `0.904762`，grounding accuracy 从 `0.75` 提升到 `1.0`，回答引用覆盖率从 `0.761905` 提升到 `0.797619`。原始结果在 `eval/rag/results/`，代码与结果提交 `4c2b62b`。
  - 默认 LLM 配置已修复：`LLM_MAX_TOKENS=4096`、`LLM_TIMEOUT_SECONDS=120`；本轮两组回答评测 `chat_errors=0`。
  - 可观测性与审计：`kb_retrieval_log` 已写入；`/actuator/prometheus` 可用；检索 / grounding / 对话 / LLM token 与成本指标可见；慢 SQL 拦截器已实现并有单测。
  - 工程化：100 个单测（24 个测试类）、12 个 Testcontainers 集成测试、GitHub Actions 工作流；最新 run `52776099246`（commit `4c2b62b`，100 单测 + 12 集成测试）通过。
- **未完成 / 未证明**：
  - Rerank 默认仍关闭（`RERANK_ENABLED=false`）；`min-rerank-score=0.5` 仅在本次 56 题 grounding 集上校准，样本来自小规模合成集，不能外推。
  - 回答质量评测无人工语义评分；引用精确率 / 覆盖率按标注的相关 chunk 计算，不能解读为“回答准确率”；HYBRID 基线 / Rerank 分别有 5 / 7 条可回答回答含宽泛拒答措辞，需要人工复核。
  - 无并发 / 容量压测、无真实 Rerank 故障注入、无 LLM 配额 / 限流、无检索日志保留与清理策略、无 Prometheus 告警规则与可视化看板。
  - 慢 SQL 只有单测覆盖、无真实慢 SQL 样本；LLM 成本默认单价为 0，成本指标不是实际账单；集成测试的 ES 使用 cjk，未在容器内验证 IK 插件。
- **Mock 仍是安全默认**：`.env.example` 默认 `mock` Embedding/LLM；仓库不包含真实密钥，本地 `.env` 不提交。Mock 只用于确定性单元测试 / 验收，不能代表真实检索/生成效果。

### 11.2 检索

- 只检索 `READY` 文档；`PENDING` / `FAILED` / `DELETING` 不参与。
- 无查询改写、无元数据过滤（除 `kbId` / `documentId` 外）、无分页、无融合权重、无多路召回（仅 BM25 + kNN 两路）。
- **模式范围**：`mode` 枚举只有 `VECTOR` 与 `HYBRID`；`VECTOR` 只走 kNN，`HYBRID` 走 BM25 + kNN + RRF。不支持纯 BM25 关键词模式，`mode=BM25` 会按未知枚举返回 `4001`。阶段三验收覆盖 `HYBRID` 与 `VECTOR`。
- `VECTOR` 用 `min-vector-score=0.75` 判断“有依据”，该阈值仍是**启发式配置，未经单独校准**；无 Rerank 的 `HYBRID` 仍以 BM25 任意命中或向量阈值判定有依据，BM25 命中不判断相关性强度。启用 Rerank 且存在候选时改由 Top1 Rerank 分数 ≥ `min-rerank-score`（默认 0.5）判定，该阈值仅在 56 题固定集上校准。
- 分词器 A/B 只在 20 篇合成语料 / 30 条查询上做了单次运行；`api_hybrid` 已饱和且延迟变化含噪声，不能据此声称排序或性能普遍提升（见 [evaluation-report.md](docs/evaluation-report.md)）。
- `kb_retrieval_log` 已写入检索审计；无日志保留 / 清理策略，审计写入失败只告警不影响检索。
- 无 Redis 缓存、无限流；检索为同步调用。错误码：ES 检索异常 → `6004`；查询向量生成失败 / Rerank 失败（含显式 `rerank=true` 但服务未启用）→ `6003`；入库阶段 Embedding 失败仍为 `6002`。
- `rerank=true` 时若重排失败按 `6003` 返回（不静默降级）；Rerank 已用真实 SiliconFlow 服务完成检索、grounding 与带答案对比，但默认关闭，未纳入常规验收脚本。

### 11.3 对话与 SSE

- 拒答仅由检索 `grounded` 决定，不做 LLM 二次判断；拒答文案固定 `知识库中没有足够依据`。
- 引用只识别 `[n]` 并按 `refNo` 校验、保留首次出现顺序，**不保证答案事实正确**，也不支持自定义引用格式。
- 无重新生成、编辑、删除、重命名会话；无点赞 / 反馈；无消息内部分内容持久化（流式只在完成后落库助手消息）。
- 模型 / 检索失败时保留 USER 消息、不写 ASSISTANT；不自动重试、无降级模型；SSE 超时 120s；无断点续传。
- 历史仅取最近 3 轮、估算 ≤800 token，且只取 `SUCCESS` 消息；估算为 CJK 1 字符 ≈ 1 token、其他 4 字符 ≈ 1 token，非真实 tokenizer。
- 客户端断开时取消上游调用；但无法保证下游已经产生的部分内容落库（按设计不落库）。
- 会话仅所有者可读写；**管理员 / 共享会话 / RBAC 未实现**；`kb_chat_session` / `kb_chat_message` / `kb_retrieval_log` 均已启用（审计日志写入与边界见 §2（阶段五）与 §8.5）；未新增 V3 迁移。

### 11.4 工程与运维

- **已有 CI（GitHub Actions，最新 run `52776099246`）与 Testcontainers 集成测试、Prometheus 指标和检索审计**；但无覆盖率门槛；无告警规则 / 看板 / 指标长期存储、无完整分布式链路追踪（仅 TraceId + 日志）；无 Outbox；无管理员后台 / 知识库统计 / 任务进度查询 / 文档在线预览。
- 本地运行集成测试需要可用的 Docker daemon；Windows 本机 Testcontainers 2.0.5 需要 `DOCKER_HOST=npipe:////./pipe/dockerDesktopLinuxEngine`（或由 Testcontainers 识别的 Docker 配置）；CI 环境使用默认 Docker。
- 无文档版本管理；重建索引为同步触发异步任务，无批量重建 API；失败重试需手动 `reindex` 或恢复调度。
- `kb_document.file_sha256` 仅记录文件指纹，**未做内容去重 / 秒传**；同一文件可重复上传为不同文档。
- 文档删除为逻辑删除，ES / 文件清理与 DB 事务存在短暂不一致窗口；无 DLQ 可视化管理。
- 单机部署，未做高可用、多租户、限流、配额；验收会在本地库留下测试数据，无清理脚本。
- 当前 `docker-compose.yml` 中的 Redis 仅启动未使用；`scripts/init_db.sql` 仅作参考，正常流程使用 Flyway。

### 11.5 文档与交付

- 文档更新范围：本轮新增 [项目全景与面试问答](docs/project-overview-and-interview.md)，并更新本 README 的文档导航与 [resume-project.md](docs/resume-project.md) 顶部历史说明；其余 `docs/` 阶段文档仍为对应阶段的版本。面试与最新总览以 `project-overview-and-interview.md` 与 README 为准。
- 阶段一完整 26 项验收需 Docker CLI 执行 DB / 文件检查；本轮最终回归只执行 HTTP-only 24 项。
- 本版本已在真实 BGE-M3 + DeepSeek Flash 配置下跑通入库、检索与问答；Rerank 已完成检索、grounding 与带答案评测，但默认关闭，阈值仅在小型固定集上校准；分词器 A/B 与 阶段五评测均为小规模合成集上的单次运行，不能外推为生产质量。

## 12. 版本与提交

| 项目 | 值 |
| --- | --- |
| 项目版本 | `0.4.0`（阶段一至阶段五 + 真实模型 + Rerank/grounding 闭环与可观测性） |
| 代码与评测提交 | `4c2b62b`（Rerank/grounding + 可观测性，最新）；`e0cc302`（阶段五评测资产）；`ccb2e3a`（集成测试 + CI）；`8943705`（CI YAML 修复）；`79687a5`（真实模型 + IK + 分词器评测）；功能代码基线 `3169ca5` |
| 测试 | 100 个 JUnit 单元测试（24 个测试类）+ 12 个集成测试（Testcontainers 2.0.5） |
| 验收 | 阶段一 24/24（HTTP-only）；阶段二 35/35；阶段三 14/14；阶段四 27/27 |
| 阶段五评测 | 检索 VECTOR / HYBRID / HYBRID_RERANK Hit@5 = 0.690476 / 0.833333 / 0.904762；HYBRID v5 与 HYBRID_RERANK v1 回答均 0 错误、42/42 带引用；Rerank grounding accuracy 1.0；最新 CI run `52776099246` |
| 真实模型 | 本地 `.env`：Embedding = SiliconFlow `BAAI/bge-m3`；LLM = DeepSeek `deepseek-flash`；`.env.example` 默认 Mock；应用默认 `LLM_MAX_TOKENS=4096`、`LLM_TIMEOUT_SECONDS=120`；Rerank 已完成检索、grounding 与带答案评测 |
| 分词器 | 当前 IK Analyzer（`ik_max_word` / `ik_smart`）；cjk 基线结果见评测报告 |
| 未实现 | 人工语义评测、并发/容量压测、Rerank 默认开启、真实 Rerank 故障注入、Prometheus 告警与可视化面板、日志清理、V3 迁移 |

---

**相关文档**：[项目全景与面试问答](docs/project-overview-and-interview.md) · [接口文档](docs/api.md) · [架构说明](docs/architecture.md) · [阶段五评测与工程化报告](docs/day5-report.md) · [分词器 A/B 评测](docs/evaluation-report.md) · [阶段三报告](docs/day3-report.md) · [阶段四报告](docs/day4-report.md) · [阶段一报告](docs/day1-report.md) · [阶段二报告](docs/day2-report.md)
