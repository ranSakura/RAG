# RAG 知识库后端（Java / Spring Boot + Vue 3）

> 文档异步入库，支持版本快照与回滚、父子切片、BM25 + kNN + RRF 混合检索、可选 Rerank、带可回溯引用的多轮流式问答；配套 Vue 3 查看台与自动评测脚本。

项目地址：<https://github.com/ranSakura/RAG>

## 核心特性

- **文档生命周期**：PDF / DOCX / Markdown / TXT 异步入库，支持父子切片、自动摘要、版本快照、版本回滚和参数化重建索引。
- **检索**：ES BM25 与 kNN 双路召回，应用层 RRF 融合，可选 Rerank；返回 grounded 判定与父块上下文。
- **可回溯问答**：会话与多轮历史、SSE 流式回答、无依据拒答；citation 带页号、段落序号和原文 quote，可在查看台中定位并高亮。
- **Vue 3 查看台**：覆盖登录、知识库、文档上传/版本/摘要/切片、PDF 与文本文档预览、检索结果、问答和引用跳转。
- **自动评测**：从真实文档自动生成问题，比较不同切片参数和检索策略的 Hit@5、答案准确率与 token 成本，输出可复现报告。

## 1. 架构与主链路

### 1.1 组件架构

```mermaid
flowchart LR
    U["用户 / 浏览器"] --> FE["Vue 3 + Vite + PDF.js 查看台"]
    FE -->|"JWT + REST / SSE"| API["Spring Boot 3.2 API"]
    API --> AU["认证 / 知识库 owner·visibility"]
    API --> DS["DocumentService"]
    DS --> FS["本地文件"]
    DS --> DB["MySQL 8"]
    DS -->|"afterCommit 投递"| MQ["RabbitMQ 文档入库队列"]
    MQ --> IP["IngestProcessor"]
    IP --> PA["解析 / 父子切块"]
    PA --> EM["Embedding"]
    IP --> ES["Elasticsearch 8"]
    IP --> SM["LLM 摘要 / 抽取式回退"]
    SM --> DB
    API --> RS["RetrievalService"]
    RS --> ES
    RS --> RR["RRF / 可选 Rerank / grounding"]
    RR --> CS["ChatService / Prompt"]
    CS --> LLM["DeepSeek / Mock LLM"]
    CS --> DB
    CS --> SSE["SSE：delta / citations / done"] --> FE
```

### 1.2 核心时序

```mermaid
sequenceDiagram
    actor U as 用户
    participant FE as 查看台
    participant API as Spring Boot API
    participant DB as MySQL
    participant MQ as RabbitMQ
    participant ING as IngestProcessor
    participant ES as Elasticsearch
    participant LLM as LLM

    U->>FE: 上传文档 / 上传新版本 / 回滚
    FE->>API: POST /documents（JWT）
    API->>DB: 创建文档、版本与入库任务
    API->>MQ: 事务提交后投递入库消息
    API-->>FE: 返回 PENDING，前端轮询文档状态
    MQ->>ING: claim 任务
    ING->>ING: 解析、父子切片、Embedding
    ING->>ES: 删除旧 chunks 后批量索引新 chunks
    ING->>LLM: 生成摘要（失败回退抽取式）
    ING->>DB: 事务标记版本 READY 并激活 activeVersionId
    U->>FE: 提问
    FE->>API: 发起 SSE 问答
    API->>ES: BM25 + kNN 召回
    API->>API: RRF 融合 + 可选 Rerank + grounding
    alt grounding 通过
        API->>LLM: 携带父块上下文的 Prompt
        API-->>FE: delta → citations → done
    else 无依据
        API-->>FE: 固定拒答（不调用 LLM）
    end
```

## 2. 功能说明

### 2.1 文档接入、父子切片与版本

