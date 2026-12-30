# 数据模型（Day 1–Day 5，含完整评测与集成测试）

> Flyway `V1__init.sql` 一次创建 8 张业务表；`V2__ingest_publish_attempts.sql` 为 `kb_ingest_task` 增加发布补偿计数 `publish_attempts`。**Day 3–Day 4 没有新增迁移，Day 5 评测、集成测试与 CI 也没有新增迁移；当前仍只有 V1、V2，没有 V3**。  
> 截至 Day 5 实际写入 7 张表：`kb_user`、`kb_knowledge_base`、`kb_document`、`kb_ingest_task`、`kb_chunk`、`kb_chat_session`、`kb_chat_message`。`kb_retrieval_log` 仍为预留表（后续评测/排障计划启用）：Day 3 已实现检索、Day 4 已实现问答、Day 5 做了评测，但**当前代码仍不写检索日志表**。  
> 2026-12-30 补充：当前 ES 映射已从 `cjk` 切换为 IK Analyzer（`ik_max_word` 索引 / `ik_smart` 检索），并以真实 SiliconFlow `BAAI/bge-m3`（1024 维）与 DeepSeek `deepseek-flash` 完成验收回归；Day 5 另用固定 60 题完成检索/回答评测并做了真实 Rerank 检索对比，评测资产在 `eval/rag/` 与 `eval/analyzer/`，不写入数据库。详见 `docs/day5-report.md`、`docs/evaluation-report.md`。  
> 最后更新：2026-12-30（Day 5 固定评测 + Testcontainers 集成测试；版本 0.4.0，代码/评测提交 `ccb2e3a` / `e0cc302`）。

## 1. 全局约定

- 数据库：MySQL 8.0；本地库名 `rag_kb`（`.env` 的 `MYSQL_DATABASE`）。
- 迁移脚本：`src/main/resources/db/migration/V1__init.sql`、`V2__ingest_publish_attempts.sql`；已执行的迁移不修改，后续变更只能追加 `V3__...sql`。**当前没有 V3**。
- 存储引擎：InnoDB；字符集 `utf8mb4`；排序规则 `utf8mb4_0900_ai_ci`。
- 时间：所有时间列均为 `DATETIME(6)`（微秒精度），默认 `CURRENT_TIMESTAMP(6)`；`updated_at` 带 `ON UPDATE CURRENT_TIMESTAMP(6)`；应用层也会用 `TimeUtils` 写入/更新时间，时区固定 `Asia/Shanghai`。
- 主键：`BIGINT AUTO_INCREMENT`；不额外暴露业务主键。
- 外键：**全部不建物理外键**，关系由应用层保证，便于本地测试、造数据和后续扩展。代价是删除/写入顺序需要服务层谨慎控制。
- 枚举：用 `VARCHAR` 保存 Java 枚举名，不使用 MySQL `ENUM`。
- 不存大文件：原文件在 `./data/files`，数据库只存元数据和存储 key。
- 冷数据：`kb_document` 逻辑删除（`status=DELETED`）；删除文档会同时清理该文档的 chunk 行、任务行与 ES 索引数据。
- 幂等基础：`kb_chunk` 的 `(document_id, chunk_index)` 唯一约束；任务状态 CAS 更新；消息重复时不重复处理（见 §5）。
- 消息引用：`kb_chat_message.citations` 存 JSON 数组，元素为 `{refNo, chunkId, documentId, documentName, sectionPath, pageNo}`。`refNo` 是**本次回答内从 1 开始**的引用编号；`chunkId` 是 **`documentId:chunkIndex` 字符串**（与 ES `_id` 一致），**不是** MySQL `kb_chunk.id`；`score` 不持久化。USER 行该列为 NULL（消息列表 API 映射为 `[]`）；ASSISTANT 拒答行存 `[]`，正常回答只存回答中实际引用到的来源。详见 §3.7。
- 消息状态：当前**只写入 `SUCCESS`**。没有 `FAILED`/`CANCELLED` 消息行，也没有消息状态机；模型/检索失败或 SSE 取消时只保留已写入的 USER 行（见 §3.7、§5）。
- 检索配置（`application.yml`）：`app.retrieval.default-top-k=5`、`max-top-k=20`、`candidate-size=20`、`rrf-k=60`、`min-vector-score=0.75`；`app.rerank.enabled=false`。语义见 §6.2。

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

这些关系在数据库中没有外键约束；上图为逻辑关系。

- Day 1–Day 2 已写入：用户→知识库、知识库→文档、文档→入库任务、文档→chunk。
- Day 3 检索**不新增表**：以 MySQL 的 `kb_document`（筛选 READY）+ `kb_chunk` 原始数据产生的 ES 索引 `kb_chunks` 为检索源，返回的 `chunkId` 是 ES 文档 `_id`（`documentId:chunkIndex`），不是 `kb_chunk.id`。
- Day 4 已写入：`kb_chat_session`、`kb_chat_message`，仍不写 `kb_retrieval_log`。
- 删除知识库只删除知识库行（要求没有未删除文档）；**不会级联删除会话/消息**。知识库删除后，旧会话的消息仍可被其所有者读取（`requireOwned` 不查知识库），但该知识库下不能再创建/列出会话或发起问答（`requireReadableForRetrieval` 返回 4040）。详见 §5。

