package io.github.ransakura.rag.document.enums;

public enum DocumentStatus {
    PENDING,
    PARSING,
    CHUNKING,
    EMBEDDING,
    INDEXING,
    READY,
    FAILED,
    DELETING,
    DELETED
}
