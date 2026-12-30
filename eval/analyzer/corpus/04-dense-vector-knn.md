# 向量检索与 kNN

dense_vector 字段用于存储稠密向量，可以设置维度 dims 和相似度函数 similarity，例如 cosine。检索时 Elasticsearch 的 kNN 查询会寻找查询向量附近最相似的文档。kNN 通常使用近似最近邻算法，例如 HNSW，通过图索引加速搜索，因此是近似结果，不保证与暴力计算的精确 topK 完全一致。相似度模式为 cosine 时，向量得分是余弦相似度；向量维度必须与写入的 embedding 维度一致。