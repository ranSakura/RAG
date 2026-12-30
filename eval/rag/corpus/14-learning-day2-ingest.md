# Learning guide: Day 2 ingest

## 6. Day 2 异步入库链路（已实现）

这一节是 Day 2 的主体：一条文档从上传到 `READY` 的完整路径、每个组件负责什么、失败/恢复/重试/重索引/删除怎么走、以及面试会被追问的边界。

### 6.1 从上传到 READY 的端到端调用链

```text
① 上传（同步，HTTP 线程）
POST /api/v1/knowledge-bases/{kbId}/documents
  → DocumentController.upload
  → DocumentService.upload（@Transactional）
       requireOwned(kbId, userId)
       校验空、20MB、文件名、扩展名（pdf/docx/md/txt）
       LocalFileStorage.store() → storageKey + SHA-256
       INSERT kb_document（PENDING, chunk_count=0, retry_count=0）
       INSERT kb_ingest_task（PENDING, attempt=0, max_attempts=3, publish_attempts=0）
       注册 afterCommit 回调：IngestTaskDispatcher.publishAfterCommit(task, traceId)
  → 事务提交
  → afterCommit（事务已提交，文件/DB 都可见）
       IngestMessagePublisher.publish(IngestMessage{taskId, documentId, kbId, attempt, traceId})
       ├─ publisher confirm ack 且未被退回 → true
       └─ 确认超时（默认 5s）/ nack / 被退回 / 异常 → false（记日志，不抛回上传）
  → 返回 DocumentUploadResponse{documentId, taskId, fileName, status=PENDING}

② 消费（异步，RabbitMQ 监听线程）
rag.ingest.queue → IngestMessageConsumer.onMessage
  → 取消息 traceId 写入 MDC（结束时恢复）
  → IngestProcessor.process(message)
       claim(taskId)
         UPDATE kb_ingest_task SET status='PROCESSING', attempt=attempt+1, started_at=now
         WHERE id=? AND status='PENDING' AND attempt < max_attempts
       ├─ 影响 0 行 → 记录"重复或非 PENDING 消息"，直接 return
       └─ 影响 1 行 → 读取任务与文档
              markStage(PARSING)  → 读存储文件 → DocumentParser.parse
              markStage(CHUNKING) → TextChunker.chunk
              markStage(EMBEDDING)→ EmbeddingService.embedAll
              markStage(INDEXING) → ChunkStoreService.replaceChunks（DB 删旧插新）
                                    → EsChunkIndexer.deleteByDocument
                                    → EsChunkIndexer.indexChunks（bulk, refresh=true）
              IngestLifecycleService.completeSuccess（同一事务）
                   文档 READY + chunk_count + indexed_at（retry_count=attempt）
                   任务 SUCCESS + finished_at
       └─ 任意异常（解析/切块/Embedding/DB/ES 异常）
             → cleanupIndex（ES delete_by_document；失败仅 warn）
             → IngestLifecycleService.markFailed（同一事务）
                  任务 FAILED + error_message
                  文档 FAILED + error_message + retry_count=attempt
                  删除该文档在 kb_chunk 的行
```

几个读代码时容易忽略的点：

- **`claim` 在处理器最前面**，不是消费者里；所以"重复消息忽略"是处理器用数据库 CAS 做的，不是靠消息去重表。
- **消息里的 `attempt` 只用于日志**；认领时真正判断/递增的是数据库里的 `attempt`。不要以为消息带 attempt 就能跳过 CAS。
- **文档状态在 `completeSuccess` 之前已经被推进到 `READY` 之外的各种中间态**（`PARSING`/`CHUNKING`/`EMBEDDING`/`INDEXING`），任务状态一直是 `PROCESSING`；任务状态管并发，文档状态主要给调用方/排障看。
- **ES 先删后写**：`deleteByDocument` 再 `indexChunks`，保证重索引/重放不会留下旧版本 chunk；两步不是原子操作，中间有短暂窗口。
- **异常处理在处理器内部完成**：`IngestProcessor` 捕获异常后 `markFailed`，监听方法正常返回，所以业务失败不会触发 RabbitMQ 的 requeue/DLQ（详见 6.3）。

### 6.2 组件职责表

