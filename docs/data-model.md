# 数据模型（Day 1–Day 2）

> Flyway `V1__init.sql` 一次创建 8 张业务表；`V2__ingest_publish_attempts.sql` 为 `kb_ingest_task` 增加发布补偿计数 `publish_attempts`。  
> Day 1–Day 2 实际写入 `kb_user`、`kb_knowledge_base`、`kb_document`、`kb_ingest_task`、`kb_chunk` 五张表；`kb_chat_session`、`kb_chat_message`、`kb_retrieval_log` 仍为 Day 3–5 预留。  
> 最后更新：2026-12-29（Day 2 完成时）。

## 1. 全局约定

- 数据库：MySQL 8.0；本地库名 `rag_kb`（`.env` 的 `MYSQL_DATABASE`）。
- 迁移脚本：`src/main/resources/db/migration/V1__init.sql`、`V2__ingest_publish_attempts.sql`；已执行的迁移不修改，后续变更只能追加 `V3__...sql`。
- 存储引擎：InnoDB；字符集 `utf8mb4`；排序规则 `utf8mb4_0900_ai_ci`。
- 时间：所有时间列均为 `DATETIME(6)`（微秒精度），默认 `CURRENT_TIMESTAMP(6)`；`updated_at` 带 `ON UPDATE CURRENT_TIMESTAMP(6)`；应用层也会用 `TimeUtils` 写入/更新时间，时区固定 `Asia/Shanghai`。
- 主键：`BIGINT AUTO_INCREMENT`；不额外暴露业务主键。
- 外键：**全部不建物理外键**，关系由应用层保证，便于本地测试、造数据和后续扩展。代价是删除/写入顺序需要服务层谨慎控制。
- 枚举：用 `VARCHAR` 保存 Java 枚举名，不使用 MySQL `ENUM`。
- 不存大文件：原文件在 `./data/files`，数据库只存元数据和存储 key。
- 冷数据：`kb_document` 逻辑删除（`status=DELETED`）；删除文档会同时清理该文档的 chunk 行、任务行与 ES 索引数据。
- 幂等基础：`kb_chunk` 的 `(document_id, chunk_index)` 唯一约束；任务状态 CAS 更新；消息重复时不重复处理（见 §5）。

## 2. 逻辑关系

```text
kb_user 1 ──── N kb_knowledge_base (owner_id)
                 │
                 ├── N kb_document (kb_id, created_by → kb_user.id)
                 │      │
                 │      ├── N kb_ingest_task (document_id, kb_id)
                 │      └── N kb_chunk (document_id, kb_id)
                 │
                 ├── N kb_chat_session (kb_id, user_id → kb_user.id)
                 │      └── N kb_chat_message (session_id, user_id)
                 │
                 └── N kb_retrieval_log (kb_id, user_id, session_id nullable)
```

这些关系在数据库中没有外键约束；上图为逻辑关系。Day 1–Day 2 已写入：用户→知识库、知识库→文档、文档→入库任务、文档→chunk。会话、消息、检索日志尚未写入。

## 3. 表结构

### 3.1 `kb_user`

用途：本地账号。Day 1 起有写入，Day 2 无结构变化。

| 列 | 类型 | 空/默认 | 说明 |
|---|---|---|---|
| `id` | BIGINT | PK, AUTO_INCREMENT | 用户 id |
| `username` | VARCHAR(64) | NOT NULL, UNIQUE `uk_user_username` | 登录名；注册时校验 3–32 字符、字母/数字/下划线；数据库列宽 64，兼容未来放宽 |
| `password_hash` | VARCHAR(100) | NOT NULL | BCrypt 哈希（不是明文） |
| `status` | VARCHAR(16) | NOT NULL, DEFAULT 'ACTIVE' | `ACTIVE` / `DISABLED`；JWT 每次请求重新加载用户，禁用后旧 token 立即不可用 |
| `created_at` | DATETIME(6) | NOT NULL, 默认当前时间 | 创建时间 |
| `updated_at` | DATETIME(6) | NOT NULL, ON UPDATE | 更新时间 |

索引：主键、唯一索引 `uk_user_username`。无角色/权限表，当前所有登录用户身份等价（`ROLE_USER`）。

### 3.2 `kb_knowledge_base`

用途：知识库元数据。Day 1 起有写入，Day 2 支持“文档全部删除后再删知识库”。

