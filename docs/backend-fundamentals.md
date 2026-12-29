# 后端基础与项目回扣（RAG 知识库 · Day 2）

> 这份文档回答两个问题：**这些后端基础是什么、为什么重要**，以及**它们在本项目里具体落在哪一行行为上**。  
> 当前项目完成 Day 1 与 Day 2（`0.2.0 / day2`，代码提交 `15ea9bb`）：MQ 异步消费、解析/切块、Embedding（Mock 与 OpenAI 兼容）、ES 索引写入、任务状态机、恢复调度、重索引与删除均已实现；**检索查询、Rerank、LLM 对话、评测仍是 Day 3+ 规划**，真实 Embedding API 尚未联调。  
> 验收口径：`mvnw test` 46 个测试全过（11 个测试类）；Day 2 验收脚本 35 项通过 / 0 失败；Day 1 验收脚本 HTTP-only 24 项通过，完整模式 DB/文件检查受本机 Docker named pipe 权限限制；历史 [Day 1 验收报告](day1-report.md) 的 26 项保留为历史记录，不作为当前全量数字。  
> 配套：[README](../README.md)、[架构说明](architecture.md)、[接口文档](api.md)、[数据模型](data-model.md)、[Day 1 验收报告](day1-report.md)、[Day 2 验收报告](day2-report.md)、[学习手册](learning-guide.md)、[简历素材](resume-project.md)。

## 1. 先看一张后端地图

一个最普通的后端请求（本项目登录接口）大致经过：

```text
HTTP 请求
  → Tomcat（连接、线程、解析 HTTP）
  → Filter（TraceIdFilter → Spring Security 的 FilterChain → JwtAuthenticationFilter）
  → DispatcherServlet（Spring MVC 找 Controller、做参数绑定/校验）
  → Controller（协议层：接收请求、返回 Result）
  → Service（业务层：权限、事务、规则）
  → Mapper（持久层：MyBatis-Plus）
  → MySQL（约束、索引、事务）
  → 响应序列化（JSON）
```

Day 2 之后，项目里实际有两条路径：

```text
同步路径（登录/查询/上传受理/重索引触发/删除）：
HTTP → Filter → Controller → Service → MySQL（→ 需要时调用 ES/注册 afterCommit）

异步入库路径（上传提交之后）：
afterCommit → RabbitMQ → 消费者 → 解析/切块/Embedding → MySQL kb_chunk + Elasticsearch → 任务/文档状态
```

横切关注点：配置（`application.yml` / `.env`）、异常处理（`@RestControllerAdvice`）、迁移（Flyway）、文件存储（`LocalFileStorage`）、消息（RabbitMQ）、搜索索引（Elasticsearch）、容器（Docker Compose）、测试（JUnit/Mockito/验收脚本）。

**面试表达建议**：不要按"我用了 Spring Boot、MyBatis、MySQL、RabbitMQ、Elasticsearch"报菜名；按"一个请求从入口到数据库被哪些机制保障，以及一条文档从上传到可检索经过哪些状态和补偿"讲。项目当前是一个**单体分层 Java 后端 + 同进程的 MQ 消费者 + 外部 MySQL/RabbitMQ/ES/本地磁盘**，不要把它说成微服务或分布式系统。

## 2. HTTP、REST 与统一响应

### 2.1 请求和响应

- 请求：方法（GET/POST/PATCH/DELETE）、URL、请求头（`Authorization`、`Content-Type`、`X-Trace-Id`）、请求体（JSON 或 multipart）。
- 响应：状态码、响应头、响应体。
- 语义：
  - `GET` 查询，理论上幂等且无副作用；
  - `POST` 创建或执行动作（注册、登录、上传、**重索引 `POST /documents/{id}/reindex`**）；
  - `PATCH` 局部更新（本项目知识库 `name/description/visibility` 的白名单更新）；
  - `DELETE` 删除（**Day 2 文档删除**：状态置 `DELETING`→`DELETED`，清理 chunk/任务/ES，提交后删文件；知识库仍只允许删除没有未删除文档的库）。
- 查询参数用于过滤/分页（`page`、`size`），路径参数用于资源 id（`{kbId}`、`{documentId}`），JSON body 用于结构化输入；文件上传必须用 `multipart/form-data`，不是 JSON。
- Day 2 新增的读取接口：`GET /documents/{documentId}`（轮询状态）、`GET /documents/{documentId}/chunks`（分页查看 chunk，仅所有者）。reindex 是"动作型 POST"，不是创建新资源，每次调用会创建新的入库任务；只有 `READY`/`FAILED` 状态允许，重复调用在 `PENDING` 后会返回 4090。

### 2.2 为什么本项目"HTTP 状态码总是 200，业务码在 body 里"？

本项目的统一响应是：

```json
{"code": 0, "message": "success", "data": {}, "traceId": "..."}
```

错误使用 HTTP 200 + 非 0 `code`（例如 4010、4030、4040、4090、6001、6002）。这是**统一协议约定**，优点是前端和验收脚本只需处理一种响应格式，网关/客户端不因业务失败抛出传输层异常；缺点是：

- 仅看 HTTP 状态码的监控会漏掉 401/403/400 类错误，必须结合 `code`、日志或后续指标；
- 不符合严格的 REST/HTTP 语义（真正 REST 会把未认证映射到 401、无权限映射到 403、冲突映射到 409 等）。

这是项目有意做的取舍，**面试要主动说明**，不要说"HTTP 200 就代表成功"。`GlobalExceptionHandler` 对系统异常也只返回 HTTP 200 + 5000，真实线上应额外暴露 5xx 给监控或单独处理（可作为反问/改进点）。

**异步流程要特别解释**：上传返回 200 + `PENDING` 只表示"受理成功"，不表示解析/索引成功；后续失败不会改变已返回的 HTTP 响应，而是体现在文档 `status=FAILED` 与 `errorMessage` 上。调用方要轮询 `GET /documents/{id}`（或看 chunks），不能把上传接口的 200 当作入库完成。

### 2.3 分页

`PageResult<T>` 包含 `page`（从 1 开始）、`size`（1..100）、`total`、`records`。先单独查总数，再查当前页数据（`LIMIT/OFFSET`）。这对正确性和实现难度最友好；大表深分页的优化（游标分页/延迟关联）是后续可扩展话题，当前没有做。Day 2 的 `GET /documents/{id}/chunks` 也复用这套分页与参数校验。

### 2.4 接口文档

`springdoc` 自动读取 Controller 和 DTO 生成 OpenAPI JSON，Knife4j 提供 `/doc.html` 页面。注解是活文档，但**字段校验规则、业务异常与权限语义**仍需要手写说明；[api.md](api.md) 就是人工维护的契约，修改接口时要同步。Day 2 新增的 chunks/reindex/delete 接口和状态说明以 Controller 与 `api.md` 为准。

## 3. Spring Boot 与 Spring MVC

### 3.1 IoC 与依赖注入

- 容器管理对象（Bean）的创建、依赖和生命周期；本项目用构造器注入（Service 的依赖用 `private final` + 构造器）。
- 好处：依赖显式、容易写单测（直接 `new` Service 并传入 mock）、不容易出现循环依赖。
- `@Component` / `@Service` / `@RestController` 是语义化注解；`@Configuration` 里的 `@Bean` 用来装配第三方/需要手工配置的对象（如 `PasswordEncoder`、`SecurityFilterChain`、OpenAPI、Rabbit 拓扑、ES `RestClient`）。
- `@ConfigurationProperties(prefix = "...")` 把 `application.yml` 里的配置绑定成属性类：认证用的 `JwtProperties`，Day 2 的 `IngestProperties`、`EmbeddingProperties`、`ElasticsearchProperties` 等。配置集中绑定后，Service 不直接散落读 `@Value`，也方便单测构造。

### 3.2 自动配置与 Starter

