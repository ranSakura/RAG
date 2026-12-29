# 数据模型（Day 1）

> 所有表由 Flyway `V1__init.sql` 一次创建；Day 1 实际写入 `kb_user`、`kb_knowledge_base`、`kb_document`、`kb_ingest_task` 四张表。其余四张表为 Day 2–5 预留，当前为空。  
> 最后更新：2026-12-29（Day 1 完成时）。

## 1. 全局约定

- 数据库：MySQL 8.0；本地库名 `rag_kb`（`.env` 的 `MYSQL_DATABASE`）。
- 迁移脚本：`src/main/resources/db/migration/V1__init.sql`；后续变更**不得修改 V1**，只能追加 `V2__...sql`。
- 存储引擎：InnoDB；字符集 `utf8mb4`；排序规则 `utf8mb4_0900_ai_ci`。
- 时间：所有时间列均为 `DATETIME(6)`（微秒精度），默认 `CURRENT_TIMESTAMP(6)`；`updated_at` 带 `ON UPDATE CURRENT_TIMESTAMP(6)`；应用层也会用 `TimeUtils` 写入/更新时间，时区固定 `Asia/Shanghai`。
- 主键：`BIGINT AUTO_INCREMENT`；不暴露自增 id 以外的业务主键。
- 外键：**全部不建物理外键**，关系由应用层保证，便于本地测试、造数据和未来扩展。代价是删除/写入顺序需要服务层谨慎控制。
- 枚举：用 `VARCHAR` 保存 Java 枚举名，不使用 MySQL `ENUM`；这样便于跨环境迁移和代码演进。
- 不存大文件：原文件在 `./data/files`，数据库只存元数据和存储 key。
- 无软删除统一字段；文档用 `status=DELETED` 作为逻辑删除标记（**当前 Day 1 尚未实现文档删除**，只有列表查询按该状态过滤）。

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

这些关系在数据库中没有外键约束；上图为逻辑关系。Day 1 只实现了用户→知识库、知识库→文档、文档→入库任务这几条写入关系。

## 3. 表结构

### 3.1 `kb_user`

用途：本地账号。Day 1 有写入。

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

用途：知识库元数据。Day 1 有写入。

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
- `idx_kb_visibility`：列表中的公开知识库查询。列表 SQL 实际为 `owner_id = ? OR visibility = 'PUBLIC'`，数据量上来后可能需要复合索引或更细拆分（当前 Day 1 不做过度优化）。

访问规则：所有者可读写；`PUBLIC` 允许其他登录用户读；`PRIVATE` 对其他用户按不存在（4040）。

### 3.3 `kb_document`

用途：上传文档的元信息和当前处理状态。Day 1 有写入。

| 列 | 类型 | 空/默认 | 说明 |
|---|---|---|---|
| `id` | BIGINT | PK, AUTO_INCREMENT | 文档 id |
| `kb_id` | BIGINT | NOT NULL | 所属知识库（逻辑引用） |
| `file_name` | VARCHAR(255) | NOT NULL | 清洗后的展示文件名（仅 basename，去路径） |
| `file_ext` | VARCHAR(10) | NOT NULL | 小写扩展名：`pdf`/`docx`/`md`/`txt` |
| `mime_type` | VARCHAR(128) | NULL | 上传时 Content-Type；客户端不可信，仅记录 |
| `file_size` | BIGINT | NOT NULL | 文件字节数；应用层 ≤20 MB |
| `file_sha256` | CHAR(64) | NOT NULL, INDEX `idx_doc_sha` | 文件内容 SHA-256；Day 1 只保存不做去重 |
| `storage_key` | VARCHAR(512) | NOT NULL | 本地存储相对 key，形如 `{kbId}/{uuid}.{ext}`；**不是磁盘绝对路径** |
| `status` | VARCHAR(20) | NOT NULL, DEFAULT 'PENDING' | 文档状态（见 4.1） |
| `retry_count` | INT | NOT NULL, DEFAULT 0 | 解析/索引重试计数（Day 2+ 使用） |
| `error_message` | VARCHAR(1000) | NULL | 失败原因，供前端展示/排障（Day 2+ 使用） |
| `chunk_count` | INT | NOT NULL, DEFAULT 0 | 切片数量（Day 2+ 使用） |
| `created_by` | BIGINT | NOT NULL | 上传者用户 id |
| `created_at` | DATETIME(6) | NOT NULL | 创建时间 |
| `updated_at` | DATETIME(6) | NOT NULL, ON UPDATE | 更新时间 |
| `indexed_at` | DATETIME(6) | NULL | 索引成功时间（Day 2+ 使用） |

索引：
- `idx_doc_kb_status (kb_id, status)`：按知识库列文档、统计非删除文档、筛选 READY 文档；
- `idx_doc_kb_created (kb_id, created_at)`：文档列表排序/分页；
- `idx_doc_sha (file_sha256)`：未来内容去重/审计。

