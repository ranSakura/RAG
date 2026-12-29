# 后端基础与项目回扣（RAG 知识库 · Day 1）

> 这份文档回答两个问题：**这些后端基础是什么、为什么重要**，以及**它们在本项目里具体落在哪一行行为上**。  
> 当前项目只完成 Day 1；文中所有关于 MQ 消费、Embedding、Elasticsearch 检索、LLM 对话的内容都明确标为"后续/规划"。  
> 配套：[README](../README.md)、[架构说明](architecture.md)、[接口文档](api.md)、[数据模型](data-model.md)、[Day 1 验收报告](day1-report.md)、[学习手册](learning-guide.md)、[简历素材](resume-project.md)。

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

横切关注点：配置（`application.yml` / `.env`）、异常处理（`@RestControllerAdvice`）、迁移（Flyway）、文件存储（`LocalFileStorage`）、容器（Docker Compose）、测试（JUnit/Mockito/验收脚本）。

**面试表达建议**：不要按"我用了 Spring Boot、MyBatis、MySQL"报菜名；按"一个请求从入口到数据库被哪些机制保障"讲。项目当前是一个**单体分层 Java 后端**，不要把它说成微服务或分布式系统。

## 2. HTTP、REST 与统一响应

### 2.1 请求和响应

- 请求：方法（GET/POST/PATCH/DELETE）、URL、请求头（`Authorization`、`Content-Type`、`X-Trace-Id`）、请求体（JSON 或 multipart）。
- 响应：状态码、响应头、响应体。
- 语义：
  - `GET` 查询，理论上幂等且无副作用；
  - `POST` 创建或执行动作（注册、登录、上传）；
  - `PATCH` 局部更新（本项目知识库 `name/description/visibility` 的白名单更新）；
  - `DELETE` 删除（本项目只允许删除没有未删除文档的知识库）。
- 查询参数用于过滤/分页（`page`、`size`），路径参数用于资源 id（`{kbId}`），JSON body 用于结构化输入；文件上传必须用 `multipart/form-data`，不是 JSON。

### 2.2 为什么本项目"HTTP 状态码总是 200，业务码在 body 里"？

本项目的统一响应是：

```json
{"code": 0, "message": "success", "data": {}, "traceId": "..."}
```

错误使用 HTTP 200 + 非 0 `code`（例如 4010、4030、4040、4090、6001）。这是**统一协议约定**，优点是前端和验收脚本只需处理一种响应格式，网关/客户端不因业务失败抛出传输层异常；缺点是：

- 仅看 HTTP 状态码的监控会漏掉 401/403/400 类错误，必须结合 `code`、日志或后续指标；
- 不符合严格的 REST/HTTP 语义（真正 REST 会把未认证映射到 401、无权限映射到 403、冲突映射到 409 等）。

这是项目有意做的取舍，**面试要主动说明**，不要说"HTTP 200 就代表成功"。`GlobalExceptionHandler` 对系统异常也只返回 HTTP 200 + 5000，真实线上应额外暴露 5xx 给监控或单独处理（可作为反问/改进点）。

### 2.3 分页

`PageResult<T>` 包含 `page`（从 1 开始）、`size`（1..100）、`total`、`records`。先单独查总数，再查当前页数据（`LIMIT/OFFSET`）。这对正确性和实现难度最友好；大表深分页的优化（游标分页/延迟关联）是后续可扩展话题，当前没有做。

### 2.4 接口文档

`springdoc` 自动读取 Controller 和 DTO 生成 OpenAPI JSON，Knife4j 提供 `/doc.html` 页面。注解是活文档，但**字段校验规则、业务异常与权限语义**仍需要手写说明；[api.md](api.md) 就是人工维护的契约，修改接口时要同步。

## 3. Spring Boot 与 Spring MVC

### 3.1 IoC 与依赖注入

