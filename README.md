# RAG 知识库后端（rag-knowledge-base）

> 一个从零实现的 Java 后端 RAG 知识库项目：文档上传、异步入库、混合检索、带引用回答与评测闭环。  
> 仓库：<https://github.com/ranSakura/RAG>  
> 技术栈：Java 17 · Spring Boot 3.2.5 · Spring Security 6 · MyBatis-Plus · MySQL 8 · Redis 7 · RabbitMQ 3.13 · Elasticsearch 8 · JUnit 5

> **当前进度：Day 1 已完成**（工程骨架、基础设施、Flyway 表结构、JWT 认证、知识库 CRUD、文档上传与 `PENDING` 入库任务、统一异常、接口文档、26 个单元测试和 26 项验收检查）。  
> **Day 2 起**的异步解析/切片/向量化/索引、检索、对话与评测尚未实现，文档中已明确标注"计划中"，请勿把规划当成现状。

项目定位与边界、七天排期见 [Day 1 验收报告](docs/day1-report.md) 与 [架构说明](docs/architecture.md)。RAGFlow / LightRAG 仅作为设计参考与对照，不是本项目的代码基线；具体边界见 [architecture.md](docs/architecture.md)。

---

## 1. 当前已完成能力（Day 1）

| 模块 | 已实现内容 | 证据 |
|---|---|---|
| 工程骨架 | Maven Wrapper、单模块 Spring Boot 工程、分层包结构、统一启动类 | `pom.xml`、`RagApplication.java` |
| 基础设施 | Docker Compose 启动 MySQL / Redis / RabbitMQ / Elasticsearch；健康检查 | `docker-compose.yml` |
| 数据层 | Flyway `V1__init.sql` 一次建好 8 张业务表；MyBatis-Plus 映射；`created_at/updated_at` 自动填充 | `src/main/resources/db/migration/V1__init.sql` |
| 认证与安全 | 注册、登录、当前用户；BCrypt 密码；JWT（HS256）无状态认证；每次请求从数据库重新加载用户状态；统一 4010/4030 输出 | `auth/`、`config/SecurityConfig.java` |
| 知识库 | 创建、分页列表、详情、PATCH 白名单更新、删除；`PRIVATE/PUBLIC` 权限隔离；有未删除文档时禁止删除 | `kb/` |
| 文档上传 | 仅知识库所有者可上传；校验空文件、文件名长度、扩展名、20 MB 限制；服务端生成 UUID 存储名；SHA-256；同一事务写入文档与 `PENDING` 入库任务；DB 失败时清理磁盘文件 | `document/`、`ingest/` |
| 工程约定 | `Result<T>` / `PageResult<T>`、错误码、全局异常映射、`X-Trace-Id` 日志追踪、Actuator health/info、Knife4j/OpenAPI | `common/`、`config/` |
| 验证 | 26 个 JUnit 5 单元测试全部通过；26 项 Day 1 验收全部通过；Flyway V1 已应用到 MySQL 8 | [Day 1 验收报告](docs/day1-report.md) |