- 支持 `PDF`、`DOCX`、`Markdown`、`TXT` 四类文件；单文件上限 20MB，原文件落本地存储并记录 SHA-256；同一文件可重复上传，内容去重暂未实现。
- 入库通过 RabbitMQ 异步执行，任务状态和文档状态使用状态机管理，失败可由定时恢复任务补发或由用户手动重建。状态流转：`PENDING → PARSING → CHUNKING → EMBEDDING → INDEXING → READY / FAILED`。
- **父子切片**：子块默认 600 字符、重叠 80 字符，按句末边界切分；多个相邻子块组成目标 1200 字符的父块。检索命中子块，回答时把父块上下文交给模型；父内容同样记录在切片中，供查看台展示。重新索引时可通过参数调整 `chunkSize`、`chunkOverlap`、`parentSize`。
- **文档摘要**：入库完成后调用 LLM 生成简洁摘要并写入文档及当前版本；未配置真实 LLM 或调用失败时回退为抽取式摘要。
- **版本快照与回滚**：每次上传新版本都会生成一条 `kb_document_version`，保存文件名、类型、大小、SHA-256、本地存储位置、切片数与摘要，并异步重新解析和建立索引；成功后才切换 `activeVersionId`。历史版本可在版本列表中查看，并回滚到处于 `READY` 状态的版本。
- **引用定位信息**：PDF 逐页解析并记录页码，Markdown 记录标题路径，所有切片记录段落序号；检索结果和 citation 同时携带原文 `quote`，供前端在 PDF 页或文本中高亮。

### 2.2 检索与 grounding

- 支持两种检索模式：
  - `VECTOR`：仅向量 kNN；
  - `HYBRID`：BM25 与 kNN 各召回候选，再用应用层 RRF（`k=60`）融合。
- 默认 topK=5，范围 1–20；无查询改写、无额外元数据过滤；只检索当前用户可读且状态为 `READY` 的文档。
- 可选 HTTP Rerank（默认关闭）。开启后先对候选重排，再用 Top1 Rerank 分数与阈值判断是否有依据；未开启 Rerank 时，`VECTOR` 看向量相似度阈值，`HYBRID` 看 BM25 是否命中或向量最高分是否达到阈值。
- 检索响应包含 `query`、`mode`、`latencyMs`、`grounded` 与 `hits`；命中包含子块内容、父块上下文、页码、段落序号、来源文档、标题路径和分数。
- Rerank 不可用时不静默降级：显式请求 Rerank 但服务未启用或调用失败会返回错误。

### 2.3 多轮问答、SSE 与引用

- 会话归属于用户；消息按顺序持久化，提问会携带最近 3 轮、估算不超过 800 token 的历史。
- 提问前先检索当前知识库；无足够依据时返回固定拒答，不调用 LLM。回答过程中的检索与生成失败不会写入助手消息。
- 默认返回 SSE 流，事件顺序为：`delta`（增量文本）→ `citations`（引用列表）→ `done`（助手消息 ID、usage、耗时）；流建立后的错误以 `error` 事件返回。加 `?stream=false` 可获得普通 JSON 响应。
- 每轮请求可指定检索模式：`VECTOR`、`HYBRID` 或 `HYBRID_RERANK`（等价于 HYBRID + Rerank）；`mode` 和 `rerank` 都不传时沿用服务端配置；显式传了 `mode` 但未传 `rerank` 时，`HYBRID_RERANK` 开启 Rerank，`VECTOR`/`HYBRID` 不开启。直接调用检索接口时 `mode` 枚举只有 `VECTOR`/`HYBRID`，Rerank 用单独的 `rerank=true` 开启。
- 回答中的 `[n]` 会校验并映射为 citation。citation 字段：`refNo`、`chunkId`、`documentId`、`documentName`、`sectionPath`、`pageNo`、`paragraphNo`、`quote`。引用号用于展示和定位，不代表对答案事实正确性的保证。

### 2.4 Vue 3 查看台

前端位于 [`frontend/`](frontend/)，使用 Vue 3、Vite 和 PDF.js：