### 3.4 `kb_chunk`

用途：切块内容与检索元数据。**Day 1 只建表，不写入**（Day 2 实现）。

| 列 | 类型 | 空/默认 | 说明 |
|---|---|---|---|
| `id` | BIGINT | PK, AUTO_INCREMENT | chunk id |
| `kb_id` | BIGINT | NOT NULL, INDEX `idx_chunk_kb` | 所属知识库（冗余，便于权限/过滤查询） |
| `document_id` | BIGINT | NOT NULL, INDEX `idx_chunk_doc` | 所属文档 |
| `chunk_index` | INT | NOT NULL | 文档内从 0 开始的顺序号 |
| `content` | TEXT | NOT NULL | chunk 原文（后续入库前需控制长度） |
| `content_hash` | CHAR(64) | NOT NULL | 内容哈希，便于幂等/变更检测 |
| `token_count` | INT | NOT NULL, DEFAULT 0 | token 估算/计数 |
| `section_path` | VARCHAR(512) | NULL | 章节标题路径（如 `1.2/安装`） |
| `page_no` | INT | NULL | 页码（PDF 等可提供时） |
| `created_at` | DATETIME(6) | NOT NULL | 创建时间 |

唯一约束：`uk_chunk_doc_index (document_id, chunk_index)`——同一文档的同一顺序号最多一条，是 Day 2 重复消费幂等的重要基础。

### 3.5 `kb_ingest_task`

用途：文档异步入库任务。Day 1 上传时会插入一条 `PENDING` 任务，**没有消费者处理**（Day 2 实现）。

| 列 | 类型 | 空/默认 | 说明 |
|---|---|---|---|
| `id` | BIGINT | PK, AUTO_INCREMENT | 任务 id |
| `document_id` | BIGINT | NOT NULL | 对应文档 |
| `kb_id` | BIGINT | NOT NULL | 对应知识库（冗余） |
| `status` | VARCHAR(20) | NOT NULL, DEFAULT 'PENDING' | 任务状态（见 4.2） |
| `attempt` | INT | NOT NULL, DEFAULT 0 | 已尝试次数；Day 1 恒为 0 |
| `max_attempts` | INT | NOT NULL, DEFAULT 3 | 最大尝试次数；Day 1 固定写 3 |
| `error_message` | VARCHAR(1000) | NULL | 失败原因 |
| `started_at` | DATETIME(6) | NULL | 开始处理时间 |
| `finished_at` | DATETIME(6) | NULL | 结束时间 |
| `created_at` | DATETIME(6) | NOT NULL | 创建时间 |
| `updated_at` | DATETIME(6) | NOT NULL, ON UPDATE | 更新时间 |

索引：
- `idx_task_doc_status (document_id, status)`：按文档查找任务；
- `idx_task_status_updated (status, updated_at)`：Day 2 定时扫描 `PENDING`/卡住 `PROCESSING` 任务的候选索引。

注意：当前没有对 `document_id` 的**唯一约束**——同一次上传只创建一个任务，但未来重复上传同一文档、重试/重索引都可能产生多条任务；Day 2 设计消费者时要考虑“最新有效任务”和幂等，不能假设一文档一任务。

### 3.6 `kb_chat_session`

用途：对话会话。**Day 1 只建表，不写入**（Day 4 实现）。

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

用途：会话中的消息、引用和模型用量。**Day 1 只建表，不写入**（Day 4 实现）。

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
| `trace_id` | VARCHAR(64) | NULL | HTTP traceId（跨 MQ/异步传播 Day 6 计划） |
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

## 4. 状态枚举

> 下列 Java 枚举已在 Day 1 代码中建好；Day 1 实际产生/使用的值有限。字段值的持久化形式是枚举的 `name()` 字符串。

### 4.1 `DocumentStatus`（`document/enums/DocumentStatus.java`）

`PENDING` → `PARSING` → `CHUNKING` → `EMBEDDING` → `INDEXING` → `READY`；失败为 `FAILED`；删除相关为 `DELETING` → `DELETED`。

- Day 1 上传后固定 `PENDING`；
- 列表/知识库 documentCount 用 `status != DELETED` 过滤；
- 文档详情把 `DELETED` 当不存在（4040）。当前没有代码把文档置为其他状态或执行删除。

### 4.2 `IngestTaskStatus`（`ingest/enums/IngestTaskStatus.java`）

`PENDING` → `PROCESSING` → `SUCCESS` / `FAILED`。

- Day 1 插入固定 `PENDING`，`attempt=0`，`max_attempts=3`；
- 没有消费者、消息、重试或状态迁移代码（Day 2 实现）。

### 4.3 其他枚举

