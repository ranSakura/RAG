package io.github.ransakura.rag.common.web;

import java.util.List;

/**
 * 统一分页响应结构。page 从 1 开始。
 */
public record PageResult<T>(int page, int size, long total, List<T> records) {

    public static <T> PageResult<T> of(int page, int size, long total, List<T> records) {
        return new PageResult<>(page, size, total, records);
    }
}
