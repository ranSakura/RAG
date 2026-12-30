# Day 1 验收报告：工程骨架、认证、知识库与文档上传

> 日期：2026-12-29  
> 代码版本：`6bbf720`（Day 1 代码提交；本文档为随后的文档提交内容）  
> 当前结论：**Day 1 目标已完成并验证通过**。Day 2+ 的异步入库、检索、对话不在本报告范围内。  
> **历史说明（2026-12-29 补注）**：本文保留 Day 1 验收当时的状态、证据和“未实现”边界；Day 2 异步入库已在后续完成（代码提交 `15ea9bb`，46 个单测、Day 2 验收 35 项通过），当前实现与剩余限制以 [Day 2 验收报告](day2-report.md) 和 [README](../README.md) 为准。

## 1. Day 1 目标

Day 1 要解决的不是"把接口写完"，而是给 RAG 知识库后端搭一个可继续演进、能被验证的工程底座：

1. 初始化仓库与 Maven 骨架，基础设施可由 Docker Compose 启动；
2. 用 Flyway 一次建好后续需要的表；
3. Spring Security + JWT 注册/登录/当前用户；
4. 知识库 CRUD 与 PRIVATE/PUBLIC 权限隔离；
5. 文档上传：校验、本地存储、文档与入库任务落库，初始状态 `PENDING`；
6. 统一 `Result`/错误码/异常处理、traceId、Actuator、Knife4j；
7. 单元测试通过，端到端验收通过，提交代码。

验收标准（Day 1 图）：**注册 → 登录 → 建 KB → 上传文件成功，文档 PENDING、任务入库；单元测试通过；提交**。

## 2. 环境

| 项目 | 值 |
|---|---|
| 构建/运行 | JDK 17、Maven Wrapper、Spring Boot 3.2.5 |
| 数据库 | MySQL 8.0（Compose），本机映射 `3307 → 3306`，库 `rag_kb` |
| Redis | 7.2-alpine，`6379 → 6379`（Day 1 已启动但业务未使用） |
| RabbitMQ | 3.13-management-alpine，`5672 → 5672`，管理台 `15673 → 15672`（Day 1 仅启动） |
| Elasticsearch | 8.11.4 single-node，`9200 → 9200`（Day 1 仅启动；镜像需数分钟拉取） |
| Compose 项目 | `rag`；容器 `rag-mysql`、`rag-redis`、`rag-rabbitmq`、`rag-elasticsearch` |
| 应用端口 | 8080 |
| 本地环境文件 | 仓库根目录 `.env`（被 `.gitignore` 忽略）；`.env.example` 保留默认端口 |
| 测试数据目录 | `./data/files`（默认） |

> 本机 3307、15673 是为了避开同机另一项目的端口占用。仓库默认配置仍是 3306/15672，环境差异通过 `.env` 覆盖；不要在文档或 CI 中写死本机端口。

## 3. 交付物

| 交付项 | 位置/证据 |
|---|---|
| Maven 工程与依赖 | `pom.xml`、`.mvn/`、`mvnw`、`mvnw.cmd` |
| 组合基础设施 | `docker-compose.yml`、`.env.example` |
| 初始数据库迁移 | `src/main/resources/db/migration/V1__init.sql`（8 张业务表） |
| 认证与安全 | `auth/`、`config/SecurityConfig.java`、`auth/security/` |
| 知识库 | `kb/controller`、`kb/service`、`kb/mapper`、`kb/dto` |
| 文档上传与本地存储 | `document/`、`ingest/` |
| 公共基础设施 | `common/`（Result/异常/错误码/traceId/时间/安全响应） |
| 自动化验收脚本 | `scripts/day1-acceptance-test.py` |
| 单元测试 | `src/test/java` 下 6 个测试类，26 个用例 |
| 文档 | 根目录 `README.md` 及 `docs/` 下架构、API、数据模型、学习手册、后端基础、简历素材、本报告 |

## 4. 验收结果

### 4.1 单元测试

命令：

```powershell
$env:JAVA_HOME = 'D:\Java\Java17'
.\mvnw.cmd -s ..\.tmp\mvn-settings.xml test
```

结果：**26 个用例，0 failures，0 errors，0 skipped**。分布：

| 测试类 | 数量 | 覆盖点 |
|---|---:|---|
| `auth.security.JwtServiceTest` | 3 | 生成/解析 token、短密钥拒绝、过期 token 拒绝 |
| `auth.security.JwtAuthenticationFilterTest` | 3 | 合法 token 建立认证、无效 token 清上下文、缺失/非法 scheme 不建立认证 |
| `auth.service.AuthServiceTest` | 6 | 注册成功、重复用户名 4090、密码 BCrypt、登录成功、错误密码 4010、me 查询 |
| `kb.service.KnowledgeBaseServiceTest` | 6 | 创建默认 PRIVATE、PATCH 白名单、空更新 4001、删除空库、有文档 4090、私有隐藏/公共可读与写权限 |
| `document.service.DocumentServiceTest` | 5 | 上传成功落库 PENDING、失败删除文件、非法扩展名、空文件、非所有者拒绝 |
| `document.storage.LocalFileStorageTest` | 3 | 存储路径与命名、SHA-256、非法 storageKey 拒绝 |

