# Day 2 验收报告：异步入库、解析切块、Embedding 与 Elasticsearch 索引

> 日期：2026-12-29  
> 代码版本：`0.2.0`（day2）；Day 2 代码提交：`15ea9bb`  
> 当前结论：**Day 2 目标已完成并验证通过**。Day 3+ 的检索、会话/LLM 与评测不在本报告范围内。

> **后续变更（2026-12-30，代码与评测提交 `79687a5`）**：本报告记录 Day 2 当时状态（默认 Mock Embedding、cjk analyzer、46 单测）。后续已用真实 SiliconFlow `BAAI/bge-m3` 与 DeepSeek `deepseek-flash` 做回归验证，ES analyzer 从 cjk 切为 IK，并新增 2 个测试类（当前 88 单测/21 类）；Day 2 的 35/35 结论在真实模型回归下不变。当前总览见 [README](../README.md) 与 [评测报告](evaluation-report.md)。历史正文保留不改。

## 1. Day 2 目标与验收标准

Day 2 要把 Day 1 的“上传后只有 PENDING 任务”变成可验证的异步入库闭环：

1. 上传事务提交后发送 RabbitMQ 入库消息，生产者确认 + mandatory return；
2. 消费者认领任务、CAS 推进状态，重复消息幂等；
3. Tika/PDFBox 解析 PDF/DOCX，Markdown 标题路径解析，TXT 解析；
4. 按 600 字符 / 80 重叠切块；
5. Embedding Provider 抽象（Mock + OpenAI 兼容 HTTP 实现），批量调用与有限重试；
6. 批量写 MySQL `kb_chunk` 与 Elasticsearch `kb_chunks`；
7. 失败分类、发布失败补发、卡住任务恢复；chunk 列表、重索引与删除清理 API；
8. 单元测试、端到端验收与文档更新。

验收标准：**md/pdf 上传后状态变为 READY，chunk 与 ES 文档可见；重复消息幂等；失败后可重试；`mvn test` 通过。**

## 2. 环境与版本

| 项目 | 值 |
|---|---|
| 构建/运行 | JDK 17、Maven Wrapper、Spring Boot 3.2.5 |
| 单元测试 | JUnit 5 + Mockito（11 个测试类，46 个用例） |
| MySQL | 8.0，本机 `3307 → 3306`，库 `rag_kb`；Flyway `V1` + `V2__ingest_publish_attempts.sql` |
| Redis | 7.2-alpine，`6379`；Day 2 业务仍未使用（保留给后续缓存/会话） |
| RabbitMQ | 3.13 management，`5672`，管理台本机 `15673`；队列/交换机由应用声明 |
| Elasticsearch | 8.11.4 single-node，`9200`，索引 `kb_chunks`（`cjk` analyzer、1024 维 `dense_vector`） |
| 应用 | 8080，`/actuator/health` = `UP` |
| 新依赖 | Tika 2.9.2、PDFBox 2.0.31、`elasticsearch-rest-client`（pom 保留依赖，Boot BOM 8.10.4；业务实际使用 Spring `RestClient` 直连 ES REST API，未直接使用该官方客户端） |
| 代码提交 | Day 1：`6bbf720`；Day 2：`15ea9bb` |

> 本机 3307/15673 是本地 `.env` 覆盖默认端口，仓库默认使用 3306/15672。文档不把本机端口写死为项目默认值。

## 3. 交付物

