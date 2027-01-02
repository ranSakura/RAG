# RAG 知识库问答系统

基于 Java 17 / Spring Boot 3.2 的多用户 RAG 后端：文档经 RabbitMQ 异步入库，支持父子切片、Elasticsearch BM25 + kNN 混合检索、可选 Rerank 和带可回溯引用的 SSE 流式问答；配套 Vue 3 + PDF.js 查看台。

项目地址：<https://github.com/ranSakura/RAG>

## 能做什么

**检索与问答**

- 混合检索：Elasticsearch BM25 与 kNN 双路召回，应用层 RRF（`k=60`）融合，支持可选 BGE Rerank 与 grounding 判定。
- 可回溯回答：无依据时返回固定拒答，不调用 LLM；回答通过 SSE 输出，引用带文档、章节、页码、段落序号和原文 `quote`，可在查看台中定位高亮。
- 多轮与权限：会话归属于用户，历史消息持久化；知识库按 owner 与 `PRIVATE/PUBLIC` 控制读写，检索只覆盖当前用户可读的 READY 文档。

**文档与知识**

- 异步入库：PDF / DOCX / Markdown / TXT 经 RabbitMQ 解析、父子切片、Embedding 后写入 Elasticsearch；MySQL 任务状态机负责重试、失败清理与定时恢复。
- 摘要与版本：入库时生成文档摘要（模型失败时回退抽取式摘要）；每个版本保存完整文件和元数据，支持版本列表、上传新版本与回滚到 READY 版本。
- 参数重建：通过 reindex 调整 `chunkSize`、`chunkOverlap`、`parentSize`，便于比较不同切片配置下的检索效果。

**查看台**

- Vue 3 + Vite + PDF.js，覆盖登录、知识库、文档上传/摘要/切片、PDF 与文本预览、版本历史/回滚、检索结果、SSE 问答和引用跳转高亮。

## 快速开始（源码）

前置要求：JDK 17、Docker（MySQL、RabbitMQ、Elasticsearch）、Node.js 22.13+ 与 pnpm 11.28.5（查看台）、Python 3（可选，评测）。以下命令在仓库根目录执行。

```powershell
Copy-Item .env.example .env
docker compose up -d
.\mvnw.cmd clean package -DskipTests
java -jar target\rag-knowledge-base.jar
```

后端默认启动在 `http://127.0.0.1:8080`。首次启动时 Flyway 自动执行 V1–V3 迁移；默认使用 Mock Embedding/LLM 可直接跑通业务链路。接入真实模型和 Rerank、修改端口见[配置与运行](docs/配置与运行.md)。

查看台单独启动：

```powershell
cd frontend
pnpm install
pnpm dev
```

打开 `http://127.0.0.1:5173`；开发代理默认指向 `http://127.0.0.1:8080`，请先启动后端。Linux / macOS 可将 `.\mvnw.cmd` 换成 `./mvnw`、`Copy-Item` 换成 `cp`。

## 项目结构（骨架）

```text
RAG/
├─ src/main/java/       认证、知识库、文档切分、检索与问答后端
├─ src/main/resources/  配置、Flyway V1–V3、提示词
├─ frontend/            Vue 3 + Vite + PDF.js 查看台
├─ scripts/             固定 60 题与自动评测脚本
├─ eval/rag/            评测数据、固定集结果与自动评测报告
├─ docs/                架构、配置与评测文档
└─ docker-compose.yml   本地依赖编排
```

## 文档

| 文档 | 里面有什么 |
| --- | --- |
| [架构与设计](docs/架构与设计.md) | 组件架构、核心时序、父子切片、检索与 grounding、数据模型、失败案例和已知边界 |
| [配置与运行](docs/配置与运行.md) | 环境变量、基础设施、模型/Rerank、查看台启动、23 个接口 |
| [测试与评测](docs/测试与评测.md) | 固定 60 题、自动评测脚本、运行方式与样本边界 |
| [自动评测报告](eval/rag/auto/auto-eval-report.md) | 最近一次 8 题自动评测的数据集与结果 |

## 注意

- 默认配置使用 Mock Embedding/LLM；自动摘要和真实问答需要在 `.env` 中配置模型，`HYBRID_RERANK` 需要启用 Rerank。
- PDF 当前按页解析，不包含 OCR、复杂表格结构和精确段落坐标；引用是编号与位置校验，不代表逐句语义蕴含。
- 单向本地存储、无高可用与多租户隔离方案，当前定位为个人项目和面试演示系统，不是生产部署方案。