| 组件 | 职责 | 关键行为 / 边界 |
|---|---|---|
| `DocumentService` | 上传、重索引、删除、列表/详情/chunks 查询 | 上传/重索引/删除带事务；上传与重索引在事务提交后发消息；删除时 ES 删除发生在 DB 事务内（见 6.6） |
| `LocalFileStorage` | 本地文件保存、读取、删除 | 服务端生成 `kbId/UUID.ext`；路径限制在 baseDir 内；流式 SHA-256；`delete` 失败只 warn |
| `IngestTaskDispatcher` | 决定"何时发消息" | 有事务时注册 `afterCommit`；无事务时立即发；`afterCommit` 中发送失败只记 error，不抛回业务；维护 MDC traceId |
| `IngestMessagePublisher` | RabbitTemplate 发送 + 确认 | `CorrelationData` 等 publisher confirm（默认 5s）、`mandatory` + returns callback；失败返回 `false`，不向上抛 |
| Rabbit 配置类 | 声明拓扑与转换器 | `rag.ingest.exchange`、`rag.ingest.queue`、DLX、DLQ、JSON converter |
| `IngestMessageConsumer` | 监听 `rag.ingest.queue` | 从消息取 traceId 写 MDC，调用处理器，结束恢复；不负责写业务状态 |
| `IngestProcessor` | 入库编排 | claim→读文件→解析→切块→嵌入→写 DB/ES→成功/失败；非事务编排；阶段状态更新与失败清理 |
| `IngestLifecycleService` | 状态收尾事务 | `completeSuccess`：任务 SUCCESS + 文档 READY + chunkCount/indexedAt；`markFailed`：任务/文档 FAILED + 错误信息（截断 1000）+ 删除 DB chunk |
| `IngestRecoveryScheduler` | 定时补偿 | 每 60s；PENDING 超时重发、达到 `publish_attempts` 上限标失败；PROCESSING 卡住重置/标失败；每批 50 |
| `DocumentParser` | 解析 | PDF 逐页（pageNo）、DOCX 全文（Tika）、Markdown 标题路径、TXT；空文本/仅空白报 6002 |
| `TextChunker` | 切块 | 600 字符 / 80 overlap；按解析块分别切；边界优先标点/换行/空白；tokenCount 估算 |
| `EmbeddingService` + Provider | 向量化 | 批量 16；Mock（确定性、1024 维、L2 归一化）；OpenAI 兼容 `/embeddings`；仅对 408/429/5xx/网络重试 |
| `ChunkStoreService` | MySQL chunk 读写 | `replaceChunks` 在事务内先删后插；`deleteByDocument` |
| `EsChunkIndexer` | ES 索引写入 | 首次写入建 `kb_chunks`；`delete_by_document` + `_bulk?refresh=true`；UTF-8 字节；汇总最多 3 条 ES 错误 |
| `IngestMessage` | 消息体 | `{taskId, documentId, kbId, attempt, traceId}`，JSON 序列化 |

### 6.3 RabbitMQ 拓扑、确认与 DLQ 的真实边界

**拓扑**

| 名称 | 值 | 作用 |
|---|---|---|
| 业务 exchange | `rag.ingest.exchange` | 接收入库消息 |
| 业务 queue | `rag.ingest.queue` | 消费者监听；绑定 routing key `rag.ingest` |
| 死信 exchange（DLX） | `rag.ingest.dlx.exchange` | 业务队列拒绝/过期等死信转发目标 |
| 死信 queue（DLQ） | `rag.ingest.dlq` | 存放无法正常消费/转换的消息；dead routing key `rag.ingest.dead` |
| 转换器 | JSON | `IngestMessage` 与 JSON 互转 |
| 监听容器 | `prefetch=4`，默认 AUTO ack，`default-requeue-rejected=false` | 每条消息处理完自动 ack；被拒绝的消息不重新入队 |

消息路径：

```text
publisher → rag.ingest.exchange --rag.ingest--> rag.ingest.queue → consumer
                                                  │ 拒绝且 requeue=false / 其他死信条件
                                                  ▼
                                      rag.ingest.dlx.exchange --rag.ingest.dead--> rag.ingest.dlq
```

**publisher confirm 解决什么、不解决什么**

- 发送后通过 `CorrelationData` 等 broker 确认（默认最长 5 秒）；`mandatory=true` + returns callback 用来发现"exchange 收了但路由不到队列"的消息。确认超时、nack、被退回、异常都返回 `false`。
- 它解决的是"我有没有把消息可靠交给 broker"；**不解决**"消费者有没有成功处理"。
- 发送发生在事务提交之后。发送失败不会回滚上传：文档/任务已经提交，状态保持 `PENDING`；`afterCommit` 只打 error 日志，恢复调度负责补发（6.5）。
- 发送成功但消费者处理失败，也不是靠 confirm 发现，而是靠消费者落 `FAILED` 状态。
- 没有 Outbox / 本地消息表：**极端情况下"事务已提交、进程立刻崩溃、afterCommit 还没执行"**，消息不会发出；恢复调度在 60 秒后按 PENDING 扫描补发。这是本项目当前对"DB 与 MQ 一致性"的答案，不是生产级事务消息方案。

**为什么业务失败不进 DLQ**

- 监听容器是 Spring Boot 默认的 AUTO ack：监听方法正常返回后 ack。
- `IngestProcessor.process` 在内部 try/catch 所有异常（包括解析失败、空文本、DB/ES 异常），catch 里 `markFailed` 后**正常返回**；`IngestMessageConsumer` 只负责 MDC 和调用，所以业务失败消息会被 ack，而 DB 里任务/文档是 `FAILED`。
- **DLQ 主要接收无法正常消费/转换的消息**，例如消息体不是合法 JSON、监听器内部在处理器 try 之外抛出的异常等；`default-requeue-rejected=false` 让它被拒绝后不回到原队列，而是走 DLX 到 DLQ。不要笼统地说"处理失败会进 DLQ"。
- 当前**没有 DLQ 重放控制台/自动重放消费者**，也没有 DLQ 监控告警和针对 DLQ 的专门验收；DLQ 是兜底通道，不是自动重试机制。
- 当前**没有**消费者 auto retry/backoff、没有手动 ack、没有基于消息 attempt 的延迟重试队列。失败后的重新处理靠人工/脚本 `POST reindex`。

**"至少一次"与幂等**