- 容器管理对象（Bean）的创建、依赖和生命周期；本项目用构造器注入（Service 的依赖用 `private final` + 构造器）。
- 好处：依赖显式、容易写单测（直接 `new` Service 并传入 mock）、不容易出现循环依赖。
- `@Component` / `@Service` / `@RestController` 是语义化注解；`@Configuration` 里的 `@Bean` 用来装配第三方/需要手工配置的对象（如 `PasswordEncoder`、`SecurityFilterChain`、OpenAPI）。
- `@ConfigurationProperties(prefix = "security.jwt")` 把 `application.yml` 里的 `security.jwt.*` 绑定成 `JwtProperties`。

### 3.2 自动配置与 Starter

`spring-boot-starter-web` 带来 Spring MVC/Tomcat/Jackson；`spring-boot-starter-security` 带来安全过滤链；`mybatis-plus-boot-starter` 带来 MyBatis-Plus 自动配置；`spring-boot-starter-actuator` 带来健康检查。 Starter 减少了版本协调成本，但出问题时要知道**自动配置也是代码**：可以看条件注解、配置属性，必要时用配置覆盖。

### 3.3 MVC 请求处理链

`DispatcherServlet` 接住请求，经过 `HandlerMapping` 找到 Controller 方法；`HandlerMethodArgumentResolver` 把 body/path/query 变成参数；`HandlerMethodValidation`/`@Valid` 触发校验；返回值由 `HttpMessageConverter` 序列化为 JSON。

- **Filter** 在 Servlet 请求之前/之后，更适合安全、traceId、压缩。
- **Interceptor** 在 DispatcherServlet 内、Controller 前，适合 MVC 级别横切；`@ControllerAdvice` 处理 Controller 抛出的异常。
- 本项目使用 Filter（traceId、JWT）+ `@RestControllerAdvice`（异常），没有引入 AOP（日志/事务代理由 Spring 自身完成）。
- 文件上传的 `@RequestPart("file") MultipartFile file` 在参数解析阶段就会触发 multipart 解析；文件缺失/请求不是 multipart 会在进入 Service 之前被异常处理器接住（缺 part → 4001；multipart 解析类错误 → 6001）。

### 3.4 配置外部化

- `application.yml` 里写普通配置与 `${ENV:default}` 占位符；`.env` 不建议进版本库。
- 本项目使用 `spring.config.import: optional:file:./.env[.properties]` 从**当前工作目录**加载 `.env`；因此必须从仓库根目录启动，否则 `JWT_SECRET` 缺失，`JwtService` 的构造检查会让启动失败。
- 配置属性类（`JwtProperties`）负责绑定和校验；加密密钥/密码不能写死在代码/仓库中。
- **环境差异通过环境变量覆盖，不靠改代码**：本机验证用 MySQL 3307、Rabbit 管理台 15673；默认值仍是 3306/15672。

### 3.5 Spring 事务（当前用于两个写接口）

`@Transactional(rollbackFor = Exception.class)` 通过代理在方法前后开启/提交/回滚事务。关键知识：

1. **默认只对 RuntimeException / Error 回滚**，checked exception 不回滚；显式写 `rollbackFor = Exception.class` 避免遗漏。
2. **自调用不走代理**：同类中一个事务方法直接调用另一个 `@Transactional` 方法，内部调用的注解会失效（本项目的写服务被 Controller 和验收脚本从外部调用，当前不存在这个问题，面试常问）。
3. **方法要 public、类要被 Spring 代理**；private/final 方法的事务注解不会生效。
4. 事务内做远程调用/发 MQ/写文件会增加持有连接/锁的时间，也会产生"DB 回滚了，但外部副作用发生"的不一致。当前上传把文件写在事务内（失败用 catch 补偿删除），未来接 MQ 时要把事务与消息的关系讲清楚（Day 2 重点）。
5. **隔离级别**：MySQL 默认 REPEATABLE READ。本项目的上传事务内没有并发竞争的关键读；Day 5 后续实现统计/检索时再讨论快照与一致性。