## 3. 表结构

### 3.1 `kb_user`

用途：本地账号。Day 1 起有写入，Day 2–Day 4 无结构变化。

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

用途：知识库元数据。Day 1 起有写入；Day 3 起作为检索入口的权限来源；Day 4 起作为会话/问答入口的权限来源。Day 2–Day 4 无结构变化。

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

访问规则：
- 管理类接口（知识库/文档/chunk 等）：所有者可读写；`PUBLIC` 允许其他登录用户读；`PRIVATE` 对其他用户按不存在（4040）。
- 检索入口（Day 3）：所有者或 `PUBLIC` 的其他登录用户可检索；`PRIVATE` 非所有者返回 4030（不暴露检索结果）。
- 会话/问答入口（Day 4）：`requireReadableForRetrieval` 只决定能否在该知识库下创建/列出会话；**会话与消息只能由会话所有者读写**（`requireOwned`，非所有者 4030）。`PUBLIC` 知识库的非所有者不能读取或继续别人的会话。
- 删除知识库前统计 `status != DELETED` 的文档数，只有为 0 才允许删除（4090）；**不检查、不级联 `kb_chat_session` / `kb_chat_message`**。

### 3.3 `kb_document`

用途：上传文档的元信息和当前处理状态。Day 1 上传时写 `PENDING`；Day 2 由消费者推进状态；Day 3 检索通过 `selectReadyDocumentIds(kbId)` 只选取 `status='READY'` 的文档 ID 用于 ES 过滤；Day 4 问答复用同一 READY 过滤。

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
- `idx_doc_kb_status (kb_id, status)`：按知识库列文档、统计非删除文档；**Day 3 起 `selectReadyDocumentIds` 也用它筛选 READY 文档**；
- `idx_doc_kb_created (kb_id, created_at)`：文档列表排序/分页；
- `idx_doc_sha (file_sha256)`：未来内容去重/审计。

注意：`LocalFileStorage` 生成的 `storage_key` 就是 `{kbId}/{uuid}.{ext}` 相对 key，具体根目录由 `APP_STORAGE_DIR` 决定；它位于知识库子目录下，不是磁盘绝对路径。检索只选择 READY 文档；上传后仍是 `PENDING/PARSING/...`、`FAILED`、`DELETING/DELETED` 的文档不会进入检索候选，即使 ES 中残留其旧 chunk。

### 3.4 `kb_chunk`

用途：切块内容与检索元数据。**Day 1 只建表，Day 2 开始写入**（`ChunkStoreService.replaceChunks`）；Day 3 起检索通过 ES 使用切片内容与元数据，**MySQL `kb_chunk` 不直接参与检索查询**。

| 列 | 类型 | 空/默认 | 说明 |
|---|---|---|---|
| `id` | BIGINT | PK, AUTO_INCREMENT | chunk id；写入 ES source 的数值字段 `chunkId`（检索 API 的 `chunkId` 是 ES `_id` 字符串，不是此列） |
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

检索口径：ES 的 `_id = documentId:chunkIndex`，`content`/`sectionPath`/`pageNo`/`documentName` 等来自本表与 `kb_document`；`RetrievalHit.chunkId` 返回该 `_id` 字符串。引用里的 `chunkId` 与之一致，因此**不能把引用里的 `chunkId` 当作 `kb_chunk.id` 去查 MySQL**。

### 3.5 `kb_ingest_task`

用途：文档异步入库任务。Day 1 上传时插入 `PENDING` 任务；Day 2 由消费者、管理端 reindex 与恢复调度推进。V2 新增 `publish_attempts`。Day 3–Day 4 无结构/流程变化。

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

用途：对话会话。**Day 1 只建表；Day 4 起写入**（`ChatSessionService.create`），按用户+知识库列出并按最近活跃排序。

| 列 | 类型 | 空/默认 | 说明 |
|---|---|---|---|
| `id` | BIGINT | PK, AUTO_INCREMENT | 会话 id |
| `kb_id` | BIGINT | NOT NULL | 绑定知识库（逻辑引用；不保证知识库仍存在，见 §5） |
| `user_id` | BIGINT | NOT NULL | 会话所有者 |
| `title` | VARCHAR(255) | NULL | 会话标题。创建请求的 `title` 可空；trim 后为空时应用层写入默认 `新对话`，长度 >255 返回 4001。**当前没有自动按首条问题生成标题，也没有重命名 API** |
| `created_at` | DATETIME(6) | NOT NULL | 创建时间 |
| `updated_at` | DATETIME(6) | NOT NULL, ON UPDATE | 最后活跃时间；`ChatSessionMapper.touch` 在问答成功/拒答时更新（非流式与流式均如此），模型失败或 SSE 取消不更新 |

索引：`idx_session_user_kb (user_id, kb_id, updated_at)`，支撑按用户+知识库列出会话并按最近活跃排序。列表 SQL 实际按 `updated_at DESC, id DESC` 排序，`page` 从 1 开始、`size` 默认 20、最大 100。