| 交付项 | 位置/证据 |
|---|---|
| 入库消息与消费者 | `src/main/java/.../ingest/mq/`、`ingest/service/`、`config/RabbitIngestConfig.java` |
| 状态机与恢复 | `IngestProcessor`、`IngestLifecycleService`、`IngestRecoveryScheduler`、`V2__ingest_publish_attempts.sql` |
| 解析与切块 | `document/parse/`（Tika/PDFBox/Markdown/TXT）、`document/chunk/`（TextChunker） |
| Embedding | `embedding/`（Provider 抽象、Mock、OpenAI 兼容、EmbeddingService 批量/重试） |
| Elasticsearch 索引 | `search/EsChunkIndexer.java`（`kb_chunks` 映射、bulk、delete-by-query、UTF-8 请求） |
| 文档维护接口 | `DocumentController`：chunks 列表、reindex、delete；`DocumentService` 查询/清理 |
| 数据访问 | `Chunk`/`ChunkMapper`、`ChunkVO`；`DocumentMapper`/`IngestTaskMapper` 状态 SQL |
| 迁移脚本 | `src/main/resources/db/migration/V2__ingest_publish_attempts.sql` |
| 配置 | `ChunkingProperties`、`EmbeddingProperties`、`IngestProperties`、`ElasticsearchProperties` |
| 自动化验收 | `scripts/day2-acceptance-test.py`；`scripts/day1-acceptance-test.py` 已适配异步入库 |
| 单元测试 | `src/test/java` 下 11 个测试类共 46 个用例 |
| 文档 | 更新后的 README、api、architecture、data-model、learning-guide、backend-fundamentals、resume-project，以及本报告 |

## 4. 验收结果

### 4.1 单元测试

命令（在 `RAG/` 根目录执行）：

```powershell
$env:JAVA_HOME = 'D:\Java\Java17'
.\mvnw.cmd -s ..\.tmp\mvn-settings.xml clean test
```

结果：**46 个用例，0 failures，0 errors，0 skipped**。分布：

| 测试类 | 数量 | 覆盖点 |
|---|---:|---|
| `auth.security.JwtServiceTest` | 3 | JWT 签发/解析、过期/短密钥 |
| `auth.security.JwtAuthenticationFilterTest` | 3 | 合法 token、无效 token、缺失 scheme |
| `auth.service.AuthServiceTest` | 6 | 注册/重复/登录/密码/me |
| `kb.service.KnowledgeBaseServiceTest` | 6 | 知识库 CRUD、权限与删除限制 |
| `document.storage.LocalFileStorageTest` | 3 | 路径、哈希、非法 storageKey |
| `document.service.DocumentServiceTest` | 7 | 上传校验/任务落库/失败清理，重索引与删除 |
| `document.parse.DocumentParserTest` | 4 | Markdown 标题路径、fenced code、PDF 页码、TXT；含 UTF-8 BOM 标题测试 |
| `document.chunk.TextChunkerTest` | 4 | 大小/重叠、长文本、边界与 token 估算 |
| `embedding.EmbeddingServiceTest` | 3 | 批量、重试、错误 Provider |
| `ingest.service.IngestProcessorTest` | 3 | 成功链路、失败落 FAILED 并清理、重复/无效任务处理 |
| `ingest.service.IngestRecoverySchedulerTest` | 4 | PENDING 补发、发布上限、卡住任务恢复与耗尽失败 |

### 4.2 Day 2 端到端验收

前置：应用运行在 8080，RabbitMQ/Elasticsearch 可访问。命令：

```powershell
python -X utf8 scripts\day2-acceptance-test.py
```

最终复跑：**`Day 2 acceptance: passed=35 failed=0`，退出码 0**；测试数据为 `kbId=10`，Markdown/PDF/重索引文档 id 16/17/18（每次运行会变化）。覆盖：

| 类别 | 验证项（摘） | 结果 |
|---|---|---|
| 基础 | Actuator health UP、ES 可达、Rabbit 管理 API 与 ingest 队列可达、OpenAPI 暴露 chunk 接口 | 通过 |
| 鉴权/权限 | 注册/登录两个用户；非所有者访问私有库文档 chunks 返回 4040 | 通过 |
| Markdown | 含 UTF-8 BOM 的 Markdown 上传返回 PENDING；轮询至 READY；3 个 chunk 与 `chunkCount`/ES 数量一致；chunk 有序、无 BOM、Markdown 标题路径/正文标记保留 | 通过 |
| Elasticsearch | Markdown 文档中文可检索命中；`content` analyzer 为 `cjk`；删除/重建数量与 MySQL 一致 | 通过 |
| PDF | PDF 上传至 READY；chunk 带 `pageNo=1` 与抽取文本；ES 文档数一致 | 通过 |
| 失败与重试 | 纯空白 Markdown 变 FAILED、chunks/ES 为 0、错误信息明确；替换磁盘文件后 reindex 成功 READY | 通过 |
| 幂等 | 手工重投同一 RabbitMQ 消息后文档仍 READY，chunk 与 ES 数量不变 | 通过 |
| 重索引 | READY Markdown 重索引后再次 READY，chunk/ES 不重复 | 通过 |
| 删除 | 删除 READY PDF 后详情、chunks 返回 4040，ES 与本地文件清理 | 通过 |

