package io.github.ransakura.rag.auth.dto;

import io.github.ransakura.rag.auth.entity.User;
import io.github.ransakura.rag.common.util.TimeUtils;

import java.time.OffsetDateTime;

public record UserView(Long id, String username, String status, OffsetDateTime createdAt) {

    public static UserView from(User user) {
        return new UserView(user.getId(), user.getUsername(), user.getStatus(), TimeUtils.toOffset(user.getCreatedAt()));
    }
}