访问与生命周期：
- 创建/列出会话：`requireReadableForRetrieval(kbId, userId)`；私有知识库非所有者 4030，不存在 4040。
- 读取消息/提问：`requireOwned(sessionId, userId)`；不存在 4040，非所有者 4030（即使知识库是 PUBLIC）。会话不校验绑定知识库是否仍存在。
- **没有删除会话、重命名、共享/迁移会话的接口**；删除知识库也不清理会话。

### 3.7 `kb_chat_message`

用途：会话中的消息、引用和模型用量。**Day 1 只建表；Day 4 起写入**（`ChatService`）。

| 列 | 类型 | 空/默认 | 说明 |
|---|---|---|---|
| `id` | BIGINT | PK, AUTO_INCREMENT | 消息 id |
| `session_id` | BIGINT | NOT NULL | 所属会话（逻辑引用） |
| `user_id` | BIGINT | NOT NULL | 发送者/会话用户 |
| `role` | VARCHAR(16) | NOT NULL | `ChatRole` 枚举名：`USER` / `ASSISTANT`（Day 4 起实际使用） |
| `content` | MEDIUMTEXT | NOT NULL | 消息正文：USER 为 trim 后的问题；ASSISTANT 为最终回答（含 `[n]` 引用标记）或拒答文案 |
| `citations` | JSON | NULL | 引用列表；USER 行为 **NULL**（API 返回 `[]`）；ASSISTANT 正常回答为 `[{refNo, chunkId, documentId, documentName, sectionPath, pageNo}]`，拒答为 `[]`；`score` 不写入。详见下方说明 |
| `prompt_tokens` | INT | NULL | 本次 LLM prompt token 数；USER 行 NULL；ASSISTANT 拒答为 `0`；正常回答取 Provider 返回的 usage |
| `completion_tokens` | INT | NULL | 生成 token 数；USER 行 NULL；ASSISTANT 拒答为 `0`；正常回答取 Provider 返回的 usage |
| `model` | VARCHAR(128) | NULL | USER 行 NULL；ASSISTANT 拒答 NULL；正常回答为实际解析到的模型名（默认 Mock 在未配置 `app.chat.model` 时为 `mock-chat`） |
| `latency_ms` | INT | NULL | USER 行 NULL；ASSISTANT 为 `ChatService` 本次处理耗时（毫秒），拒答也会记录 |
| `status` | VARCHAR(16) | NOT NULL, DEFAULT 'SUCCESS' | **当前实际只写入 `SUCCESS`**；没有 `FAILED`/`CANCELLED` 行，也没有状态迁移 |
| `created_at` | DATETIME(6) | NOT NULL | 创建时间（按 id 顺序即写入顺序） |

索引：`idx_message_session (session_id, id)`，按会话拉取历史。

引用 JSON 说明：
- `refNo`：命中结果在**本次检索**中的编号，从 1 开始，与回答里的 `[n]` 对应；
- `chunkId`：ES `_id`，即 `documentId:chunkIndex` 字符串；
- `documentId`、`documentName`、`sectionPath`、`pageNo`：来自本次命中的来源元数据（`sectionPath`/`pageNo` 可为 null）；
- 只保留回答中实际出现、且 `refNo` 存在于本次命中列表的引用，按首次出现顺序去重；不存在/无法解析的 `[n]` 被忽略（`CitationParser`）。没有引用标记的正常回答可以存 `[]`。
- 拒答（无足够证据）不调用模型，`content` 为 `app.chat.refusal-text`（默认 `知识库中没有足够依据`），`citations=[]`、`model=null`、usage `0/0`。

写入时序与失败边界（Day 4 实际行为）：
- 非流式与流式都是**先插入 USER**（`status=SUCCESS`，其余可空列不写）→ 再检索/调用模型 → 成功或拒答时插入 ASSISTANT → `touch` 会话。`ChatService` 没有跨消息事务，USER 插入后即持久化。
- 模型调用失败：USER 已存在，**不写 ASSISTANT、不 touch 会话**；非流式返回 6003，流式发 `error` 事件。检索失败（6003/6004）发生在 USER 写入之后，同样只留下 USER。
- SSE 客户端断开/取消：不写 ASSISTANT、不发 `error`、不 touch 会话；USER 可能保留。当前没有 `CANCELLED` 行。
- 若 ASSISTANT 插入失败，USER 仍已存在；没有回滚/补偿逻辑。
- 多轮：问答时读取最近历史的 `history-rounds*2+4` 条成功消息，按 `USER/ASSISTANT` 成对、最多 `history-rounds=3` 轮且总 token ≤ `history-max-tokens=800` 拼入 Prompt；完整历史仍全部保存在表里。历史窗口裁剪只影响 Prompt，不影响持久化。
- 当前**没有**：消息幂等键、同一会话并发提问控制、失败/取消状态持久化、会话标题自动生成、会话/消息删除、流式断点续传、历史摘要。

### 3.8 `kb_retrieval_log`

