package io.github.ransakura.rag.observability;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.SqlCommandType;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Plugin;
import org.apache.ibatis.plugin.Signature;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.session.RowBounds;
import org.springframework.stereotype.Component;

import java.util.Properties;
import java.util.concurrent.TimeUnit;

/**
 * 记录超过阈值的 SQL。SQL 文本和 MappedStatement 只写在 WARN 日志中，指标只使用 query/update 标签，避免高基数。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@Intercepts({
        @Signature(type = Executor.class, method = "query",
                args = {MappedStatement.class, Object.class, RowBounds.class, ResultHandler.class}),
        @Signature(type = Executor.class, method = "query",
                args = {MappedStatement.class, Object.class, RowBounds.class, ResultHandler.class,
                        org.apache.ibatis.cache.CacheKey.class, org.apache.ibatis.mapping.BoundSql.class}),
        @Signature(type = Executor.class, method = "update",
                args = {MappedStatement.class, Object.class})
})
public class SlowQueryInterceptor implements Interceptor {

    private final ObservabilityProperties properties;
    private final RagMetrics ragMetrics;

    @Override
    public Object intercept(Invocation invocation) throws Throwable {
        MappedStatement statement = (MappedStatement) invocation.getArgs()[0];
        long startedAt = System.nanoTime();
        try {
            return invocation.proceed();
        } finally {
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
            if (statement != null && elapsedMs >= properties.getSlowQueryThresholdMs()) {
                String kind = commandKind(statement.getSqlCommandType());
                log.warn("慢查询 statement={}, kind={}, elapsedMs={}", statement.getId(), kind, elapsedMs);
                ragMetrics.recordSlowQuery(kind);
            }
        }
    }

    @Override
    public Object plugin(Object target) {
        return Plugin.wrap(target, this);
    }

    @Override
    public void setProperties(Properties properties) {
        // 阈值和指标通过 Spring 注入，MyBatis 的 properties 仅保留空实现。
    }

    private String commandKind(SqlCommandType commandType) {
        if (commandType == null) {
            return "unknown";
        }
        return switch (commandType) {
            case SELECT -> "query";
            case INSERT, UPDATE, DELETE -> "update";
            default -> "other";
        };
    }
}