`spring-boot-starter-web` 带来 Spring MVC/Tomcat/Jackson；`spring-boot-starter-security` 带来安全过滤链；`mybatis-plus-boot-starter` 带来 MyBatis-Plus 自动配置；`spring-boot-starter-actuator` 带来健康检查；Day 2 引入 `spring-boot-starter-amqp` 接入 RabbitMQ；ES 调用使用 Spring `RestClient` 直接调 REST（`EsChunkIndexer`，`app.elasticsearch.url`），不引入 Spring Data Elasticsearch；pom 里保留了 `elasticsearch-rest-client`（Boot 管理 8.10.4），但业务代码没有 import `org.elasticsearch.*`。Starter 减少了版本协调成本，但出问题时要知道**自动配置也是代码**：可以看条件注解、配置属性，必要时用配置覆盖。本机验证的 ES 服务端是 8.11.4；`elasticsearch-rest-client` 8.10.4 只是 pom 里的依赖版本，实际 HTTP 调用由 Spring `RestClient` 完成；这个版本差异本身也是面试可讲的"依赖管理"细节。

### 3.3 MVC 请求处理链

`DispatcherServlet` 接住请求，经过 `HandlerMapping` 找到 Controller 方法；`HandlerMethodArgumentResolver` 把 body/path/query 变成参数；`HandlerMethodValidation`/`@Valid` 触发校验；返回值由 `HttpMessageConverter` 序列化为 JSON。

- **Filter** 在 Servlet 请求之前/之后，更适合安全、traceId、压缩。
- **Interceptor** 在 DispatcherServlet 内、Controller 前，适合 MVC 级别横切；`@ControllerAdvice` 处理 Controller 抛出的异常。
- 本项目使用 Filter（traceId、JWT）+ `@RestControllerAdvice`（异常），没有引入 AOP（日志/事务代理由 Spring 自身完成）。
- 文件上传的 `@RequestPart("file") MultipartFile file` 在参数解析阶段就会触发 multipart 解析；文件缺失/请求不是 multipart 会在进入 Service 之前被异常处理器接住（缺 part → 4001；multipart 解析类错误 → 6001）。
- **Day 2 的消费者不在 MVC 链里**：它由 Spring AMQP 的监听容器调用，不经过 DispatcherServlet、Controller、`@Valid` 或 `GlobalExceptionHandler`。消息里也没有 HTTP 请求上下文，traceId 需要从消息体恢复。

### 3.4 配置外部化

- `application.yml` 里写普通配置与 `${ENV:default}` 占位符；`.env` 不建议进版本库。
- 本项目使用 `spring.config.import: optional:file:./.env[.properties]` 从**当前工作目录**加载 `.env`；因此必须从仓库根目录启动，否则 `JWT_SECRET` 缺失，`JwtService` 的构造检查会让启动失败。
- 配置属性类（`JwtProperties` 等）负责绑定和校验；加密密钥/密码不能写死在代码/仓库中。
- **环境差异通过环境变量覆盖，不靠改代码**：本机验证用 MySQL 3307、Rabbit 管理台 15673；默认值仍是 3306/15672。
- Day 2 新增的配置分组：`app.chunking`（600/80）、`app.embedding`（provider 默认 mock、dimensions=1024、batch-size=16、max-retries=2、timeout=30s、mock-failure-count）、`app.ingest`（publish-timeout=5s、publish-retry-delay=60s、processing-timeout=600s、recovery-interval=60000ms、recovery-batch=50）、`app.elasticsearch`（url、index=kb_chunks）。真实 OpenAI 兼容 Provider 缺 `base-url`/`api-key`/`model` 会以 `type=config` 失败且不重试；默认 `mock` 不依赖任何外部 Key。
- 改配置前先想清楚影响面：`EMBEDDING_DIM` 改了而 ES 索引已存在、mapping 未重建，会导致写入向量维度不匹配；恢复阈值改小可能把正常长任务误判为卡住。

### 3.5 Spring 事务（Day 2 后事务边界更多）

`@Transactional(rollbackFor = Exception.class)` 通过代理在方法前后开启/提交/回滚事务。关键知识：

1. **默认只对 RuntimeException / Error 回滚**，checked exception 不回滚；显式写 `rollbackFor = Exception.class` 避免遗漏。
2. **自调用不走代理**：同类中一个事务方法直接调用另一个 `@Transactional` 方法，内部调用的注解会失效。Day 2 把"状态收尾"放进独立的 `IngestLifecycleService`（`completeSuccess`/`markFailed`）、把 chunk 落库放进 `ChunkStoreService.replaceChunks`，由 `IngestProcessor` 从外部调用，正是为了避免这个问题。
3. **方法要 public、类要被 Spring 代理**；private/final 方法的事务注解不会生效。
4. **事务里不要做慢操作/远程调用**：Day 2 的解析、切块、Embedding 都在事务外；事务只包住短的 DB 操作——上传的双表插入、重索引的"置 PENDING + 删旧 chunk + 建任务"、删除的"置 DELETING + 删 ES/DB + 置 DELETED"、chunk 的"删旧插新"、以及成功/失败收尾。
5. **隔离级别**：MySQL 默认 REPEATABLE READ。项目当前没有靠事务隔离解决并发冲突，而是靠条件 UPDATE（CAS）、唯一索引和状态约束；高并发统计/检索留到后续再讨论快照与一致性。
6. **为什么 `IngestProcessor` 不用一个大事务包住全流程？** 解析/Embedding 可能耗时很久，大事务会长时间占用连接、持有行锁；而且失败时如果把整条流程回滚，任务/文档会回到 `PROCESSING`/中间态，无法把"失败"落成业务状态。当前选择是：中间步骤各自短事务推进状态，最终成功/失败各用一个事务收尾——成功时"任务 SUCCESS + 文档 READY + chunkCount/indexedAt"一起提交；失败时"任务/文档 FAILED + 删除 DB chunk"一起提交。
7. **收尾失败会怎样？** `completeSuccess` 若抛异常会回滚它自己的事务，随后进入 catch：处理器清理 ES，再调用 `markFailed`（新事务）把任务/文档置 FAILED；若 `markFailed` 自身也失败，只记录日志，任务可能停在 `PROCESSING`，等待 600 秒恢复调度兜底。
8. **事务与消息（Day 2 重点）**：上传/重索引在事务内只写 DB，事务提交后由 `IngestTaskDispatcher.publishAfterCommit` 调 `IngestMessagePublisher` 发消息。原因是避免"消费者在事务提交前认领任务、读不到未提交数据"，也避免"事务回滚但消息已投递"。代价是：提交后发送失败不能回滚上传，文档/任务保持 `PENDING`，由 60 秒恢复调度按 `publish_attempts` 补发；极端窗口（提交后进程立刻崩溃、afterCommit 未执行）也靠恢复调度。**这是 afterCommit + 恢复补偿，不是 Outbox/本地消息表，也不是分布式事务**；发送成功但消费失败同样不回滚，落 `FAILED` 后靠 reindex。
9. **事务与 ES/文件**：
   - 上传：文件先落盘、再进 DB 事务；DB 失败用 catch 删除文件（补偿）。文件系统不参与事务。
   - 删除：ES 删除发生在 DB 事务**内**；若 ES 抛异常，DB 事务回滚（文档回到删除前状态），但 ES 可能已经删了一部分——DB 回滚无法撤销 ES 的删除。文件删除放在 afterCommit，失败只 warn，可能留下孤儿文件。
   - 入库：`replaceChunks` 在 DB 事务内先删后插；ES 的 `delete_by_document` + bulk 在事务外，DB 提交后、ES 完成前存在短暂不一致窗口；失败时 `markFailed` 清 DB chunk、`cleanupIndex` 尽力清 ES。
   - 这些都属于"跨存储一致性边界"，当前没有对账/补偿调度；面试要主动说明，不要包装成强一致或分布式事务。

## 4. 数据库、SQL 与索引

### 4.1 当前的表和访问

`V1__init.sql` 建 8 张表：用户、知识库、文档、chunk、入库任务、会话、消息、检索日志；`V2__ingest_publish_attempts.sql` 只给任务表增加 `publish_attempts`。Day 2 后实际读写 5 张：