实现细节：测试没有启动 Spring 容器，使用 Mockito 单元测试。首次运行曾因默认 inline mock maker 无法在 Windows/JDK 17 上 self-attach 而出现 20 个初始化错误；在 `src/test/resources/mockito-extensions/org.mockito.plugins.MockMaker` 中写入 `mock-maker-subclass` 后全部通过。这是测试基础设施配置问题，不是业务逻辑失败。

### 4.2 Day 1 端到端验收

前置：应用运行在 8080、Compose 容器健康。命令：

```powershell
python -X utf8 scripts\day1-acceptance-test.py
```

脚本自动读取 `.env`、注册两个随机用户、使用真实 HTTP 请求与 MySQL 行校验（通过 `docker compose exec -T mysql`）。最终复跑结果：**26 passed, 0 failed，退出码 0**。

覆盖内容：

| 类别 | 验证项（摘） | 结果 |
|---|---|---|
| 基础可用 | Actuator health = UP；OpenAPI `/v3/api-docs` 可访问 | 通过 |
| 认证 | 注册成功；重复注册 4090；错误密码 4010；登录返回 JWT；`/auth/me` 返回用户 | 通过 |
| 安全 | 未登录访问知识库返回业务码 4010（HTTP 200） | 通过 |
| 知识库 | 创建默认 PRIVATE；所有者可读、列表包含；第二个用户看不到 PRIVATE（4040）；所有者改 PUBLIC 后第二个用户可读；非所有者 PATCH/DELETE PUBLIC 返回 4030 | 通过 |
| 文档上传 | 以所有者上传 `.md` 成功，返回 `documentId`、`taskId`、`status=PENDING`；列表包含；详情状态 PENDING、chunkCount=0；PUBLIC 文档可被另一用户读取 | 通过 |
| 约束 | 有文档的知识库删除返回 4090；不支持的扩展名返回 6001；空文件返回 4001 | 通过 |
| 数据库 | `kb_document` 为 PENDING、`retry_count=0`、`chunk_count=0`；`kb_ingest_task` 为 PENDING、`attempt=0`、`max_attempts=3`，与文档关联 | 通过 |
| 文件存储 | 文件实际存在于 `APP_STORAGE_DIR/storage_key` 下 | 通过 |

最终复跑的一次样本（每次运行随机用户名/文件名，因此 id 与文件名会变化）：

- 第 1 次验收曾创建 `kbId=1 / documentId=1 / taskId=1`；
- 本次创建 `kbId=2 / documentId=2 / taskId=2`，上传文件 `day1-acceptance-1229194932e890.md`，存储于 `data/files/2/dfe5bd7f-9091-4e63-b7a5-7a2b50d6a57a.md`；库中行 `PENDING / 0 / 0` 与 `PENDING / 0 / 3` 与接口返回一致。

### 4.3 启动、迁移与基础设施

- `docker compose up -d` 后，MySQL、Redis、RabbitMQ、Elasticsearch 均为 healthy；Elasticsearch 首次拉取镜像耗时较长。
- 应用启动耗时约 19.848 秒；Hikari 连接目标是 `127.0.0.1:3307/rag_kb`。
- Flyway 成功应用 `V1__init.sql`；数据库中存在 `flyway_schema_history`、`kb_user`、`kb_knowledge_base`、`kb_document`、`kb_chunk`、`kb_ingest_task`、`kb_chat_session`、`kb_chat_message`、`kb_retrieval_log`。
- 启动时 Flyway 输出 `Integer display width is deprecated ...` 的告警（MySQL 8 对 `INT(n)` 的弃用提示），不影响迁移结果。

### 4.4 验收标准对照

| 验收标准 | 证据 | 状态 |
|---|---|---|
| 注册 → 登录 → 建 KB → 上传文件成功 | 验收脚本对应 10+ 项通过；接口与 DB 校验 | ✅ |
| 文档 PENDING、任务入库 | 响应 `status=PENDING`；数据库两表行校验 | ✅ |
| 单元测试通过 | 26/26，0 failures/errors | ✅ |
| 提交 | `6bbf720`（Day 1 代码） | ✅ |
| 建立工程文档与学习文档 | README 与 `docs/` 文档 | ✅ |

## 5. 问题与修复记录

