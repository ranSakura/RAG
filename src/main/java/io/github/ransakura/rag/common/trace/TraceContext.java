package io.github.ransakura.rag.common.trace;

import org.slf4j.MDC;

/**
 * 请求链路追踪上下文。TraceIdFilter 会将 traceId 写入 MDC 与响应头。
 */
public final class TraceContext {

    public static final String TRACE_ID_HEADER = "X-Trace-Id";
    public static final String MDC_KEY = "traceId";

    private TraceContext() {
    }

    public static String currentTraceId() {
        return MDC.get(MDC_KEY);
    }
}