- 发布侧：confirm 成功 + afterCommit；若 broker 已收但确认丢失/恢复调度误判，可能重复发送。消费侧：AUTO ack 在处理完成后，消费者崩溃会重投未 ack 的消息。所以整体是 **at-least-once** 语义，不是 exactly-once。
- 重复消息由 `claim` 的 CAS 挡住：只有 `PENDING` 且 `attempt<max_attempts` 的任务能被认领；成功后状态是 `SUCCESS`，再投递会被忽略；正在处理中是 `PROCESSING`，重复投递也会被忽略。注意这带来一个细节：**若消费者在处理中崩溃，未 ack 的消息重投时 `claim` 同样返回 0**（任务仍是 `PROCESSING`），真正把它救回来的是 600 秒后的恢复调度，而不是这条重投消息。
- 幂等不只靠消息层：`replaceChunks` 先删后插、`kb_chunk` 唯一键 `(document_id, chunk_index)`、ES 先 `delete_by_document` 再按确定性 `_id`（`{documentId}:{chunkIndex}`）bulk 写入、状态条件 UPDATE，共同保证重复执行不产生重复数据/状态回退。

### 6.4 任务状态机、CAS 与幂等

**任务状态（`kb_ingest_task`）**

```text
PENDING ──claim(CAS, attempt+1)──▶ PROCESSING ──completeSuccess──▶ SUCCESS
   │                                    │
   │                                    ├─ 处理异常 / 超时且 attempt≥max ──▶ FAILED
   │                                    └─ 超时且 attempt<max ──reset──▶ PENDING（保留 attempt）
   ├─ 恢复重发达到 publish_attempts 上限 ──▶ FAILED
   └─ 文档已删除/不存在 ──▶ FAILED
```

**文档状态（`kb_document`）**

```text
PENDING → PARSING → CHUNKING → EMBEDDING → INDEXING → READY
   │          │          │           │           │
   └──────────┴──────────┴───────────┴───────────┴─ 任意异常 ─▶ FAILED
READY / FAILED ──reindex（清字段、删旧 chunk、建新任务）──▶ PENDING
PENDING / READY / FAILED ──DELETE──▶ DELETING ──▶ DELETED
```

- 文档的中间状态由处理器在对应步骤**开始前**更新：读文件/解析前 `PARSING`，切块前 `CHUNKING`，嵌入前 `EMBEDDING`，写库/索引前 `INDEXING`；最后 `completeSuccess` 一次事务写 `READY` + `chunkCount` + `indexedAt`，任务 `SUCCESS`。
- 更新文档阶段用条件 UPDATE：`WHERE status NOT IN ('DELETING','DELETED')`；影响行数不是 1 就抛 `CONFLICT` 并走失败清理，防止正在删除的文档被入库流程改回中间态。
- 任务状态负责互斥和恢复，文档状态负责对外展示与操作前置条件；两者不是同一个状态机字段，不要混着讲。

**关键 CAS 语句（都在 Mapper 的 SQL 里）**

| 动作 | 条件（WHERE） | 效果 / 失败含义 |
|---|---|---|
| `claim` | `id=? AND status='PENDING' AND attempt<max_attempts` | `status=PROCESSING, attempt+1, started_at=now`；0 行=重复/过期/已达上限 |
| `markSuccess` | `id=? AND status='PROCESSING'` | 任务 SUCCESS；0 行说明状态已被改 |
| `markFailed` | `id=? AND status IN ('PENDING','PROCESSING')` | 任务 FAILED；不会把已 SUCCESS 的任务改回 FAILED |
| `resetStaleProcessing` | `status='PROCESSING' AND attempt<max_attempts` | 回到 PENDING，清 `started_at`，保留 `attempt` |
| `failPending` | `id=? AND status='PENDING'` | 文档已删/不存在时，直接 FAILED |
| `incrementPublishAttempts` | `id=? AND status='PENDING'` | `publish_attempts+1`；恢复重发前先占位 |
| `prepareReindex` | `status IN ('READY','FAILED')` | 置 PENDING，清 `chunk_count/retry_count/indexed_at/error_message` |
| `markDeleting` | `status IN ('PENDING','READY','FAILED')` | 置 DELETING；中间态/已删返回 0 |
| `markDeleted` | `status='DELETING'` | 置 DELETED |
| `updateStage` | `id=? AND status NOT IN ('DELETING','DELETED')` | 推进中间态；0 行=文档正在/已经被删 |
| `markReady` | `status NOT IN ('DELETING','DELETED')` | 写 READY、chunkCount、retryCount、indexedAt、清错误 |
| 文档 `markFailed` | `status NOT IN ('DELETING','DELETED')` | 写 FAILED、retryCount、errorMessage |

**为什么用 CAS 而不是"先查再改"**：两个消费者/恢复任务可能同时看到同一条 PENDING 任务；"先查状态再 UPDATE"之间有窗口，会重复处理。CAS 把判断和修改放进同一条 UPDATE，由数据库行锁保证原子性，用影响行数判断谁抢到。注意 CAS 不是"无锁"——UPDATE 本身会加行锁，只是锁的持有时间被压到一条语句内，避免了应用层的长临界区。

**attempt 与 publish_attempts 的区别（Day 2 最容易讲混）**

