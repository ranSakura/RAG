package io.github.ransakura.rag.ingest.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import io.github.ransakura.rag.common.util.TimeUtils;
import io.github.ransakura.rag.config.IngestProperties;
import io.github.ransakura.rag.document.entity.Document;
import io.github.ransakura.rag.document.enums.DocumentStatus;
import io.github.ransakura.rag.document.mapper.DocumentMapper;
import io.github.ransakura.rag.ingest.entity.IngestTask;
import io.github.ransakura.rag.ingest.enums.IngestTaskStatus;
import io.github.ransakura.rag.ingest.mapper.IngestTaskMapper;
import io.github.ransakura.rag.ingest.mq.IngestMessage;
import io.github.ransakura.rag.ingest.mq.IngestTaskDispatcher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 补偿任务：重发长期 PENDING 的任务消息，并回收卡在 PROCESSING 的旧任务。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class IngestRecoveryScheduler {

    private final IngestTaskMapper ingestTaskMapper;
    private final DocumentMapper documentMapper;
    private final IngestTaskDispatcher dispatcher;
    private final IngestLifecycleService lifecycleService;
    private final IngestProperties properties;

    @Scheduled(fixedDelayString = "${app.ingest.recovery-interval-ms:60000}",
            initialDelayString = "${app.ingest.recovery-interval-ms:60000}")
    public void recover() {
        LocalDateTime now = TimeUtils.now();
        recoverPending(now);
        recoverStaleProcessing(now);
    }

    private void recoverPending(LocalDateTime now) {
        LocalDateTime threshold = now.minusSeconds(Math.max(1, properties.getPublishRetryDelaySeconds()));
        List<IngestTask> tasks = ingestTaskMapper.selectList(
                Wrappers.<IngestTask>lambdaQuery()
                        .eq(IngestTask::getStatus, IngestTaskStatus.PENDING.name())
                        .lt(IngestTask::getUpdatedAt, threshold)
                        .orderByAsc(IngestTask::getId)
                        .last("LIMIT " + Math.max(1, properties.getRecoveryBatchSize())));
        for (IngestTask task : tasks) {
            Document document = documentMapper.selectById(task.getDocumentId());
            if (document == null || isDeleted(document)) {
                lifecycleService.markFailed(task.getId(), task.getDocumentId(), task.getAttempt(),
                        "文档不存在或已删除，取消入库", now);
                continue;
            }
            int publishAttempts = task.getPublishAttempts() == null ? 0 : task.getPublishAttempts();
            int maxAttempts = task.getMaxAttempts() == null ? 0 : task.getMaxAttempts();
            if (publishAttempts >= maxAttempts) {
                lifecycleService.markFailed(task.getId(), task.getDocumentId(), task.getAttempt(),
                        "入库消息重新发布达到最大尝试次数", now);
                log.warn("入库任务发布重试耗尽: taskId={}", task.getId());
                continue;
            }
            if (ingestTaskMapper.incrementPublishAttempts(task.getId(), now) != 1) {
                continue;
            }
            if (publish(task, task.getAttempt())) {
                ingestTaskMapper.touch(task.getId(), TimeUtils.now());
                log.info("恢复 PENDING 入库任务: taskId={}, documentId={}, publishAttempt={}",
                        task.getId(), task.getDocumentId(), publishAttempts + 1);
            }
        }
    }

    private void recoverStaleProcessing(LocalDateTime now) {
        LocalDateTime threshold = now.minusSeconds(Math.max(1, properties.getProcessingTimeoutSeconds()));
        List<IngestTask> tasks = ingestTaskMapper.selectList(
                Wrappers.<IngestTask>lambdaQuery()
                        .eq(IngestTask::getStatus, IngestTaskStatus.PROCESSING.name())
                        .isNotNull(IngestTask::getStartedAt)
                        .lt(IngestTask::getStartedAt, threshold)
                        .orderByAsc(IngestTask::getId)
                        .last("LIMIT " + Math.max(1, properties.getRecoveryBatchSize())));
        for (IngestTask task : tasks) {
            int attempt = task.getAttempt() == null ? 0 : task.getAttempt();
            int maxAttempts = task.getMaxAttempts() == null ? 0 : task.getMaxAttempts();
            if (attempt >= maxAttempts) {
                lifecycleService.markFailed(task.getId(), task.getDocumentId(), attempt,
                        "入库任务处理超时且达到最大尝试次数", now);
                log.warn("入库任务超时且重试耗尽: taskId={}", task.getId());
                continue;
            }
            int reset = ingestTaskMapper.resetStaleProcessing(
                    task.getId(), "入库处理超时，重新进入队列", now);
            if (reset != 1) {
                continue;
            }
            Document document = documentMapper.selectById(task.getDocumentId());
            if (document == null || isDeleted(document)) {
                ingestTaskMapper.failPending(task.getId(), "文档不存在或已删除，取消入库", now);
                continue;
            }
            if (publish(task, attempt)) {
                ingestTaskMapper.touch(task.getId(), TimeUtils.now());
                log.info("回收卡住的入库任务并重新发布: taskId={}, attempt={}", task.getId(), attempt);
            }
        }
    }

    private boolean publish(IngestTask task, Integer attempt) {
        IngestMessage message = new IngestMessage(
                task.getId(), task.getDocumentId(), task.getKbId(), attempt, "recovery-" + task.getId());
        return dispatcher.publishNow(message);
    }

    private boolean isDeleted(Document document) {
        return DocumentStatus.DELETED.name().equals(document.getStatus())
                || DocumentStatus.DELETING.name().equals(document.getStatus());
    }
}