`DocumentService.upload` 在一次事务里写 `kb_document` 和 `kb_ingest_task`，失败一起回滚；文件系统无法参与事务，因此 catch RuntimeException 后删除已保存的文件。该方案仍是最终一致/补偿，不是分布式事务；崩溃窗口的孤儿文件属于已知边界。

## 4. 数据库、SQL 与索引

### 4.1 Day 1 的表和访问

`V1__init.sql` 建 8 张表：用户、知识库、文档、chunk、入库任务、会话、消息、检索日志；Day 1 只读写：

- `kb_user`：注册 INSERT、登录/过滤器 SELECT、`kb_knowledge_base.owner_id` 的逻辑关联；
- `kb_knowledge_base`：CRUD、按 owner/visibility 过滤；
- `kb_document`：上传 INSERT、列表/详情 SELECT、`documentCount` 统计；
- `kb_ingest_task`：上传时 INSERT（`PENDING`，`attempt=0`，`max_attempts=3`）。

业务表没有物理外键；关联靠 `id`（应用自增）+ 索引 + 事务保证。没有外键简化了删除/迁移与测试，但**孤儿数据风险由应用承担**。例如删除知识库前必须检查是否存在未删除文档，正因为数据库不会替我们级联拒绝。没有 `deleted` 布尔位，文档状态枚举中的 `DELETED` 就是软删除语义（Day 1 还没有删除文档 API）。

### 4.2 索引

- 主键 `id BIGINT AUTO_INCREMENT`：InnoDB 聚簇索引，行数据与主键放一起。
- 唯一索引：`kb_user.username`、`kb_chunk(document_id, chunk_index)`（后者 Day 2+ 校验幂等时使用）；`kb_ingest_task.document_id` 只有普通联合索引，**没有唯一约束**，因为未来可能重试/重索引产生多条任务。索引既约束业务也有查询价值。
- 普通/联合索引：列表按 `owner_id`、`visibility`，文档按 `kb_id`/`created_at` 等；详见 [data-model.md](data-model.md)。
- 最左前缀：联合索引 `(kb_id, created_at)` 能支持 `WHERE kb_id=? ORDER BY created_at`，但不能只凭 `created_at` 高效查。设计索引时按真实查询模式，不要每列都建索引（写放大、空间、优化器负担）。
- 唯一索引在并发下提供**最终裁判**：`AuthService` 预查用户名后还要 catch `DuplicateKeyException`；未来 chunk/任务幂等也会用同样思路。

### 4.3 SQL 注入与 MyBatis-Plus

- MyBatis 的 `#{}` 是预编译参数（PreparedStatement），`${}` 是字符串拼接，有 SQL 注入风险，禁止把用户输入直接拼到 `${}`。
- MyBatis-Plus 的 `LambdaQueryWrapper` / `LambdaUpdateWrapper` 用方法引用生成列名，减少手写列名错误；但动态条件自己拼时要小心 OR/AND 括号。
- 本项目知识库更新用 LambdaUpdateWrapper 只 set 白名单字段；不把整个读出来的实体 `updateById` 写回，避免把旧字段覆盖掉（上一个项目的库存丢失更新教训）。

### 4.4 事务 ACID、隔离级别与 MVCC

- 原子性/一致性/隔离性/持久性；InnoDB 行锁与 MVCC 让读写可以并发。
- 脏读/不可重复读/幻读：MySQL 默认 REPEATABLE READ，普通 SELECT 使用一致性快照；`SELECT ... FOR UPDATE` 或 UPDATE/DELETE 走当前读/锁。
- 唯一索引冲突会在 INSERT 时立即报错，这是并发安全的关键机制（不要只依赖先查后插）。
- **不要照搬面试八股**：本项目当前没有高并发写入场景，重点是知道"约束/事务/唯一索引共同防止重复"，而不是声称使用了分布式锁/Seata。

### 4.5 Flyway

