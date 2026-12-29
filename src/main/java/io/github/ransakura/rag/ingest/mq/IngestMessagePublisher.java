package io.github.ransakura.rag.ingest.mq;

import io.github.ransakura.rag.config.IngestProperties;
import io.github.ransakura.rag.config.RabbitIngestConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 使用 publisher confirm + mandatory return 发送入库消息。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class IngestMessagePublisher {

    private final RabbitTemplate rabbitTemplate;
    private final IngestProperties ingestProperties;

    public boolean publish(IngestMessage message) {
        CorrelationData correlationData = new CorrelationData(
                "ingest-" + message.getTaskId() + "-" + UUID.randomUUID());
        try {
            rabbitTemplate.convertAndSend(
                    RabbitIngestConfig.INGEST_EXCHANGE,
                    RabbitIngestConfig.INGEST_ROUTING_KEY,
                    message,
                    correlationData);
            CorrelationData.Confirm confirm = correlationData.getFuture()
                    .get(ingestProperties.getPublishTimeoutSeconds(), TimeUnit.SECONDS);
            if (confirm == null || !confirm.isAck()) {
                log.warn("入库消息未被 Broker 确认: taskId={}, documentId={}, reason={}",
                        message.getTaskId(), message.getDocumentId(),
                        confirm == null ? "no-confirm" : confirm.getReason());
                return false;
            }
            if (correlationData.getReturned() != null) {
                log.warn("入库消息被退回: taskId={}, documentId={}, replyText={}",
                        message.getTaskId(), message.getDocumentId(),
                        correlationData.getReturned().getReplyText());
                return false;
            }
            return true;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("等待入库消息确认被中断: taskId={}", message.getTaskId(), ex);
            return false;
        } catch (Exception ex) {
            log.warn("发送入库消息失败: taskId={}, documentId={}, reason={}",
                    message.getTaskId(), message.getDocumentId(), ex.getMessage());
            return false;
        }
    }
}
