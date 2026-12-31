package io.github.ransakura.rag.ingest.service;

import io.github.ransakura.rag.common.error.BizException;
import io.github.ransakura.rag.common.error.ErrorCode;
import io.github.ransakura.rag.common.util.TimeUtils;
import io.github.ransakura.rag.document.chunk.TextChunk;
import io.github.ransakura.rag.document.chunk.TextChunker;
import io.github.ransakura.rag.document.entity.Chunk;
import io.github.ransakura.rag.document.entity.Document;
import io.github.ransakura.rag.document.entity.DocumentVersion;
import io.github.ransakura.rag.document.enums.DocumentStatus;
import io.github.ransakura.rag.document.mapper.DocumentMapper;
import io.github.ransakura.rag.document.mapper.DocumentVersionMapper;
import io.github.ransakura.rag.document.parse.DocumentParser;
import io.github.ransakura.rag.document.parse.ParsedBlock;
import io.github.ransakura.rag.document.service.ChunkStoreService;
import io.github.ransakura.rag.document.service.DocumentSummaryService;
import io.github.ransakura.rag.document.storage.FileStorage;
import io.github.ransakura.rag.embedding.EmbeddingService;
import io.github.ransakura.rag.ingest.entity.IngestTask;
import io.github.ransakura.rag.ingest.mapper.IngestTaskMapper;
import io.github.ransakura.rag.ingest.mq.IngestMessage;
import io.github.ransakura.rag.search.EsChunkIndexer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 单个入库任务的完整流水线。阶段状态在每一步写库；任务领取用状态 CAS 保证重复消息只处理一次。
 * 处理失败统一标记文档与任务 FAILED 并清理部分索引；再次处理由用户 reindex 产生新任务。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class IngestProcessor {

    private final IngestTaskMapper ingestTaskMapper;
    private final DocumentMapper documentMapper;
    private final DocumentVersionMapper documentVersionMapper;
    private final FileStorage fileStorage;
    private final DocumentParser documentParser;
    private final TextChunker textChunker;
    private final EmbeddingService embeddingService;
    private final ChunkStoreService chunkStoreService;
    private final EsChunkIndexer esChunkIndexer;
    private final IngestLifecycleService ingestLifecycleService;
    private final DocumentSummaryService documentSummaryService;

    public void process(IngestMessage message) {
        if (message == null || message.getTaskId() == null) {
            log.warn("忽略缺少 taskId 的入库消息");
            return;
        }
        LocalDateTime now = TimeUtils.now();
        int claimed = ingestTaskMapper.claim(message.getTaskId(), now);
        if (claimed == 0) {
            log.info("忽略重复或非 PENDING 的入库消息: taskId={}, documentId={}",
                    message.getTaskId(), message.getDocumentId());
            return;
        }
        IngestTask task = ingestTaskMapper.selectById(message.getTaskId());
        if (task == null) {
            log.warn("入库任务不存在: taskId={}", message.getTaskId());
            return;
        }
        int attempt = task.getAttempt() == null ? 1 : task.getAttempt();
        Long documentId = task.getDocumentId();
        try {
            Document document = documentMapper.selectById(documentId);
            if (document == null || isDeleted(document)) {
                throw new BizException(ErrorCode.NOT_FOUND, "文档不存在或已删除");
            }
            if (task.getKbId() == null || !task.getKbId().equals(document.getKbId())) {
                throw new BizException(ErrorCode.CONFLICT, "统计任务与文档所属知识库不一致");
            }

            DocumentVersion version = task.getVersionId() == null
                    ? null : documentVersionMapper.selectById(task.getVersionId());
            String storageKey = version == null ? document.getStorageKey() : version.getStorageKey();
            String fileExt = version == null ? document.getFileExt() : version.getFileExt();

            markStage(documentId, DocumentStatus.PARSING);
            byte[] bytes = fileStorage.read(storageKey);
            List<ParsedBlock> blocks = documentParser.parse(fileExt, bytes);
            if (blocks.isEmpty()) {
                throw new BizException(ErrorCode.DOCUMENT_PROCESS_FAILED, "未能从文档中提取文本");
            }

            markStage(documentId, DocumentStatus.CHUNKING);
            List<TextChunk> chunks = textChunker.chunk(blocks,
                    task.getChunkSize(), task.getChunkOverlap(), task.getParentSize());
            if (chunks.isEmpty()) {
                throw new BizException(ErrorCode.DOCUMENT_PROCESS_FAILED, "文档切块结果为空");
            }

            markStage(documentId, DocumentStatus.EMBEDDING);
            List<float[]> vectors = embeddingService.embedAll(
                    chunks.stream().map(TextChunk::content).toList());

            markStage(documentId, DocumentStatus.INDEXING);
            List<Chunk> storedChunks = chunkStoreService.replaceChunks(
                    document.getKbId(), documentId, chunks);
            esChunkIndexer.deleteByDocument(documentId);
            esChunkIndexer.indexChunks(document, storedChunks, vectors);
            String summary = documentSummaryService.summarize(document, chunks);

            ingestLifecycleService.completeSuccess(
                    task.getId(), documentId, task.getVersionId(), summary,
                    storedChunks.size(), attempt, TimeUtils.now());
            log.info("文档入库成功: taskId={}, documentId={}, chunks={}, attempt={}",
                    task.getId(), documentId, storedChunks.size(), attempt);
        } catch (Exception ex) {
            String reason = "文档入库失败: "
                    + (ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
            log.error("文档入库失败: taskId={}, documentId={}, attempt={}",
                    task.getId(), documentId, attempt, ex);
            cleanupIndex(documentId);
            try {
                ingestLifecycleService.markFailed(task.getId(), documentId, task.getVersionId(),
                        attempt, reason, TimeUtils.now());
            } catch (Exception stateEx) {
                log.error("记录入库失败状态时发生异常: taskId={}, documentId={}",
                        task.getId(), documentId, stateEx);
            }
        }
    }

    private void markStage(Long documentId, DocumentStatus status) {
        int rows = documentMapper.updateStage(documentId, status.name(), TimeUtils.now());
        if (rows != 1) {
            throw new BizException(ErrorCode.CONFLICT, "文档状态已变化，停止入库");
        }
    }

    private boolean isDeleted(Document document) {
        return DocumentStatus.DELETED.name().equals(document.getStatus())
                || DocumentStatus.DELETING.name().equals(document.getStatus());
    }

    private void cleanupIndex(Long documentId) {
        try {
            esChunkIndexer.deleteByDocument(documentId);
        } catch (Exception ex) {
            log.warn("清理 Elasticsearch 部分数据失败: documentId={}, reason={}", documentId, ex.getMessage());
        }
    }
}