- 注册、登录与 JWT 会话；
- 知识库列表、创建和删除；
- 文档上传、状态列表、文档摘要、切片列表；
- PDF（Canvas 渲染 + 引文高亮）和 Markdown/TXT 原文预览；
- 版本历史、上传新版本、回滚到 READY 版本；
- 检索页：选择 VECTOR / HYBRID / HYBRID_RERANK，查看命中与父块上下文；
- 问答页：创建/切换会话、SSE 流式输出、引用列表；
- 点击 citation 自动跳转到文档页签，并定位到对应 PDF 页或文本片段进行高亮。

> 查看台通过 Vite `/api` 代理访问后端，开发模式默认代理到 `http://127.0.0.1:8080`。登录状态保存在浏览器 `localStorage` 的 `rag-viewer-auth` 中。

### 2.5 自动评测闭环

`scripts/eval_auto.py` 只依赖 Python 标准库，用于在真实后端上自动完成一次小型评测闭环：

1. 创建私有知识库并上传语料中的文档；
2. 让 LLM 根据已入库文档生成问题、参考答案与来源文档；
3. 用不同的切片参数重建索引；
4. 对比 VECTOR / HYBRID / HYBRID_RERANK 的检索 Hit@5、答案准确率和 token 成本；
5. 输出数据集、原始结果和 Markdown 报告到 [`eval/rag/auto/`](eval/rag/auto/)。

当前报告：[`eval/rag/auto/auto-eval-report.md`](eval/rag/auto/auto-eval-report.md)。最近一次运行使用 6 篇文档、8 个问题（6 个单文档、2 个多文档）、topK=5：

| 切片配置 | 检索策略 | Hit@5 | 答案准确率 | 估算成本（元） |
| --- | --- | ---: | ---: | ---: |
| default（600/80/1200） | VECTOR | 0.750 | 0.875 | 0.0408 |
| default（600/80/1200） | HYBRID | 0.625 | 0.625 | 0.0405 |
| default（600/80/1200） | HYBRID_RERANK | 0.750 | 1.000 | 0.0429 |
| compact（400/60/800） | VECTOR | 0.750 | 0.750 | 0.0374 |
| compact（400/60/800） | HYBRID | 0.750 | 0.750 | 0.0344 |
| compact（400/60/800） | HYBRID_RERANK | 0.875 | 1.000 | 0.0334 |

- 当前自动评测是小样本回归评测：问题由 LLM 自动生成，答案由 LLM judge 对照参考答案判断；如果语料本身是历史文档，题目和参考答案也可能继承旧口径。
- 成本按输入 1 元/百万 token、输出 4 元/百万 token 估算，不含缓存折扣、Embedding、Rerank 和重建索引费用。
- `HYBRID_RERANK` 需要服务端启用 Rerank 并配置可用服务。
- 仓库同时保留固定 60 题评测脚本和数据（`scripts/eval_rag.py`、`eval/rag/corpus/`、`eval/rag/results/`），用于固定集对比；本 README 的最新结果来自上述自动评测。

## 固定 60 题评测结果

固定评测集由 60 题组成：30 道单文档题、12 道多文档题、14 道不可回答题和 4 道权限检查。它与 8 题自动生成评测是两套不同资产。固定集由 `scripts/eval_rag.py` 运行，TopK=5：

| 检索策略 | Hit@5 | Recall@5 | MRR |
| --- | ---: | ---: | ---: |
| VECTOR | 0.690 | 0.607 | 0.493 |
| HYBRID | 0.833 | 0.762 | 0.587 |
| HYBRID + Rerank | 0.905 | 0.798 | 0.721 |

- 在固定集的 Rerank 答案评测中，42/42 道可回答题生成了带引用的回答，14 道不可回答题带引用为 0，4/4 权限检查通过，grounding accuracy 为 1.0；citation precision 0.248、coverage 0.798。引用号只校验 `[n]` 是否存在于本次检索命中，不代表逐句语义蕴含，不能把“有引用”理解为事实核验。
- 固定 60 题是小规模人工集，不能外推为生产 SLO；启用 Rerank 会增加一次外部调用，延迟与成本区间应结合自动评测一起看。

