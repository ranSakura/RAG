# ES 索引与字段映射

本项目的 Elasticsearch 索引名是 kb_chunks，用于存放切块和向量。文档的 _id 使用 documentId:chunkIndex 的格式，例如 22:0，便于定位来源。content 和 documentName 使用中文分析器，contentEmbedding 是 dense_vector，维度 1024，相似度为 cosine。Elasticsearch 的字段 analyzer 在索引创建后不能直接修改，修改为 IK 等分析器需要删除并重建索引，然后重新写入全部切块。删除索引后，应在应用启动时自动创建新索引。