1. **Mockito 初始化失败**：首次测试出现 `Could not initialize plugin: interface org.mockito.plugins.MockMaker` 和 "Could not self-attach to current VM using external process"，20 个测试报错、6 个通过。原因是 inline mock maker 在当前 Windows/JDK 17 环境无法 self-attach。增加 `src/test/resources/mockito-extensions/org.mockito.plugins.MockMaker`（内容 `mock-maker-subclass`）后 26 个测试全部通过。
2. **编译期 import 错误**：实现本地文件 SHA-256 时误 import 了 `java.io.DigestInputStream`（不存在），改为 `java.security.DigestInputStream` 后编译通过（该错误未进入提交）。
3. **PowerShell 误报**：Docker Compose 拉取 Elasticsearch 日志通过 stderr 输出进度，PowerShell 将其视为 `NativeCommandError`，后台任务退出码为 1；实际上容器随后全部 healthy。后续执行 Docker/SSH 命令时需要权限（sandbox 中 Docker named pipe 可能不被允许），不要仅凭退出码判断 compose 失败，应再看 `docker compose ps`。
4. **Flyway 警告**：MySQL 8 对 `INT` 显示宽度的弃用提示；不改变执行结果，Day 1 不把它当成失败。

## 6. 已知限制

- Day 1 **没有真正的 RAG 能力**：文档不会解析、切片、Embedding、入库 ES，也不会被检索或问答；`kb_ingest_task` 只是 `PENDING`。
- 上传只校验扩展名、大小、文件名长度；未做文件内容魔数、病毒扫描、OCR。
- 本地文件保存与 DB 不是同一事务：DB 写失败会删文件，但进程在写盘后、写库前崩溃可能留下孤儿文件。
- 知识库只有所有者可写；存在文档的知识库不能删除，且暂无文档删除/重索引接口。
- Redis/RabbitMQ/Elasticsearch 容器已启动但业务未使用；pom 中 Redis/AMQP 依赖未触发实际逻辑，ES 无客户端代码。
- JWT 无状态但无 refresh token/登出黑名单；每次请求重新查用户状态。
- 没有限流、CI、跨 MQ/异步线程的 traceId、Prometheus 指标。
- 验收脚本会在本地数据库留下测试用户、知识库、文档与任务；没有清理脚本。
- `kb_chunk`、`kb_chat_*`、`kb_retrieval_log` 只有表结构，没有对应 Service/Mapper 写入。

## 7. 复现命令

```powershell
# 1) 基础设施（可能需要较长时间拉取 Elasticsearch 镜像）
$env:MYSQL_PORT = '3307'
$env:RABBITMQ_MANAGEMENT_PORT = '15673'
docker compose up -d
docker compose ps

# 2) 单测
$env:JAVA_HOME = 'D:\Java\Java17'
.\mvnw.cmd -s ..\.tmp\mvn-settings.xml test

# 3) 启动应用（必须从仓库根目录，确保读取 .env）
java -jar target\rag-knowledge-base.jar

# 4) 验收（另开终端）
python -X utf8 scripts\day1-acceptance-test.py
```

> 若只用默认端口，可跳过第 1 步的两行环境变量并从 `.env.example` 复制 `.env`；`JWT_SECRET` 必须至少 32 字节。

## 8. 证据记录

- 单元测试结果：26 tests，0 failures，0 errors，0 skipped（Maven Surefire）。
- 验收脚本最终输出：`Day 1 acceptance: 26 passed, 0 failed`，退出码 0；复跑日志保存在本地临时目录 `.tmp/rag-day1-acceptance-final.log`（不提交）。
- 应用启动日志：`Started RagApplication in 19.848 seconds`；Tomcat 8080；Flyway 迁移成功；`/actuator/health` 为 `UP`。
- 数据库表：8 张业务表 + `flyway_schema_history`，`flyway_schema_history` 中 V1 记录为成功。
- Git：Day 1 代码提交 `6bbf720`（`feat(rag): complete Day 1 auth, knowledge base and document upload`）；文档随同一里程碑提交。

## 9. 下一步

Day 2：RabbitMQ 异步入库链路（发布确认、消费者 CAS 认领、文档状态机、Tika/PDFBox 解析、切块、Embedding、MySQL chunk + Elasticsearch 索引、重试/补偿/任务恢复）。在此之前，Day 1 的所有"未实现"边界不得在简历、README 或面试中写成已完成。

> 后续进展：Day 2 已完成并单独记录在 [Day 2 验收报告](day2-report.md)（代码提交 `15ea9bb`；Day 2 验收 35/35，单元测试累计 46 个）。Day 1 的接口、测试与限制仍是历史证据，但“Day 2 尚未实现”的状态已经过时。

相关文档：[架构说明](architecture.md)、[接口文档](api.md)、[数据模型](data-model.md)、[学习手册](learning-guide.md)、[后端基础](backend-fundamentals.md)、[简历素材](resume-project.md)、[Day 2 验收报告](day2-report.md)。