- `kb_user`：注册 INSERT、登录/过滤器 SELECT、`kb_knowledge_base.owner_id` 的逻辑关联；
- `kb_knowledge_base`：CRUD、按 owner/visibility 过滤；
- `kb_document`：上传 INSERT、列表/详情 SELECT、`documentCount` 统计、状态更新（PARSING/CHUNKING/EMBEDDING/INDEXING/READY/FAILED/DELETING/DELETED）、重索引重置；
- `kb_ingest_task`：上传/重索引 INSERT、claim/markSuccess/markFailed/resetStaleProcessing/failPending/incrementPublishAttempts、按文档删除；
- `kb_chunk`：`replaceChunks` 删旧插新、`deleteByDocument`、chunks 分页查询。

`kb_chat_session`、`kb_chat_message`、`kb_retrieval_log` 仍为空（Day 4/5 才用）。ES 的 `kb_chunks` 是搜索引擎里的索引，不是 MySQL 表，两者靠 `documentId`、`chunkIndex` 等字段关联。

业务表没有物理外键；关联靠 `id`（应用自增）+ 索引 + 事务保证。没有外键简化了删除/迁移与测试，但**孤儿数据风险由应用承担**。例如删除知识库前必须检查是否存在未删除文档，正因为数据库不会替我们级联拒绝；没有 `deleted` 布尔位，文档状态枚举中的 `DELETED` 就是软删除语义（Day 2 已提供文档删除 API）。

### 4.2 索引

- 主键 `id BIGINT AUTO_INCREMENT`：InnoDB 聚簇索引，行数据与主键放一起。
- 唯一索引：`kb_user.username`；`kb_chunk(document_id, chunk_index)` 在 Day 2 真正用上，为"删旧插新 + 唯一约束"的幂等提供基础；`kb_ingest_task.document_id` 只有普通联合索引，**没有唯一约束**，因为重索引/恢复会为同一文档产生多条任务。
- 普通/联合索引：列表按 `owner_id`、`visibility`；文档按 `(kb_id, status)`、`(kb_id, created_at)` 等；任务表有 `(document_id, status)` 与 `(status, updated_at)`，后者支撑恢复调度按状态 + 更新时间扫描 PENDING。恢复调度的卡住判定还看 `started_at`，`started_at` 没有单独索引；当前数据量小可接受，数据量变大时可再评估（属于可讨论的优化点）。
- 最左前缀：联合索引 `(kb_id, created_at)` 能支持 `WHERE kb_id=? ORDER BY created_at`，但不能只凭 `created_at` 高效查。设计索引时按真实查询模式，不要每列都建索引（写放大、空间、优化器负担）。
- 唯一索引在并发下提供**最终裁判**：`AuthService` 预查用户名后还要 catch `DuplicateKeyException`；`kb_chunk` 唯一键为重复入库/重索引时的数据正确性兜底。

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

- 数据库结构用版本化 SQL 迁移（`src/main/resources/db/migration/V1__init.sql`、`V2__ingest_publish_attempts.sql`），应用启动时自动执行；
- `flyway_schema_history` 表记录已经执行过的版本；**已应用的迁移文件不要直接修改**，改表结构要新增 `V3__xxx.sql`；
- 相比 Hibernate `ddl-auto=update`，Flyway 可审计、可复现，不会因为实体类改动悄悄改表；
- Day 2 的 `V2__ingest_publish_attempts.sql` 只有一条 `ALTER TABLE kb_ingest_task ADD COLUMN publish_attempts INT NOT NULL DEFAULT 0 AFTER max_attempts;`；`attempt`/`max_attempts` 在 V1 已有，不要混淆；
- Day 1 启动时出现了 `Integer display width is deprecated` 警告（MySQL 8 对 `INT(11)` 这类显示宽度弃用）；它只是 SQL 方言警告，不影响迁移结果。后续建表可以去掉数字长度，减少警告。

### 4.6 时间与时区

- 数据库用 `DATETIME(6)`（微秒精度），Java 使用 `LocalDateTime` 作为实体字段；`application.yml` 设置 Jackson/全局时区为 `Asia/Shanghai`。
- 对外的 `createdAt/updatedAt` 用 `OffsetDateTime` 返回（带 `+08:00`）；`TimeUtils` 完成 LocalDateTime ↔ OffsetDateTime 的转换。
- Day 2 的任务/文档时间字段：`started_at`、`finished_at`、`indexed_at` 与 `updated_at`；恢复调度用 `TimeUtils.now()` 与这些字段比较判断 60s/600s 超时。时间字段以数据库写入为准，不在应用里缓存。
- 时区是后端常见事故来源：不要在数据库存字符串时间，不要让服务端/数据库/客户端默认时区不一致；跨时区系统优先存 UTC。

## 5. 认证、授权与安全

### 5.1 Authentication vs Authorization

- **认证（4010）**：你是谁？用户是否登录、token 是否有效。
- **授权（4030）**：你能不能做这件事？即使登录了，也不能改别人的 PRIVATE 知识库、上传文件、重索引/删除别人的文档。
- **资源隐藏（4040）**：对无权访问的私有资源返回"不存在"，避免泄露资源存在性。

### 5.2 Spring Security 核心组件

- `SecurityFilterChain`：定义 URL 授权规则、异常处理、session 策略、filter 位置。
- `AuthenticationManager` + `DaoAuthenticationProvider`：登录时校验用户名/密码；`UserDetailsService.loadUserByUsername` 负责查库。
- `PasswordEncoder`（BCrypt）：注册加密、登录比对；不可逆。
- `SecurityContextHolder`：保存当前请求的认证信息；Controller 通过 `@AuthenticationPrincipal AuthUser` 拿当前用户。
- `AuthenticationEntryPoint`：未认证时处理（本项目写 200 + 4010）。
- `AccessDeniedHandler`：已认证但无权限时处理（本项目写 200 + 4030）。
- `SessionCreationPolicy.STATELESS`：不创建 session；JWT 每次请求认证。
- CSRF：API 无状态场景一般关闭；若未来使用 Cookie 会话，需重新评估。

### 5.3 JWT（JSON Web Token）

结构：`base64url(header).base64url(payload).signature`。Header 指明算法（HS256），payload 是 claims（本项目 `sub=username`、`uid=userId`、`iat`、`exp`），signature 用服务端密钥对前两段签名。

- **不是加密**，payload 可被读取，不能放敏感数据；
- **防篡改**：改 payload 后签名不匹配，校验失败；
- **HS256 对称签名**，服务端同一密钥签发和验证；密钥长度不足 32 字节会在 `JwtService` 构造时启动失败（防止弱密钥）。
- **无状态**：服务端不保存登录态，水平扩展容易；代价是撤销麻烦（无 refresh token/黑名单/登出即失效）；本项目通过"每次请求查库、用户禁用立即失效"缓解。
- **token 存哪里**：本项目只做后端，不规定客户端存储；如果未来有前端，需讨论 HttpOnly Cookie vs localStorage 的 XSS/CSRF 取舍（不在当前范围）。

### 5.4 为什么有了 JWT 还要每次请求查库？

JWT 只能证明"这个 token 曾经合法签发且未过期"，不能反映之后的用户禁用、改角色。本项目的过滤器仍然用 `sub` 查库：

- 用户存在且 `ACTIVE` → 建立 `AuthUser` 的认证上下文；
- 被禁用/删除 → 不认证，受保护资源最终 4010。

这是"**权限以数据库当前状态为准**"的取舍：多一次 DB 查询，换来即时生效。`uid` claim 在本项目中并未被过滤器使用，不要误说"用 token 里的 id 直接信任"。这也是一个可以改进/讨论的点：大流量下可缓存用户状态或使用短有效期 + 撤销机制。

### 5.5 过滤器失败语义

`JwtAuthenticationFilter` 校验失败时只是不设置 `SecurityContext`、继续 filter chain，不直接写响应。这样做的好处是：

- 公开接口（如 `/api/v1/auth/login`）即使携带过期 token 仍可访问；
- 受保护接口的拒绝由 `SecurityConfig` 的 `AuthenticationEntryPoint` 统一产生 4010；
- 授权失败由 `AccessDeniedHandler` 统一产生 4030。

### 5.6 密码与输入安全