用途：检索调用日志，支撑评测、排障和延迟分析。**Day 1 只建表，Day 3 检索实现后仍未写入，Day 4 问答也未写入，Day 5 评测仍未启用。** 当前检索的 `query`、`mode`、`latencyMs`、命中数只出现在接口响应和应用日志/评测结果文件中，不落库。

| 列 | 类型 | 空/默认 | 说明 |
|---|---|---|---|
| `id` | BIGINT | PK, AUTO_INCREMENT | 日志 id |
| `trace_id` | VARCHAR(64) | NULL | 检索请求 traceId；Day 2 已把 HTTP traceId 传到入库消费者，但检索日志未使用 |
| `kb_id` | BIGINT | NOT NULL | 检索的知识库 |
| `user_id` | BIGINT | NOT NULL | 发起用户 |
| `session_id` | BIGINT | NULL | 若在对话中使用，则为会话 id；当前 `retrieveForChat` 不接收 sessionId，启用前需补传 |
| `query_text` | TEXT | NOT NULL | 查询文本（当前实现未写入；若启用，应明确记录原始 query 还是改写后 query） |
| `mode` | VARCHAR(20) | NOT NULL | `VECTOR` / `HYBRID`（Day 3 已支持这两种；未来其他） |
| `rerank` | TINYINT(1) | NOT NULL, DEFAULT 0 | 是否实际启用重排 |
| `top_k` | INT | NOT NULL | 请求的 topK |
| `latency_ms` | INT | NULL | 检索耗时 |
| `hit_count` | INT | NOT NULL, DEFAULT 0 | 命中数 |
| `created_at` | DATETIME(6) | NOT NULL | 创建时间 |

索引：`idx_retrieval_kb_created (kb_id, created_at)`，按知识库+时间范围查日志。

注意：
- 当前 `SELECT COUNT(*) FROM kb_retrieval_log` 应为 0（没有写入路径；测试与验收也不会写它）。
- 没有日志意味着：无法从数据库还原历史检索 query/耗时/命中数。2026-12-30 的 cjk→IK A/B 评测由 `scripts/eval_analyzer.py` 直接采集 API/ES 结果完成，不依赖该表；线上效果分析与长期回归仍应补写日志或评测记录。

## 4. 状态枚举与运行取值（Day 2–Day 5 实际使用）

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
- 重索引只允许 `READY` 或 `FAILED`；删除允许 `PENDING/READY/FAILED`；
- **Day 3 起检索只选 `READY`**：`selectReadyDocumentIds(kbId)` 只返回 `status='READY'` 的文档 id；其余状态即使 ES 有残留 chunk 也不会被检索返回。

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
- `claim` 成功：`status=PROCESSING, attempt=attempt+1, started_at=now`；重复/非 PENDING/attempt 超限返回 0；
- 失败处理：只有 `PENDING/PROCESSING` 可被置 `FAILED`；
- 卡住回收：`PROCESSING` 且超时，`attempt<max_attempts` 则重置回 `PENDING`（未完成的尝试保留）；否则 FAILED；
- 重新发布：调度使用 `publish_attempts`，达到 `max_attempts` 后置 FAILED。

### 4.3 对话与检索相关取值

- `ChatRole`（`chat/enums/ChatRole.java`）：`USER`、`ASSISTANT`，以枚举名写入 `kb_chat_message.role`。
- 消息 `status`：当前没有独立枚举/状态机，`ChatService` 直接写入字符串 `SUCCESS`；不写 `FAILED`/`CANCELLED`。
- `RetrievalMode`（`retrieval/enums/RetrievalMode.java`）：`VECTOR`、`HYBRID`；请求不传时默认 `HYBRID`；对话内部固定使用 `HYBRID`。
- RRF（`RrfFusion`）：应用层融合，`score = Σ 1/(k + rank)`，`rank` 从 1 开始，同一 `_id` 跨两路合并分数；`k = app.retrieval.rrf-k = 60`；候选上限 `candidateSize = max(topK, candidate-size)`（默认 `max(topK, 20)`）。
- `topK`：检索 API 与问答请求都可选；默认 `default-top-k=5`，必须在 `1..max-top-k`（默认 20）内，否则 4001；`candidateSize` 不足时按 `max(topK, 20)` 取。
- 检索证据门槛（`grounded`）：`VECTOR` 要求最高向量分 `>= min-vector-score`（0.75）；`HYBRID` 要求 BM25 命中非空**或**最高向量分 `>= 0.75`。该门槛只用于 (a) 对话是否有证据、是否拒答；(b) 对话场景是否执行 Rerank。**公开检索 API 不会因低于 0.75 而过滤命中**（见 §5）。
- Rerank：`app.rerank.enabled=false` 时，请求显式 `rerank=true` 返回 6003“Rerank 服务未启用”；开启时对候选调用 HTTP `/rerank`，失败/空结果返回 6003；对话只在 `grounded=true` 时 Rerank。Day 5 已用真实 SiliconFlow `BAAI/bge-reranker-v2-m3` 做检索侧对比，但带答案评测、故障/超时与成本未验证，最终配置关闭。
- 对话默认值：`app.chat.provider=mock`；`history-rounds=3`；`history-max-tokens=800`；`refusal-text=知识库中没有足够依据`；问题 trim 后非空且 ≤2000 字符，否则 4001；会话 `title` trim 后为空默认 `新对话`，>255 返回 4001。
- 2026-12-30 本机 `.env` 实测使用 `EMBEDDING_PROVIDER=openai`（SiliconFlow BAAI/bge-m3，1024 维）和 `LLM_PROVIDER=openai`（DeepSeek `deepseek-flash`）；Mock 仍是代码默认值。`min-vector-score=0.75` 尚未在真实向量上校准。