## 数据模型

MySQL 共 9 张表，Flyway V1–V3 管理；不在数据库层定义物理外键，关联一致性由应用层维护：

| 表 | 作用 | 关键字段/约束 |
| --- | --- | --- |
| `kb_user` | 用户账号 | `username` 唯一、`password_hash`（BCrypt） |
| `kb_knowledge_base` | 知识库 | `owner_id`、`visibility`（PRIVATE/PUBLIC） |
| `kb_document` | 文档当前状态与当前文件 | `status`、`storage_key`、`chunk_count`、`summary`、`active_version_id`、`file_sha256` |
| `kb_document_version` | 文件级版本快照 | `document_id`、`version_no`、`storage_key`、`status`、`chunk_count`、`summary`、`activated_at` |
| `kb_chunk` | 子块与父块上下文 | `document_id`、`chunk_index`、`paragraph_no`、`content`、`parent_content`、`token_count`、`section_path`、`page_no`；`(document_id, chunk_index)` 唯一 |
| `kb_ingest_task` | 异步入库任务 | `document_id`、`version_id`、`status`、`attempt`、`max_attempts`、`publish_attempts`、`chunk_size`、`chunk_overlap`、`parent_size` |
| `kb_chat_session` | 会话 | `kb_id`、`user_id`、`title` |
| `kb_chat_message` | 会话消息 | `session_id`、`role`、`content`、`citations`（JSON）、`prompt_tokens`、`completion_tokens`、`model`、`latency_ms`、`status` |
| `kb_retrieval_log` | 检索审计 | `trace_id`、`kb_id`、`user_id`、`session_id`、`query_text`、`mode`、`rerank`、`top_k`、`latency_ms`、`hit_count` |

版本与切片之间的关系是：`kb_document.active_version_id` 指向当前 READY 的 `kb_document_version`；`kb_chunk` 保存的是当前文档版本生成的切片集合；`kb_document_version` 保留各版本文件元数据与摘要，但历史版本的 chunks 不并存。引用由 `kb_chat_message.citations` JSON 保存，评测结果存放在 `eval/rag/` 的文件中，不另建评测结果表。

## 失败案例复盘

- **DeepSeek 思考模式耗尽默认 token 预算**：默认 `max_tokens=1024` 时，DeepSeek flash 的 reasoning 会先消耗预算，导致 `content` 为空。修复为把默认值与 `.env.example` 调到 4096，并在评测和高频调用场景控制思考模式；这类问题应先核对模型协议与用量，而不是无脑重试。
- **版本切换不是原子“双版本并存”**：上传新版本/回滚会先把文档置为 `PENDING`、删除旧 chunks，再异步重建；失败时文档与版本标记 `FAILED`，不自动回退旧版本。这样避免新旧 chunks 混用，但失败时需要重新上传或对 READY 版本再次回滚恢复，属于已知取舍。
- **引用精度与定位粒度**：citation 的 `paragraphNo` 是解析块序号，PDF 按页解析时通常只能依赖 `pageNo + quote` 高亮；quote 取子块前 160 字符。citation precision 只有约 0.248，正确回答可能依赖多个引用，不能把“引用存在”讲成“逐句都有证据”。
- **Rerank 没有证据时不降级**：显式请求 Rerank 但开关未启用或调用失败会返回 6003，不静默改走 HYBRID；默认关闭。固定 60 题上的提升是小样本结论，阈值 0.5/0.75 只是当前校准值。

## 3. 技术栈

| 层次 | 选型 |
| --- | --- |
| 后端 | Java 17、Spring Boot 3.2.5、Spring Security + JWT、MyBatis-Plus 3.5.5、Flyway |
| 数据与检索 | MySQL 8、Elasticsearch 8.11.4（IK Analyzer）、RabbitMQ 3.13 |
| 模型 | OpenAI 兼容 Embedding（SiliconFlow BGE-M3，1024 维）、DeepSeek Chat、BGE Rerank |
| 文件解析 | Apache Tika、PDFBox |
| 前端 | Vue 3、Vite、PDF.js |
| 评测 | Python 标准库、LLM judge |
| 运行 | Docker Compose、Maven Wrapper |

