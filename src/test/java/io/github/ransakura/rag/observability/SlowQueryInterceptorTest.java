package io.github.ransakura.rag.observability;

import org.apache.ibatis.builder.StaticSqlSource;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.SqlCommandType;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class SlowQueryInterceptorTest {

    @Mock
    private RagMetrics ragMetrics;

    @Test
    void shouldRecordQueryKindAndReturnProceedResult() throws Throwable {
        ObservabilityProperties properties = new ObservabilityProperties();
        properties.setSlowQueryThresholdMs(0);
        SlowQueryInterceptor interceptor = new SlowQueryInterceptor(properties, ragMetrics);

        Object result = interceptor.intercept(invocation());

        assertEquals("result", result);
        verify(ragMetrics).recordSlowQuery("query");
    }

    @Test
    void shouldNotRecordWhenQueryIsBelowThreshold() throws Throwable {
        ObservabilityProperties properties = new ObservabilityProperties();
        properties.setSlowQueryThresholdMs(Long.MAX_VALUE);
        SlowQueryInterceptor interceptor = new SlowQueryInterceptor(properties, ragMetrics);

        Object result = interceptor.intercept(invocation());

        assertEquals("result", result);
        verifyNoInteractions(ragMetrics);
    }

    private Invocation invocation() throws NoSuchMethodException {
        Configuration configuration = new Configuration();
        MappedStatement statement = new MappedStatement.Builder(
                configuration,
                "mapper.query",
                new StaticSqlSource(configuration, "SELECT 1"),
                SqlCommandType.SELECT)
                .build();
        Method method = Target.class.getMethod("handle", Object.class);
        return new Invocation(new Target(), method, new Object[]{statement});
    }

    public static class Target {
        public Object handle(Object ignored) {
            return "result";
        }
    }
}
