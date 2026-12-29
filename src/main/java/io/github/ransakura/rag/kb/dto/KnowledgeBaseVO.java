package io.github.ransakura.rag.kb.dto;

import io.github.ransakura.rag.common.util.TimeUtils;
import io.github.ransakura.rag.kb.entity.KnowledgeBase;

import java.time.OffsetDateTime;

public record KnowledgeBaseVO(
        Long id,
        String name,
        String description,
        String visibility,
        Long ownerId,
        long documentCount,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt
) {

    public static KnowledgeBaseVO from(KnowledgeBase kb, long documentCount) {
        return new KnowledgeBaseVO(
                kb.getId(),
                kb.getName(),
                kb.getDescription(),
                kb.getVisibility(),
                kb.getOwnerId(),
                documentCount,
                TimeUtils.toOffset(kb.getCreatedAt()),
                TimeUtils.toOffset(kb.getUpdatedAt())
        );
    }
}