Redis 容器仍在 Compose 中预留，但当前版本未用于业务。

## 4. 快速开始

### 4.1 前置条件

- JDK 17
- Docker（MySQL、RabbitMQ、Elasticsearch）
- Node.js 22.13+ 与 pnpm 11.28.5（运行查看台；pnpm 11 不支持 Node 20）
- Python 3（运行自动评测）

以下命令默认在 `RAG/` 仓库根目录执行。

### 4.2 启动基础设施与后端

```powershell
copy .env.example .env
docker compose up -d
docker compose ps

# Windows 示例；Linux/macOS 用 ./mvnw
.\mvnw.cmd clean package -DskipTests
java -jar target\rag-knowledge-base.jar
```

- 应用从当前工作目录读取 `.env`，请在 `RAG/` 下启动。
- Flyway 会在启动时自动执行 V1–V3 迁移，无需手工执行 SQL。
- 启动后可访问 Knife4j：`http://127.0.0.1:8080/doc.html`，健康检查：`http://127.0.0.1:8080/actuator/health`。
- 如本机端口冲突，可在 `.env` 中调整 `MYSQL_PORT`、`ES_PORT`、`RABBITMQ_PORT` 等，并同步修改对应连接地址。
- 默认配置使用 Mock Embedding/LLM，可直接跑通业务链路；Mock LLM 不支持真实模型式问答和生成摘要，摘要会使用抽取式回退。

### 4.3 接入真实模型与 Rerank

在 `.env` 中设置（示例，不要把真实密钥提交到仓库）：

```dotenv
EMBEDDING_PROVIDER=openai
EMBEDDING_BASE_URL=https://api.siliconflow.cn/v1
EMBEDDING_MODEL=BAAI/bge-m3
EMBEDDING_API_KEY=sk-...
EMBEDDING_DIM=1024

LLM_PROVIDER=openai
LLM_BASE_URL=https://api.deepseek.com
LLM_MODEL=deepseek-flash
LLM_API_KEY=sk-...

RERANK_ENABLED=true
RERANK_BASE_URL=https://api.siliconflow.cn/v1
RERANK_MODEL=BAAI/bge-reranker-v2-m3
RERANK_API_KEY=sk-...
```

修改后重启后端。自动摘要和自动评测需要真实 LLM；`HYBRID_RERANK` 需要 `RERANK_ENABLED=true` 和可用 Rerank 服务。

### 4.4 启动 Vue 3 查看台

```powershell
cd frontend
pnpm install
pnpm dev
```

打开 `http://127.0.0.1:5173`，先注册/登录，再创建知识库并上传文档。默认代理到 `http://127.0.0.1:8080`；需要代理到其他后端时设置环境变量 `VITE_API_PROXY_TARGET`。

```powershell
pnpm build      # 生成 frontend/dist
pnpm preview    # 本地预览构建产物
```

Spring Boot 默认不托管前端静态文件；生产部署时可用 Nginx 等静态服务器托管 `frontend/dist`，并将 `/api` 反向代理到后端。

#### 4.4.1 常见问题：PowerShell 提示“无法将 pnpm 项识别为 cmdlet…”

这表示当前 PowerShell 的 PATH 中没有 pnpm 命令，不是项目代码问题。pnpm 11.28.5 要求 Node.js ≥ 22.13：

1. 安装 Node.js 22.13+（推荐 Node 24 LTS），安装时勾选 Add to PATH，然后重新打开 PowerShell。
2. 启用或安装 pnpm（二选一），并在运行前确认版本：

```powershell
node -v
npm -v
corepack enable
corepack prepare pnpm@11.28.5 --activate
# 或：npm install -g pnpm@11.28.5
pnpm -v
```

