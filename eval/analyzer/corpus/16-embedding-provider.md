# Embedding 接入

文档入库时，EmbeddingService 会把切块按批次调用 EmbeddingProvider，默认使用 Mock 以便测试，也可以切换为 OpenAI 兼容接口。OpenAI 兼容实现向 /embeddings 发送 model 与 input 字段。硅基流动上的 BAAI/bge-m3 输出维度为 1024，单条输入最多 8192 token，一次请求最多 32 条，本项目每批 16 条是安全的。EmbeddingService 会校验返回向量维度与配置的 EMBEDDING_DIM 是否一致，失败时按配置重试。