| 字段 | 含义 | 何时 +1 | 上限 | 达到上限后 |
|---|---|---|---|---|
| `attempt` | **处理认领**次数 | 消费者 `claim` 时 | `max_attempts=3` | 不能再被 claim；卡住恢复时直接失败 |
| `publish_attempts` | **恢复调度重发**消息次数 | 恢复调度对超时 PENDING 任务重发前 | `max_attempts=3` | 任务/文档标记 FAILED |

- `attempt` 在 V1 就存在；`publish_attempts` 是 Day 2 的 `V2__ingest_publish_attempts.sql` 唯一新增列（默认 0）。
- 文档的 `retry_count` 在成功/失败收尾时被写成当前 `attempt`；`reindex` 会清 0，新任务重新从 0 开始。
- `max_attempts` 被两个计数器共用为上限，但"处理次数"和"补发次数"是两条独立维度；不要用"重试 3 次"笼统概括。

### 6.5 失败、恢复、重试与重索引

**处理失败时的动作（`IngestProcessor` 的 catch）**

```text
任意异常
  → reason = "文档入库失败: " + 异常 message（message 为空用类名）
  → cleanupIndex(documentId)：ES delete_by_document；失败只 warn（可能残留 ES 数据，属于已知边界）
  → IngestLifecycleService.markFailed（事务）：
       任务 FAILED + error_message + finished_at
       文档 FAILED + error_message + retry_count=attempt
       删除 kb_chunk 中该文档的行
  → 若 markFailed 自身抛异常：只记 error 日志；任务可能停在 PROCESSING，之后由恢复调度（600s）兜底
```

- 典型错误信息：`文档入库失败: 未能从文档中提取文本`（纯空白 Markdown 验收项）；`文档入库失败: 文档切块结果为空`；ES 写入失败等也是同一前缀。`error_message` 入库前截断到 1000 字符。
- **失败后不会自动重试**：处理器把消息正常消费掉，任务/文档置 `FAILED`，不会自动重新入队。用户或验收脚本调用 `POST /api/v1/documents/{documentId}/reindex` 触发新任务重试。
- **Embedding 组件内部的自动重试**是另一回事：只对 408/429/5xx/网络错误重试，最多 2 次、退避 300ms；配置缺失（缺 base-url/api-key/model）的 `type=config` 错误不重试；解析失败、空文本、切块为空等业务错误不重试。重试仍在同一次消息处理内进行，不涉及任务状态机。
- `cleanupIndex` 只清 ES，不负责 DB；DB 的 chunk 清理由 `markFailed` 事务完成。若 ES 清理失败，可能出现 DB 已 FAILED/无 chunk、ES 仍有旧文档的窗口；当前没有对账任务（Day 6 议题）。

**恢复调度（`IngestRecoveryScheduler`，每 60 秒，`app.ingest.recovery-interval-ms`）**

| 场景 | 判定条件 | 动作 | 结果 |
|---|---|---|---|
| 消息没发出去/没被消费 | `status='PENDING' AND updated_at < now-60s`，批 50 | 文档不存在/已删 → 任务/文档 FAILED；`publish_attempts >= max_attempts` → FAILED；否则先 CAS `publish_attempts+1`，再重发消息（traceId=`recovery-{taskId}`），发布成功 `touch` | 任务保持 PENDING 等待消费；达到补发上限则失败 |
| 消费者崩溃/卡住 | `status='PROCESSING' AND started_at < now-600s`，批 50 | 先判断 `attempt >= max_attempts`：是 → 任务/文档 FAILED（"入库任务处理超时且达到最大尝试次数"）；否 → `resetStaleProcessing` 回 PENDING（**保留 attempt**），随后若文档不存在/已删 → `failPending`（仅任务置 FAILED，不再改文档）；否则本轮立即重发（traceId=`recovery-{taskId}`），发布成功 `touch` | 下一轮/下一次投递重新 claim；若本次发布失败，任务留 PENDING（`updated_at` 已由重置刷新），60 秒后 PENDING 分支递增 `publish_attempts` 再补发 |

- 恢复调度兜底的是**消息丢失、发送失败、消费者宕机/卡住**，不是"业务处理失败自动重试"。
- 时间阈值：PENDING 等 60 秒（`publish-retry-delay-seconds`）；PROCESSING 等 600 秒（`processing-timeout-seconds`）。恢复周期 60 秒、批大小 50。正常处理远快于阈值；长文档若处理超过 600 秒会被误判为卡住，这是当前阈值下的边界风险（可通过配置调大）。
- 恢复重发同样走 `IngestMessagePublisher`（confirm 超时 5 秒）；`publishNow` 的返回值决定是否 `touch`。
- 恢复重发不会重置 `publish_attempts`；`reindex` 新建任务时新任务从 0 开始。

**重索引（`POST /api/v1/documents/{documentId}/reindex`）**

```text
DocumentController.reindex → DocumentService.reindex（@Transactional）
  → requireDocument(documentId, false)   // 不存在/DELETED → 4040；DELETING → 4090
  → requireOwned(document.kbId, userId)  // PRIVATE 非所有者 4040；PUBLIC 非所有者 4030
  → DocumentMapper.prepareReindex         // 仅 READY/FAILED 可进入；否则 4090
        status=PENDING, error_message=NULL, chunk_count=0, retry_count=0, indexed_at=NULL
  → ChunkStoreService.deleteByDocument    // 删旧 kb_chunk 行
  → 新建任务（PENDING, attempt=0, max_attempts=3, publish_attempts=0）
  → publishAfterCommit（提交后发布）
  → 返回 DocumentUploadResponse{status=PENDING}
```