| 列 | 类型 | 空/默认 | 说明 |
|---|---|---|---|
| `id` | BIGINT | PK, AUTO_INCREMENT | 知识库 id |
| `owner_id` | BIGINT | NOT NULL, INDEX `idx_kb_owner` | 所有者用户 id（逻辑引用 `kb_user.id`） |
| `name` | VARCHAR(64) | NOT NULL | 名称，应用层 trim 后校验非空、≤64 |
| `description` | VARCHAR(512) | NULL | 描述 |
| `visibility` | VARCHAR(16) | NOT NULL, DEFAULT 'PRIVATE', INDEX `idx_kb_visibility` | `PRIVATE` / `PUBLIC` |
| `created_at` | DATETIME(6) | NOT NULL | 创建时间 |
| `updated_at` | DATETIME(6) | NOT NULL, ON UPDATE | 更新时间 |

索引：
- `idx_kb_owner`：按所有者查自己的知识库；
- `idx_kb_visibility`：列表中的公开知识库查询。列表 SQL 实际为 `owner_id = ? OR visibility = 'PUBLIC'`。

访问规则：所有者可读写；`PUBLIC` 允许其他登录用户读；`PRIVATE` 对其他用户按不存在（4040）。删除知识库前会统计 `status != DELETED` 的文档数，只有为 0 才允许删除（4090）。

### 3.3 `kb_document`

用途：上传文档的元信息和当前处理状态。Day 1 上传时写 `PENDING`；Day 2 由消费者推进状态。

| 列 | 类型 | 空/默认 | 说明 |
|---|---|---|---|
| `id` | BIGINT | PK, AUTO_INCREMENT | 文档 id |
| `kb_id` | BIGINT | NOT NULL | 所属知识库（逻辑引用） |
| `file_name` | VARCHAR(255) | NOT NULL | 清洗后的展示文件名（仅 basename，去路径） |
| `file_ext` | VARCHAR(10) | NOT NULL | 小写扩展名：`pdf`/`docx`/`md`/`txt` |
| `mime_type` | VARCHAR(128) | NULL | 上传时 Content-Type；客户端不可信，仅记录 |
| `file_size` | BIGINT | NOT NULL | 文件字节数；应用层 ≤20 MB |
| `file_sha256` | CHAR(64) | NOT NULL, INDEX `idx_doc_sha` | 文件内容 SHA-256；目前只保存，不做去重 |
| `storage_key` | VARCHAR(512) | NOT NULL | 本地存储相对 key，形如 `{kbId}/{uuid}.{ext}`；**不是磁盘绝对路径** |
| `status` | VARCHAR(20) | NOT NULL, DEFAULT 'PENDING' | 文档状态（见 §4.1） |
| `retry_count` | INT | NOT NULL, DEFAULT 0 | 最近一次任务的 `attempt`：首次处理成功/失败后为 1；重索引后新任务从 0 开始，`prepareReindex` 会先清零 |
| `error_message` | VARCHAR(1000) | NULL | 失败原因；写入时截断到 1000 字符 |
| `chunk_count` | INT | NOT NULL, DEFAULT 0 | 当前切片数量；成功时写入，重索引时先清零 |
| `created_by` | BIGINT | NOT NULL | 上传者用户 id |
| `created_at` | DATETIME(6) | NOT NULL | 创建时间 |
| `updated_at` | DATETIME(6) | NOT NULL, ON UPDATE | 更新时间 |
| `indexed_at` | DATETIME(6) | NULL | 最近一次索引成功时间；重索引时先清空 |

索引：
- `idx_doc_kb_status (kb_id, status)`：按知识库列文档、统计非删除文档、未来筛选 READY 文档；
- `idx_doc_kb_created (kb_id, created_at)`：文档列表排序/分页；
- `idx_doc_sha (file_sha256)`：未来内容去重/审计。

注意：`LocalFileStorage` 生成的 `storage_key` 就是 `{kbId}/{uuid}.{ext}` 相对 key，具体根目录由 `APP_STORAGE_DIR` 决定；它位于知识库子目录下，不是磁盘绝对路径。

### 3.4 `kb_chunk`

用途：切块内容与检索元数据。**Day 1 只建表，Day 2 开始写入**（`ChunkStoreService.replaceChunks`）。