### 4.3 Day 1 回归

`scripts/day1-acceptance-test.py` 已适配异步入库：上传后轮询详情，直到 READY/FAILED，再断言数据库与文件。

- 本开发沙箱中通过 HTTP-only 模式：`--skip-db-check` 为 **24/24 通过**。
- 完整模式（默认）还会通过 `docker compose exec -T mysql` 校验 MySQL 行状态与文件，共 26 项；本沙箱 Docker CLI 的 named pipe 权限受限，未能执行该 DB 检查，这不是业务断言失败。
- 数据库层验收已在 Day 2 的 35 项脚本中通过 Elasticsearch/chunks/文档状态等外部证据覆盖；如本机 Docker CLI 可用，应补跑 Day 1 完整模式。

## 5. 关键实现说明

### 5.1 消息与状态机

- 上传/重索引在数据库事务提交后发送消息；消息先尝试 `publisher confirm`，并通过 mandatory return 检测不可路由。
- 消费者以 `claim` 的条件更新认领任务（`PENDING` 且 `attempt < max_attempts`），推进 `PARSING → CHUNKING → EMBEDDING → INDEXING`，成功写 READY/SUCCESS。
- 处理失败时文档与任务标记 FAILED，清理 MySQL chunk 并尝试清理 ES；**失败任务不会自动重新消费**，通过重索引 API 手动重试。Embedding Provider 内部对网络错误/429/5xx 有有限重试。
- 恢复调度默认每 60 秒扫描：长时间 PENDING 的任务重发（发布次数独立记录在 `publish_attempts`，最多 3 次）；卡住超过 600 秒的 PROCESSING 任务在 `attempt < 3` 时重置为 PENDING 并重发，否则标记失败。恢复消息的 traceId 为 `recovery-{taskId}`。
- 消费采用 Spring AMQP 默认 AUTO ack，`default-requeue-rejected=false`；正常业务失败在 Processor 内捕获，不依赖 RabbitMQ DLQ 重试。

### 5.2 解析与切块

- Markdown：按标题层级维护 `sectionPath`，忽略 fenced code 中的 `#`，解析前移除 UTF-8 BOM；TXT 直接分段；DOCX 用 Tika；PDF 用 PDFBox 按页抽取文本（`pageNo` 从 1 开始），不做 OCR 或版面还原。
- TextChunker：默认 600 字符、80 重叠；在每个 ParsedBlock 内切块，尽量在标点/空白边界截断；`tokenCount` 为估算值（CJK 约 1 字符 1 token，其他约 4 字符 1 token），不是模型 tokenizer 精确值。

### 5.3 Embedding 与 Elasticsearch

- Provider 抽象：`mock`（无网络、确定性向量）和 `openai-compatible`（HTTP `/embeddings`，支持超时、批量与有限重试）。真实模型 Key 未用于验收，验收口径为 Mock。
- `kb_chunks` 使用 `cjk` analyzer 与 1024 维 `dense_vector`（cosine）；`_id` 为 `documentId:chunkIndex`，bulk 请求 `refresh=true`；删除使用按 `documentId` 的 `_delete_by_query`。
- Day 2 只做写入/删除；检索查询、RRF、Rerank 与权限过滤属于 Day 3。

## 6. 问题与修复记录

