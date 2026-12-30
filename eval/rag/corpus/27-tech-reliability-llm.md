# Technical notes: reliability, SSE, refusals, LLM client

## 幂等与重复消费

消息队列的至少一次投递可能导致重复消费，因此消费者需要幂等。常用方法包括：先按业务唯一键查询，如果已存在就直接确认；数据库唯一索引兜底；更新状态时附带状态条件，例如只允许从 PENDING 改成 PROCESSING；消息中携带任务 ID 与业务 ID，处理前先 CAS 认领任务。幂等不是加锁，而是保证同一业务操作重复执行的结果一致，并区分消息重投、业务重试和用户重复提交。

## Outbox 本地消息表

Outbox 本地消息表用于解决本地数据库事务提交和向消息队列发送事件不能原子完成的双写问题。业务数据与待发送消息在同一数据库事务中写入，再由后台任务扫描并投递消息，投递成功后标记已发送。它只能解决本地事务与消息发送之间的一致性，不能解决 Redis 预扣与 MQ 的跨系统原子性，也不能自动解决消费者重复，需要配合幂等和重试。

## RabbitMQ 发布确认与 return 回调

RabbitMQ 的 publisher confirm 确认消息是否到达交换机，Broker 通过 ACK 或 NACK 回调告诉生产者结果。消息发送时设置 mandatory 和 return 回调，可以收到消息到达交换机但无法路由到队列的退回通知。confirm 处理的是消息是否被 Broker 接收，return 处理的是路由不可达，两者关注点不同。生产者可以等待两者并结合超时，超时消息可能已经成功也可能没有，需要幂等消费和对账。

## SSE 流式回答

SSE 适合服务端向浏览器单向推送文本。本项目的流式事件顺序是：先连续发送多个 delta 正文增量，然后发送 citations 引用列表，最后发送 done 结束事件。如果生成过程中出现异常，会发送 error 事件。客户端断开连接时，服务端应取消上游模型请求，停止推送，并记录日志；不完整回答不写入助手消息。检索和权限校验在建立流之前完成，失败时直接返回普通 JSON 错误响应。SSE 的响应头应禁用缓存，并关闭代理缓冲。

## 无依据拒答

如果检索没有命中任何文档，或者没有达到相关性阈值，系统应拒答，而不是让大模型凭空回答。拒答时不调用 LLM，直接返回固定文案“知识库中没有足够依据”，引用为空，token 用量为 0。流式模式下同样先推送拒答文本，再发送空的 citations 列表和 done 事件。拒答来源仍应作为助手消息保存，便于回溯历史。拒答的目标是降低幻觉，不能保证覆盖所有知识盲区。

## OpenAI 兼容 LLM 调用

项目默认的 LLM Provider 是 Mock，用于单元测试和离线验收。要调用真实模型，可把 LLM_PROVIDER 设为 openai，并配置 LLM_BASE_URL、LLM_API_KEY、LLM_MODEL。OpenAiCompatibleChatClient 会向 baseUrl 加上 /chat/completions 发送流式请求。请求中 stream_options.include_usage 设为 true 后，服务端会在最后的流式 chunk 返回 token 用量。DeepSeek 使用 deepseek-flash 模型，测试时注意兼容流式增量和空 choices 的 usage chunk。
