# OpenAI 兼容 LLM 调用

项目默认的 LLM Provider 是 Mock，用于单元测试和离线验收。要调用真实模型，可把 LLM_PROVIDER 设为 openai，并配置 LLM_BASE_URL、LLM_API_KEY、LLM_MODEL。OpenAiCompatibleChatClient 会向 baseUrl 加上 /chat/completions 发送流式请求。请求中 stream_options.include_usage 设为 true 后，服务端会在最后的流式 chunk 返回 token 用量。DeepSeek 使用 deepseek-flash 模型，测试时注意兼容流式增量和空 choices 的 usage chunk。