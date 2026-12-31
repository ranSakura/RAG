package io.github.ransakura.rag.document.dto;

import io.github.ransakura.rag.common.util.TimeUtils;
import io.github.ransakura.rag.document.entity.Document;

import java.time.OffsetDateTime;

public record DocumentVO(
        Long id,
        Long kbId,
        String fileName,
        String fileExt,
        String mimeType,
        Long fileSize,
        String status,
        String errorMessage,
        Integer chunkCount,
        String summary,
        Long activeVersionId,
        Integer retryCount,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt,
        OffsetDateTime indexedAt
) {

    public static DocumentVO from(Document document) {
        return new DocumentVO(
                document.getId(),
                document.getKbId(),
                document.getFileName(),
                document.getFileExt(),
                document.getMimeType(),
                document.getFileSize(),
                document.getStatus(),
                document.getErrorMessage(),
                document.getChunkCount(),
                document.getSummary(),
                document.getActiveVersionId(),
                document.getRetryCount(),
                TimeUtils.toOffset(document.getCreatedAt()),
                TimeUtils.toOffset(document.getUpdatedAt()),
                TimeUtils.toOffset(document.getIndexedAt())
        );
    }
}
