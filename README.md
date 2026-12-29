# RAG 知识库后端（rag-knowledge-base）

> 一个从零实现的 Java 后端 RAG 知识库项目：认证与知识库、文档上传、RabbitMQ 异步入库、解析/切块/向量化、MySQL chunk 与 Elasticsearch 索引；检索、带引用回答与评测将在后续阶段实现。  
> 仓库：<https://github.com/ranSakura/RAG>  
> 技术栈：Java 17 · Spring Boot 3.2.5 · Spring Security 6 · MyBatis-Plus · MySQL 8 · Redis 7 · RabbitMQ 3.13 · Elasticsearch 8 · JUnit 5

> **当前进度：Day 2 已完成**（`0.2.0`）。在 Day 1 的认证、知识库、文档上传之上，已经打通：MQ 入库消息、任务/文档状态机、Tika/PDFBox/Markdown 解析、TextChunker 切块、Embedding Provider（Mock/OpenAI 兼容）、MySQL chunk + ES 索引、发布确认/失败恢复、卡住任务回收、重索引与删除清理。当前 **46 个单元测试、35 项 Day 2 验收通过**（2026-12-29）。  
> Day 3+ 的混合检索、Rerank、LLM 会话/SSE 与评测尚未实现，文档中均标注为“计划中”；不要把规划当成现状。

项目定位与边界见 [Day 1 验收报告](docs/day1-report.md)、[Day 2 验收报告](docs/day2-report.md) 与 [架构说明](docs/architecture.md)。RAGFlow / LightRAG 仅作为设计参考与对照，不是本项目的代码基线；具体边界见 [architecture.md](docs/architecture.md)。

---

## 1. 当前已完成能力（Day 2）

| 模块 | 已实现内容 | 证据 |
|---|---|---|
| 工程骨架 | Maven Wrapper、单模块 Spring Boot 工程、分层包结构、统一启动类；版本 `0.2.0/day2` | `pom.xml`、`application.yml`、`RagApplication.java` |
| 基础设施 | Docker Compose 启动 MySQL / Redis / RabbitMQ / Elasticsearch；健康检查 | `docker-compose.yml` |
| 数据层 | Flyway `V1__init.sql` 建 8 张业务表；`V2__ingest_publish_attempts.sql` 为任务表增加 `publish_attempts`；MyBatis-Plus 映射 | `src/main/resources/db/migration/` |
| 认证与安全 | 注册、登录、当前用户；BCrypt 密码；JWT（HS256）无状态认证；每次请求从数据库重新加载用户状态；统一 4010/4030 输出 | `auth/`、`config/SecurityConfig.java` |
| 知识库 | 创建、分页列表、详情、PATCH 白名单更新、删除；`PRIVATE/PUBLIC` 权限隔离；有未删除文档时禁止删除 | `kb/` |
| 文档上传 | 仅知识库所有者可上传；校验空文件、文件名长度、扩展名、20 MB 限制；服务端生成 UUID 存储名；SHA-256；同一事务写入文档和 `PENDING` 入库任务，事务提交后发送 MQ；DB 失败时清理磁盘文件 | `document/`、`ingest/` |
| 异步入库 | RabbitMQ 入库消息、publisher confirm + mandatory return、消费者、任务 CAS/状态机；重复消息幂等；失败时清理 chunk/ES | `ingest/`、`config/RabbitIngestConfig.java` |
| 解析与切块 | Tika + PDFBox 解析 PDF/DOCX，Markdown 标题路径解析、TXT 解析；TextChunker 600 字符/80 overlap 切块；BOM 和 fenced code 已处理 | `document/parse/`、`document/chunk/` |
| Embedding 与索引 | Embedding Provider 抽象（Mock 确定性向量、OpenAI 兼容 HTTP Provider，含批量/超时/重试）；MySQL `kb_chunk` 写入与 Elasticsearch `kb_chunks` 索引；ES 使用 `cjk` 中文 analyzer 和 1024 维 dense_vector | `embedding/`、`search/` |
| 恢复与维护 | PENDING 发布补发、PROCESSING 卡住任务回收、发布次数上限；文档 chunks 分页、重索引、删除清理 API | `ingest/service/`、`document/` |
| 工程约定 | `Result<T>` / `PageResult<T>`、错误码、全局异常映射、`X-Trace-Id` 日志追踪（HTTP + MQ 消费者 MDC）、Actuator health/info、Knife4j/OpenAPI | `common/`、`config/` |
| 验证 | 46 个 JUnit 5 单元测试全部通过；Day 2 验收 35 项通过；Day 1 验收脚本已适配异步入库，HTTP-only 模式 24 项通过 | [Day 2 验收报告](docs/day2-report.md)、[Day 1 验收报告](docs/day1-report.md) |