> 验证环境日期：2026-12-29；Day 1 代码提交：`6bbf720`。  
> 本地环境将 MySQL 映射到 3307、RabbitMQ 管理台映射到 15673（与同机另一项目端口错开），见[启动与端口](#4-快速开始)。

---

## 2. 七天路线图

| 阶段 | 目标 | 状态 |
|---|---|---|
| **Day 1** | 工程骨架 + 基础设施；Flyway 建表；JWT 注册/登录；知识库 CRUD；文档上传、任务落库；统一异常/Result；Knife4j；测试与验收 | ✅ 已完成 |
| Day 2 | RabbitMQ 入库消息与消费者、状态机；Tika/PDFBox 解析；Markdown/通用切块；Embedding Provider（含 Mock）；批量写 MySQL chunk 与 ES；重试、补偿、卡住任务恢复 | ⏳ 计划中 |
| Day 3 | ES 索引初始化；BM25 + kNN + RRF 混合检索；权限过滤；可选 Rerank；检索 API 与测试 | ⏳ 计划中 |
| Day 4 | 会话与消息；检索 → Prompt → LLM；非流式与 SSE；引用解析/校验；无上下文拒答；多轮历史 | ⏳ 计划中 |
| Day 5 | 50–100 题评测集；`scripts/eval_rag.py`；VECTOR / HYBRID（+ RERANK）对比；`docs/evaluation-report.md` | ⏳ 计划中 |
| Day 6 | 加固：限流、traceId 跨 MQ/异步传播、任务恢复/清理测试、CI、工程文档定稿 | ⏳ 计划中 |
| Day 7 | 学习/面试文档、最终验收、`v1.0.0` tag、推送 | ⏳ 计划中 |

当前只应把 Day 1 的"已实现"写进简历或对外介绍；完整成稿见 [docs/resume-project.md](docs/resume-project.md)。

---

## 3. 技术栈

| 层 | 选型 | 当前用途 |
|---|---|---|
| 语言 / 构建 | Java 17、Maven Wrapper | 编译与测试 |
| Web | Spring Boot 3.2.5、Spring MVC | REST API |
| 安全 | Spring Security 6、JJWT 0.11.5、BCrypt | 无状态 JWT 认证与访问控制 |
| 持久层 | MyBatis-Plus 3.5.5、MySQL Connector/J | 业务数据访问 |
| 数据库迁移 | Flyway | `V1__init.sql` 建 8 张业务表 |
| 数据库 | MySQL 8.0 | 用户、知识库、文档、任务等元数据 |
| 缓存 / 异步 / 检索 | Redis 7、RabbitMQ 3.13、Elasticsearch 8.11.4 | 基础设施已通过 Compose 启动；Day 1 **尚未接入业务**，Day 2+ 使用 |
| 接口文档 | springdoc-openapi、Knife4j 4.5.0 | `/v3/api-docs`、`/doc.html` |
| 可观测 | Spring Boot Actuator、SLF4J/Logback + MDC | 健康检查、日志 traceId |
| 测试 | JUnit 5、Mockito、Python 验收脚本 | 26 个单元测试；验收脚本用 urllib 调真实接口 |
| 容器 | Docker Compose | MySQL / Redis / RabbitMQ / Elasticsearch |

> 说明：pom 中已引入 Redis/AMQP 依赖，应用配置也有对应连接项，但 Day 1 没有缓存、发消息或消费逻辑；Elasticsearch 目前只有容器，没有 Java Client 依赖和索引代码。不要把"基础设施启动"误写成"已实现 Redis/RabbitMQ/ES 功能"。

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
- `.env` 中已经预留了后续切片、Embedding、LLM、Rerank 参数；Day 1 不使用，等 Day 2+ 接入。

### 4.3 启动基础设施

```bash
docker compose up -d
docker compose ps
```

等 `rag-mysql`、`rag-redis`、`rag-rabbitmq`、`rag-elasticsearch` 均为 `healthy`。首次拉取 Elasticsearch 镜像可能需要数分钟。本机若已有同名端口占用，先改 `.env` 中的端口再启动。

本地验证时的容器：

| 服务 | 镜像 | 本机端口映射 | 用途 |
|---|---|---|---|
| mysql | mysql:8.0 | 3307 → 3306 | `rag_kb` 数据库；Day 1 唯一被应用实际访问的中间件 |
| redis | redis:7.2-alpine | 6379 → 6379 | Day 2+ 缓存/会话等预留 |
| rabbitmq | rabbitmq:3.13-management-alpine | 5672 → 5672；15673 → 15672 | Day 2 异步入库任务 |
| elasticsearch | elasticsearch:8.11.4 | 9200 → 9200 | Day 3 检索索引 |

### 4.4 构建与启动

```bash
export JAVA_HOME=/path/to/jdk-17      # Windows PowerShell 用 $env:JAVA_HOME = 'D:\Java\Java17'
./mvnw clean package
java -jar target/rag-knowledge-base.jar
```

- 如果你在本机需要独立的 Maven settings / 本地仓库，可在命令中追加 `-s <settings.xml>`。
- 启动后 Flyway 自动执行 `V1__init.sql`；启动成功日志中可见 `Started RagApplication`。
- 访问：
  - Knife4j：<http://127.0.0.1:8080/doc.html>
  - Swagger UI：<http://127.0.0.1:8080/swagger-ui.html>
  - OpenAPI JSON：<http://127.0.0.1:8080/v3/api-docs>
  - 健康检查：<http://127.0.0.1:8080/actuator/health>

### 4.5 测试与验收

```bash
./mvnw test
```

期望结果：`Tests run: 26, Failures: 0, Errors: 0, Skipped: 0`。

在应用运行、Docker 容器可访问的前提下：

```bash
python -X utf8 scripts/day1-acceptance-test.py
```

或调整基础地址/跳过 Docker 内 MySQL 校验：

```bash
python -X utf8 scripts/day1-acceptance-test.py --base-url http://127.0.0.1:8080 --skip-db-check
```

脚本会自动读取仓库根目录 `.env` 的 `MYSQL_*` 配置；验收通过会打印 26 个 `[PASS]`，任何一项失败以非 0 退出码结束。详细验收清单与证据见 [Day 1 验收报告](docs/day1-report.md)。

> 验收会创建时间戳用户、知识库和文档数据，目前没有清理脚本，验证库中会保留测试数据；删除知识库时如果仍有文档会返回 4090。不要用测试库做真实数据。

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
| POST | `/api/v1/knowledge-bases/{kbId}/documents` | `multipart/form-data` 上传文档 | 所有者 |
| GET | `/api/v1/knowledge-bases/{kbId}/documents?page=1&size=20` | 文档列表（排除 DELETED） | 可读 |
| GET | `/api/v1/documents/{documentId}` | 文档状态、错误、chunk 数、索引时间 | 可读 |

约定：统一返回 HTTP 200 + `{"code": 0, "message": "success", "data": ..., "traceId": "..."}`；业务错误使用 HTTP 200 + 非 0 `code`。完整错误码见 [接口文档](docs/api.md#2-错误码)。

Day 2+ 将补充：异步入库状态轮询、文档 chunk/重索引/删除、检索、聊天会话与 SSE；目前**未实现**。

---

## 6. 环境变量

| 变量 | 默认/示例 | 说明 |
|---|---|---|
| `MYSQL_HOST` / `MYSQL_PORT` | `127.0.0.1` / `3306` | MySQL 地址（本地验证端口 3307） |
| `MYSQL_DATABASE` | `rag_kb` | 业务库名 |
| `MYSQL_USER` / `MYSQL_PASSWORD` | `rag` / `rag123456` | 应用连接账号 |
| `MYSQL_ROOT_PASSWORD` | `root123456` | 仅 Compose 初始化使用 |
| `REDIS_HOST` / `REDIS_PORT` | `127.0.0.1` / `6379` | Redis 连接（Day 2+ 使用） |
| `RABBITMQ_HOST` / `RABBITMQ_PORT` | `127.0.0.1` / `5672` | RabbitMQ 连接（Day 2 使用） |
| `RABBITMQ_MANAGEMENT_PORT` | `15672` | Compose 管理台映射（本地验证 15673） |
| `RABBITMQ_USER` / `RABBITMQ_PASSWORD` | `rag` / `rag123456` | RabbitMQ 账号 |
| `ES_PORT` / `ES_URL` | `9200` / `http://127.0.0.1:9200` | Elasticsearch（Day 3 使用） |
| `JWT_SECRET` | 必须自行设置，≥32 字节 | JWT HS256 签名密钥，禁止提交真实值 |
| `JWT_EXPIRE` | `24h` | JWT 有效期 |
| `APP_STORAGE_DIR` | `./data/files` | 上传文件本地存储目录 |
| `CHUNK_SIZE` / `CHUNK_OVERLAP` / `TOP_K` | `600` / `80` / `5` | 后续切片与检索参数（Day 1 未使用） |
| `EMBEDDING_*` / `LLM_*` / `RERANK_*` | 空 | Day 2+ 模型接入参数，Key 只从环境变量读取 |

完整模板以 [`.env.example`](.env.example) 为准。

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
│   ├── learning-guide.md
│   ├── backend-fundamentals.md
│   └── resume-project.md
├── scripts/
│   └── day1-acceptance-test.py
└── src/
    ├── main/
    │   ├── java/io/github/ransakura/rag/
    │   │   ├── RagApplication.java
    │   │   ├── auth/             # 认证：注册/登录/JWT
    │   │   ├── kb/               # 知识库与权限
    │   │   ├── document/         # 文档上传、校验、本地存储
    │   │   ├── ingest/           # 入库任务实体（Day 1 只创建 PENDING 任务）
    │   │   ├── common/           # Result、异常、traceId、错误码、时间
    │   │   └── config/           # Security、MyBatis-Plus、OpenAPI、自动填充
    │   └── resources/
    │       ├── application.yml
    │       └── db/migration/V1__init.sql
    └── test/
        ├── java/io/github/ransakura/rag/...
        └── resources/mockito-extensions/org.mockito.plugins.MockMaker
```

---

## 8. 文档导航

| 文档 | 内容 |
|---|---|
| [架构说明](docs/architecture.md) | 当前架构、请求链路、认证/权限/上传流程、设计取舍、已知边界、Day 2+ 规划 |
| [接口文档](docs/api.md) | Day 1 所有接口的请求/响应、字段校验、错误码与 curl 示例 |
| [数据模型](docs/data-model.md) | 8 张 MySQL 表、索引、状态枚举、逻辑关系与后续索引/清理策略 |
| [Day 1 验收报告](docs/day1-report.md) | Day 1 完成内容、环境、验收命令与结果、问题与修复、已知限制 |
| [学习手册（给自己的笔记）](docs/learning-guide.md) | Day 1 的完整学习路径、代码流程、自测题、后续接入说明 |
| [后端基础与项目回扣](docs/backend-fundamentals.md) | HTTP/Spring Security/JWT/SQL/事务/Docker 等基础，以及在本项目中的落点 |
| [简历项目素材](docs/resume-project.md) | 当前 Day 1 可写的简历要点，以及 Day 7 完成前**不能写**的部分 |

> 当前 Day 1 文档覆盖的是认证、知识库、上传和任务落库；Day 2+ 的异步解析、检索、对话、评测会在实现后继续更新。不要把规划中的能力当成已完成。

---

## 9. 设计约定与已知边界

### 9.1 约定

- **HTTP 与业务码**：业务错误、未认证、无权限统一返回 HTTP 200 + 非 0 `code`，客户端以 `code` 判断。
- **权限**：`PRIVATE` 只读/写均仅所有者；对非所有者按 4040 隐藏。`PUBLIC` 登录用户可读，但只有所有者可改/删/上传。
- **文件**：默认本地存储，`storageKey` 由服务端生成，磁盘路径与原始文件名解耦；原始文件名只用于展示。
- **迁移**：所有表结构变更通过 Flyway 新版本 SQL，禁止修改已应用的 `V1__init.sql`。
- **时间**：业务时区固定为 `Asia/Shanghai`，数据库使用 `DATETIME(6)`，响应返回带 `+08:00` 的 `OffsetDateTime`。
- **安全**：JWT 无状态、无 refresh token、无登出黑名单；每次请求从数据库重新加载用户状态以支持禁用用户，代价是每次认证多一次数据库查询。

### 9.2 已知边界（Day 1）

- 项目还没有真正的 RAG 能力：没有文档解析、切块、Embedding、ES 写入、检索、LLM 调用、会话与 SSE。
- 上传只校验扩展名、大小、文件名长度；未做文件内容/MIME 魔数检测、病毒扫描或 OCR。
- 文档、知识库删除目前只有知识库空删除；文档的物理删除、索引清理、重索引在后续阶段实现。
- 本地磁盘存储没有备份/多副本；`FileStorage` 接口预留了更换对象存储的位置。
- 本地文件写入与数据库操作不是分布式事务：先落盘，再写 DB；DB 写失败会删除已写文件。进程在写盘后、写库前崩溃仍可能留下孤儿文件（后续可用清理任务兜底）。
- 测试数据不会自动清理；验收用户/知识库/文档会保留在本地库中。
- 还没有 CI、限流、缓存、MQ 消费、可观测性指标等 Day 6 内容；Actuator 只暴露 `health/info`。

### 9.3 下一步

按路线图先完成 Day 2 的异步入库链路：RabbitMQ 消息、任务状态机、解析/切片、Embedding 与 ES 写入，再推进检索、对话与评测。Day 2 起的接口与数据模型会在实现并验证后更新到本文档体系。

---

## 10. 验证记录

| 项目 | 结果 |
|---|---|
| 单元测试 | 26 个通过，0 失败，0 错误（JUnit 5 / Mockito） |
| Day 1 验收 | 26 项全部通过（`scripts/day1-acceptance-test.py`） |
| 启动 / 迁移 | Boot 3.2.5 启动成功；Flyway V1 应用成功，创建 8 张业务表 |
| 环境 | JDK 17；MySQL 8.0（3307）/ Redis 7.2 / RabbitMQ 3.13 / ES 8.11.4 Compose |
| Day 1 代码提交 | `6bbf720`（`feat(rag): complete Day 1 auth, knowledge base and document upload`） |

> 更完整的环境、验收明细与问题修复记录见 [Day 1 验收报告](docs/day1-report.md)。