- BCrypt 是慢哈希 + 随机盐，适合密码；文件 SHA-256 是内容指纹，适合完整性/去重，**不能用来存密码**；
- 登录失败统一 4010，不区分用户名不存在/密码错误（降低账号枚举风险）；
- 参数校验用 Bean Validation；服务层仍要校验业务规则（如空文件、扩展名、20MB），不能只信前端；
- 错误响应不返回堆栈/数据库错误细节；未知异常记日志并返回 5000；
- 日志中不打印密码/JWT。

### 5.7 Day 2 的授权检查点

文档相关接口的权限都以**数据库里的 `kb_id` 与当前用户**为准，不信任请求里可能携带的归属信息；先查文档、再对文档所属知识库做 `requireOwned`/`requireReadable`：

| 操作 | 入口 | 检查 |
|---|---|---|
| 上传 | `POST /knowledge-bases/{kbId}/documents` | `requireOwned(kbId)`：PRIVATE 非所有者 4040，PUBLIC 非所有者 4030 |
| 列表 / 详情 | `GET /knowledge-bases/{kbId}/documents`、`GET /documents/{id}` | 列表 `requireReadable(kb)`；详情先 `requireDocument(false)`（DELETED→4040、DELETING→4090）再 `requireReadable` |
| 查看 chunks | `GET /documents/{id}/chunks` | `requireDocument(true)`（DELETING 可读、DELETED→4040）+ **`requireOwned`**：仅所有者；PUBLIC 文档的非所有者同样 4030，PRIVATE 非所有者 4040 |
| 重索引 | `POST /documents/{id}/reindex` | `requireDocument(false)` + `requireOwned` + 状态必须 READY/FAILED；PENDING/中间态 4090，DELETING 4090，DELETED 4040 |
| 删除 | `DELETE /documents/{id}` | `requireDocument(false)` + `requireOwned` + 状态必须 PENDING/READY/FAILED；DELETING 4090，DELETED 4040 |

- 这是"资源隐藏"原则的延续：猜 `documentId` 不能越权读私有文档的 chunks，也不能触发别人的 reindex/delete。
- 消费者和恢复调度**不做用户权限判断**：它们只处理已经受理的任务；权限在受理时的 HTTP 层和查询接口层完成。任务消息里不带用户身份，也不需要。

## 6. 参数校验、异常与 traceId

### 6.1 Bean Validation

- DTO 的 `@NotBlank`、`@Size`、`@Pattern` 等是声明式规范；Controller 方法参数加 `@Valid` 触发。
- 多字段关系/业务规则（知识库从 PRIVATE 改 PUBLIC 是否允许、上传者是否所有者、文件是否超限、文档状态是否允许 reindex/delete）在 Service 里校验并抛 `BizException`。
- 建议：错误 message 写用户可理解的字段提示；Validation 批量错误当前取第一条字段错误（满足简单 API 场景，后续可返回所有字段错误）。
- 异步入库的参数只有消息体：`IngestMessage` 的 `taskId` 为空会被处理器忽略/记录；消息格式错误属于"无法正常消费"，不在 Bean Validation 体系内，由监听容器的转换/异常处理兜底（见 11.1）。

### 6.2 错误码设计

`ErrorCode` 枚举集中管理 code/message：0 成功；4001 通用参数；4010 未认证；4030 无权限；4040 不存在/隐藏；4090 冲突；4290（预留限流）；5000 系统；6xxx 文档/模型/检索：

- 6001 `DOCUMENT_UNSUPPORTED`：文档类型不支持或文件超出限制；
- 6002 `DOCUMENT_PROCESS_FAILED`：文档处理失败（文件读写、解析、切块、索引等）；
- 6003 `MODEL_PROVIDER_ERROR`：模型服务调用失败（Embedding 重试耗尽或配置错误）；
- 6004 `RETRIEVAL_ERROR`：检索索引不可用（Day 3 才用，目前预留）。

统一错误码的好处是客户端/脚本能可靠断言；**新增错误码应更新 api.md**。注意：入库失败时，同步接口并不会返回 6002，而是把失败写入 `kb_document.status=FAILED` 与 `errorMessage`（形如 `文档入库失败: 未能从文档中提取文本`，截断 1000 字符）；6002 也会在部分同步路径（如本地文件存储 IOException）出现，具体以异常处理器为准。

### 6.3 全局异常处理

- `BizException` 保留自己的 ErrorCode；
- `MethodArgumentNotValidException`/`BindException`/`ConstraintViolationException`、JSON 解析、请求方法/类型错误、缺失参数统一 4001；
- 上传相关：`MaxUploadSizeExceededException`/`MultipartException` → 6001；`MissingServletRequestPartException` → 4001；
- `NoResourceFoundException`（未匹配静态资源/路径）→ 4040；
- `DataIntegrityViolationException` → 4090；
- 兜底 `Exception` → 5000 并记录完整堆栈。
- **Day 2 的边界**：`@RestControllerAdvice` 只覆盖同步 HTTP 请求。消费者里的异常由 `IngestProcessor` 自己 try/catch 并落 FAILED，不会变成 HTTP 响应；恢复调度里的异常也不经过全局异常处理器；监听容器层面的异常走 RabbitMQ 的拒绝/死信机制。排查异步失败要看应用日志、文档 `errorMessage`、任务表状态与 DLQ，而不是看 HTTP 响应。

### 6.4 traceId 与 MDC

`TraceIdFilter` 在请求最前面生成/采纳 traceId，放入 SLF4J 的 MDC（`traceId`），响应头 `X-Trace-Id` 返回，请求结束清理。日志 pattern 包含 `%X{traceId}` 后，同一请求的多行日志可以串起来。

Day 2 的传播方式：

- 上传线程的 `TraceContext.currentTraceId()` 被放进 `IngestMessage.traceId`；`afterCommit` 发送时也会临时把该 traceId 放进 MDC（发送完恢复原值）；
- 消费者从消息取 `traceId` 写入 MDC，处理结束恢复；`IngestProcessor` 的成功/失败日志与上传请求共享同一个 traceId；
- 恢复调度重发的消息 traceId 是 `recovery-{taskId}`，不是原始上传请求的 traceId；
- **不是自动传播**：MDC 不会跨线程/消息自动继承，项目是手动传值；没有 OpenTelemetry span、没有 trace 存储；恢复重发无法自动关联最初上传请求；DLQ 消息只在消息体里保留 traceId，没有额外 header。Day 6 计划补全。
- 不要把 traceId 当权限/幂等键——它只是可观测关联 ID。

## 7. 文件上传与本地存储

### 7.1 multipart 与限制

浏览器/客户端用 `multipart/form-data` 把文件作为 part 发送。Spring 的 multipart 配置限制单文件 20MB、单请求 21MB；请求解析阶段超限会抛异常，被映射为 6001；Service 再检查空文件/大小/文件名/扩展名做业务边界（pdf/docx/md/txt、文件名 ≤255 等，以代码为准）。

### 7.2 安全与存储

- **路径穿越**：`LocalFileStorage.resolveInsideBase` 先 normalize 再验证仍在 `baseDir` 内；
- **文件名**：服务端生成 `UUID.ext`，展示名单独保存；`FileNames` 做 basename 清洗、长度检查；
- **扩展名校验**：`pdf/docx/md/txt` 白名单；没有做 MIME 魔数/病毒扫描，面试要说明这是边界；
- **哈希**：以流式复制计算 SHA-256（避免把大文件一次性读入内存）；
- **异常语义**：IOException → 6002；已写入的部分文件会删除；上传失败（DB 异常）由 Service catch 删除已保存文件；
- **一致性**：文件系统 + DB 不是原子操作；当前是补偿方案，最坏情况进程崩溃留下孤儿文件；后续可加清理任务/对象存储；
- **目录外配置**：`app.storage-dir` 由 `APP_STORAGE_DIR` 覆盖，测试用临时目录（`LocalFileStorageTest` 用 `@TempDir`）；
- **Day 2 的读取与删除**：消费者通过 `LocalFileStorage.read(storageKey)` 读字节再解析；reindex 读的是当前磁盘文件（替换文件后 reindex 能读新内容），但 `file_sha256` 不会重算；删除文档时磁盘文件在 DB 事务提交后删除（`deleteFileAfterCommit`），删除失败只 warn 可能留孤儿文件；消费/重索引期间不会写回文件；
- **没有做**：去重（`file_sha256` 只保存未做唯一约束/秒传）、内容嗅探、OCR、病毒扫描、文件清理调度。

