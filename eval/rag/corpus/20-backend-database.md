# Backend: database, SQL, indexes

## 4. 数据库、SQL 与索引

### 4.1 当前的表和访问

`V1__init.sql` 建 8 张表：用户、知识库、文档、chunk、入库任务、会话、消息、检索日志；`V2__ingest_publish_attempts.sql` 只给任务表增加 `publish_attempts`；**Day 3/4 没有新增迁移**（会话/消息/检索日志表在 V1 里已经建好，Day 4 只是开始使用）。到 Day 4 结束实际读写 7 张：

- `kb_user`：注册 INSERT、登录/过滤器 SELECT、`kb_knowledge_base.owner_id` 的逻辑关联；
- `kb_knowledge_base`：CRUD、按 owner/visibility 过滤；
- `kb_document`：上传 INSERT、列表/详情 SELECT、`documentCount` 统计、状态更新（PARSING/CHUNKING/EMBEDDING/INDEXING/READY/FAILED/DELETING/DELETED）、重索引重置；Day 3 检索用 `selectReadyDocumentIds(kbId)` 取 READY 文档 id 集合作为 ES 过滤条件，Day 4 对话复用同一检索；
- `kb_ingest_task`：上传/重索引 INSERT、claim/markSuccess/markFailed/resetStaleProcessing/failPending/incrementPublishAttempts、按文档删除；
- `kb_chunk`：`replaceChunks` 删旧插新、`deleteByDocument`、chunks 分页查询；
- `kb_chat_session`：创建会话 INSERT、按知识库/用户分页 SELECT、归属检查 `selectById`/`selectByIdAndUser`、`touch` 更新 `updated_at`；
- `kb_chat_message`：提问时 INSERT USER、成功后 INSERT ASSISTANT、消息分页 `selectPageBySessionId`、历史查询 `selectRecentSuccessful`（只取 `status='SUCCESS'`）、`countBySessionId`。

`kb_retrieval_log` 仍然为空——Day 3 检索没有写检索日志（`trace_id/query_text/mode/rerank/top_k/latency_ms/hit_count` 这些列都还是预留），Day 5 评测若要复用要先设计脱敏与写入。ES 的 `kb_chunks` 是搜索引擎里的索引，不是 MySQL 表，两者靠 `documentId`、`chunkIndex` 等字段关联。

会话/消息表同样没有物理外键：`kb_chat_session` 通过 `kb_id`/`user_id` 逻辑关联，`kb_chat_message` 通过 `session_id` 关联；消息没有删除接口，`kb_chat_message.role` 存 `USER`/`ASSISTANT`，`status` 默认 `SUCCESS`。**实现上当前只写 `status='SUCCESS'`**，没有落库 FAILED/CANCELLED 消息；`citations` 是 JSON 列，存 `ChatCitation` 列表。由于没有外键，删除知识库前必须自己检查未删除文档；删除会话/消息的级联也不存在。

业务表没有物理外键；关联靠 `id`（应用自增）+ 索引 + 事务保证。没有外键简化了删除/迁移与测试，但**孤儿数据风险由应用承担**。例如删除知识库前必须检查是否存在未删除文档，正因为数据库不会替我们级联拒绝；没有 `deleted` 布尔位，文档状态枚举中的 `DELETED` 就是软删除语义（Day 2 已提供文档删除 API）。

### 4.2 索引

- 主键 `id BIGINT AUTO_INCREMENT`：InnoDB 聚簇索引，行数据与主键放一起。
- 唯一索引：`kb_user.username`；`kb_chunk(document_id, chunk_index)` 在 Day 2 真正用上，为"删旧插新 + 唯一约束"的幂等提供基础；`kb_ingest_task.document_id` 只有普通联合索引，**没有唯一约束**，因为重索引/恢复会为同一文档产生多条任务。
- 普通/联合索引：列表按 `owner_id`、`visibility`；文档按 `(kb_id, status)`、`(kb_id, created_at)` 等；任务表有 `(document_id, status)` 与 `(status, updated_at)`，后者支撑恢复调度按状态 + 更新时间扫描 PENDING。恢复调度的卡住判定还看 `started_at`，`started_at` 没有单独索引；当前数据量小可接受，数据量变大时可再评估（属于可讨论的优化点）。
- Day 3/4 使用的索引：`kb_document(kb_id, status)` 支撑 `selectReadyDocumentIds`（`WHERE kb_id=? AND status='READY'`）；`kb_chat_session(user_id, kb_id, updated_at)` 支撑"某用户在知识库下的会话列表 + 最近活跃排序"，`kb_chat_session(user_id, kb_id)` 也用于计数；`kb_chat_message(session_id, id)` 支撑按会话取消息/历史。`selectRecentSuccessful` 还带 `status='SUCCESS'` 条件；当前消息量小，没有为它单独建 `(session_id, status, id)` 索引，数据量大时值得评估。`kb_retrieval_log` 的 `(kb_id, created_at)` 索引目前没有查询使用（表未写入）。
- 最左前缀：联合索引 `(kb_id, created_at)` 能支持 `WHERE kb_id=? ORDER BY created_at`，但不能只凭 `created_at` 高效查。设计索引时按真实查询模式，不要每列都建索引（写放大、空间、优化器负担）。`kb_chat_message` 按 `session_id` 查询再按 `id` 排序，`(session_id, id)` 正好覆盖。
- 唯一索引在并发下提供**最终裁判**：`AuthService` 预查用户名后还要 catch `DuplicateKeyException`；`kb_chunk` 唯一键为重复入库/重索引时的数据正确性兜底。对话的会话/消息表没有业务唯一键，依赖归属校验与自增 id；没有"同一问题只允许一次"的约束。