- 数据库结构用版本化 SQL 迁移（`src/main/resources/db/migration/V1__init.sql`），应用启动时自动执行；
- `flyway_schema_history` 表记录已经执行过的版本；**已应用的迁移文件不要直接修改**，改表结构要新增 `V2__xxx.sql`；
- 相比 Hibernate `ddl-auto=update`，Flyway 可审计、可复现，不会因为实体类改动悄悄改表；
- Day 1 启动时出现了 `Integer display width is deprecated` 警告（MySQL 8 对 `INT(11)` 这类显示宽度弃用）；它只是 SQL 方言警告，不影响迁移结果。后续建表可以去掉数字长度，减少警告。

### 4.6 时间与时区

- 数据库用 `DATETIME(6)`（微秒精度），Java 使用 `LocalDateTime` 作为实体字段；`application.yml` 设置 Jackson/全局时区为 `Asia/Shanghai`。
- 对外的 `createdAt/updatedAt` 用 `OffsetDateTime` 返回（带 `+08:00`）；`TimeUtils` 完成 LocalDateTime ↔ OffsetDateTime 的转换。
- 时区是后端常见事故来源：不要在数据库存字符串时间，不要让服务端/数据库/客户端默认时区不一致；跨时区系统优先存 UTC。

## 5. 认证、授权与安全

### 5.1 Authentication vs Authorization

- **认证（4010）**：你是谁？用户是否登录、token 是否有效。
- **授权（4030）**：你能不能做这件事？即使登录了，也不能改别人的 PRIVATE 知识库或上传文件。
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

## 6. 参数校验、异常与 traceId

### 6.1 Bean Validation

- DTO 的 `@NotBlank`、`@Size`、`@Pattern` 等是声明式规范；Controller 方法参数加 `@Valid` 触发。
- 多字段关系/业务规则（知识库从 PRIVATE 改 PUBLIC 是否允许、上传者是否所有者、文件是否超限）在 Service 里校验并抛 `BizException`。
- 建议：错误 message 写用户可理解的字段提示；Validation 批量错误当前取第一条字段错误（满足简单 API 场景，后续可返回所有字段错误）。

### 6.2 错误码设计

`ErrorCode` 枚举集中管理 code/message：0 成功；4001 通用参数；4010 未认证；4030 无权限；4040 不存在/隐藏；4090 冲突；4290（预留）；5000 系统；6xxx 业务/文档/模型/检索。统一错误码的好处是客户端/脚本能可靠断言；**新增错误码应更新 api.md**。

### 6.3 全局异常处理

- `BizException` 保留自己的 ErrorCode；
- `MethodArgumentNotValidException`/`BindException`/`ConstraintViolationException`、JSON 解析、请求方法/类型错误、缺失参数统一 4001；
- 上传相关：`MaxUploadSizeExceededException`/`MultipartException` → 6001；`MissingServletRequestPartException` → 4001；
- `NoResourceFoundException`（未匹配静态资源/路径）→ 4040；
- `DataIntegrityViolationException` → 4090；
- 兜底 `Exception` → 5000 并记录完整堆栈。

### 6.4 traceId 与 MDC

`TraceIdFilter` 在请求最前面生成/采纳 traceId，放入 SLF4J 的 MDC（`traceId`），响应头 `X-Trace-Id` 返回，请求结束清理。日志 pattern 包含 `%X{traceId}` 后，同一请求的多行日志可以串起来。

- 当前只在 HTTP 线程内有效；**MQ 消费者、异步线程池、定时任务不会自动继承 MDC**，Day 6 计划做跨线程/消息头传播；
- 不要把 traceId 当权限/幂等键——它只是可观测关联 ID。

## 7. 文件上传与本地存储

### 7.1 multipart 与限制

浏览器/客户端用 `multipart/form-data` 把文件作为 part 发送。Spring 的 multipart 配置限制单文件 20MB、单请求 21MB；请求解析阶段超限会抛异常，被映射为 6001；Service 再检查空文件/大小/文件名/扩展名做业务边界。

### 7.2 安全与存储