> 验证环境日期：2026-12-29；Day 1 代码提交：`6bbf720`；Day 2 代码提交：`15ea9bb`。  
> 本地环境将 MySQL 映射到 3307、RabbitMQ 管理台映射到 15673（与同机另一项目端口错开），见[启动与端口](#4-快速开始)。

---

## 2. 七天路线图

| 阶段 | 目标 | 状态 |
|---|---|---|
| **Day 1** | 工程骨架 + 基础设施；Flyway 建表；JWT 注册/登录；知识库 CRUD；文档上传、任务落库；统一异常/Result；Knife4j；测试与验收 | ✅ 已完成 |
| **Day 2** | RabbitMQ 入库消息与消费者、状态机；Tika/PDFBox 解析；Markdown/通用切块；Embedding Provider（含 Mock）；批量写 MySQL chunk 与 ES；重试、补偿、卡住任务恢复；重索引/删除 | ✅ 已完成 |
| Day 3 | ES 索引初始化已提前具备；BM25 + kNN + RRF 混合检索；权限过滤；可选 Rerank；检索 API 与测试 | ⏳ 计划中 |
| Day 4 | 会话与消息；检索 → Prompt → LLM；非流式与 SSE；引用解析/校验；无上下文拒答；多轮历史 | ⏳ 计划中 |
| Day 5 | 50–100 题评测集；`scripts/eval_rag.py`；VECTOR / HYBRID（+ RERANK）对比；`docs/evaluation-report.md` | ⏳ 计划中 |
| Day 6 | 加固：限流、任务恢复/清理测试、CI、工程文档定稿 | ⏳ 计划中 |
| Day 7 | 学习/面试文档、最终验收、`v1.0.0` tag、推送 | ⏳ 计划中 |

当前只应把 Day 1–2 的“已实现”写进简历或对外介绍；Day 3+ 的能力仍是规划，完整成稿见 [docs/resume-project.md](docs/resume-project.md)。

---

## 3. 技术栈

| 层 | 选型 | 当前用途 |
|---|---|---|
| 语言 / 构建 | Java 17、Maven Wrapper | 编译与测试 |
| Web | Spring Boot 3.2.5、Spring MVC | REST API |
| 安全 | Spring Security 6、JJWT 0.11.5、BCrypt | 无状态 JWT 认证与访问控制 |
| 持久层 | MyBatis-Plus 3.5.5、MySQL Connector/J | 业务数据访问、chunk/任务 CAS |
| 数据库迁移 | Flyway | `V1` 建表，`V2` 增加 `publish_attempts` |
| 数据库 | MySQL 8.0 | 用户、知识库、文档、任务、chunk 等元数据 |
| 异步 | RabbitMQ 3.13（management） | 文档异步入库、确认/退回、DLX/DLQ；本机管理台 15673 |
| 检索索引 | Elasticsearch 8.11.4 | `kb_chunks` 索引写入/删除、`cjk` analyzer、1024 维 dense_vector；检索查询 Day 3 才做 |
| 缓存 | Redis 7.2 | 基础设施已启动，当前业务仍**未使用**；预留给后续会话/缓存 |
| 文档解析 | Tika 2.9.2、PDFBox 2.0.31 | DOCX/TXT/Markdown/PDF 文本提取 |
| 模型调用 | Embedding Provider 抽象 | Mock（本地默认、无网络）或 OpenAI 兼容 `/embeddings`；尚未接入真实 Key 做验收 |
| 接口文档 | springdoc-openapi、Knife4j 4.5.0 | `/v3/api-docs`、`/doc.html` |
| 可观测 | Spring Boot Actuator、SLF4J/Logback + MDC | health/info、HTTP 和 MQ 消费日志 traceId |
| 测试 | JUnit 5、Mockito、Python 验收脚本 | 46 个单元测试；Day 1/Day 2 验收脚本 |
| 容器 | Docker Compose | MySQL / Redis / RabbitMQ / Elasticsearch |

> 说明：Redis 依赖和配置已在工程中，但当前没有缓存、会话或限流实现；Elasticsearch 在 Day 2 已用于索引写入/删除。检索（BM25/kNN/混合排序）与 LLM 问答尚未实现。

---

## 4. 快速开始

### 4.1 前置要求

- JDK 17（`java -version` 确认为 17；本机验证使用 `D:\Java\Java17`）
- Docker Desktop / Docker Engine + Docker Compose v2
- Python 3（仅验收脚本需要）
- 首次启动需能拉取 MySQL、Redis、RabbitMQ、Elasticsearch 镜像；Elasticsearch 镜像较大且建议至少留 2 GB 以上可用内存

### 4.2 配置环境变量

```bash
cp .env.example .env
```

- `.env` 已被 `.gitignore` 忽略，**不要提交真实密码或 Key**；仓库只保留 `.env.example`。
- 默认连接：MySQL `127.0.0.1:3306`、Redis `6379`、RabbitMQ `5672`（管理台 `15672`）、Elasticsearch `9200`。
- 如果本机端口被其他项目占用，直接修改 `.env`。本次验证环境使用：

```dotenv
MYSQL_PORT=3307
RABBITMQ_MANAGEMENT_PORT=15673
```

- `JWT_SECRET` 至少 32 字节；`JwtService` 在启动时会校验，太短会直接启动失败。
- `application.yml` 使用 `spring.config.import: optional:file:./.env[.properties]`，因此**请在仓库根目录启动应用**，否则读不到 `.env`。
- Day 2 已生效的配置：`CHUNK_SIZE`/`CHUNK_OVERLAP`、`EMBEDDING_*`、`INGEST_*`（后者有默认值，可不写进 `.env`）、`ES_URL`/`ES_INDEX`。`LLM_*`、`RERANK_*` 仍为后续阶段预留。
- `EMBEDDING_PROVIDER=mock` 为默认，不访问网络；设为 `openai-compatible` 时必须同时提供 `EMBEDDING_BASE_URL`、`EMBEDDING_API_KEY`、`EMBEDDING_MODEL`，否则 Embedding 调用失败（属配置错误，不重试）。`EMBEDDING_MOCK_FAILURE_COUNT` 可用于测试 Mock 失败重试，默认 0。
- `INGEST_*` 的默认值见 `application.yml`：发布确认超时 5 秒、PENDING 补发等待 60 秒、PROCESSING 超时 600 秒、恢复扫描间隔 60 秒、每批 50 个任务。

### 4.3 启动基础设施

```bash
docker compose up -d
docker compose ps
```

等 `rag-mysql`、`rag-redis`、`rag-rabbitmq`、`rag-elasticsearch` 均为 `healthy`。首次拉取 Elasticsearch 镜像可能需要数分钟。本机若已有同名端口占用，先改 `.env` 中的端口再启动。

本地验证时的容器与当前用途：

| 服务 | 镜像 | 本机端口映射 | 当前用途 |
|---|---|---|---|
| mysql | mysql:8.0 | 3307 → 3306 | `rag_kb` 数据库：元数据、入库任务、chunk、文档 |
| redis | redis:7.2-alpine | 6379 → 6379 | 已启动；当前业务尚未使用（后续缓存/会话预留） |
| rabbitmq | rabbitmq:3.13-management-alpine | 5672 → 5672；15673 → 15672 | Day 2 异步入库任务、DLX/DLQ；管理台 `http://127.0.0.1:15673` |
| elasticsearch | elasticsearch:8.11.4 | 9200 → 9200 | Day 2 索引写入/删除，索引 `kb_chunks`；检索后续再做 |

- RabbitMQ 队列/交换机由应用启动时声明：`rag.ingest.exchange` / `rag.ingest.queue` / routing `rag.ingest`，DLX `rag.ingest.dlx.exchange` / DLQ `rag.ingest.dlq` / routing `rag.ingest.dead`。应用启动或首次连接后，可在 Rabbit 管理台看到这些队列。

### 4.4 构建与启动

```bash
export JAVA_HOME=/path/to/jdk-17      # Windows PowerShell 用 $env:JAVA_HOME = 'D:\Java\Java17'
./mvnw clean package
java -jar target/rag-knowledge-base.jar
```

- 如果你在本机需要独立的 Maven settings / 本地仓库，可在命令中追加 `-s <settings.xml>`。
- 启动后 Flyway 自动执行 `V1__init.sql` 和 `V2__ingest_publish_attempts.sql`；启动成功日志中可见 `Started RagApplication`。
- 访问：
  - Knife4j：<http://127.0.0.1:8080/doc.html>
  - Swagger UI：<http://127.0.0.1:8080/swagger-ui.html>
  - OpenAPI JSON：<http://127.0.0.1:8080/v3/api-docs>
  - 健康检查：<http://127.0.0.1:8080/actuator/health>

### 4.5 测试与验收

```bash
./mvnw test
```

期望结果：`Tests run: 46, Failures: 0, Errors: 0, Skipped: 0`。

在应用运行、RabbitMQ/Elasticsearch 可访问的前提下：

```bash
python -X utf8 scripts/day2-acceptance-test.py
```

期望结果：`Day 2 acceptance: passed=35 failed=0`。脚本会自动读取仓库根目录 `.env`，创建私有知识库和 Markdown/PDF 文档，验证 BOM Markdown 入库、chunks/ES/cjk、PDF pageNo、空白 Markdown 失败与改文件后 reindex、重复消息幂等、reindex、删除清理与权限。

Day 1 验收脚本仍保留，但 Day 2 起文档异步入库，脚本已经改为轮询至 READY（详见 [Day 2 报告](docs/day2-report.md)）。如果你的 Docker 容器不能从宿主 CLI 访问，可跳过 MySQL 直查：

```bash
python -X utf8 scripts/day1-acceptance-test.py --base-url http://127.0.0.1:8080 --skip-db-check
```

本次开发沙箱中 Docker CLI 的 named pipe 权限受限，Day 1 脚本 HTTP-only 模式为 24 项通过；完整模式另外还需验证 MySQL 行状态与磁盘文件。详细验收清单与当前限制见 [Day 1 报告](docs/day1-report.md) 与 [Day 2 报告](docs/day2-report.md)。

> 验收会创建时间戳用户、知识库和文档数据，目前没有清理脚本，验证库中会保留测试数据；删除知识库时如果仍有非 DELETED 文档会返回 4090。不要用测试库做真实数据。

---

## 5. API 速览

完整字段、校验和示例见 [接口文档](docs/api.md)。

| 方法 | 路径 | 说明 | 认证 |
|---|---|---|---|
| POST | `/api/v1/auth/register` | 注册（用户名唯一、BCrypt） | 公开 |
| POST | `/api/v1/auth/login` | 登录并返回 JWT | 公开 |
| GET | `/api/v1/auth/me` | 当前用户 | 需要 |
| POST | `/api/v1/knowledge-bases` | 创建知识库 | 需要 |
| GET | `/api/v1/knowledge-bases?page=1&size=20` | 自己的 + PUBLIC 知识库 | 需要 |
| GET | `/api/v1/knowledge-bases/{kbId}` | 知识库详情 | 需要（可读） |
| PATCH | `/api/v1/knowledge-bases/{kbId}` | 只更新 name/description/visibility | 所有者 |
| DELETE | `/api/v1/knowledge-bases/{kbId}` | 删除空知识库 | 所有者 |
| POST | `/api/v1/knowledge-bases/{kbId}/documents` | `multipart/form-data` 上传文档，返回 PENDING，事务提交后发送 MQ | 所有者 |
| GET | `/api/v1/knowledge-bases/{kbId}/documents?page=1&size=20` | 文档列表（排除 DELETED） | 可读 |
| GET | `/api/v1/documents/{documentId}` | 文档状态、错误、chunk 数、索引时间 | 可读 |
| GET | `/api/v1/documents/{documentId}/chunks?page=1&size=20` | 文档 chunk 列表，按 chunkIndex 升序 | 所有者 |
| POST | `/api/v1/documents/{documentId}/reindex` | 对 READY/FAILED 文档重建索引，清旧 chunk 并创建 PENDING 新任务 | 所有者 |
| DELETE | `/api/v1/documents/{documentId}` | 删除文档：DELETING→DELETED，清 ES/chunk/任务，提交后删文件 | 所有者 |

约定：统一返回 HTTP 200 + `{"code": 0, "message": "success", "data": ..., "traceId": "..."}`；业务错误使用 HTTP 200 + 非 0 `code`。完整错误码见 [接口文档](docs/api.md#2-错误码)。

异步入库的文档状态：`PENDING → PARSING → CHUNKING → EMBEDDING → INDEXING → READY`；出错进入 `FAILED`，删除时经过 `DELETING → DELETED`。重复消息按任务状态/attempt 幂等处理，处理失败后需要调用 reindex 重试。

后续才做：检索（BM25/kNN/RRF）、Rerank、会话与消息、SSE 流式回答、评测接口；目前**未实现**。

---

## 6. 环境变量

| 变量 | 默认/示例 | 说明 |
|---|---|---|
| `MYSQL_HOST` / `MYSQL_PORT` | `127.0.0.1` / `3306` | MySQL 地址（本地验证端口 3307） |
| `MYSQL_DATABASE` | `rag_kb` | 业务库名 |
| `MYSQL_USER` / `MYSQL_PASSWORD` | `rag` / `rag123456` | 应用连接账号 |
| `MYSQL_ROOT_PASSWORD` | `root123456` | 仅 Compose 初始化使用 |
| `REDIS_HOST` / `REDIS_PORT` | `127.0.0.1` / `6379` | Redis 连接（当前业务未使用） |
| `RABBITMQ_HOST` / `RABBITMQ_PORT` | `127.0.0.1` / `5672` | RabbitMQ 连接（Day 2 使用） |
| `RABBITMQ_MANAGEMENT_PORT` | `15672` | Compose 管理台映射（本地验证 15673） |
| `RABBITMQ_USER` / `RABBITMQ_PASSWORD` | `rag` / `rag123456` | RabbitMQ 账号 |
| `ES_PORT` / `ES_URL` | `9200` / `http://127.0.0.1:9200` | Elasticsearch 地址 |
| `ES_INDEX` | `kb_chunks` | Elasticsearch 索引名 |
| `JWT_SECRET` | 必须自行设置，≥32 字节 | JWT HS256 签名密钥，禁止提交真实值 |
| `JWT_EXPIRE` | `24h` | JWT 有效期 |
| `APP_STORAGE_DIR` | `./data/files` | 上传文件本地存储目录 |
| `CHUNK_SIZE` / `CHUNK_OVERLAP` | `600` / `80` | 切块大小与重叠字符数（`app.chunking`） |
| `TOP_K` | `5` | 后续检索参数；当前检索未实现 |
| `EMBEDDING_PROVIDER` | `mock` | `mock` 或 `openai-compatible` |
| `EMBEDDING_BASE_URL` / `EMBEDDING_API_KEY` / `EMBEDDING_MODEL` | 空 | OpenAI 兼容 Embedding 服务配置；真实 Key 只从环境变量读取 |
| `EMBEDDING_DIM` | `1024` | 向量维度 |
| `EMBEDDING_BATCH_SIZE` / `EMBEDDING_MAX_RETRIES` / `EMBEDDING_RETRY_BACKOFF_MS` / `EMBEDDING_TIMEOUT_SECONDS` | `16` / `2` / `300` / `30` | Embedding 批量、重试与超时 |
| `EMBEDDING_MOCK_FAILURE_COUNT` | `0` | 仅 Mock Provider：前若干次调用故意失败，用于本地验证重试；可不写入 `.env` |
| `INGEST_PUBLISH_TIMEOUT_SECONDS` | `5` | RabbitMQ publisher confirm 等待秒数 |
| `INGEST_PUBLISH_RETRY_DELAY_SECONDS` | `60` | PENDING 任务超过该时间由恢复调度补发 |
| `INGEST_PROCESSING_TIMEOUT_SECONDS` | `600` | PROCESSING 任务超过该时间视为卡住 |
| `INGEST_RECOVERY_INTERVAL_MS` / `INGEST_RECOVERY_BATCH_SIZE` | `60000` / `50` | 恢复调度间隔与批量 |
| `LLM_*` / `RERANK_*` | 空 | Day 4/5 模型与 Rerank 参数，当前未使用 |

完整模板以 [`.env.example`](.env.example) 为准；`INGEST_*`、`EMBEDDING_MOCK_FAILURE_COUNT`、`ES_INDEX` 有默认值，未出现在模板中也可通过环境变量覆盖。

---

## 7. 项目结构

```text
RAG/
├── pom.xml
├── docker-compose.yml
├── .env.example / .env（本地忽略）
├── .gitignore
├── mvnw / mvnw.cmd / .mvn/
├── README.md
├── docs/
│   ├── architecture.md
│   ├── api.md
│   ├── data-model.md
│   ├── day1-report.md
│   ├── day2-report.md
│   ├── learning-guide.md
│   ├── backend-fundamentals.md
│   └── resume-project.md
├── scripts/
│   ├── day1-acceptance-test.py
│   └── day2-acceptance-test.py
└── src/
    ├── main/
    │   ├── java/io/github/ransakura/rag/
    │   │   ├── RagApplication.java
    │   │   ├── auth/             # 认证：注册/登录/JWT
    │   │   ├── kb/               # 知识库与权限
    │   │   ├── document/         # 文档上传/查询、parse 解析、chunk 切块、storage 存储
    │   │   ├── embedding/        # Embedding Provider、Mock/OpenAI 兼容、批量与重试
    │   │   ├── search/           # EsChunkIndexer：kb_chunks 索引写入/删除
    │   │   ├── ingest/           # 任务实体、状态机、RabbitMQ 消息/消费者、恢复调度
    │   │   ├── common/           # Result、异常、traceId、错误码、时间
    │   │   └── config/           # Security、MyBatis-Plus、OpenAPI、Rabbit、属性类、调度
    │   └── resources/
    │       ├── application.yml
    │       └── db/migration/
    │           ├── V1__init.sql
    │           └── V2__ingest_publish_attempts.sql
    └── test/
        ├── java/io/github/ransakura/rag/...   # 46 个单元测试
        └── resources/mockito-extensions/org.mockito.plugins.MockMaker
```

---

## 8. 文档导航

| 文档 | 内容 |
|---|---|
| [架构说明](docs/architecture.md) | 当前 Day 2 架构、异步入库链路、状态机、失败/恢复、设计取舍与已知边界 |
| [接口文档](docs/api.md) | Day 1–Day 2 全部接口的请求/响应、字段校验、错误码与 curl 示例 |
| [数据模型](docs/data-model.md) | 8 张 MySQL 表、V2 字段、ES `kb_chunks` 映射与一致性边界 |
| [Day 1 验收报告](docs/day1-report.md) | Day 1 历史验收记录（设计背景、环境、验收命令与结果） |
| [Day 2 验收报告](docs/day2-report.md) | Day 2 完成内容、环境、验收结果、问题修复、已知限制与复现命令 |
| [学习手册（给自己的笔记）](docs/learning-guide.md) | Day 1–2 的完整学习路径、端到端业务流程、代码流程、自测题、后续接入说明 |
| [后端基础与项目回扣](docs/backend-fundamentals.md) | HTTP/Spring Security/JWT/SQL/事务/MQ/解析/Embedding/ES 等基础，以及在本项目中的落点 |
| [简历项目素材](docs/resume-project.md) | 当前 Day 2 可写的简历要点，以及 Day 7 完成前**不能写**的部分 |

> 当前文档覆盖认证、知识库、上传、异步入库、解析/切块/Embedding/ES 索引与恢复；Day 3+ 的检索、对话、评测会在实现后继续更新。不要把规划中的能力当成已完成。

---

## 9. 设计约定与已知边界

### 9.1 约定

- **HTTP 与业务码**：业务错误、未认证、无权限统一返回 HTTP 200 + 非 0 `code`，客户端以 `code` 判断。
- **权限**：`PRIVATE` 对非所有者连读都不暴露（4040）；`PUBLIC` 登录用户可读，但只有所有者可改/删/上传/看 chunks/reindex。chunks 仅所有者可看。
- **文件**：默认本地存储，`storageKey` 由服务端生成，磁盘路径与原始文件名解耦；原始文件名只用于展示。
- **迁移**：所有表结构变更通过 Flyway 新版本 SQL，禁止修改已应用的 `V1__init.sql`；Day 2 新增 `V2`。
- **时间**：业务时区固定为 `Asia/Shanghai`，数据库使用 `DATETIME(6)`，响应返回带 `+08:00` 的 `OffsetDateTime`。
- **安全**：JWT 无状态、无 refresh token、无登出黑名单；每次请求从数据库重新加载用户状态以支持禁用用户，代价是每次认证多一次数据库查询。
- **异步一致性**：文档与任务在事务内写入，MQ 消息在事务提交后发送；消息确认/退回失败时文档保持 PENDING，由恢复调度补发；消息消费按任务状态 CAS 保证幂等，目标是至少一次投递 + 幂等处理，而不是 exactly-once。

### 9.2 已知边界（Day 2）

- **RAG 仍未形成完整检索链路**：目前已经可以解析、切块、Embedding 并写入 ES，但还没有检索 API、BM25/kNN/RRF、Rerank、会话、LLM 调用或 SSE。
- **没有真实模型验收**：当前验收使用 Mock Embedding（无网络、确定性向量）；OpenAI 兼容 Provider 已实现但未用真实 Key 做端到端验收，不能宣称“已接入真实模型”。
- **处理失败不会自动重试**：解析/切块/Embedding/ES 写入失败会把文档和任务标为 FAILED 并清空 chunk/ES，需要用户或脚本调用 `POST /api/v1/documents/{documentId}/reindex` 重新发起；`attempt` 是任务认领次数，`publish_attempts` 是恢复调度补发次数。发布确认失败会由恢复调度每 60 秒重试，达到上限后失败。
- **没有 Outbox/本地消息表**：数据库事务与 RabbitMQ 发送不是原子操作；提交后确认丢失等窗口可能导致消息重复或文档停留在 PENDING，靠幂等消费和恢复调度兜底，仍有“消息已到、MySQL/ES 状态不一致”等边界需要人工/后续任务处理。当前未使用 Redis。
- **消息失败与 DLQ**：消费者使用 Spring Boot 默认 AUTO ack、`default-requeue-rejected=false`；业务异常在 `IngestProcessor` 中被捕获并标记 FAILED，因此正常处理失败不会进入 DLQ。DLQ 主要用于消息转换/监听器层面无法处理的异常；没有 DLQ 重放控制台。
- **解析限制**：支持 PDF/DOCX/MD/TXT；不包含 OCR、表格结构还原、图片理解或复杂版式；PDF 按页提取，DOCX 提取文本，Markdown 按标题路径。空文本/纯空白文档会失败。
- **切片与向量**：默认 600 字符/80 overlap；`tokenCount` 是估算值（CJK 约 1 字符 1 token，其他约 4 字符 1 token），不是真实模型 tokenizer；Mock 向量仅用于本地开发，不代表语义检索质量。
- **ES 与索引**：只做 `kb_chunks` 的写入/删除和 `cjk` analyzer、dense_vector 映射；没有检索查询、别名/重建索引、批量回填或运维重放；`cjk` 已用于中文，但检索效果尚未评测。
- **文档删除**：删除成功时在事务中同步删除 ES、chunk 行、任务行并将文档标记 DELETED，文件在事务提交后删除；ES 删除发生在数据库事务内，数据库回滚无法撤销已删除的 ES 文档，存在跨存储一致性边界。若 ES 删除失败会回滚数据库并返回错误，文件不会删除。
- **文件安全**：上传只校验扩展名、大小、文件名长度；未做 MIME 魔数检测、病毒扫描或内容去重。
- **本地存储**：没有备份/多副本；`FileStorage` 接口预留更换对象存储的位置。写盘后、写库前崩溃可能留下孤儿文件。
- **运维**：测试数据不会自动清理；还没有 CI、限流、可观测性指标或 DLQ 管理界面；Actuator 只暴露 `health/info`。`traceId` 已从 HTTP 传入 MQ 消费者 MDC，恢复调度使用 `recovery-{taskId}`，但不跨进程继续传播到后续所有异步步骤。

### 9.3 下一步

按路线图先完成 Day 3 的检索链路（BM25 + kNN + RRF、权限过滤、可选 Rerank、检索 API 与评测基础），再推进会话/SSE 与 Day 5 评测。Day 3 起的接口与数据模型会在实现并验证后更新到本文档体系。

---

## 10. 验证记录

| 项目 | 结果 |
|---|---|
| 单元测试（Day 1–2） | **46 个通过**，0 失败，0 错误，0 跳过（JUnit 5 / Mockito；11 个测试类） |
| Day 2 验收 | **35 项通过**（`scripts/day2-acceptance-test.py`，2026-12-29） |
| Day 1 验收（异步适配后） | HTTP-only 24 项通过；完整模式还会校验 MySQL 行与文件，本开发沙箱因 Docker CLI named pipe 权限未执行 DB 校验 |
| 启动 / 迁移 | Boot 3.2.5 启动成功；Flyway 应用 V1、V2；ES 8.11.4 创建 `kb_chunks` |
| 环境 | JDK 17；MySQL 8.0（3307）/ Redis 7.2 / RabbitMQ 3.13 / ES 8.11.4 Compose |
| Day 1 代码提交 | `6bbf720`（`feat(rag): complete Day 1 auth, knowledge base and document upload`） |
| Day 2 代码提交 | `15ea9bb`（`feat(rag): complete Day 2 async ingest pipeline`） |

> 更完整的环境、验收明细与问题修复记录见 [Day 1 验收报告](docs/day1-report.md) 与 [Day 2 验收报告](docs/day2-report.md)。