如果 corepack 被 PowerShell 执行策略拦截，可改用 `corepack.cmd enable`，或直接执行 `npm install -g pnpm@11.28.5`。

3. 进入 `frontend` 目录（不是 `RAG` 根目录）安装和启动：

```powershell
cd frontend
pnpm install
pnpm dev
```

打开 `http://127.0.0.1:5173`；同时确保后端在 `http://127.0.0.1:8080` 运行，否则 `/api` 代理请求会失败。

如果不想安装全局 Node，也可以使用当前 DSH 运行时自带的 Node 和 pnpm：

```powershell
$node = 'C:\Users\31902\.dsh\dsh-runtimes\dsh-primary-runtime\dependencies\node\bin\node.exe'
$pnpm = 'C:\Users\31902\.dsh\dsh-runtimes\dsh-primary-runtime\dependencies\pnpm\bin\pnpm.mjs'
cd 'RAG\frontend'
& $node $pnpm install --registry=https://registry.npmmirror.com
& $node $pnpm dev --host 127.0.0.1 --port 5173 --strictPort
```

### 4.5 运行自动评测

自动评测需要后端正在运行，并在 `RAG/.env` 中配置真实 LLM：

```powershell
python -X utf8 scripts/eval_auto.py
```

脚本默认创建一个临时私有知识库，上传语料目录中的文档，自动生成问题并按 `default:600:80:1200`、`compact:400:60:800` 两种配置重建索引，比较三种检索策略。常用选项：

```powershell
python -X utf8 scripts/eval_auto.py --help
python -X utf8 scripts/eval_auto.py --workers 3 --no-judge
python -X utf8 scripts/eval_auto.py --documents 14-learning-day2-ingest.md,15-learning-day3-retrieval.md
```

结果写入 `eval/rag/auto/`，会覆盖上一次的报告、数据集和原始结果。

## 5. 接口

后端统一前缀为 `/api/v1`。统一响应为 `Result<T>`：`code=0` 表示成功，其余为业务错误码；JSON 业务错误和 SSE 错误事件使用同一套错误码。除注册、登录、OpenAPI/健康检查外，接口需要 `Authorization: Bearer <token>`。

共 23 个业务接口：

| 模块 | 方法 | 路径 | 说明 |
| --- | --- | --- | --- |
| 认证 | POST | `/api/v1/auth/register` | 注册（`username` / `password`） |
| 认证 | POST | `/api/v1/auth/login` | 登录并返回 JWT |
| 认证 | GET | `/api/v1/auth/me` | 当前用户 |
| 知识库 | POST | `/api/v1/knowledge-bases` | 创建知识库，`visibility` 默认 `PRIVATE` |
| 知识库 | GET | `/api/v1/knowledge-bases` | 分页列出自己的与公开的知识库 |
| 知识库 | GET | `/api/v1/knowledge-bases/{kbId}` | 知识库详情 |
| 知识库 | PATCH | `/api/v1/knowledge-bases/{kbId}` | 更新名称、描述或可见性（仅所有者） |
| 知识库 | DELETE | `/api/v1/knowledge-bases/{kbId}` | 删除知识库（仅所有者） |
| 文档 | POST | `/api/v1/knowledge-bases/{kbId}/documents` | 上传首个版本（multipart `file`） |
| 文档 | GET | `/api/v1/knowledge-bases/{kbId}/documents` | 文档分页列表 |
| 文档 | GET | `/api/v1/documents/{documentId}` | 文档详情、摘要和当前版本 |
| 文档 | GET | `/api/v1/documents/{documentId}/chunks` | 切片列表（含父块、段落序号） |
| 文档 | POST | `/api/v1/documents/{documentId}/versions` | 上传新版本（multipart `file`） |
| 文档 | GET | `/api/v1/documents/{documentId}/versions` | 版本列表（包含当前生效版本） |
| 文档 | POST | `/api/v1/documents/{documentId}/versions/{versionId}/rollback` | 回滚到 READY 版本并重新入库 |
| 文档 | GET | `/api/v1/documents/{documentId}/file` | 以 inline 形式获取文档原文 |
| 文档 | POST | `/api/v1/documents/{documentId}/reindex` | 重建索引，可选 query 参数：`chunkSize`、`chunkOverlap`、`parentSize` |
| 文档 | DELETE | `/api/v1/documents/{documentId}` | 删除文档及其版本文件 |
| 检索 | POST | `/api/v1/knowledge-bases/{kbId}/retrieval` | 检索；请求体字段包括 `query`、`topK`、`mode`（VECTOR/HYBRID）、`rerank` |
| 会话 | POST | `/api/v1/knowledge-bases/{kbId}/chat-sessions` | 新建会话 |
| 会话 | GET | `/api/v1/knowledge-bases/{kbId}/chat-sessions` | 会话分页列表 |
| 会话 | GET | `/api/v1/chat-sessions/{sessionId}/messages` | 消息分页列表（含 citation） |
| 问答 | POST | `/api/v1/chat-sessions/{sessionId}/messages` | 提问；默认 SSE，`?stream=false` 返回 JSON；请求体可选 `mode`（VECTOR/HYBRID/HYBRID_RERANK）与 `rerank` |

