package io.github.ransakura.rag.ingest.mq;

import io.github.ransakura.rag.ingest.entity.IngestTask;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 事务提交后再发送入库消息。提交后发送失败时任务保持 PENDING，由恢复任务补偿重发。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class IngestTaskDispatcher {

    private final IngestMessagePublisher publisher;

    public void publishAfterCommit(IngestTask task, String traceId) {
        IngestMessage message = new IngestMessage(
                task.getId(), task.getDocumentId(), task.getKbId(), task.getAttempt(), traceId);
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            send(message);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                send(message);
            }
        });
    }

    public boolean publishNow(IngestMessage message) {
        return publisher.publish(message);
    }

    private void send(IngestMessage message) {
        String previous = MDC.get("traceId");
        if (message.getTraceId() != null && !message.getTraceId().isBlank()) {
            MDC.put("traceId", message.getTraceId());
        }
        try {
            boolean published = publisher.publish(message);
            if (!published) {
                log.error("入库消息提交后发布失败，将由恢复任务补偿: taskId={}, documentId={}",
                        message.getTaskId(), message.getDocumentId());
            }
        } finally {
            if (previous == null) {
                MDC.remove("traceId");
            } else {
                MDC.put("traceId", previous);
            }
        }
    }
}