| 列 | 类型 | 空/默认 | 说明 |
|---|---|---|---|
| `id` | BIGINT | PK, AUTO_INCREMENT | chunk id |
| `kb_id` | BIGINT | NOT NULL, INDEX `idx_chunk_kb` | 所属知识库（冗余，便于权限/过滤查询） |
| `document_id` | BIGINT | NOT NULL, INDEX `idx_chunk_doc` | 所属文档 |
| `chunk_index` | INT | NOT NULL | 文档内从 0 开始的顺序号 |
| `content` | TEXT | NOT NULL | chunk 原文（默认 600 字符上限，带 80 重叠） |
| `content_hash` | CHAR(64) | NOT NULL | 内容 SHA-256，便于幂等/变更检测 |
| `token_count` | INT | NOT NULL, DEFAULT 0 | 估算 token 数（CJK 约 1 字符/token，其他约 4 字符/token） |
| `section_path` | VARCHAR(512) | NULL | 章节标题路径（Markdown 标题层级，如 `秒杀系统/一致性与补偿`；TXT/PDF 可能为空） |
| `page_no` | INT | NULL | 页码（PDF 从 1 开始；Markdown/TXT 通常为空） |
| `created_at` | DATETIME(6) | NOT NULL | 创建时间 |

唯一约束：`uk_chunk_doc_index (document_id, chunk_index)`——同一文档的同一顺序号最多一条，是重复消费幂等的重要基础。Day 2 消费者在同一事务中删除旧 chunk 行并插入新行；重索引时先删除该文档全部旧 chunk 行。

### 3.5 `kb_ingest_task`

用途：文档异步入库任务。Day 1 上传时插入 `PENDING` 任务；Day 2 由消费者、管理端 reindex 与恢复调度推进。V2 新增 `publish_attempts`。

| 列 | 类型 | 空/默认 | 说明 |
|---|---|---|---|
| `id` | BIGINT | PK, AUTO_INCREMENT | 任务 id |
| `document_id` | BIGINT | NOT NULL | 对应文档 |
| `kb_id` | BIGINT | NOT NULL | 对应知识库（冗余） |
| `status` | VARCHAR(20) | NOT NULL, DEFAULT 'PENDING' | 任务状态（见 §4.2） |
| `attempt` | INT | NOT NULL, DEFAULT 0 | 消费者认领次数；每次 `claim` 加 1 |
| `max_attempts` | INT | NOT NULL, DEFAULT 3 | 最大消费尝试次数；同时被恢复调度用作补发次数上限 |
| `publish_attempts` | INT | NOT NULL, DEFAULT 0 | **V2 新增**：恢复调度重新发布（publish）的次数；与 `attempt` 分开计数 |
| `error_message` | VARCHAR(1000) | NULL | 失败原因；写入时截断到 1000 字符 |
| `started_at` | DATETIME(6) | NULL | 开始处理时间（claim 时写入） |
| `finished_at` | DATETIME(6) | NULL | 结束时间（成功或失败时写入） |
| `created_at` | DATETIME(6) | NOT NULL | 创建时间 |
| `updated_at` | DATETIME(6) | NOT NULL, ON UPDATE | 更新时间；恢复调度会 touch 它 |

索引：
- `idx_task_doc_status (document_id, status)`：按文档查找任务；
- `idx_task_status_updated (status, updated_at)`：扫描 `PENDING` 任务；
- V2 没有为 `PROCESSING + started_at` 增加索引；Day 2 恢复调度按现有主键扫描/条件查询，数据量增大后需补充索引。

注意：
- 没有对 `document_id` 的唯一约束。上传一个任务，重试/重索引会追加多个任务；不能假设一文档一任务。
- 每次 reindex 创建一个新任务（`attempt=0, max_attempts=3, publish_attempts=0`）。旧任务保留，便于审计。
- `claim` 条件为 `status='PENDING' AND attempt < max_attempts`；重复/非 PENDING 消息会影响 0 行并被忽略。
- 消息发布失败/卡住扫描后的重发由 `publish_attempts` 记录次数；达到 `max_attempts` 后由恢复调度置 FAILED。

### 3.6 `kb_chat_session`

用途：对话会话。**Day 1 只建表，不写入**（Day 4 计划实现）。

| 列 | 类型 | 空/默认 | 说明 |
|---|---|---|---|
| `id` | BIGINT | PK, AUTO_INCREMENT | 会话 id |
| `kb_id` | BIGINT | NOT NULL | 绑定知识库 |
| `user_id` | BIGINT | NOT NULL | 会话所有者 |
| `title` | VARCHAR(255) | NULL | 会话标题（可由首条问题生成或手填） |
| `created_at` | DATETIME(6) | NOT NULL | 创建时间 |
| `updated_at` | DATETIME(6) | NOT NULL, ON UPDATE | 更新时间 |