补充说明：

- **版本上传/回滚/重建索引**都会创建异步入库任务并返回任务 ID；需要通过文档详情或版本列表轮询状态变化，完成后才会进入 `READY`。
- **PDF 文件预览**：查看台用 JWT 拉取 `/file` 得到二进制内容，再用 PDF.js 渲染；citation 跳转先翻到 `pageNo`，再用 `quote` 高亮匹配片段。
- **SSE 事件**：`delta`、`citations`、`done`、`error`；鉴权、参数、归属等建立流之前的错误仍返回普通 JSON。
- 完整请求/响应字段可在启动后通过 Knife4j 查看，或阅读对应 Controller / DTO 源码。

## 6. 配置

完整变量见 [`.env.example`](.env.example) 与 `src/main/resources/application.yml`。主要配置：

| 分类 | 变量 | 说明 |
| --- | --- | --- |
| 基础设施 | `MYSQL_*`、`RABBITMQ_*`、`ES_URL`、`ES_INDEX` | 数据库、消息队列、Elasticsearch 连接 |
| 安全与存储 | `JWT_SECRET`、`JWT_EXPIRE`、`APP_STORAGE_DIR` | JWT 密钥与有效期、文件落盘目录 |
| Embedding | `EMBEDDING_PROVIDER`、`EMBEDDING_DIM`、`EMBEDDING_BATCH_SIZE`、`EMBEDDING_*` | 默认 `mock`，可切换 OpenAI 兼容服务 |
| 切片 | `CHUNK_SIZE=600`、`CHUNK_OVERLAP=80` | 子块大小与重叠；父块默认 1200，可在重建时用 `parentSize` 调整 |
| 检索 | `TOP_K=5`、`RETRIEVAL_CANDIDATE_SIZE=20`、`RETRIEVAL_RRF_K=60`、`RETRIEVAL_MIN_VECTOR_SCORE=0.75`、`RETRIEVAL_MIN_RERANK_SCORE=0.5` | 召回、融合与 grounding 阈值 |
| Rerank | `RERANK_ENABLED`、`RERANK_BASE_URL`、`RERANK_MODEL`、`RERANK_API_KEY`、`RERANK_TIMEOUT_SECONDS` | 默认关闭；启用后使用 `{baseUrl}/rerank` |
| LLM | `LLM_PROVIDER`、`LLM_BASE_URL`、`LLM_MODEL`、`LLM_API_KEY`、`LLM_TEMPERATURE`、`LLM_MAX_TOKENS=4096`、`LLM_TIMEOUT_SECONDS=120` | 默认 `mock`；真实模型接入后可生成摘要和回答 |
| 历史 | `LLM_HISTORY_ROUNDS=3`、`LLM_HISTORY_MAX_TOKENS=800` | 多轮对话携带的历史范围 |
| 入库 | `INGEST_PUBLISH_TIMEOUT_SECONDS`、`INGEST_PROCESSING_TIMEOUT_SECONDS`、`INGEST_RECOVERY_INTERVAL_MS` 等 | MQ 发布确认与失败恢复 |

