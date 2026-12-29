package io.github.ransakura.rag.document.dto;

import io.github.ransakura.rag.common.util.TimeUtils;
import io.github.ransakura.rag.document.entity.Chunk;

import java.time.OffsetDateTime;

public record ChunkVO(
        Long id,
        Integer chunkIndex,
        String content,
        Integer tokenCount,
        String sectionPath,
        Integer pageNo,
        OffsetDateTime createdAt
) {

    public static ChunkVO from(Chunk chunk) {
        return new ChunkVO(
                chunk.getId(),
                chunk.getChunkIndex(),
                chunk.getContent(),
                chunk.getTokenCount(),
                chunk.getSectionPath(),
                chunk.getPageNo(),
                TimeUtils.toOffset(chunk.getCreatedAt())
        );
    }
}