索引：`idx_session_user_kb (user_id, kb_id, updated_at)`，支撑按用户+知识库列出会话并按最近活跃排序。

### 3.7 `kb_chat_message`

用途：会话中的消息、引用和模型用量。**Day 1 只建表，不写入**（Day 4 计划实现）。

| 列 | 类型 | 空/默认 | 说明 |
|---|---|---|---|
| `id` | BIGINT | PK, AUTO_INCREMENT | 消息 id |
| `session_id` | BIGINT | NOT NULL | 所属会话 |
| `user_id` | BIGINT | NOT NULL | 发送者/会话用户 |
| `role` | VARCHAR(16) | NOT NULL | `USER` / `ASSISTANT`（计划值；当前没有代码使用） |
| `content` | MEDIUMTEXT | NOT NULL | 消息正文（含最终回答或引用标记） |
| `citations` | JSON | NULL | 引用列表（chunk/document/score/片段等结构，Day 4 定义） |
| `prompt_tokens` | INT | NULL | 本次 LLM prompt token 数（若 provider 返回） |
| `completion_tokens` | INT | NULL | 生成 token 数（若 provider 返回） |
| `model` | VARCHAR(128) | NULL | 使用的模型/Provider 名 |
| `latency_ms` | INT | NULL | 调用总延迟 |
| `status` | VARCHAR(16) | NOT NULL, DEFAULT 'SUCCESS' | 计划：`SUCCESS`/`FAILED`/`CANCELLED` 等，Day 4 定义 |
| `created_at` | DATETIME(6) | NOT NULL | 创建时间 |

索引：`idx_message_session (session_id, id)`，按会话拉取历史。

### 3.8 `kb_retrieval_log`

用途：检索调用日志，支撑评测、排障和延迟分析。**Day 1 只建表，不写入**（Day 3 计划写入）。

| 列 | 类型 | 空/默认 | 说明 |
|---|---|---|---|
| `id` | BIGINT | PK, AUTO_INCREMENT | 日志 id |
| `trace_id` | VARCHAR(64) | NULL | 检索请求 traceId（Day 2 已把 HTTP traceId 传到入库消费者，但检索日志未使用） |
| `kb_id` | BIGINT | NOT NULL | 检索的知识库 |
| `user_id` | BIGINT | NOT NULL | 发起用户 |
| `session_id` | BIGINT | NULL | 若在对话中使用，则为会话 id |
| `query_text` | TEXT | NOT NULL | 原始查询（或 rewrite 后，需在实现时约定） |
| `mode` | VARCHAR(20) | NOT NULL | `VECTOR` / `HYBRID` /（未来其他） |
| `rerank` | TINYINT(1) | NOT NULL, DEFAULT 0 | 是否启用重排 |
| `top_k` | INT | NOT NULL | 请求的 topK |
| `latency_ms` | INT | NULL | 检索耗时 |
| `hit_count` | INT | NOT NULL, DEFAULT 0 | 命中数 |
| `created_at` | DATETIME(6) | NOT NULL | 创建时间 |

索引：`idx_retrieval_kb_created (kb_id, created_at)`，按知识库+时间范围查日志。

## 4. 状态枚举（Day 2 实际使用）

### 4.1 `DocumentStatus`（`document/enums/DocumentStatus.java`）

```text
PENDING → PARSING → CHUNKING → EMBEDDING → INDEXING → READY
   任意处理状态/READY/FAILED 可进入 FAILED
   READY 或 FAILED ──reindex──► PENDING（创建新任务）
   PENDING 或 READY 或 FAILED ──delete──► DELETING → DELETED
```

- 上传后固定 `PENDING`；消费者依次把文档状态更新到 `PARSING/CHUNKING/EMBEDDING/INDEXING`，成功置 `READY`，失败置 `FAILED`；
- 阶段更新使用条件 SQL（排除 `DELETING/DELETED`），行数不为 1 时抛 4090；
- 列表/知识库 documentCount 用 `status != DELETED` 过滤；`DELETING` 对外表现为“正在删除”（详情/重索引返回 4090，列表仍可见）；
- 文档详情把 `DELETED` 当不存在（4040）；
- 重索引只允许 `READY` 或 `FAILED`；删除允许 `PENDING/READY/FAILED`。

### 4.2 `IngestTaskStatus`（`ingest/enums/IngestTaskStatus.java`）

