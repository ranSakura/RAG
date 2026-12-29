package io.github.ransakura.rag.ingest.mq;

import io.github.ransakura.rag.common.trace.TraceContext;
import io.github.ransakura.rag.config.RabbitIngestConfig;
import io.github.ransakura.rag.ingest.service.IngestProcessor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class IngestMessageConsumer {

    private final IngestProcessor ingestProcessor;

    @RabbitListener(queues = RabbitIngestConfig.INGEST_QUEUE)
    public void onMessage(IngestMessage message) {
        if (message == null) {
            throw new IllegalArgumentException("入库消息不能为空");
        }
        String previousTraceId = MDC.get(TraceContext.MDC_KEY);
        if (message.getTraceId() != null && !message.getTraceId().isBlank()) {
            MDC.put(TraceContext.MDC_KEY, message.getTraceId());
        }
        try {
            ingestProcessor.process(message);
        } finally {
            if (previousTraceId == null) {
                MDC.remove(TraceContext.MDC_KEY);
            } else {
                MDC.put(TraceContext.MDC_KEY, previousTraceId);
            }
        }
    }
}