## 5. 一致性与边界（Day 1–Day 5）

已经保证的：

1. **上传事务**：`kb_document` 与 `kb_ingest_task` 在同一数据库事务中插入；`afterCommit` 后才发送 RabbitMQ 消息。上传失败会回滚并删除已保存文件（本机文件系统场景）。
2. **任务认领幂等**：`claim` 条件更新使同一任务只有一个消费者从 PENDING 进入 PROCESSING；重复消息 claim=0 直接跳过。相关日志：`IngestMessageConsumer` 重复消息直接返回。
3. **chunk 幂等**：同一文档的 chunk 行按 `(document_id, chunk_index)` 唯一，并在更换任务/重索引时先删除旧行再写入；ES 文档 `_id=documentId:chunkIndex`，写入前按 documentId 删除旧数据，重复索引不会产生重复文档。
4. **恢复补偿**：`publish_attempts` 限制由恢复调度重发次数；`PROCESSING` 超时后回收；消费者异常/处理失败转 FAILED；不会无限重试。
5. **状态并发安全**：文档/任务状态都用带条件的 UPDATE（CAS）推进，不依赖读-改-写；SQL 行数为 0 视为状态变化/越权。
6. **权限在 Service 层**：不信任客户端传入 owner/status/role。管理类接口：私有 KB 非所有者按不存在（4040），公开 KB 非所有者写操作 4030；检索/会话入口：私有 KB 非所有者 4030；会话/消息仅所有者可读写（非所有者 4030）。
7. **逻辑删除清理范围**：删除接口在数据库事务内标记 DELETING、删除 chunk、删除任务、标记 DELETED，提交后删除文件；ES 删除实际发生在数据库事务提交前，失败会抛 6002 回滚数据库事务。
8. **traceId**：HTTP traceId 随 `IngestMessage` 传给消费者，消费者设置 MDC；恢复调度使用 `recovery-{taskId}`。检索日志未落库，traceId 目前未与检索记录关联。
9. **检索只读 READY + 知识库过滤下推**：`selectReadyDocumentIds(kbId)` 给出 READY id 集合；BM25 与 kNN 查询都带 `kbId` term + `documentId` terms 过滤，未 READY 文档的 ES 残留不会被返回。没有 READY 文档时直接返回空结果，不生成 query 向量。
10. **引用有效性**：ASSISTANT 的 `citations` 只包含回答中实际出现且存在于本次命中列表的 `[n]`；不存在的编号被忽略；`refNo` 从 1 开始对应本次命中；拒答固定 `[]`；`chunkId` 与 ES `_id` 一致。
11. **对话写入顺序**：USER 先写；只有成功或拒答才写 ASSISTANT；模型/检索失败、SSE 取消不写 ASSISTANT，不写 `FAILED`/`CANCELLED`。USER 与 ASSISTANT 是独立 insert，没有跨消息事务。
12. **会话活跃时间**：成功/拒答时 `touch` 更新 `updated_at`；列表按 `updated_at DESC, id DESC`；失败/取消不 touch。
13. **对话只有成功/拒答两种落库形态**：ASSISTANT 的 `status` 恒为 `SUCCESS`；拒答的 `model=null`、usage `0/0`、`citations=[]`；正常回答的 usage/model/延迟来自实际调用结果。
14. **历史只影响 Prompt**：多轮历史按完整 USER/ASSISTANT 对、最多 3 轮、≤800 token 拼入 Prompt；数据库保留全部消息，消息列表不受历史窗口影响。

没有保证 / 已知边界：