- **路径穿越**：`LocalFileStorage.resolveInsideBase` 先 normalize 再验证仍在 `baseDir` 内；
- **文件名**：服务端生成 `UUID.ext`，展示名单独保存；`FileNames` 做 basename 清洗、长度检查；
- **扩展名校验**：`pdf/docx/md/txt` 白名单；没有做 MIME 魔数/病毒扫描，面试要说明这是边界；
- **哈希**：以流式复制计算 SHA-256（避免把大文件一次性读入内存）；
- **异常语义**：IOException → 6002；已写入的部分文件会删除；上传失败（DB 异常）由 Service catch 删除已保存文件；
- **一致性**：文件系统 + DB 不是原子操作；当前是补偿方案，最坏情况进程崩溃留下孤儿文件；后续可加清理任务/对象存储；
- **目录外配置**：`app.storage-dir` 由 `APP_STORAGE_DIR` 覆盖，测试用临时目录（`LocalFileStorageTest` 用 `@TempDir`）。

## 8. 日志、Actuator 与可观测性

- 日志：SLF4J + Logback；通过 `logging.pattern` 格式包含 traceId；接口关键路径打 info/error；不记录敏感信息。日志是事后排障的第一工具。
- Actuator：当前暴露 `health`（含 db/redis/rabbit/diskSpace 等健康指示器）和 `info`；`server.tomcat.mbeanregistry.enabled=true` 以便暴露 Tomcat 指标。生产要把 metrics/Prometheus 接入（Day 6），并对敏感端点做鉴权/暴露控制。
- Metrics/Tracing：Day 6/后续可接 Micrometer + Prometheus + OpenTelemetry；当前没有完整链路追踪。

## 9. Docker Compose 环境

| 服务 | 镜像 | 本机端口（本次验证） | 当前用途 |
|---|---|---|---|
| mysql | mysql:8.0 | 3307→3306 | Day 1 唯一业务使用的中间件 |
| redis | redis:7.2-alpine | 6379→6379 | Day 2+ 预留 |
| rabbitmq | rabbitmq:3.13-management-alpine | 5672→5672，15673→15672 | Day 2 异步任务预留给 |
| elasticsearch | elasticsearch:8.11.4 | 9200→9200 | Day 3 检索预留 |

- Compose 用 `.env` 做变量替换（默认 3306/15672；本机为避让其他项目改成 3307/15673）。
- 数据保存在命名卷（本地开发可删除容器保留/重建）；健康检查让启动顺序更可控，但 Spring 启动前仍应先让容器 healthy。
- 端口冲突、Docker Desktop named pipe 权限、Windows 保留端口、PowerShell 把原生命令 stderr 当错误，都是 Windows 本地开发的常见坑；要看 `docker compose ps` 的真实状态而不是只看退出码。

## 10. 测试：单元、集成、验收

- **单元测试**：不启动 Spring，用 JUnit 5 + Mockito 验证 Service 业务逻辑/边界；本项目 6 个测试类 26 个用例。优点快、稳定；缺点不验证 SQL、事务、过滤器链、JSON 序列化和真实数据库约束。
- **集成/端到端验收**：`scripts/day1-acceptance-test.py` 启动真实应用，通过 HTTP 验证认证、权限、上传、异常与数据库/文件系统状态；26 项通过。它依赖 Docker MySQL 校验，因此脚本提供 `--skip-db-check`。
- **测试的边界**：当前没有 Testcontainers、没有 MQ/ES 真实链路测试、没有并发上传测试、没有覆盖率门禁；这些是后续计划。
- **Mockito 配置**：本机 JVM 下默认 inline mock maker self-attach 失败，测试资源写 `mock-maker-subclass`；这是环境兼容性处理，面试可提"测试基础设施问题"但要能解释根因与影响。
- **测试数据清洁**：验收脚本使用时间戳用户名，但不会清理；本地测试库会积累数据；CI 应该用独立/临时数据库。当前没有 CI。

## 11. Day 2+ 需要提前建立的基础概念（尚未实现）

### 11.1 消息队列（RabbitMQ）

