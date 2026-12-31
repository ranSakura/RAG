package io.github.ransakura.rag.document.dto;

import io.github.ransakura.rag.common.util.TimeUtils;
import io.github.ransakura.rag.document.entity.Chunk;

import java.time.OffsetDateTime;

public record ChunkVO(
        Long id,
        Integer chunkIndex,
        Integer paragraphNo,
        String content,
        String parentContent,
        Integer tokenCount,
        String sectionPath,
        Integer pageNo,
        OffsetDateTime createdAt
) {

    public static ChunkVO from(Chunk chunk) {
        return new ChunkVO(
                chunk.getId(),
                chunk.getChunkIndex(),
                chunk.getParagraphNo(),
                chunk.getContent(),
                chunk.getParentContent(),
                chunk.getTokenCount(),
                chunk.getSectionPath(),
                chunk.getPageNo(),
                TimeUtils.toOffset(chunk.getCreatedAt())
        );
    }
}