- `Visibility`：`PRIVATE`、`PUBLIC`（`kb/enums/Visibility.java`）。
- `UserStatus`：`ACTIVE`、`DISABLED`（`auth/entity/UserStatus.java`）。

## 5. 一致性与边界

Day 1 能保证的：

1. 上传接口在同一数据库事务内插入 `kb_document` 与 `kb_ingest_task`：要么两条都在，要么都不在；插入文档时 `status=PENDING, retry_count=0, chunk_count=0`，任务 `status=PENDING, attempt=0, max_attempts=3`。
2. 文件先写磁盘、再写数据库；DB 写入抛出运行时异常时删除已写文件。**磁盘+数据库不是单一事务**：进程在写盘后崩溃可能留下孤儿文件（Day 1 未实现清理任务）。
3. 用户名唯一由数据库唯一索引保证；并发注册时由 `DataIntegrityViolationException` 统一转 4090。
4. 知识库列表、文档列表用 `created_at DESC, id DESC` 稳定排序；分页由 MyBatis-Plus 分页插件处理。
5. `visibility` 更新只写白名单字段；不会因更新知识库而误动库存/状态等其他列（当前 KB 表本来也没有这些列）。
6. 权限在 Service 层每次查库判断，不信任客户端传入 owner/status。

Day 1 没有保证的：

- 没有数据库外键，不支持数据库级级联删除；
- 没有防重复上传（`file_sha256` 未唯一）、没有文档删除、没有任务消费者；
- 没有跨服务/跨存储事务、没有 Outbox/对账；Redis/RabbitMQ/ES 当前无业务数据；
- 没有对 `attempt` 并发更新的锁/CAS（Day 2 需补）；
- `kb_chat_*`、`kb_chunk`、`kb_retrieval_log` 目前为空，没有对应 Service/Mapper（`kb_chunk` 也没有对应 Java 实体；Day 2 再建）。

## 6. 与 Elasticsearch 的关系（计划中）

当前只有 MySQL；Elasticsearch 8.11.4 容器已启动但**没有索引、没有 Java Client 依赖、没有写入代码**。Day 3 计划：

- MySQL 仍是元数据源；ES 只存 chunk 的检索索引（`content` 用于 BM25，`content_embedding` 为 dense_vector，另带 kbId/documentId/chunkIndex 等过滤字段）；
- MySQL `kb_chunk` 与 ES 文档通过 `documentId + chunkIndex` 对齐；写入/更新要幂等（Day 2 写 chunk 的唯一索引可作为基准）；
- 只索引并检索 `READY` 文档的 chunk；权限过滤在检索前按 kbId/visibility 和文档状态约束；
- ES mapping、向量维度、分词器（中文建议 `cjk` 或 IK 视环境而定）、索引别名/重建策略在 Day 3 实现并记录到本文档。

具体维度、字段类型和 mapping 尚未实现，不应在面试中声称已存在。

## 7. 常用 SQL / 运维查询

```sql
-- 查看某知识库仍存在的文档数量（与服务层 countLiveDocuments 一致）
SELECT COUNT(*) FROM kb_document WHERE kb_id = ? AND status <> 'DELETED';

-- 检查 Day 1 上传后文档与任务是否成对落库
SELECT d.id, d.kb_id, d.status AS doc_status, d.chunk_count, d.retry_count,
       t.id AS task_id, t.status AS task_status, t.attempt, t.max_attempts
FROM kb_document d
LEFT JOIN kb_ingest_task t ON t.document_id = d.id
WHERE d.kb_id = ?
ORDER BY d.id DESC
LIMIT 20;

-- 当前数据量（Day 1 只有前四张表会有数据）
SELECT 'kb_user' AS tbl, COUNT(*) AS cnt FROM kb_user
UNION ALL SELECT 'kb_knowledge_base', COUNT(*) FROM kb_knowledge_base
UNION ALL SELECT 'kb_document', COUNT(*) FROM kb_document
UNION ALL SELECT 'kb_ingest_task', COUNT(*) FROM kb_ingest_task;
```

## 8. 后续迁移规划（尚未实现）

- Day 2 可能追加 `kb_chunk`/`kb_ingest_task` 相关索引或字段（以真实实现为准，必须新增 Flyway `V2__*.sql`，不改 V1）。
- 若需要文档去重，可考虑对 `file_sha256`、`kb_id` 建组合索引/唯一约束，但需先明确“同内容多文档”的业务规则；
- ES 索引不是 MySQL migration 的一部分，由 Day 3 的初始化脚本/代码负责；
- 数据清理（孤儿文件、遗留 PENDING 任务、会话/日志归档）为 Day 5–6 计划项。

## 9. 相关文档

- [架构说明](architecture.md)：模块、流程与设计取舍
- [API 文档](api.md)：字段在接口中的呈现与校验
- [Day 1 验收报告](day1-report.md)：数据库验收证据与问题