- **没有 Outbox/本地消息表**：上传事务提交后发送消息，若发送 `confirm` 超时/失败，文档与任务保持 PENDING，依赖恢复调度在 60 秒后重发；RabbitMQ 消息与 MySQL 不是严格原子。
- **非 exactly-once**：队列至少一次 + 消费幂等；极端情况下的重复消息由 claim 跳过。
- **文件与数据库不是单一事务**：进程在写文件后、提交前崩溃可能留下孤儿文件；删除文档时文件删除在数据库提交后，进程崩溃/磁盘失败也可能残留文件。
- **ES 与 MySQL 非事务**：索引写入/删除是独立调用；失败时文档可进入 FAILED，或删除接口返回 6002 并回滚数据库；ES 已发生的写入/删除无法回滚，可能留下旧文档/已删文档残留，需要后续对账/补偿。ES 里的失败清理失败仅记日志。
- **检索读的是 ES，不是 MySQL `kb_chunk`**：MySQL 是 READY 状态与元数据来源，ES 是检索索引。ES 不可用或查询失败时检索返回 6004（`RETRIEVAL_ERROR`），不会回退扫 MySQL；嵌入查询向量失败返回 6003；`Rerank` 失败/未启用返回 6003。没有索引别名、重建或双写对账。
- **ES 残留与旧版本**：虽然查询按 READY 过滤，但同一 READY 文档的旧 chunk 依赖“先删后写”清理；没有版本号/别名/快照，异常中断后可能残留旧 chunk，需后续对账。ES 索引 mapping 变更当前需要手工重建（代码只在索引不存在时创建）。
- **`kb_retrieval_log` 未写入**：检索 query/mode/latency/hitCount 不落库；无法做基于数据库的检索审计、召回统计或评测；`rerank` 列也无实际数据。公开检索与对话内检索都未写日志。
- **Rerank 只完成检索侧对比**：接口/客户端/配置已实现，但默认关闭；Day 5 用真实 SiliconFlow `BAAI/bge-reranker-v2-m3` 对比显示 Hit@5 0.833333→0.904762、平均延迟 280.62→580.02ms。未做带答案评测、成本评估、失败/超时故障注入，也没有权重/阈值调参；`min-vector-score=0.75` 只是证据门槛，不是调优后的召回阈值。
- **LLM 默认 Mock，但真实服务已完成验证与 Day 5 评测**：`app.chat.provider=mock` 时回答为固定模板（含证据时固定引用 `[1]`），只用于本地验收与单测；2026-12-30 已在 DeepSeek `deepseek-flash` 和 SiliconFlow `BAAI/bge-m3` 上完成真实接口冒烟、Day 2–4 验收回归与固定 60 题 Day 5 评测（`.env` 显式切 `openai`）。Day 5 评测发现 `deepseek-flash` 默认思考模式在 `LLM_MAX_TOKENS=1024` 时可能无 content，评测环境用 4096/timeout 120s 后取得 0 chat error；应用默认仍未改 1024。评测没有人工语义标注、多次重复或成本统计；Mock 向量不代表真实语义召回质量，真实模型结果也不等同于生产评估。
- **无证据拒答的端到端验证使用空知识库**：Day 4 验收（含 2026-12-30 真实模型回归）主要在空知识库上验证拒答；低分/无 BM25 的阈值分支由单测覆盖，不是真实模型效果验证。
- **对话失败/取消不落库**：模型/检索失败只保留 USER，不写 ASSISTANT，不写 `FAILED`/`CANCELLED`；SSE 断开也不写 assistant、不发 error。没有失败消息查询、重试或补偿；消息没有幂等键；同一会话并发提问没有串行化/锁；ASSISTANT 保存失败不会回滚 USER。
- **会话/消息生命周期不完整**：没有会话重命名、删除、自动标题、共享/迁移、消息删除；删除知识库不级联清理会话/消息（可能留下孤儿会话，所有者的旧消息仍可读，但知识库入口 4040）。没有按用户/知识库清理测试数据或归档的任务。
- **知识库删除仍只检查未删除文档**：删除后可能残留会话/消息、`kb_retrieval_log`（目前为空）、旧 ES 数据（ES 按文档删除在文档删除时处理；知识库删除本身不扫 ES；由于删除 KB 前必须先删光文档，正常路径下 ES 已清）。
- **历史窗口固定**：只拼最近 3 轮/800 token，不做摘要、滑窗重写或长期记忆；`history-rounds=0` 可关闭历史。对话内 Rerank 只在 `grounded` 时执行，不改变“无证据拒答”的判定来源。
- **没有防重复上传**：`file_sha256` 非唯一；同一文件可上传多次（会产生不同 storage key/文档）。
- **没有分区/归档/清理任务**：任务、逻辑删除文档、会话、消息会持续增长；测试数据也没有清理脚本。
- **无物理外键**：不支持数据库级级联删除，跨表一致性靠服务层与验收；`kb_chat_session.kb_id`、`kb_chat_message.session_id` 都可能悬空。
- 没有把 Redis 用于业务（虽然 Compose 启动了 Redis）；没有限流、缓存、Prometheus 指标；CI 工作流已实跑通过（GitHub Actions run 52763375978），但只覆盖 Mock provider 与容器化集成，测试集成使用 cjk 分析器。
- 没有任务进度查询 API、DLQ 重放控制台、自动对账。

## 6. 与 Elasticsearch 的关系（Day 2 索引写入 + Day 3 检索）

MySQL 仍是元数据、权限、READY 状态与“最终文档内容”的源；ES 保存 chunk 的检索索引（内容 + 向量 + 过滤字段）。Day 3 的检索查询只读 ES，并与 MySQL 的 READY 文档 ID 集合组合。

### 6.1 索引、写入与删除