- 为什么用 MQ：解耦上传请求与耗时的解析、切块、Embedding、索引；削峰；重试。
- 基础：exchange / queue / binding / routing key、producer、consumer、ACK/NACK、publisher confirm/return、prefetch、死信交换机/死信队列。
- 可靠性：至少一次投递 → 消费者幂等（状态 CAS/唯一键/去重表）；不要直接说"MQ 保证不丢"。
- DB 与消息一致性：本地消息表/Outbox、事务后发送、失败补偿/扫描；本项目 Day 2/6 计划实现。

### 11.2 Redis

本项目当前仅启动 Redis，未用于业务。后续可能用于缓存/限流/会话等；学习时先掌握 key 设计、TTL、缓存穿透/击穿/雪崩、原子操作与 Lua，而不是套"缓存"两个字。

### 11.3 RAG 与 LLM（后续核心）

- 文档解析（Tika/PDFBox）、切片（chunk size/overlap）、Embedding、向量索引；
- Elasticsearch 8：倒排索引/BM25、dense_vector/kNN、RRF 融合、Rerank；
- Prompt、上下文窗口、token 计费、SSE 流式输出、引用校验、拒答、Prompt Injection；
- 评测：固定语料和问题集、Hit@k、Recall@k、MRR、引用准确率/覆盖率、拒答正确率、P95 延迟、成本。详见 [learning-guide.md](learning-guide.md)。

### 11.4 其他

- 限流（令牌桶/滑窗）、幂等、可观测性（Prometheus/OTel）、CI、Testcontainers；
- 这些是后续阶段；当前文档已经把它们放在路线图中，**不代表已实现**。

## 12. 高频基础问题（速答）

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
12. **HTTP 200 全是成功吗？** 不是，看业务 `code`；这是项目协议约定。
13. **Actuator health UP 代表业务没问题吗？** 不代表；它只检查组件健康，不验证权限、上传逻辑、数据正确性；验收脚本覆盖业务流。
14. **什么是幂等？** 同一请求重复执行，结果一致（或效果只发生一次）；登录/注册的唯一约束、未来文档任务状态 CAS 都涉及。
15. **这个项目当前能声称实现 RAG 吗？** 不能。只有 Day 1 底座 + 上传/任务落库；解析、检索、生成、评测均未实现。

## 13. 学习路径与练习

1. 先读 [learning-guide.md](learning-guide.md) 第 3、4 节，亲自用 curl 运行注册→登录→建 KB→上传→查文档。
2. 阅读 `AuthController` → `AuthService` → `JwtService` → `JwtAuthenticationFilter` → `SecurityConfig` 的调用链，在笔记中画出过滤链。
3. 阅读 `DocumentService.upload`，尝试回答：如果第 2 次 INSERT 失败，磁盘上的文件会怎样？如果进程在两次 INSERT 后崩溃，会发生什么？如果同时上传同名文件，会不会覆盖？
4. 阅读 `V1__init.sql`，为目标查询写出对应索引并思考为什么；用 MySQL `EXPLAIN` 观察。
5. 修改一个小功能（例如给知识库加 `tags` 字段）走完整流程：新增 Flyway 迁移 → 改实体/DTO/Service → 改 API 文档和测试。不要直接改 `V1__init.sql`。
6. 用 Mockito 为 `AuthService` 新增一个测试；用验收脚本验证真实行为。
7. 把 Day 2 的异步链路设计画成时序图；提前想清楚"消息重复/消费失败/数据库状态 CAS"三个问题。

## 14. 相关文档

- [学习手册](learning-guide.md)：Day 1 全流程、自测题与 Day 2+ 学习地图
- [架构说明](architecture.md)：模块、请求链路、设计取舍与规划
- [接口文档](api.md)：请求/响应/错误码/curl
- [数据模型](data-model.md)：表/索引/状态枚举/一致性
- [Day 1 验收报告](day1-report.md)：实际验证证据
- [简历素材](resume-project.md)：当前能写与不能写的内容
