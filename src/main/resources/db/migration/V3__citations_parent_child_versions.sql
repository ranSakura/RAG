-- 引用定位、父子切片、自动摘要与文档版本。
-- 旧数据保持可读：parent_content 为空时按原 chunk 内容回答；paragraph_no 为空时前端不突出段落。

ALTER TABLE kb_document
    ADD COLUMN summary VARCHAR(2000) NULL AFTER chunk_count,
    ADD COLUMN active_version_id BIGINT NULL AFTER summary;

ALTER TABLE kb_chunk
    ADD COLUMN paragraph_no INT NULL AFTER chunk_index,
    ADD COLUMN parent_content TEXT NULL AFTER content;

ALTER TABLE kb_ingest_task
    ADD COLUMN version_id BIGINT NULL AFTER document_id,
    ADD COLUMN chunk_size INT NULL AFTER version_id,
    ADD COLUMN chunk_overlap INT NULL AFTER chunk_size,
    ADD COLUMN parent_size INT NULL AFTER chunk_overlap;

CREATE TABLE kb_document_version (
    id BIGINT NOT NULL AUTO_INCREMENT,
    kb_id BIGINT NOT NULL,
    document_id BIGINT NOT NULL,
    version_no INT NOT NULL,
    file_name VARCHAR(255) NOT NULL,
    file_ext VARCHAR(10) NOT NULL,
    mime_type VARCHAR(128) NULL,
    file_size BIGINT NOT NULL,
    file_sha256 CHAR(64) NOT NULL,
    storage_key VARCHAR(512) NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    chunk_count INT NOT NULL DEFAULT 0,
    summary VARCHAR(2000) NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    activated_at DATETIME(6) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_doc_version_no (document_id, version_no),
    KEY idx_version_doc_created (document_id, created_at),
    KEY idx_version_kb (kb_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- 已有文档作为 v1 回填，避免版本列表为空；旧文档摘要由后续按需生成或手动重建。
INSERT INTO kb_document_version (
    kb_id, document_id, version_no, file_name, file_ext, mime_type, file_size,
    file_sha256, storage_key, status, chunk_count, created_at, updated_at, activated_at
)
SELECT kb_id, id, 1, file_name, file_ext, mime_type, file_size,
       file_sha256, storage_key, status, chunk_count, created_at, updated_at,
       CASE WHEN status = 'READY' THEN COALESCE(indexed_at, updated_at) ELSE NULL END
FROM kb_document;

UPDATE kb_document d
    JOIN kb_document_version v ON v.document_id = d.id AND v.version_no = 1
SET d.active_version_id = CASE WHEN d.status = 'READY' THEN v.id ELSE NULL END;

UPDATE kb_chunk SET paragraph_no = 1 WHERE paragraph_no IS NULL;