- 允许状态只有 `READY` 与 `FAILED`；`PENDING`/中间态不能 reindex（返回 4090），`DELETING`/`DELETED` 也不能（4090/4040）。非所有者按知识库可见性规则返回 4040 或 4030。
- **会读当前磁盘文件**：reindex 不重新上传文件，处理器读 `storage_key` 指向的文件；验收里"替换存储文件后 reindex"能读到新内容，就是因为没有缓存旧文本。注意 `file_sha256` / `file_size` 不会更新（当前不重算文件元数据），这是已知边界。
- 旧 ES 文档不在 reindex 事务里删除，而是在下一次消费时由 `deleteByDocument` + bulk 覆盖；中间存在"DB 已删旧 chunk、ES 还有旧文档"的窗口。若新任务失败，ES 会被清理（至少尽力清理），文档为 `FAILED`。
- `READY` 状态重复 reindex 不会产生重复 chunk/ES 文档：`prepareReindex` 条件、`replaceChunks` 删旧插新、ES `_id` 确定性都保证了这一点（验收覆盖）。
- reindex 需要人工/脚本触发；没有"失败自动重跑"配置，也没有管理后台。

### 6.6 删除流程与跨存储一致性

```text
DELETE /api/v1/documents/{documentId}
  → DocumentService.delete（@Transactional）
       requireDocument(documentId, false)  // 不存在/DELETED → 4040；DELETING → 4090
       requireOwned(document.kbId, userId)
       markDeleting（仅 PENDING/READY/FAILED 可成功；中间态 4090）
       EsChunkIndexer.deleteByDocument        // ES 删除发生在 DB 事务内
       ChunkStoreService.deleteByDocument     // 删 kb_chunk
       IngestTaskMapper.deleteByDocument      // 删该文档全部任务
       markDeleted（DELETING → DELETED）
       deleteFileAfterCommit                  // 事务提交后删磁盘文件；失败只 warn
  → 返回成功
```

- 删除后：`GET /documents/{id}` 返回 4040；`GET /documents/{id}/chunks` 也返回 4040（`requireDocument` 对 `DELETED` 一律 4040）；ES 按 `documentId` 删除、DB chunk/任务清理（验收覆盖）；磁盘文件在提交后删除。
- **`DELETING` 是短暂的中间态**：`GET /documents/{id}` 用 `requireDocument(documentId, false)`，对 `DELETING` 返回 4090（"文档正在删除"）；`GET /documents/{id}/chunks` 用 `requireDocument(documentId, true)`，`DELETING` 仍可只读查询；文档列表只排除 `DELETED`，因此 `DELETING` 文档仍会出现在列表里（`status=DELETING`）。`DELETED` 对详情/chunks 都是 4040。
- **整体不是单个事务**：DB 的 `markDeleting`、chunk 删除、任务删除、`markDeleted` 在同一个 MySQL 事务里；但 ES 删除发生在该事务**内部**（如果 ES 删除抛异常，DB 事务会回滚，文档回到删除前状态，但 ES 可能已经删掉一部分/全部，出现"DB 还有、ES 没有"的不一致）；磁盘文件删除在 **afterCommit**，失败仅 warn，可能留下孤儿文件。当前没有跨存储的补偿/对账/重试，也没有 Outbox。
- 若删除与在途消费并发：处理器 `markStage` 的条件 UPDATE 会因 `DELETING` 影响 0 行而抛 `CONFLICT`，随后走失败清理并尝试 `markFailed`（`markFailed` 的文档 UPDATE 对 `DELETING`/`DELETED` 不生效，但任务可能被置 FAILED）；删除事务随后会删除任务/chunk。最终文档为 `DELETED`。这里依赖状态条件 UPDATE 而不是分布式锁；并发细节没有专门的验收覆盖，面试时不要把它说成"严格串行化"。
- 删除接口可重复调用：第一次后文档 `DELETED`，第二次返回 4040；`DELETING` 期间重试返回 4090（"文档正在删除"）。没有删除任务/清理孤儿文件的调度。

### 6.7 解析、切块与 Embedding

**解析（`DocumentParser`，支持 pdf/docx/md/txt）**

| 格式 | 实现 | 产出与边界 |
|---|---|---|
| PDF | PDFBox 逐页提取 | 保留页码 `pageNo`（从 1 开始）；不做 OCR，扫描件/纯图片 PDF 提取为空 → 6002；复杂表格/多栏只能按文本流提取，效果有限 |
| DOCX | Apache Tika 解析全文 | 不保留页信息/标题层级（`pageNo` 为空、无 sectionPath）；当前不做表格结构还原 |
| Markdown | 按标题层级生成标题路径 | `sectionPath` 形如 `秒杀系统 > 一致性与补偿`；忽略 fenced code 里的 `#` 标题；先剥离开头 BOM 再识别标题（验收项）；按标题分块交给切块器 |
| TXT | 读取全文去 BOM/清理 | 作为单个解析块交给切块器；无标题路径/页码 |