## 8. 日志、Actuator 与可观测性

- 日志：SLF4J + Logback；通过 `logging.pattern` 格式包含 traceId；接口关键路径打 info/error；不记录敏感信息。日志是事后排障的第一工具。
- Day 2 的关键日志：消费者/处理器的任务与文档 id、attempt、chunks 数；失败原因与堆栈（`文档入库失败: ...`）；消息发送失败（`入库消息提交后发布失败，将由恢复任务补偿`）；恢复重发的任务 id；ES 清理失败仅 warn；`markFailed` 自身失败记 error。排障顺序：文档 `errorMessage` → 任务状态/`attempt`/`publish_attempts` → 应用日志（按 traceId）→ RabbitMQ 队列/DLQ → ES 文档是否残留。
- Actuator：当前暴露 `health`（`show-details: never`，外部只看整体 UP）和 `info`；`server.tomcat.mbeanregistry.enabled=true` 以便暴露 Tomcat 指标。`health` 只反映 Boot 自动配置的组件连通性，不验证权限、入库业务与 `kb_chunks` 的 mapping/数据；ES 写入走自建 Spring `RestClient`（`app.elasticsearch.url`），而 pom 里的 `elasticsearch-rest-client` 可能另触发 Boot 默认的 ES 自动配置，两者不是同一条路径；ES 是否可用以实际写入和验收脚本为准。生产要把 metrics/Prometheus 接入（Day 6），并对敏感端点做鉴权/暴露控制。
- Metrics/Tracing：Day 6/后续可接 Micrometer + Prometheus + OpenTelemetry；当前没有完整链路追踪、没有入库成功率/恢复次数/DLQ 深度等指标、没有告警。

## 9. Docker Compose 环境与中间件实际用途

| 服务 | 镜像 | 本机端口（本次验证） | 当前用途（Day 2 后） |
|---|---|---|---|
| mysql | mysql:8.0 | 3307→3306 | Day 1/2 业务主库：用户、知识库、文档、任务、chunk；Day 1 验收完整模式的 DB 校验 |
| redis | redis:7.2-alpine | 6379→6379 | 当前仅启动，业务未使用；后续可能用于缓存/限流/会话 |
| rabbitmq | rabbitmq:3.13-management-alpine | 5672→5672，15673→15672 | Day 2 入库消息队列：`rag.ingest.*` 拓扑、DLX/DLQ；管理 API/控制台用于验收与排障 |
| elasticsearch | elasticsearch:8.11.4 | 9200→9200 | Day 2 `kb_chunks` 索引写入/删除；Day 3 检索查询 |

- 为什么 Day 1 就把四个容器都搭好：环境一次到位，避免后续阶段反复改基础设施；Day 2 起 RabbitMQ 与 Elasticsearch 真正参与业务，**Redis 仍只是预留**。不要因为 Compose 里有 Redis 就说"项目用了 Redis 缓存/限流"。
- Compose 用 `.env` 做变量替换（默认 3306/15672；本机为避让其他项目改成 3307/15673）；ES 默认 9200、RabbitMQ 默认 5672/15672，应用通过 `ES_URL`/`RABBITMQ_*` 覆盖。
- 数据保存在命名卷（本地开发可删除容器保留/重建）；健康检查让启动顺序更可控，但 Spring 启动前仍应先让容器 healthy。
- 端口冲突、Docker Desktop named pipe 权限、Windows 保留端口、PowerShell 把原生命令 stderr 当错误，都是 Windows 本地开发的常见坑；要看 `docker compose ps` 的真实状态而不是只看退出码。本机沙箱里 `docker compose exec` 因 named pipe 权限失败，是 Day 1 验收完整模式 DB 检查未通过的环境原因，不影响 HTTP-only 24 项。
- 验收脚本对中间件的使用：Day 2 验收不调用 docker，ES 用 HTTP 9200、RabbitMQ 用管理 API（15673→15672）；Day 1 完整模式才用 `docker compose exec mysql` 校验 DB/文件。这也说明"应用能连上中间件"和"验收能操作中间件"是两条不同的权限路径。

## 10. 测试：单元、集成、验收

### 10.1 单元测试（11 个测试类、46 个用例）

| 类别 | 测试类 | 数量 | 覆盖重点 |
|---|---|---:|---|
| Day 1 | `JwtServiceTest` | 3 | 生成/解析、短密钥、过期 |
| Day 1 | `JwtAuthenticationFilterTest` | 3 | 合法 token、无效 token、非 Bearer |
| Day 1 | `AuthServiceTest` | 6 | 注册/登录/禁用/me |
| Day 1 | `KnowledgeBaseServiceTest` | 6 | 默认 PRIVATE、白名单更新、权限、删除边界 |
| Day 1 | `DocumentServiceTest` | 7（Day 1 为 5） | 上传落库+消息发布、DB 失败补偿、校验、reindex、delete |
| Day 1 | `LocalFileStorageTest` | 3 | 生成 key/SHA-256、baseDir 异常、文件名清洗 |
| Day 2 新增 | `TextChunkerTest` | 4 | overlap、句末边界、sectionPath/pageNo 保留、token 估算 |
| Day 2 新增 | `DocumentParserTest` | 4 | Markdown 标题路径/忽略 fenced 标题、PDF pageNo、BOM、TXT |
| Day 2 新增 | `EmbeddingServiceTest` | 3 | 可重试失败重试+确定性向量、重试耗尽、默认 Mock |
| Day 2 新增 | `IngestProcessorTest` | 3 | 重复消息忽略、流水线成功、失败清理 |
| Day 2 新增 | `IngestRecoverySchedulerTest` | 4 | PENDING 重发、publish_attempts 耗尽、PROCESSING 重置、attempt 耗尽 |

- **单元测试**不启动 Spring，用 JUnit 5 + Mockito 验证 Service/处理器/调度器逻辑与边界；`DocumentParser`/`TextChunker` 是纯函数测试，`IngestProcessor`/`IngestRecoveryScheduler` 通过 mock Mapper/Publisher/Service 验证编排与调用顺序。优点快、稳定；缺点不验证 SQL、事务、过滤器链、JSON 序列化、真实 RabbitMQ/ES。
- **Mockito 配置**：本机 JVM 下默认 inline mock maker self-attach 失败，测试资源写 `mock-maker-subclass`；这是环境兼容性处理，面试可提"测试基础设施问题"但要能解释根因与影响。
- **测试的边界**：当前没有 Testcontainers、没有 Maven 构建内的真实 MQ/ES 集成测试、没有并发上传/并发消费测试、没有故障注入、没有覆盖率门禁；`IngestProcessorTest` 的"失败清理"是 mock 级别，真实 ES 失败/清理只在验收或人工场景验证。

### 10.2 端到端验收（Day 1 与 Day 2 分开看）

