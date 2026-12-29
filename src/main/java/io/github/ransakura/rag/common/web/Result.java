package io.github.ransakura.rag.common.web;

import io.github.ransakura.rag.common.error.ErrorCode;
import io.github.ransakura.rag.common.trace.TraceContext;

/**
 * 统一响应体。业务错误统一使用 HTTP 200 + 非 0 code 表达。
 */
public record Result<T>(int code, String message, T data, String traceId) {

    public static <T> Result<T> success(T data) {
        return success(ErrorCode.SUCCESS.getMessage(), data);
    }

    public static <T> Result<T> success(String message, T data) {
        return new Result<>(ErrorCode.SUCCESS.getCode(), message, data, TraceContext.currentTraceId());
    }

    public static <T> Result<T> success() {
        return success(null);
    }

    public static <T> Result<T> fail(ErrorCode errorCode) {
        return fail(errorCode.getCode(), errorCode.getMessage());
    }

    public static <T> Result<T> fail(ErrorCode errorCode, String message) {
        return fail(errorCode.getCode(), message);
    }

    public static <T> Result<T> fail(int code, String message) {
        return new Result<>(code, message, null, TraceContext.currentTraceId());
    }
}