- 空文本或仅空白：抛 `DOCUMENT_PROCESS_FAILED`，消息 `未能从文档中提取文本`；处理器也检查 `blocks` 为空，错误消息一致，最终存成 `文档入库失败: 未能从文档中提取文本`。
- 文本清理：多余空行会收敛；BOM 在 Markdown/TXT 入口剥离。解析失败、不支持 OCR、没有病毒扫描/MIME 魔数校验，这些都要在面试里主动说明为当前边界。
- 解析是纯 CPU/内存操作，失败不会重试；非法/损坏 PDF 会抛异常并被统一落 `FAILED`，错误信息可能带底层异常文本。

**切块（`TextChunker`，默认 600 字符 / 80 overlap，`app.chunking`）**

- 对**每个解析块分别切块**，不会把不同标题/不同 PDF 页的内容混进同一个 chunk；`sectionPath`、`pageNo` 从解析块带到 chunk。
- 每块目标长度 600 字符；相邻块重叠 80 字符（overlap 最多取 `size/2`，防止 overlap ≥ size 死循环）。边界搜索在后半段（`start+size/2` 到硬结尾）倒序找标点/换行/分号（`。！？.!?;；\n`），找不到再找空白；尽量不截断英文单词；找不到合适边界才硬切。
- `tokenCount` 是估算值：CJK 字符（汉字/假名/谚文）约 1 字符 = 1 token，其他字符按 `ceil(字符数/4)`，空白不计，最小 1。它用于展示/元数据，不是模型真实 tokenizer，不能拿来精确算费用。
- 600/80 只是起点，不保证检索效果；PDF 页眉页脚、表格、跨页段落没有专门处理。切块质量对检索影响很大，但当前没有检索评测数据。

**Embedding（`EmbeddingService` + Provider 接口，配置前缀 `app.embedding`）**

- 批量默认 16；`EmbeddingService.embedAll` 按批调用 Provider；`max-retries=2`、`retry-backoff-ms=300`、`timeout-seconds=30`。
- **MockEmbeddingProvider**：用 SHA-256 派生确定性向量，1024 维、L2 归一化；同一文本得到同一向量，可配置 `mock-failure-count` 模拟失败（用于测试重试）。仅用于本地开发/测试/验收——**向量没有语义相似性**，不能拿它评估检索效果，也不能对外说"做了 Embedding 模型接入"。
- **OpenAiEmbeddingProvider**：调用 OpenAI 兼容 `/embeddings`，支持 base-url/api-key/model；缺配置抛 `type=config` 的 6003 且不重试；无真实 API Key 联调记录。
- 维度：默认 1024，必须与 ES `contentEmbedding` 的 `dims` 一致；修改 `EMBEDDING_DIM` 需要重建索引，否则写入的向量维度与 mapping 不匹配会被 ES 拒绝（最终文档 `FAILED`）。
- Day 2 **没有**调用检索/排序/生成模型，没有 token 成本统计、没有模型降级/多 Provider 路由，也没有 embedding 缓存。

### 6.8 ES 索引与写入

- 索引名 `kb_chunks`（`app.elasticsearch.index`）；用 Spring `RestClient` 直接调 ES REST API（本机 ES 8.11.4；pom 里另有 `elasticsearch-rest-client` 8.10.4 依赖但业务未使用，实际调用走 Spring `RestClient`）。首次写入时 `ensureIndex` 按需创建索引，`dynamic=false`。
- 映射：

| 字段 | 类型 / 参数 | 说明 |
|---|---|---|
| `chunkId` | `long` | MySQL `kb_chunk.id` |
| `kbId` | `long` | 知识库 id，后续检索按知识库过滤 |
| `documentId` | `long` | 文档 id，删除/重索引用 |
| `chunkIndex` | `integer` | 文档内序号，从 0 开始 |
| `documentName` | `text` + `cjk` analyzer | 文件展示名；中文分词检索可用 |
| `content` | `text` + `cjk` analyzer | chunk 正文；中文检索的核心字段 |
| `contentEmbedding` | `dense_vector`，`dims=1024`，`index=true`，`similarity=cosine` | 向量；维度必须与 Embedding 配置一致 |
| `sectionPath` | `keyword` | 标题路径，精确过滤/聚合；不参与分词 |
| `pageNo` | `integer` | PDF 页码 |
| `tokenCount` | `integer` | 估算 token |

> 注：当前代码的 mapping 与写入体里**没有** `createdAt` 字段（`EsChunkIndexer.buildMapping/buildChunkBody`）；`dynamic=false` 下即使写入多余字段也不会进索引。若 Day 3 需要按时间排序/过滤，要先改 mapping 并重建索引。

- 批量文档 `_id` 固定为 `{documentId}:{chunkIndex}`：重复写入同一 chunk 是覆盖而不是新增，这是幂等/重索引的基础之一。
- 写入流程：`ensureIndex` → `POST /{index}/_bulk?refresh=true`，请求体用 UTF-8 字节发送；响应里 `errors=true` 时汇总最多 3 条 `index.error` 并抛错；`refresh=true` 让写后立即可查（代价是刷新开销；当前数据量小，可接受）。此前修过中文 bulk 的 UTF-8 编码/截断问题，验收用 ES 中的中文内容与 cjk analyzer 做了确认。
- 删除/清旧：`POST /{index}/_delete_by_query?refresh=true&conflicts=proceed`，按 `documentId` 删除；`conflicts=proceed` 让版本冲突不阻塞删除。删除为按查询删除，不是单文档事务，失败时可能部分删除。
- Day 2 时只做**索引写入/删除**；Day 3 起 `kb_chunks` 同时被 `EsChunkSearcher` 用于 BM25/kNN 查询（查询字段与过滤见 7.3），mapping 没有变化。仍没有别名/滚动重建、没有 ES 与 MySQL 的对账任务；`refresh=true` 与"写后即查"是当前简化选择。