### 4.3 SQL 注入与 MyBatis-Plus

- MyBatis 的 `#{}` 是预编译参数（PreparedStatement），`${}` 是字符串拼接，有 SQL 注入风险，禁止把用户输入直接拼到 `${}`。
- MyBatis-Plus 的 `LambdaQueryWrapper` / `LambdaUpdateWrapper` 用方法引用生成列名，减少手写列名错误；但动态条件自己拼时要小心 OR/AND 括号。
- 本项目知识库更新用 LambdaUpdateWrapper 只 set 白名单字段；不把整个读出来的实体 `updateById` 写回，避免把旧字段覆盖掉（上一个项目的库存丢失更新教训）。
- Day 2 的状态迁移/CAS 写在 Mapper 的 `@Update` SQL 里（`WHERE status=...` + `SET`），条件与修改在同一语句内；这些 SQL 是状态机正确性的核心，读代码时要和 6.4 的表格对照。

### 4.4 事务 ACID、隔离级别与 MVCC

- 原子性/一致性/隔离性/持久性；InnoDB 行锁与 MVCC 让读写可以并发。
- 脏读/不可重复读/幻读：MySQL 默认 REPEATABLE READ，普通 SELECT 使用一致性快照；`SELECT ... FOR UPDATE` 或 UPDATE/DELETE 走当前读/锁。
- 唯一索引冲突会在 INSERT 时立即报错，这是并发安全的关键机制（不要只依赖先查后插）。
- **CAS 与行锁**：`UPDATE ... WHERE status='PENDING'` 是当前读，会对命中行加锁；数据库保证同一行只有一个事务能把它从 PENDING 改成 PROCESSING。CAS 不是"无锁"，而是把锁的持有时间压到一条语句内，避免应用层"先查再改"的长窗口。恢复调度、消费者、reindex 都依赖这层原子性。
- **不要照搬面试八股**：本项目没有高并发写入场景，重点是知道"状态条件更新/唯一索引/事务共同防止重复和状态回退"，而不是声称使用了分布式锁/Seata。

### 4.5 Flyway

- 数据库结构用版本化 SQL 迁移（`src/main/resources/db/migration/V1__init.sql`、`V2__ingest_publish_attempts.sql`），应用启动时自动执行；**Day 3/4 没有新增 V3**——会话/消息/检索日志表在 V1 已建，Day 4 只写会话/消息，检索日志仍未写；
- `flyway_schema_history` 表记录已经执行过的版本；**已应用的迁移文件不要直接修改**，改表结构要新增 `V3__xxx.sql`；
- 相比 Hibernate `ddl-auto=update`，Flyway 可审计、可复现，不会因为实体类改动悄悄改表；
- Day 2 的 `V2__ingest_publish_attempts.sql` 只有一条 `ALTER TABLE kb_ingest_task ADD COLUMN publish_attempts INT NOT NULL DEFAULT 0 AFTER max_attempts;`；`attempt`/`max_attempts` 在 V1 已有，不要混淆；
- Day 1 启动时出现了 `Integer display width is deprecated` 警告（MySQL 8 对 `INT(11)` 这类显示宽度弃用）；它只是 SQL 方言警告，不影响迁移结果。后续建表可以去掉数字长度，减少警告。

### 4.6 时间与时区

- 数据库用 `DATETIME(6)`（微秒精度），Java 使用 `LocalDateTime` 作为实体字段；`application.yml` 设置 Jackson/全局时区为 `Asia/Shanghai`。
- 对外的 `createdAt/updatedAt` 用 `OffsetDateTime` 返回（带 `+08:00`）；`TimeUtils` 完成 LocalDateTime ↔ OffsetDateTime 的转换。
- Day 2 的任务/文档时间字段：`started_at`、`finished_at`、`indexed_at` 与 `updated_at`；恢复调度用 `TimeUtils.now()` 与这些字段比较判断 60s/600s 超时。时间字段以数据库写入为准，不在应用里缓存。
- Day 4 的会话/消息时间字段：`kb_chat_session.created_at/updated_at`、`kb_chat_message.created_at`；`latency_ms` 是问答耗时（毫秒，非时间戳），`touch` 在每轮提问/回答后刷新会话 `updated_at`，会话列表按它倒序。`ChatSessionVO`/`ChatMessageVO` 对外用 `OffsetDateTime`（`+08:00`），历史消息排序用自增 `id` 而不是 `created_at`（同一毫秒内也能稳定排序）。
- 时区是后端常见事故来源：不要在数据库存字符串时间，不要让服务端/数据库/客户端默认时区不一致；跨时区系统优先存 UTC。