- **Day 1 验收脚本** `scripts/day1-acceptance-test.py`：启动真实应用，通过 HTTP 验证认证、权限、上传、异常与数据库/文件系统状态。Day 2 把上传改为异步后，脚本已改为**上传后轮询 READY/FAILED** 并断言新任务字段；当前本机 **HTTP-only 24/24 通过**，完整模式中的 MySQL/文件检查因沙箱 `docker compose exec` 的 named pipe 权限限制未通过，因此**不能写成"Day 1 完整验收全部通过"**。历史 [Day 1 验收报告](day1-report.md) 的 26 项是 Day 1 当时的记录，保留为历史证据。
- **Day 2 验收脚本** `scripts/day2-acceptance-test.py`：仅用 Python 标准库，应用先启动；ES/RabbitMQ 检查走 HTTP，不依赖 docker。最终 **35 项通过 / 0 失败**，覆盖 BOM Markdown 上传→READY→chunks=chunkCount=3→标题路径 `秒杀系统 > 一致性与补偿`→ES 3 篇且 `content` analyzer 为 cjk、中文正确；PDF 上传→READY、`pageNo=1`；纯空白 Markdown→FAILED、错误 `文档入库失败: 未能从文档中提取文本`、零 chunk/零 ES；替换存储文件后 reindex→READY；重复消息幂等；READY reindex 无重复；删除 READY PDF 后 API 4040、ES/DB 清理、文件删除；非所有者访问私有文档 chunks 返回 4040。完整证据、问题与修复记录、已知限制见 [Day 2 验收报告](day2-report.md)。
- **测试数据清洁**：验收脚本使用时间戳用户名/文档，但不会清理；本地测试库与 ES 会积累数据；CI 应该用独立/临时数据库。当前没有 CI。
- **怎么讲测试策略**：单测固定编排/分支/状态写入；验收脚本证明真实 HTTP + MySQL + RabbitMQ + ES + 磁盘下的链路和失败边界；检索/回答质量留给 Day 5 评测集。不要用 46 或 35 这两个数字去证明检索效果或生产可靠性。

## 11. Day 2 已实现的基础概念

### 11.1 异步消息与事务 afterCommit

- 为什么用 MQ：解耦上传请求与耗时的解析、切块、Embedding、索引；上传接口快速返回；把"长任务"从同步 HTTP 里拆出来，交由消费者和恢复调度推进。
- 基础：exchange / queue / binding / routing key、producer、consumer、ACK、publisher confirm/return、prefetch、死信交换机/死信队列。本项目：`rag.ingest.exchange` → `rag.ingest.queue`（routing key `rag.ingest`）；DLX `rag.ingest.dlx.exchange` → DLQ `rag.ingest.dlq`（dead routing `rag.ingest.dead`）；JSON 转换；prefetch=4；AUTO ack；`default-requeue-rejected=false`。
- **DB 与消息一致性**：本项目用"事务后发送 + 恢复扫描"，不是 Outbox/本地消息表。上传/重索引在事务里只写 DB 并注册 `afterCommit`；提交后发送消息；`CorrelationData` 等 publisher confirm 最长 5 秒，检查 `mandatory` 退回；确认超时/nack/被退回/异常返回 `false`，`afterCommit` 只记 error，不回滚上传；文档/任务保持 `PENDING`，恢复调度 60 秒后按 `publish_attempts<3` 补发，达到上限置 FAILED。
- **为什么不能简单说"MQ 保证不丢"**：broker 确认、消费者 ack、恢复调度共同覆盖不同失败窗口；提交后进程崩溃、DLQ 消息无人处理、ES 清理失败等边界仍存在；当前也没有 DLQ 重放控制台和告警。
- **DLQ 的真实位置**：业务处理异常在 `IngestProcessor` 内 catch 并 `markFailed`，监听器正常返回，AUTO ack，所以**解析/入库失败不会进 DLQ**；DLQ 主要接无法正常消费/转换的消息（如消息体格式错误、处理器 try 块之外的监听异常）。没有 auto retry/backoff，没有延迟重试队列；失败靠 reindex 人工触发。

### 11.2 at-least-once 与幂等

- **至少一次投递**：publisher confirm + 事务后发送 + 恢复重发；消费者处理完才 ack，崩溃会重投未 ack 消息。整体是 at-least-once，不是 exactly-once。
- **幂等靠什么**：
  1. 任务 `claim` 的 CAS：`WHERE status='PENDING' AND attempt<max_attempts`，重复/过期消息影响 0 行被忽略；
  2. 完成后状态是 `SUCCESS`/`FAILED`，重复消息不会把状态改回去；`markFailed` 只作用于 PENDING/PROCESSING，`markSuccess` 只作用于 PROCESSING；
  3. `kb_chunk` 唯一键 `(document_id, chunk_index)` + `replaceChunks` 先删后插；
  4. ES 先按 `documentId` `delete_by_query`，再按确定性 `_id={documentId}:{chunkIndex}` 覆盖写；
  5. 文档更新用状态条件 UPDATE，`DELETING`/`DELETED` 文档不会被改回中间态。
- **一个容易忽略的点**：如果消费者在处理中崩溃，未 ack 消息重投时任务已经是 `PROCESSING`，`claim` 返回 0，这条重投消息不会重新执行；真正恢复靠 600 秒后的定时调度把卡住的 PROCESSING 重置为 PENDING（保留 attempt）并重发。这说明"ack/重投"不是本项目恢复卡住任务的主路径。
- **消息里的 attempt 只用于日志**：认领与次数判断以数据库字段为准，不要用消息里的 attempt 做幂等/跳过判断。

### 11.3 任务状态机与 CAS

- 任务：`PENDING → PROCESSING → SUCCESS/FAILED`；`PROCESSING` 超时且 `attempt<max` 时 `resetStaleProcessing` 回 `PENDING`（保留 attempt）；`PENDING` 重发达到 `publish_attempts` 上限或文档已删时 `FAILED`。
- 文档：`PENDING → PARSING → CHUNKING → EMBEDDING → INDEXING → READY`；任意步骤异常 → `FAILED`；`READY/FAILED` 可 reindex 回 `PENDING`；`PENDING/READY/FAILED → DELETING → DELETED`。中间态由处理器在对应步骤开始前更新，`completeSuccess` 用同一事务写 READY/chunkCount/indexedAt 与任务 SUCCESS，`markFailed` 用同一事务写 FAILED 并删 DB chunk。
- **CAS 是什么**：Compare-And-Swap 思路落到 SQL 就是"带条件的 UPDATE"，用影响行数判断是否抢到。`claim`、`markSuccess`、`markFailed`、`resetStaleProcessing`、`failPending`、`incrementPublishAttempts`、`prepareReindex`、`markDeleting`、`markDeleted`、`updateStage` 都是这个模式。
- **attempt 与 publish_attempts**：`attempt` 是处理认领次数（claim 时 +1），`publish_attempts` 是恢复调度重发次数（重发前 +1）；两者都以 `max_attempts=3` 为上限，语义独立；V2 只新增 `publish_attempts`；文档 `retry_count` 在收尾时写当前 `attempt`，reindex 会清 0。
- **恢复调度**：每 60 秒；PENDING 超过 60 秒（`updated_at`）重发；PROCESSING 超过 600 秒（`started_at`）重置/失败；每批 50；重发 traceId=`recovery-{taskId}`。它兜底"消息丢失/发送失败/消费者卡住"，不是"业务失败自动重试"。
- **为什么不用先查再改**：并发下两个消费者/恢复任务会同时看到 PENDING；先查后改的窗口会导致重复处理。CAS 把判断放进 UPDATE，由数据库行锁保证原子性；CAS 不是无锁，只是短临界区。

### 11.4 解析与切块基础

- **解析**：PDF 用 PDFBox 逐页提取并保留 `pageNo`；DOCX 用 Tika 解析全文（不保留页/标题结构）；Markdown 按标题层级生成 `sectionPath`（`秒杀系统 > 一致性与补偿`），忽略 fenced code 里的 `#` 标题，先剥开头 BOM 再识别标题；TXT 去 BOM 后全文作为解析块。空文本/仅空白以 `DOCUMENT_PROCESS_FAILED`（"未能从文档中提取文本"）失败，最终存为 `文档入库失败: 未能从文档中提取文本`；不支持 OCR/扫描件；不还原表格结构。
- **切块**：默认 600 字符、80 overlap（overlap 最多取 size/2）；按解析块分别切；边界在后半段倒序找标点/换行/空白；`sectionPath`/`pageNo` 继承到 chunk。`tokenCount` 是估算（CJK 约 1 字=1 token，其他字符 /4 向上取整），不是真实 tokenizer，不能用来精确算费用。
- **为什么要切成 chunk**：检索/上下文有长度限制；太小丢上下文、太大检索不准且贵；600/80 只是工程起点，没有检索评测前不能声称是最优参数。
- **BOM 的坑**：UTF-8 BOM 会让 Markdown 的第一个 `#` 匹配失败，导致第一个标题路径丢失/错误；Day 2 修复为先剥 BOM 再识别标题，单测与验收都覆盖。