- 索引：`kb_chunks`（可通过 `ES_INDEX` 覆盖），首次写入时按需创建；启动时 `EsIndexInitializer` 也会调用 `ensureIndex()`。
- 初始化：`EsIndexInitializer` 在应用启动时确保索引存在；ES 暂不可用**不阻塞启动**，仅记录 warn；`indexChunks` 每次写入前再次 `ensureIndex()`（双重检查 + synchronized，幂等创建）。**检索查询本身不创建索引**。
- mapping（`dynamic=false`）：
  - `chunkId` long（MySQL `kb_chunk.id`）、`kbId` long、`documentId` long、`chunkIndex` integer；
  - `documentName` text（分词器 IK：`ik_max_word` 索引 / `ik_smart` 检索）；
  - `content` text（分词器 IK：`ik_max_word` 索引 / `ik_smart` 检索）；
  - `contentEmbedding` dense_vector（dims = `EMBEDDING_DIM` 默认 1024，index=true，similarity=cosine）；
  - `sectionPath` keyword、`pageNo` integer、`tokenCount` integer；
- `_id`：`documentId:chunkIndex`；`indexChunks` 使用 bulk API（`refresh=true`）并以 **UTF-8 字节**发送请求体；`errors=true` 时记录前 3 条 `_id/type/reason` 并抛 `DOCUMENT_PROCESS_FAILED`；写入前由 `IngestProcessor` 按 documentId 删除旧数据（先删后写）。
- `deleteByDocument`：按 `documentId` term 查询执行 `_delete_by_query?refresh=true&conflicts=proceed`；索引不存在时直接返回（无需删除）。
- 索引不存在时检索的结果：启动初始化失败且无任何入库写入的情况下，查询 ES 会失败并返回 6004；但由于检索只对 READY 文档执行，而 READY 文档必然走过 `indexChunks`，正常路径下索引已存在。

### 6.2 检索查询（Day 3 实现）

入口：`POST /api/v1/knowledge-bases/{kbId}/retrieval`，请求体 `{query, topK?, mode?, rerank?}`；对话内部 `retrieveForChat(kbId, userId, question, topK)` 固定 `mode=HYBRID`、`rerank=null`（沿用配置）。

流程（`RetrievalService`）：

1. 校验：`query` trim 后非空且 ≤2000 字符（否则 4001）；`topK` 默认 5、范围 `1..max-top-k`（默认 20，越界 4001）；`mode` 默认 `HYBRID`；若请求显式 `rerank=true` 而 `app.rerank.enabled=false`，返回 6003。
2. 权限：`requireReadableForRetrieval(kbId, userId)`（所有者或 PUBLIC 可读；PRIVATE 非所有者 4030；不存在 4040）。
3. 读取 READY id：`selectReadyDocumentIds(kbId)`；为空直接返回空 `hits`、`latencyMs`，不生成 query 向量，`grounded=false`。
4. 生成 query 向量（`EmbeddingService.embedAll(List.of(query))`）；嵌入失败 6003。
5. 召回（`candidateSize = max(topK, candidate-size)`，默认 20）：
   - `VECTOR`：kNN，字段 `contentEmbedding`，`k=candidateSize`，`num_candidates=min(10000, max(100, candidateSize*5))`（candidateSize=20 时为 100）；按 score 降序作为候选，不按 `min-vector-score` 过滤命中；
   - `HYBRID`：BM25（`match` 仅作用于 `content`，IK Analyzer `ik_max_word` 索引 / `ik_smart` 检索；2026-12-30 前为 cjk 基线）+ kNN；两路各自取 `candidateSize`；应用层 RRF 融合（`1/(60+rank)` 累加，同一 `_id` 合并，取前 `candidateSize`）。
   - 两路查询都在 ES 侧用 `bool.filter` 下推：`term kbId` + `terms documentId`（READY id 集合），并只取 `_source` 中 `chunkId/kbId/documentId/chunkIndex/documentName/content/sectionPath/pageNo/tokenCount`。
6. 证据判定：`topVectorScore` 为 kNN 命中的最高分；`grounded = !candidates.isEmpty() && (VECTOR ? topVectorScore >= 0.75 : !bm25Hits.isEmpty() || topVectorScore >= 0.75)`。
7. Rerank（可选）：`rerank && !candidates.isEmpty() && (!forChat || grounded)` 时调用 `RerankClient`（HTTP `POST /rerank`，发送 `model/query/documents/top_n`）；结果按分数降序、按返回 index 回填原命中，非法/重复 index 跳过；失败/空结果返回 6003。公开检索在 `rerank=true` 且服务开启、候选非空时，即使 `grounded=false` 也会执行 Rerank；对话只在 `grounded=true` 时执行。
8. 组装：取前 `min(topK, candidates.size())` 条；`refNo = i+1`；`chunkId = documentId:chunkIndex`（ES `_id`）；响应字段为 `query`（trim 后）、`mode`、`latencyMs`、`hits`（`refNo, chunkId, documentId, documentName, chunkIndex, sectionPath, pageNo, content, score`）。

边界：
- 公开检索接口的 `hits` **不做 `min-vector-score` 过滤**；`grounded` 只供对话拒答与对话 Rerank 使用，检索响应本身没有 `grounded` 字段。
- `min-vector-score=0.75` 只在 `grounded` 判定里用；默认 Mock 嵌入下该阈值没有“语义相关性”含义，2026-12-30 使用真实 BGE-M3 后也仍未做阈值校准/系统评测。
- 没有检索日志落库（§3.8）、没有检索结果缓存、没有查询改写、没有高亮、没有多索引/别名/重建、没有学习排序或权重调参（RRF 只用固定 `rrf-k=60`）。
- 检索失败：ES 查询错误/连接失败/响应解析失败 → 6004（`RETRIEVAL_ERROR`）；查询向量生成/Rerank 失败 → 6003（`MODEL_PROVIDER_ERROR`）。对话中这些错误发生在 USER 已写入之后，只保留 USER。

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