1. **Markdown UTF-8 BOM 导致首个标题丢失**：首个 `#` 前带 BOM 时，标题匹配失败，标题落入正文且 `sectionPath` 为空。修复：Markdown 解析前剥离 BOM，并新增 `DocumentParserTest` BOM 标题测试；Day 2 验收脚本校验 chunk 无 BOM 且首个 sectionPath 正确。
2. **ES 中文内容乱码 / 批量索引失败**：RestClient 默认 String 转换器以 ISO-8859-1 编码请求体，中文 bulk 内容被错误编码，表现为 ES 批量失败或中文变 `?`。修复：bulk 请求体以 UTF-8 `byte[]` 发送；验收断言 ES 中文内容与 `cjk` analyzer。
3. **发布重试缺少持久计数**：最初发布恢复会在重试耗尽后继续重发。新增 Flyway `V2` 的 `kb_ingest_task.publish_attempts`，恢复调度按发布次数上限（`max_attempts`）停止并置失败；补充对应单测。
4. **Day 1 验收脚本与新异步语义不一致**：Day 1 脚本假设上传后立即 PENDING 且 chunk=0、DB 任务 PENDING/attempt=0。已改为轮询至 READY/FAILED 后校验，并加入 `--skip-db-check` 供无 Docker CLI 权限的环境使用。

> 说明：完整的本地调试日志保存在未提交的 `.tmp/` 下，不作为仓库证据；可复现证据以代码、测试和两份验收脚本为准。

## 7. 已知限制

- **仍不是完整 RAG**：没有检索 API、BM25/kNN/RRF、Rerank、会话、LLM 问答或 SSE；目前只完成文档入库与索引写入。
- **真实模型未验收**：默认/验收使用 Mock Embedding；OpenAI 兼容 Provider 已实现但未接真实 Key 做端到端验收。
- **失败不自动重试**：文档级处理失败需调用重索引；只有发布补发、卡住任务恢复和 Embedding 调用内部的有限重试是自动的。
- **无 Outbox/DLQ 重放控制台**：DB 与 MQ 不是原子事务；提交后确认丢失等窗口靠恢复调度与幂等消费兜底。
- **删除的跨存储边界**：删除事务中会先删 ES 数据再提交 DB；若提交失败，ES 可能已删而 DB 回滚，需要重索引修复。本地文件在事务提交后删除，极端情况下可能留下孤儿文件。
- **解析限制**：PDF 只抽取文本，不保留版面/表格结构；不支持 OCR、图片理解、加密 PDF 等场景；空白文档会失败。
- **其他**：ES 单节点；无索引别名/重建策略；测试数据不自动清理；无 CI、限流或 Prometheus。

## 8. 复现命令

```powershell
# 1) 在 RAG 根目录准备 .env（本地验证使用 3307 / 15673 等端口覆盖）

# 2) 单测
$env:JAVA_HOME = 'D:\Java\Java17'
.\mvnw.cmd -s ..\.tmp\mvn-settings.xml clean test

# 3) 启动应用（必须从 RAG 仓库根目录确保读取 .env）
.\mvnw.cmd -s ..\.tmp\mvn-settings.xml spring-boot:run

# 4) 另开终端执行验收
python -X utf8 scripts\day2-acceptance-test.py
python -X utf8 scripts\day1-acceptance-test.py --skip-db-check
```

## 9. 证据索引

- 单元测试：`mvn test`，46 tests，0 failures/errors/skipped（Maven Surefire）。
- Day 2 验收：`Day 2 acceptance: passed=35 failed=0`，退出码 0。
- Day 1 回归：HTTP-only 24/24；完整模式需要可用的 Docker CLI 执行 MySQL 检查。
- 代码版本：Day 2 代码提交 `15ea9bb`。
- 相关文档：[README](../README.md)、[架构说明](architecture.md)、[接口文档](api.md)、[数据模型](data-model.md)、[Day 1 报告](day1-report.md)、[学习手册](learning-guide.md)、[后端基础](backend-fundamentals.md)、[简历素材](resume-project.md)。
