ALTER TABLE kb_ingest_task
    ADD COLUMN publish_attempts INT NOT NULL DEFAULT 0 AFTER max_attempts;