-- 查看某知识库的 READY 文档（与检索的 READY 过滤一致；idx_doc_kb_status）
SELECT id, file_name, chunk_count, indexed_at
FROM kb_document
WHERE kb_id = ? AND status = 'READY'
ORDER BY id;

-- 查看某知识库的会话（按最近活跃；idx_session_user_kb）
SELECT id, kb_id, user_id, title, created_at, updated_at
FROM kb_chat_session
WHERE kb_id = ? AND user_id = ?
ORDER BY updated_at DESC, id DESC
LIMIT 20;

-- 查看某会话的消息、引用与用量（按写入顺序；idx_message_session）
SELECT id, role, content, citations, prompt_tokens, completion_tokens,
       model, latency_ms, status, created_at
FROM kb_chat_message
WHERE session_id = ?
ORDER BY id ASC
LIMIT 50;

-- 核对消息状态分布：当前应只有 SUCCESS
SELECT status, COUNT(*) AS messages FROM kb_chat_message GROUP BY status;

-- 核对检索日志仍未写入：当前正常情况下应为 0 行
SELECT COUNT(*) AS retrieval_logs FROM kb_retrieval_log;
```

说明：测试/验收会留下用户、知识库、文档、任务、chunk、会话与消息数据，当前没有清理脚本；`kb_retrieval_log` 当前无写入路径，正常情况下为 0 行。会话/消息可能因知识库删除而成为孤儿，可用 `LEFT JOIN kb_knowledge_base` 排查（`kb_chat_session.kb_id` 无外键）。

## 8. 后续迁移规划（尚未实现）

- **V3 尚未创建**：Day 3 检索、Day 4 对话与 Day 5 评测/集成测试都复用既有表，没有新增列或索引；后续变更必须追加 `V3__*.sql`，不修改 V1/V2。
- **启用 `kb_retrieval_log`**（后续评测/排障）：表已存在，但需要补写入路径；当前 `retrieveForChat` 不接收 `sessionId`，需补传才能填会话维度；还需明确失败是否旁路（建议不影响检索本身）、`query_text` 记原始还是改写后、`rerank` 记请求值还是实际执行值、以及日志保留/归档策略。若要按 `session_id`/`trace_id` 查询，可再补索引。Day 5 评测没有启用该表，评测记录保存在结果 JSON 中。
- **对话失败/取消状态**：若未来要落 `FAILED`/`CANCELLED` 或部分回答，需要明确：USER 与 ASSISTANT 是否同事务、取消时是否保存已生成片段、失败重试/幂等键、状态机与清理策略。当前只有 `SUCCESS`，且失败只留 USER。
- **会话与消息生命周期**：删除知识库时是否级联删除/归档会话与消息；重命名/删除会话；会话标题自动生成；消息删除/内容审核；这些都会引出新的迁移或至少服务层清理任务。
- **索引补强**：`PROCESSING` 卡住扫描目前没有 `(status, started_at)` 索引；数据量增大后可加。按 `kb_id` 列表/检索已有 `(kb_id, status)` 可用。
- **文档去重**：若需按内容去重，可考虑 `(kb_id, file_sha256)` 唯一约束，但需先明确“同内容多文档”的业务规则。
- **ES 索引治理**：mapping/别名/重建策略需要正式化（当前只有“索引不存在时创建”，没有 alias/版本化/回滚）；`cjk`→IK 已手工切换并重建索引，后续修改分词或向量维度仍需重建。
- **数据清理**：孤儿文件、历史 FAILED 任务、逻辑删除文档、测试会话/消息、检索日志（启用后）的归档/清理尚未实现。
- **Redis**：目前未被业务使用；后续如用于会话缓存/限流，需要单独评估一致性与失效策略。

## 9. 相关文档

- [架构说明](architecture.md)：模块、流程与设计取舍
- [API 文档](api.md)：字段在接口中的呈现、重索引/删除行为与校验
- [评测报告](evaluation-report.md)：真实模型验证与 cjk→IK 分词器 A/B 的方法、数据与限制
- [Day 5 评测报告](day5-report.md)：固定 60 题检索/回答评测、真实 Rerank 检索对比、集成测试与 CI
- [简历项目素材](resume-project.md)：Day 1–Day 5 可写/不可写边界与面试素材
- [Day 1 验收报告](day1-report.md)：Day 1 数据库验收证据与历史说明
- [Day 2 验收报告](day2-report.md)：Day 2 入库、恢复与查询验收证据
- 自动验收脚本：[day3-acceptance-test.py](../scripts/day3-acceptance-test.py)、[day4-acceptance-test.py](../scripts/day4-acceptance-test.py)、[eval_analyzer.py](../scripts/eval_analyzer.py)、[eval_rag.py](../scripts/eval_rag.py)
