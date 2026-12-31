package io.github.ransakura.rag.document.dto;

import io.github.ransakura.rag.common.util.TimeUtils;
import io.github.ransakura.rag.document.entity.DocumentVersion;

import java.time.OffsetDateTime;

public record DocumentVersionVO(
        Long id,
        Long documentId,
        Integer versionNo,
        String fileName,
        String fileExt,
        Long fileSize,
        String status,
        Integer chunkCount,
        String summary,
        boolean active,
        OffsetDateTime createdAt,
        OffsetDateTime activatedAt
) {

    public static DocumentVersionVO from(DocumentVersion version, Long activeVersionId) {
        return new DocumentVersionVO(
                version.getId(),
                version.getDocumentId(),
                version.getVersionNo(),
                version.getFileName(),
                version.getFileExt(),
                version.getFileSize(),
                version.getStatus(),
                version.getChunkCount(),
                version.getSummary(),
                activeVersionId != null && activeVersionId.equals(version.getId()),
                TimeUtils.toOffset(version.getCreatedAt()),
                TimeUtils.toOffset(version.getActivatedAt())
        );
    }
}
