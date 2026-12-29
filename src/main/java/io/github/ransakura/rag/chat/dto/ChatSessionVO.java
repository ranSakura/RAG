package io.github.ransakura.rag.chat.dto;

import io.github.ransakura.rag.chat.entity.ChatSession;
import io.github.ransakura.rag.common.util.TimeUtils;

import java.time.OffsetDateTime;

public record ChatSessionVO(
        Long id,
        Long kbId,
        String title,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt
) {

    public static ChatSessionVO from(ChatSession session) {
        return new ChatSessionVO(
                session.getId(),
                session.getKbId(),
                session.getTitle(),
                TimeUtils.toOffset(session.getCreatedAt()),
                TimeUtils.toOffset(session.getUpdatedAt())
        );
    }
}