```text
PENDING ──claim──► PROCESSING ──success──► SUCCESS
   │                  │
   │                  ├─失败（处理异常）──► FAILED
   │                  └─卡住超时且未达上限──► PENDING
   ├─发布失败/未确认，由恢复调度重发（保持 PENDING）
   └─达到 max_attempts 或文档已删除/不存在 ──► FAILED
```

- 上传/重索引创建任务：`status=PENDING, attempt=0, max_attempts=3, publish_attempts=0`；
- `claim` 成功：`status=PROCESSING, attempt=attempt+1, started_at=now`；重复/非 PENDING/CD 超限返回 0；
- 失败处理：只有 `PENDING/PROCESSING` 可被置 `FAILED`；
- 卡住回收：`PROCESSING` 且超时，`attempt<max_attempts` 则重置回 `PENDING`（未完成的尝试保留）；否则 FAILED；
- 重新发布：调度使用 `publish_attempts`，达到 `max_attempts` 后置 FAILED。

### 4.3 其他枚举

- `Visibility`：`PRIVATE`、`PUBLIC`（`kb/enums/Visibility.java`）。
- `UserStatus`：`ACTIVE`、`DISABLED`（`auth/entity/UserStatus.java`）。

## 5. 一致性与边界（Day 1–Day 2）

已经保证的：

1. **上传事务**：`kb_document` 与 `kb_ingest_task` 在同一数据库事务中插入；`afterCommit` 后才发送 RabbitMQ 消息。上传失败会回滚并删除已保存文件（本机文件系统场景）。
2. **任务认领幂等**：`claim` 条件更新使同一任务只有一个消费者从 PENDING 进入 PROCESSING；重复消息 claim=0 直接跳过。相关日志：`IngestMessageConsumer` 重复消息直接返回。
3. **chunk 幂等**：同一文档的 chunk 行按 `(document_id, chunk_index)` 唯一，并在更换任务/重索引时先删除旧行再写入；ES 文档 `_id=documentId:chunkIndex`，写入前按 documentId 删除旧数据，重复索引不会产生重复文档。
4. **恢复补偿**：`publish_attempts` 限制由 recovered 调度重发次数；`PROCESSING` 超时后回收；消费者异常/处理失败转 FAILED；不会无限重试。
5. **状态并发安全**：文档/任务状态都用带条件的 UPDATE（CAS）推进，不依赖读-改-写；SQL 行数为 0 视为状态变化/越权。
6. **权限在 Service 层**：不信任客户端传入 owner/status；私有 KB 非所有者按不存在处理，公开 KB 非所有者写操作 4030。
7. **逻辑删除清理范围**：删除接口在数据库事务内标记 DELETING、删除 chunk、删除任务、标记 DELETED，提交后删除文件；ES 删除实际发生在数据库事务提交前，失败会抛 6002 回滚数据库事务。
8. **traceId**：HTTP traceId 随 `IngestMessage` 传给消费者，消费者设置 MDC；恢复调度使用 `recovery-{taskId}`。

没有保证 / 已知边界：

- **没有 Outbox/本地消息表**：上传事务提交后发送消息，若发送`confirm` 超时/失败，文档与任务保持 PENDING，依赖恢复调度在 60 秒后重发；RabbitMQ 消息与 MySQL 不是严格原子。
- **非 exactly-once**：队列至少一次 + 消费幂等；极端情况下的重复消息由 claim 跳过。
- **文件与数据库不是单一事务**：进程在写文件后、提交前崩溃可能留下孤儿文件；删除文档时文件删除在数据库提交后，进程崩溃/磁盘失败也可能残留文件。
- **ES 与 MySQL 非事务**：索引写入/删除是独立调用；失败时文档可进入 FAILED，或删除接口返回 6002 并回滚数据库；ES 已发生的写入/删除无法回滚，可能留下旧文档/已删文档残留，需要后续对账/补偿。ES 里的失败清理失败仅记日志。
- **处理失败不自动重试**：失败文档需要用户调用 reindex 创建新任务（新任务 attempt 从 0 开始）；恢复调度不会把 FAILED 自动变回 PENDING。
- **没有防重复上传**：`file_sha256` 非唯一；同一文件可上传多次（会产生不同 storage key/文档）。也没有删除 KB 时的级联清理测试（当前只允许删除无未删除文档的 KB）。
- **没有分区/归档/清理任务**：任务与逻辑删除文档会持续增长；测试数据也没有清理脚本。
- **无物理外键**：不支持数据库级级联删除，跨表一致性靠服务层与验收。
- `kb_chat_*`、`kb_retrieval_log` 仍为空；`kb_chunk` 已由 Day 2 写入。
- 没有把 Redis 用于业务（虽然 Compose 启动了 Redis）。
- ES 索引没有别名/重建/检索查询；当前只有索引写入与按文档删除。

