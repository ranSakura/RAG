# Learning guide: Day 1 environment

## 3. Day 1 环境与启动

### 3.1 目录

```text
RAG/
├── pom.xml                      # 0.4.0；AMQP、Tika、PDFBox、Spring RestClient、jjwt、knife4j（Redis/ES 官方客户端依赖存在，但 Redis 未使用、ES 走 Spring RestClient）
├── docker-compose.yml
├── .env.example
├── src/main/java/io/github/ransakura/rag/
│   ├── RagApplication.java
│   ├── auth/        # JWT 认证
│   ├── kb/          # 知识库（含 requireReadableForRetrieval）
│   ├── document/    # 文档上传与本地存储、解析、切块、chunk 查询
│   ├── ingest/      # 入库任务、MQ 发布/消费、处理器、生命周期、恢复调度
│   ├── embedding/   # Embedding Provider（Mock / OpenAI 兼容）
│   ├── search/      # ES 写入 EsChunkIndexer、查询 EsChunkSearcher/EsRetrievalQueryBuilder、索引初始化
│   ├── retrieval/   # 检索 Controller/Service、RRF、Rerank Client、DTO
│   ├── chat/        # 会话/消息、Prompt/Citation、ChatClient（Mock/OpenAI 兼容）、SSE stream
│   ├── common/      # 公共返回/异常/追踪
│   └── config/      # Security / MyBatis-Plus / OpenAPI / 自动填充 / Retrieval、Rerank、Chat 配置
├── src/main/resources/
│   ├── application.yml
│   └── db/migration/V1__init.sql、V2__ingest_publish_attempts.sql   # Day 3/4 没有新增迁移
├── src/test/java...
├── scripts/day1-acceptance-test.py、day2-acceptance-test.py、day3-acceptance-test.py、day4-acceptance-test.py
└── docs/
```

### 3.2 配置的"坑点"

1. `application.yml` 使用 `spring.config.import: optional:file:./.env[.properties]`，所以**必须在仓库根目录启动**；否则 `.env` 读不到，`JWT_SECRET` 等变量会缺失；`JwtService` 构造时会因为密钥不足 32 字节而失败。
2. `.env` 被 `.gitignore` 忽略，仓库只保留 `.env.example`。
3. 本地验证端口：MySQL 3307、Rabbit 管理台 15673；默认端口被同机另一项目占用。`.env.example` 仍是标准端口 3306/15672，不要把本机端口硬编码进代码。
4. Compose 的四个服务：mysql、redis、rabbitmq、elasticsearch。**Day 4 业务实际连接 MySQL、RabbitMQ、Elasticsearch；Redis 仍只是随环境启动，业务代码没有使用**（限流/缓存/会话共享仍是规划）。验收前要求全部 healthy，因为后续阶段会继续使用。
5. **Docker 命令在沙箱里可能报 named pipe 权限错误**；执行 `docker`、`git push` 等外部操作需要相应的权限。PowerShell 会把原生命令写到 stderr 的进度信息当成 `NativeCommandError`，因此不能仅凭退出码 1 判断 Compose 失败，要看 `docker compose ps`。
6. Day 2 新增配置都有默认值：`EMBEDDING_PROVIDER=mock`（不配 Key 也能跑通入库，但向量没有语义）、`CHUNK_SIZE=600`、`CHUNK_OVERLAP=80`、`ES_INDEX=kb_chunks`、`ES_URL=http://127.0.0.1:9200`。真实 OpenAI 兼容 Provider 必须同时配置 `EMBEDDING_BASE_URL` / `EMBEDDING_API_KEY` / `EMBEDDING_MODEL`，缺一个就会以 `type=config` 失败且不重试。
7. 列表以 `.env.example` 为准；本机端口由 `.env` 覆盖，代码里不写死。改 `EMBEDDING_DIM` 之前先想清楚：ES mapping 的 `dense_vector.dims` 是在首次建索引时按当时配置生成的，已有索引不会自动改 mapping。
8. **Day 3 新增配置都有默认值**：`TOP_K=5`、`RETRIEVAL_CANDIDATE_SIZE=20`、`RETRIEVAL_RRF_K=60`、`RETRIEVAL_MIN_VECTOR_SCORE=0.75`、`RERANK_ENABLED=false`（`RERANK_BASE_URL/API_KEY/MODEL` 默认空）、`RERANK_TIMEOUT_SECONDS=10`。检索默认不访问任何外部服务；**启用 Rerank 但没有可用 base-url 时，调用会以 6003 失败**（请求显式 `rerank=true` 而 `RERANK_ENABLED=false` 时返回 6003「Rerank 服务未启用」）。
9. **Day 4 新增配置都有默认值**：`LLM_PROVIDER=mock`（`LLM_BASE_URL/API_KEY/MODEL` 默认空）、`LLM_TEMPERATURE=0.2`、`LLM_MAX_TOKENS=1024`、`LLM_TIMEOUT_SECONDS=60`、`LLM_HISTORY_ROUNDS=3`、`LLM_HISTORY_MAX_TOKENS=800`、`CHAT_REFUSAL_TEXT=知识库中没有足够依据`、`CHAT_SSE_TIMEOUT_MS=120000`、`LLM_MOCK_DELAY_MS=10`、`LLM_MOCK_CHUNK_CHARS=8`、`LLM_MOCK_FAILURE_COUNT=0`。`LLM_PROVIDER` 只支持 `mock` 与 `openai`（其他值会 6003）；真实 `openai` 必须同时配置 base-url/api-key/model，缺一个会 6003。
10. 真实 Embedding/LLM/Rerank 的 Key 只通过 `.env`/环境变量注入，不能提交到仓库或写进文档；默认 `mock` 保证本地与验收不依赖外部网络，但也意味着验收数字不代表真实模型效果。

### 3.3 启动顺序

```text
docker compose up -d
  → MySQL / Redis / RabbitMQ / Elasticsearch（全部 healthy）
  → Spring Boot 启动
      → 读取 .env
      → 连接 MySQL（rag_kb）
      → Flyway 应用 V1__init.sql、V2__ingest_publish_attempts.sql（Day 3/4 无新迁移）
      → MyBatis-Plus 装配
      → RabbitMQ 声明 rag.ingest.exchange / rag.ingest.queue / DLX / DLQ，启动消费者（prefetch=4）
      → Security 过滤链装配 JwtAuthenticationFilter（放行 ASYNC/ERROR 分派）
      → 恢复调度器（每 60 秒扫描一次）
      → chatStreamExecutor（SSE 专用线程池，core 2 / max 8 / queue 50）
      → EsIndexInitializer 调 ensureIndex 尝试创建 kb_chunks（失败只 warn，首次写入再重试）
      → Tomcat 8080
  → 首次成功入库时按需创建 ES 索引 kb_chunks（ensureIndex）；检索路径本身不建索引
```

各 Bean 的初始化先后由 Spring 决定，上图只表达依赖关系；验收前先确认 `docker compose ps` 全部 healthy、应用 `/actuator/health` 为 UP。Day 2/3/4 验收脚本不直接连 MySQL，ES/RabbitMQ 检查走 HTTP（见 5.3）；`/actuator/health` 只反映 Boot 自动配置组件，不代表检索/LLM/Rerank 可用。