### 11.5 Embedding：Mock 与真实模型

- **Provider 抽象**：`EmbeddingService` 负责批量（默认 16）、重试（仅 408/429/5xx/网络错误，最多 2 次，300ms 退避）与调用 Provider；配置前缀 `app.embedding`；缺 base-url/api-key/model 时抛 `type=config` 的 6003 且不重试。
- **MockEmbeddingProvider**：用 SHA-256 派生确定性向量，1024 维、L2 归一化；同一文本同向量，可配 `mock-failure-count` 模拟失败。仅用于本地开发/测试/验收；**没有语义相似性**，不能评估检索效果，也不能说成"接入了真实 Embedding 模型"。
- **OpenAiEmbeddingProvider**：调用 OpenAI 兼容 `/embeddings`，timeout 30s；实现了，但没有真实 API Key 联调记录；没有真实调用结果/成本/延迟数据。
- **维度与归一化**：默认 1024 维，必须与 ES `contentEmbedding.dims` 一致；cosine 相似度；换模型/换维度要重建索引。`tokenCount` 的估算与 Embedding 模型真实 token 没有关系。
- **还没做**：真实模型联调、批量并发、缓存、成本统计、降级/多 Provider 路由；检索/排序/生成模型调用都没有。

### 11.6 Elasticsearch 基础与 mapping

- **为什么用 ES**：倒排索引/BM25 做关键词检索，`dense_vector` 做向量 kNN；后续 RRF 融合两路候选。Day 2 只做了索引入口，没做查询。
- **连接方式**：Spring `RestClient` 直接调 REST API（`ES_URL`、`ES_INDEX=kb_chunks`）；本机 ES 8.11.4 服务端；pom 里的 `elasticsearch-rest-client`（Boot 管理 8.10.4）业务未使用；首次写入 `ensureIndex` 创建索引。
- **mapping**：`dynamic=false`；`content`、`documentName` 为 `text` + `cjk` analyzer；`contentEmbedding` 为 `dense_vector`（dims=1024，index=true，similarity=cosine）；`sectionPath` 为 `keyword`；`pageNo`/`tokenCount` 为 `integer`；`chunkId`/`kbId`/`documentId` 为 `long`；`chunkIndex` 为 `integer`。当前 mapping/写入体**没有** `createdAt` 字段（以 `EsChunkIndexer` 代码为准；需要时间字段要先改 mapping 并重建索引）。
- **写入与删除**：`POST /{index}/_bulk?refresh=true`，JSON 用 UTF-8 字节发送；`errors=true` 时汇总最多 3 条 `index.error` 抛错；`_id={documentId}:{chunkIndex}` 使重复写入覆盖；删除用 `POST /{index}/_delete_by_query?refresh=true&conflicts=proceed` 按 `documentId` 删。
- **中文与 cjk**：`content` 和 `documentName` 用 `cjk` analyzer，验收确认 ES 中 3 篇文档的 analyzer 为 cjk 且中文内容正确；这是 Day 3 中文 BM25 的基础，但还没有实际查询验证。
- **为什么 `refresh=true`**：写后立即可查，验收可以上传后马上查 ES；代价是刷新开销，数据量大时可改为定时 refresh/按需查询。当前数据量小，这是简化选择。
- **还没做**：检索 API、BM25/kNN/RRF/Rerank、kNN 查询、权限过滤、别名/滚动重建、ES/MySQL 对账；`dynamic=false` 下新增字段必须改 mapping。

### 11.7 中间件在项目里的实际用途

| 中间件 | Day 2 后实际用途 | 尚未做 / 不要声称 |
|---|---|---|
| MySQL | 用户、知识库、文档、任务、chunk 的主数据；状态机/CAS 的载体 | 检索日志/会话消息仍空；归档/清理未做 |
| RabbitMQ | 入库消息异步投递、confirm/return、DLX/DLQ 兜底、prefetch=4 | 无 Outbox、无 DLQ 重放/监控、无延迟重试、无自动重试 |
| Elasticsearch | `kb_chunks` 索引写入/删除；cjk 文本字段与 dense_vector 字段已就绪 | 无查询 API、无检索/排序、无 RRF/Rerank、无对账 |
| Redis | 仅随 Compose 启动 | 业务未使用；缓存/限流/会话都是后续可能项 |

## 12. Day 3+ 规划（尚未实现）

### 12.1 检索（Day 3）

- **BM25**：基于词的倒排检索，擅长精确术语、编号；中文依赖 analyzer（`content` 已是 cjk）。查询要设计 multi_match/字段权重，避免把 `sectionPath` 这种 keyword 当全文查。
- **向量 kNN**：查询文本要先 Embedding 成同维度（1024）向量，再在 `contentEmbedding` 上做 kNN；如果继续用 Mock Embedding，查询向量与文档向量虽同源但无语义，**只能验证流程，不能验证召回**；要评估需要真实模型或固定测试向量。
- **RRF**：`score = Σ 1/(k + rank)`（k 常用 60）；在两路分数尺度不一致时稳健；实现时记录 k、候选数、融合权重。
- **Rerank**：可选，对少量候选做更精细打分；没有数据前不声称提升。
- **权限过滤**：检索条件必须包含 `kbId`；返回前结合 MySQL 校验文档为 READY 且用户可读，避免"ES 有但 DB 已删/重索引中"的窗口泄露；分页/`top_k` 与检索日志设计。
- **评测**：固定语料/问题集/标注；Hit@k、Recall@k、MRR、引用准确率/覆盖率、拒答正确率、P95 延迟、token 成本；先有基线再谈优化。

### 12.2 LLM 对话（Day 4）

- 会话与消息落库（`kb_chat_session`、`kb_chat_message` 已建未用）；检索上下文拼装（系统约束 + 片段 + 历史）；超长截断/压缩。
- 流式 SSE：`delta/citations/done/error`；客户端断开取消上游；流式失败与重连；消息状态落库。
- 引用校验：`[n]` 与返回 chunk 一一对应；无效引用过滤；证据不足时拒答。
- Prompt Injection、越权、系统提示泄露、日志脱敏、token/延迟/成本记录；测试用 Mock LLM Provider，不把真实 Key 写进仓库。

### 12.3 评测与加固（Day 5–6）

- 评测集与评测脚本、对比实验（VECTOR/HYBRID(/RERANK)）、报告；当前没有评测集、脚本、报告。
- 加固：DLQ 重放/监控/告警、ES 与 MySQL 对账/重建、孤儿文件清理、删除失败补偿、长文档超时阈值评估、并发/故障注入测试、Testcontainers/CI、限流（4290 预留）、Prometheus/OpenTelemetry。
- 一致性：可选 Outbox/本地消息表；当前是 afterCommit + 恢复调度的最终一致方案，面试时讲清窗口，不要把它包装成强一致或分布式事务。

### 12.4 其他

- 限流（令牌桶/滑窗）、幂等、可观测性（Prometheus/OTel）、CI、Testcontainers；
- 这些是后续阶段；本文和路线图里出现它们，**不代表已实现**。

## 13. 高频基础问题（速答）