- `LLM_MAX_TOKENS` 默认 4096，是为了兼容思考模型会把推理 token 计入输出预算的情况；过小可能导致返回内容为空。
- 检索阈值（0.75 / 0.5）是在小规模评测集上校准的启发式值，不构成生产质量保证。
- `.env` 已被 Git 忽略；不要提交真实 API Key 或 JWT 密钥。

## 7. 项目结构

```text
RAG/
├── frontend/                         # Vue 3 + Vite + PDF.js 查看台
├── scripts/
│   ├── eval_auto.py                  # 自动生成问题并对比切片/检索策略
│   └── eval_rag.py                   # 固定 60 题评测脚本
├── eval/rag/
│   ├── auto/                         # 自动评测的数据集、结果、报告
│   ├── corpus/                       # 固定评测语料
│   └── results/                      # 固定评测历史结果
├── src/main/java/io/github/ransakura/rag/
│   ├── auth/                         # 注册、登录、JWT
│   ├── kb/                           # 知识库 CRUD 与权限
│   ├── document/                     # 文档、版本、解析、父子切片、摘要、存储
│   ├── ingest/                       # RabbitMQ 入库、任务状态与恢复
│   ├── embedding/                    # Mock / OpenAI 兼容 Embedding
│   ├── retrieval/                    # 检索、RRF、Rerank、grounding
│   ├── chat/                         # 会话、Prompt、SSE、LLM 客户端、引用解析
│   ├── search/                       # Elasticsearch 索引与查询
│   ├── common/                       # 统一响应、错误码、异常、分页
│   └── config/                       # 属性绑定、安全、OpenAPI、MyBatis-Plus
├── src/main/resources/
│   ├── application.yml
│   └── db/migration/                 # Flyway V1 + V2 + V3
├── docker-compose.yml
├── .env.example
├── pom.xml
└── README.md
```

## 8. 已知边界

- **解析能力**：PDF 按页解析，不包含 OCR、复杂版面还原、表格结构提取；`paragraphNo` 是解析块序号，PDF 场景的精确位置主要依赖 `pageNo + quote` 高亮。DOCX / TXT 解析粒度较粗，不是版面级还原。
- **父子切片**：目前只有两级；父块内容会随子块一起保存，索引空间占用会相应增加。
- **版本**：保存的是文件级版本与元数据；切换版本或回滚会触发异步重新入库，不是即时切换；不支持单版本文件直接预览、版本 diff 或删除单个历史版本。若新版本/回滚入库失败，文档与对应版本会标记为 `FAILED`（旧 chunks 已清理），当前文件字段已指向本次上传文件，需要重新上传或对 `READY` 版本再次回滚来恢复。
- **Rerank**：默认关闭；启用依赖外部 Rerank 服务；离线阈值和自动评测样本都较小，不能外推为生产 SLO。
- **自动评测**：8 题样本、LLM 生成与 LLM judge 都存在偏差，且可能继承语料中的历史口径；当前脚本报告中的问题与参考答案不等同于人工标注。成本估算不含缓存折扣、Embedding、Rerank 和重建索引费用。
- **界面**：查看台定位为演示与验证工具，不是完整管理后台；没有 RBAC、管理员角色、共享会话、消息编辑/重新生成、反馈和会话重命名。
- **系统边界**：单机部署、本地文件存储、无内容去重/秒传、无高可用与多租户；Redis 容器未参与业务；没有面向生产的限流或配额控制。

## 9. 相关材料

- [自动评测最新报告](eval/rag/auto/auto-eval-report.md)
- [自动评测脚本](scripts/eval_auto.py)
- 固定 60 题脚本：`scripts/eval_rag.py`；语料：`eval/rag/corpus/`；历史结果：`eval/rag/results/`