### 6.9 关键配置（`application.yml`）

| 配置 | 默认值 | 说明 |
|---|---|---|
| `app.chunking.size` / `overlap` | 600 / 80 | `CHUNK_SIZE` / `CHUNK_OVERLAP` |
| `app.embedding.provider` | `mock` | `EMBEDDING_PROVIDER`；真实调用用 OpenAI 兼容 Provider |
| `app.embedding.dimensions` | 1024 | 必须与 ES mapping 一致；`EMBEDDING_DIM` |
| `app.embedding.batch-size` | 16 | 每次 Provider 调用批量 |
| `app.embedding.max-retries` / `retry-backoff-ms` | 2 / 300 | 只对 408/429/5xx/网络错误 |
| `app.embedding.timeout-seconds` | 30 | OpenAI 兼容 Provider HTTP 超时 |
| `app.embedding.mock-failure-count` | 0 | 模拟前 N 次失败，用于开发/测试 |
| `app.ingest.publish-timeout-seconds` | 5 | publisher confirm 等待上限 |
| `app.ingest.publish-retry-delay-seconds` | 60 | PENDING 超过多久视为"没发出去/没被消费" |
| `app.ingest.processing-timeout-seconds` | 600 | PROCESSING 超过多久视为卡住 |
| `app.ingest.recovery-interval-ms` | 60000 | 恢复调度周期（首次延迟同值） |
| `app.ingest.recovery-batch-size` | 50 | 每类每次最多处理条数 |
| `spring.rabbitmq.listener.simple.prefetch` | 4 | 每个消费者未 ack 的预取上限 |
| `spring.rabbitmq.listener.simple.default-requeue-rejected` | false | 拒绝不重入原队列，配合 DLX/DLQ |
| `app.elasticsearch.url` / `index` | `http://127.0.0.1:9200` / `kb_chunks` | `ES_URL` / `ES_INDEX` |

环境变量与 `.env.example` 为准；端口在本机通过 `.env` 覆盖。改这些参数会直接影响恢复/重试行为，面试时建议能说出"为什么 60s/600s/5s"和它们的取舍（阈值太小会误判、太大会拉长故障恢复时间）。

> Day 3/4 新增的检索、Rerank、对话配置见 7.7 与 8.8；本节保留 Day 2 的配置口径。

### 6.10 面试问答（Day 2 高频）