## 6. 与 Elasticsearch 的关系（Day 2 已实现索引写入）

MySQL 仍是元数据与“最终文档内容”的源；ES 保存 chunk 的检索索引。当前实现（`EsChunkIndexer`）：

- 索引：`kb_chunks`（可通过 `ES_INDEX` 覆盖），首次入库时按需创建；
- mapping（`dynamic=false`）：
  - `chunkId` long、`kbId` long、`documentId` long、`chunkIndex` integer；
  - `documentName` text（分词器 `cjk`）；
  - `content` text（分词器 `cjk`）；
  - `contentEmbedding` dense_vector（dims = `EMBEDDING_DIM` 默认 1024，index=true，similarity=cosine）；
  - `sectionPath` keyword、`pageNo` integer、`tokenCount` integer；
- `_id`：`documentId:chunkIndex`；`indexChunks` 使用 bulk API（`refresh=true`）并以 UTF-8 字节发送请求体；
- `deleteByDocument`：按 `documentId` term 查询执行 `_delete_by_query?refresh=true&conflicts=proceed`；索引不存在时直接返回（无需删除）；
- 当前没有检索查询（BM25/kNN/RRF）、别名、重建策略或分词效果评测；这些在 Day 3 计划实现。
  
## 7. 常用 SQL / 运维查询

```sql
-- 查看某知识库仍存在的文档数量（与服务层 countLiveDocuments 一致）
SELECT COUNT(*) FROM kb_document WHERE kb_id = ? AND status <> 'DELETED';

-- 查看文档、任务、chunk 数（含 V2 publish_attempts）
SELECT d.id, d.file_name, d.status, d.chunk_count, d.retry_count, d.indexed_at,
       t.id AS task_id, t.status AS task_status, t.attempt, t.max_attempts,
       t.publish_attempts, t.error_message AS task_error
FROM kb_document d
LEFT JOIN kb_ingest_task t ON t.document_id = d.id
WHERE d.kb_id = ?
ORDER BY d.id DESC, t.id DESC
LIMIT 20;

-- 统计各状态文档数与 chunk 数（Day 2 使用）
SELECT d.status, COUNT(*) AS docs, COALESCE(SUM(d.chunk_count), 0) AS chunks
FROM kb_document d
WHERE d.kb_id = ?
GROUP BY d.status;

-- 检查 PENDING 任务是否超过 60 秒未更新（恢复调度候选）
SELECT id, document_id, status, attempt, publish_attempts, updated_at
FROM kb_ingest_task
WHERE status = 'PENDING' AND updated_at < NOW() - INTERVAL 60 SECOND
ORDER BY id
LIMIT 50;

-- 检查卡住的 PROCESSING 任务（恢复调度候选）
SELECT id, document_id, status, attempt, max_attempts, started_at
FROM kb_ingest_task
WHERE status = 'PROCESSING'
  AND started_at IS NOT NULL
  AND started_at < NOW() - INTERVAL 600 SECOND
ORDER BY id;
```

实际写入行需要按当前数据量核对；测试会留下用户、知识库、文档与任务数据。

## 8. 后续迁移规划（尚未实现）

- V2 已实现 `publish_attempts`；Day 3+ 的会话、检索日志可能追加索引或字段（必须新增 `V3__*.sql`，不改 V1/V2）。
- 若要提升 `PROCESSING` 卡住扫描效率，可按 `(status, started_at)` 建索引。
- 若需文档去重，可考虑 `(kb_id, file_sha256)` 唯一约束，但需先明确“同内容多文档”的业务规则。
- ES 索引 mapping/别名/重建策略需在后续迭代中正式化；当前由代码按需创建。
- 数据清理（孤儿文件、历史 FAILED 任务、逻辑删除文档、会话/日志归档）尚未实现。
- Redis 目前未被业务使用；后续如用于会话/限流，需要单独评估一致性与失效策略。

## 9. 相关文档

- [架构说明](architecture.md)：模块、流程与设计取舍
- [API 文档](api.md)：字段在接口中的呈现、重索引/删除行为与校验
- [Day 1 验收报告](day1-report.md)：Day 1 数据库验收证据与历史说明
- [Day 2 验收报告](day2-report.md)：Day 2 入库、恢复与查询验收证据