1. **JWT 与 Session 区别？** JWT 无状态、可跨服务校验、但撤销困难；Session 服务端存状态、易撤销、横向扩展需共享存储。本项目选 JWT，未做 refresh token/黑名单。
2. **BCrypt 为什么不可逆？** 慢哈希+随机盐；验证时用同盐重算比对，不能解密。
3. **为什么用数据库唯一索引而不是先查？** 先查有并发窗口；唯一索引是数据库事务层的最后防线，需捕获冲突异常并转业务码。
4. **@Transactional 怎样才算生效？** Spring 代理调用、public 方法；同类自调用不经过代理。默认只回滚 RuntimeException，显式 `rollbackFor` 更稳。
5. **MyBatis `#{}` 与 `${}` 区别？** `#{}` 预编译参数，`${}` 文本拼接、易 SQL 注入。
6. **为什么用 Flyway？** 版本化、可审计、可回放，避免 `ddl-auto` 漂移；已执行迁移不可改，追加新文件。
7. **上传为什么要分两步保存文件+写库？** 文件系统不参与 DB 事务，只能补偿；需要说明失败/崩溃可能留下的不一致。
8. **4010/4030/4040 怎么区分？** 未登录/认证失败 4010；无权限 4030；私有资源不想暴露存在时 4040。
9. **为什么过滤器不直接写 4010？** 公开接口带坏 token 仍可访问；统一交给入口点处理，避免逻辑分散。
10. **HttpOnly Cookie 存 JWT 更安全吗？** 取决于 CSRF/XSS 防护；当前项目只有后端，未实现前端存储。
11. **SQL 索引什么时候失效？** 列上函数/隐式类型转换/前导模糊 `%xx`/最左前缀不满足等；不要盲背，结合执行计划（`EXPLAIN`）看。
12. **HTTP 200 全是成功吗？** 不是，看业务 `code`；异步入库还要看文档状态，上传 200 只表示受理。
13. **Actuator health UP 代表业务没问题吗？** 不代表；它只反映基础组件连通性，不验证权限、上传/入库逻辑、索引 mapping 与数据正确性；ES 写入走自建 Spring `RestClient`，是否可用以实际写入/验收脚本为准；验收脚本覆盖业务流。
14. **什么是幂等？** 同一请求重复执行，结果一致（或效果只发生一次）；登录/注册的唯一约束、任务 CAS、chunk 唯一键、ES 确定性 `_id` 都涉及。
15. **这个项目当前能声称实现 RAG 吗？** 不能。已实现 Day 1 底座 + Day 2 异步入库/解析/切块/Mock Embedding/ES 索引写入；检索、LLM 生成、引用/拒答、评测、真实 Embedding 联调均未实现。
16. **为什么消息要在事务提交后发？发送失败怎么办？** 避免消费者读不到未提交数据/回滚后消息已发；发送失败不回滚上传，文档/任务保持 PENDING，恢复调度 60s 后按 `publish_attempts<3` 补发，达到上限标 FAILED；没有 Outbox。
17. **哪些失败会进 DLQ？业务失败为什么不会？** 业务异常在处理器内 catch 并 `markFailed`，AUTO ack；DLQ 主要接无法正常消费/转换的消息。没有自动重试，失败靠 reindex；没有 DLQ 重放控制台。
18. **重复消息如何幂等？** claim 的 CAS（PENDING 且 attempt<max）返回 0 即忽略；成功/处理中状态不回退；DB 先删后插+唯一键；ES 先删后写+`{documentId}:{chunkIndex}` 覆盖；消息 attempt 只记日志。
19. **为什么用 CAS？`attempt` 与 `publish_attempts` 区别？** 先查再改有并发窗口；带条件 UPDATE 用影响行数决定归属。attempt 是处理认领次数（claim+1），publish_attempts 是恢复重发次数（重发前+1）；都以 max_attempts=3 为上限；V2 只新增 publish_attempts。
20. **消费者崩溃如何恢复？恢复调度会重试业务失败吗？** 未 ack 重投的消息因任务已 PROCESSING 被 claim 忽略；600s 后恢复调度把 attempt<max 的 PROCESSING 重置 PENDING 并立即重发；attempt 用尽标 FAILED。恢复调度只兜底消息丢失/发送失败/卡住，不重试解析/空文本/ES 写入等业务失败；业务失败靠 reindex。
21. **解析与切块的关键点？** PDF 逐页 pageNo、DOCX Tika 全文、MD 标题路径/忽略 fenced 标题/先剥 BOM、TXT 全文；空文本 6002；600/80、按解析块分别切、边界优先标点/换行/空白；tokenCount 是估算；无 OCR。
22. **Mock Embedding 与真实模型区别？** Mock 用 SHA-256 派生 1024 维确定性向量、L2 归一化、无语义，仅开发/测试；OpenAI 兼容 Provider 已实现但无真实 Key 联调；不能用 Mock 证明检索质量；维度必须与 ES mapping 一致。
23. **ES mapping 关键点？** `content`/`documentName` cjk；`contentEmbedding` dense_vector 1024 cosine；`sectionPath` keyword；`dynamic=false`；`_id={documentId}:{chunkIndex}`；bulk UTF-8 + `errors=true` 汇总 + `refresh=true`；无 `createdAt` 字段；当前无查询 API。
24. **删除/reindex 的一致性边界？** reindex 仅 READY/FAILED，清字段、删 DB chunk、建新任务，读当前磁盘文件，旧 ES 等下次消费先删后写，不重算 SHA；删除是 DELETING→ES 删→DB 删→DELETED→afterCommit 删文件，ES 在 DB 事务内、文件删除失败仅 warn；不是单个事务/分布式事务，无对账补偿。
25. **traceId 如何跨异步？** 上传 traceId→消息→消费者 MDC；恢复重发 trace=`recovery-{taskId}`；手动传播，没有 OTel span、恢复与原始请求不自动关联，不算全链路追踪。
26. **Day 2 的测试/验收数字怎么讲？** 46 个单测（11 类）全过；Day 2 验收 35 项通过/0 失败；Day 1 验收 HTTP-only 24 项通过、完整模式 DB 检查受本机 Docker named pipe 权限限制；历史 Day 1 报告的 26 项是历史记录；这些数字证明链路与边界，不证明检索/回答质量或生产级可靠性。

## 14. 学习路径与练习

1. 先读 [learning-guide.md](learning-guide.md) 第 3、4 节，亲自用 curl 运行注册→登录→建 KB→上传→轮询文档→查 chunks。
2. 阅读 `AuthController` → `AuthService` → `JwtService` → `JwtAuthenticationFilter` → `SecurityConfig` 的调用链，在笔记中画出过滤链。
3. 阅读 `DocumentService.upload`，尝试回答：如果第 2 次 INSERT 失败，磁盘上的文件会怎样？如果进程在两次 INSERT 后崩溃，会发生什么？如果同时上传同名文件，会不会覆盖？消息在什么时刻发出、发送失败会怎样？
4. 画两张图：**时序图**（上传 → afterCommit → RabbitMQ → 消费者 → 解析/切块/Embedding → MySQL/ES → READY）与**状态机图**（任务 + 文档）。对照 `IngestProcessor`、`IngestTaskMapper`、`IngestRecoveryScheduler` 检查每个箭头。
5. 阅读 `V1__init.sql` 与 `V2__ingest_publish_attempts.sql`，为任务查询/CAS 写出对应 SQL 条件；用 MySQL `EXPLAIN` 观察索引使用；思考 `idx_task_status_updated` 与恢复扫描的关系。
6. 跑一次 Day 2 验收脚本（应用启动后），对照 35 项看每一项对应哪段代码；再跑 Day 1 验收脚本的 `--skip-db-check`，理解异步轮询与历史 DB 检查的差别。
7. 修改一个小功能（例如给切块加一个可配置项、或给 ES mapping 加 `createdAt` 并重建索引）走完整流程：改代码/配置 → 单测 → 迁移/mapping → 验收 → 更新文档；不要直接改已应用的迁移。
8. 用 Mockito 为 `IngestProcessor` 或 `IngestRecoveryScheduler` 新增一个失败分支测试；再想一个验收脚本能覆盖、单测覆盖不了的场景。
9. 准备 Day 3：先用固定小语料/问题集设计检索评测，明确"Mock 向量不能评估语义召回"；如果要真实模型，先申请 Key 并设计不把 Key 写进仓库的注入方式。

## 15. 相关文档

- [学习手册](learning-guide.md)：Day 1 全流程、Day 2 异步入库、自测题与 Day 3+ 学习地图
- [架构说明](architecture.md)：模块、请求链路、设计取舍与规划
- [接口文档](api.md)：请求/响应/错误码/curl
- [数据模型](data-model.md)：表/索引/状态枚举/一致性
- [Day 1 验收报告](day1-report.md)：Day 1 历史验证证据
- [Day 2 验收报告](day2-report.md)：Day 2 验收证据、问题修复与已知限制
- [简历素材](resume-project.md)：当前能写与不能写的内容