1. **上传返回 PENDING 后，消息什么时候发？为什么不在事务里直接发？** 事务提交后由 `TransactionSynchronization.afterCommit` 发。避免消费者看到未提交数据或事务回滚后消息已投递；代价是提交后发送失败不回滚上传，需要恢复调度补发。当前没有 Outbox。
2. **消息发送失败会怎样？** `publish` 等待 confirm 最长 5 秒，超时/nack/被退回/异常返回 `false`；`afterCommit` 只记 error，上传仍返回 PENDING；恢复调度在文档/任务 PENDING 超过 60 秒且 `publish_attempts<3` 时递增后重发；达到上限标 FAILED。发送失败不影响上传接口的"成功"响应，但入库不会完成——所以调用方要轮询状态。
3. **为什么业务处理失败不进 DLQ？** 处理器内部 catch 并 `markFailed`，监听方法正常返回，AUTO ack；DLQ 主要接无法正常消费/转换的消息。项目没有自动重试、没有 DLQ 重放控制台；失败靠 reindex 人工重试。
4. **重复消息怎么幂等？** `claim` 的 `WHERE status='PENDING' AND attempt<max_attempts`；成功后状态 SUCCESS，重复 claim 为 0；处理中为 PROCESSING，也 0；DB `replaceChunks` 先删后插 + 唯一键；ES 先 `delete_by_document` 再按 `{documentId}:{chunkIndex}` 覆盖。消息里的 `attempt` 只用于日志。
5. **消费者崩溃/卡住怎么恢复？** 未 ack 消息会被重投，但任务已是 PROCESSING，重投的 claim 返回 0 被忽略；600 秒后恢复调度把 `attempt<max_attempts` 的 PROCESSING 重置为 PENDING 并立即重发（保留 attempt），达到上限则标 FAILED。重发失败时留在 PENDING，下一轮按 PENDING 分支递增 `publish_attempts`。
6. **`attempt` 和 `publish_attempts` 区别？** attempt 是处理认领次数（claim 时 +1），publish_attempts 是恢复调度重发次数（重发前 +1）；两者都以 max_attempts=3 为上限，语义独立；V2 只新增了 publish_attempts。
7. **为什么用 CAS，不用"先查再改"？** 并发下先查后改存在窗口，会重复处理；单条条件 UPDATE 用影响行数决定归属。CAS 不是无锁，只是把行锁时间压到一条语句。
8. **文档状态和任务状态是什么关系？** 任务状态负责互斥/恢复（PENDING/PROCESSING/SUCCESS/FAILED），文档状态负责展示与操作前置（PENDING/PARSING/CHUNKING/EMBEDDING/INDEXING/READY/FAILED/DELETING/DELETED）；两者不是同一状态机，文档中间态由处理器在对应步骤前更新。
9. **Embedding 失败会重试吗？** 408/429/5xx/网络错误重试最多 2 次、退避 300ms；缺配置的 config 错误不重试；解析/空文本等业务失败不重试。重试耗尽后抛错，由处理器 markFailed；不自动重跑任务。
10. **Mock Embedding 能说明什么？** 只能说明向量生成、批量/重试、维度/mapping、索引写入、状态链路能跑通；SHA-256 派生向量没有语义相似性，不能证明检索效果、不能算"接入了真实 Embedding 模型"。真实 OpenAI 兼容 Provider 已实现但未用真实 Key 联调。
11. **ES 里怎么保证不重复/不乱？** `_id={documentId}:{chunkIndex}` 覆盖写；写入前按 documentId `delete_by_query` 清旧；`content` cjk、`contentEmbedding` dense_vector 1024 cosine、`sectionPath` keyword；`refresh=true` 便于验收读后即查；`errors=true` 时汇总最多 3 条错误抛出。`dynamic=false` 防止字段漂移。
12. **写 ES 失败会怎样？** 抛错进入 catch；`cleanupIndex` 尽力删除 ES 中该文档数据；`markFailed` 把文档/任务置 FAILED 并删除 DB chunk；`error_message` 记录原因（截断 1000）。若 ES 清理也失败只 warn，可能残留；无对账。
13. **reindex 做什么？哪些状态能做？** 仅 READY/FAILED；`prepareReindex` CAS 置 PENDING、清 chunkCount/retryCount/indexedAt/error、删旧 DB chunk、建新任务、提交后发布；读**当前磁盘文件**；旧 ES 文档等下次消费先删后写；不更新 `file_sha256`；PENDING/中间态 4090，DELETING/DELETED 不允许。
14. **删除做了什么？为什么不是单个事务？** 置 DELETING → ES 删除 → 删 DB chunk/任务 → 置 DELETED → afterCommit 删文件。ES 在 DB 事务内删，失败会回滚 DB 但 ES 可能已部分删除；文件删除在提交后、失败仅 warn；没有跨存储补偿/对账。这是当前一致性边界，不要说成"强一致"或"分布式事务"。
15. **traceId 怎么跨异步？** 上传时放进消息 `traceId`；消费者写入 MDC；发送/消费日志都能关联；恢复重发用 `recovery-{taskId}`。没有 OTel span、没有自动关联恢复与原始请求，DLQ 消息体的 traceId 也保留，但不算全链路追踪。
16. **Day 2 验收 35 项能证明什么？** 证明真实 HTTP + RabbitMQ + MySQL + ES 下的异步链路、解析/切块、Mock 向量、cjk 索引、失败清理、幂等、reindex、删除、权限；不能证明检索/回答质量或真实模型调用。Day 2 结束时是 46 个单测；当前全量 86 个（Day 3 新增 14、Day 4 新增 26），与四个验收脚本互补。
17. **当前能说"实现了 RAG"吗？** 到 Day 4：可以说实现了 RAG 的完整链路——离线入库、混合检索、引用问答、拒答与 SSE 流式，并做了权限/失败/取消边界的验收；但 Embedding 与 LLM 默认 Mock、Rerank 未联调、没有评测集，**不能说"真实模型效果好"或"检索/回答质量已验证"**。Day 2 当时只能说到"离线入库链路"，Day 3/4 补上了在线检索与对话。

### 6.11 Day 2 验收与边界（别夸大）

> 本节是 Day 2 当时的边界；Day 3 检索与 Day 4 对话补上了哪些、还缺什么，见第 7、8、9 节。

- 已实现：上传/事务后发布、RabbitMQ 拓扑与 confirm/return、消费者、CAS 认领、PDF/DOCX/MD/TXT 解析、600/80 切块、Mock + OpenAI 兼容 Embedding、`kb_chunk` 落库、ES `kb_chunks` 索引写入/删除、失败清理、定时恢复（PENDING 重发 + 粘滞 PROCESSING 重置）、reindex、删除、chunks 查询。
- Day 3/4 已补上（Day 2 当时的未实现项）：BM25/kNN/RRF 检索 API、可选 Rerank、LLM 对话、SSE、引用/拒答、会话/消息落库。
- 仍未实现/未验证：真实 Embedding 联调（无 Key）、真实 Rerank 服务、真实 LLM API、评测集/指标/报告、OCR/扫描件、DLQ 重放控制台/监控告警、Outbox/本地消息表、自动重试业务失败、ES/MySQL 对账、孤儿文件清理、全链路 tracing、限流、Redis 业务使用、`kb_retrieval_log` 写入、CI、Testcontainers、压测/故障注入。
- 验收数字口径：当前全量单测 **86（19 类）**；Day 2 验收 35 通过/0 失败；Day 3 验收 14/14；Day 4 验收 27/27；Day 1 验收 HTTP-only 24 项通过，完整模式 DB/文件检查受本机 Docker CLI/named pipe 权限限制；历史 [Day 1 验收报告](day1-report.md) 中的 26 项是 Day 1 当时的结果，不当作当前全量数字。
- 当前 `kb_ingest_task` 每次入库/重索引都新建任务；`max_attempts`/`publish_attempts` 都按单任务计数；没有任务历史清理。单测/验收数据会留在本地库和 ES，没有清理脚本。
