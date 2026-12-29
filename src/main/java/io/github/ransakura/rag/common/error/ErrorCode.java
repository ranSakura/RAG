package io.github.ransakura.rag.common.error;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * 统一业务错误码。HTTP 状态码统一为 200，业务结果由 code 表达；
 * SSE 场景通过 event:error 表达同样含义的错误码。
 */
@Getter
@RequiredArgsConstructor
public enum ErrorCode {

    SUCCESS(0, "success"),

    PARAM_ERROR(4001, "参数校验失败"),
    UNAUTHORIZED(4010, "未登录或 Token 无效"),
    FORBIDDEN(4030, "无权限访问该资源"),
    NOT_FOUND(4040, "资源不存在"),
    CONFLICT(4090, "请求冲突或当前状态不允许该操作"),
    TOO_MANY_REQUESTS(4290, "请求过于频繁，请稍后重试"),
    SYSTEM_ERROR(5000, "系统异常，请稍后重试"),

    DOCUMENT_UNSUPPORTED(6001, "文档类型不支持或文件超出限制"),
    DOCUMENT_PROCESS_FAILED(6002, "文档处理失败"),
    MODEL_PROVIDER_ERROR(6003, "模型服务调用失败"),
    RETRIEVAL_ERROR(6004, "检索索引不可用");

    private final int code;
    private final String message;
}
