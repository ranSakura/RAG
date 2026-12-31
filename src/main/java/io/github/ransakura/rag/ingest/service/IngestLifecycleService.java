package io.github.ransakura.rag.ingest.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import io.github.ransakura.rag.common.error.BizException;
import io.github.ransakura.rag.common.error.ErrorCode;
import io.github.ransakura.rag.document.entity.Chunk;
import io.github.ransakura.rag.document.entity.DocumentVersion;
import io.github.ransakura.rag.document.mapper.ChunkMapper;
import io.github.ransakura.rag.document.mapper.DocumentMapper;
import io.github.ransakura.rag.document.mapper.DocumentVersionMapper;
import io.github.ransakura.rag.ingest.mapper.IngestTaskMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

@Slf4j
@Service
@RequiredArgsConstructor
public class IngestLifecycleService {

    private final DocumentMapper documentMapper;
    private final IngestTaskMapper ingestTaskMapper;
    private final ChunkMapper chunkMapper;
    private final DocumentVersionMapper documentVersionMapper;

    @Transactional(rollbackFor = Exception.class)
    public void completeSuccess(Long taskId, Long documentId, int chunkCount, int attempt, LocalDateTime now) {
        completeSuccess(taskId, documentId, null, null, chunkCount, attempt, now);
    }

    @Transactional(rollbackFor = Exception.class)
    public void completeSuccess(Long taskId, Long documentId, Long versionId, String summary,
                                int chunkCount, int attempt, LocalDateTime now) {
        String truncatedSummary = truncateSummary(summary);
        int docRows;
        if (versionId != null) {
            docRows = documentMapper.markReadyWithVersion(documentId, versionId, truncatedSummary,
                    chunkCount, attempt, now);
            activateVersion(versionId, chunkCount, truncatedSummary, now);
        } else {
            docRows = documentMapper.markReady(documentId, chunkCount, attempt, now);
        }
        int taskRows = ingestTaskMapper.markSuccess(taskId, now);
        if (docRows != 1 || taskRows != 1) {
            throw new BizException(ErrorCode.CONFLICT, "文档状态已变化，无法完成入库任务");
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public void markFailed(Long taskId, Long documentId, int attempt, String errorMessage, LocalDateTime now) {
        markFailed(taskId, documentId, null, attempt, errorMessage, now);
    }

    @Transactional(rollbackFor = Exception.class)
    public void markFailed(Long taskId, Long documentId, Long versionId,
                           int attempt, String errorMessage, LocalDateTime now) {
        String message = truncate(errorMessage);
        int taskRows = ingestTaskMapper.markFailed(taskId, message, now);
        int docRows = documentMapper.markFailed(documentId, attempt, message, now);
        if (versionId != null) {
            DocumentVersion version = new DocumentVersion();
            version.setId(versionId);
            version.setStatus("FAILED");
            version.setChunkCount(0);
            version.setSummary(null);
            version.setUpdatedAt(now);
            documentVersionMapper.updateById(version);
        }
        chunkMapper.delete(Wrappers.<Chunk>lambdaQuery().eq(Chunk::getDocumentId, documentId));
        log.info("入库任务标记失败: taskId={}, documentId={}, taskRows={}, docRows={}",
                taskId, documentId, taskRows, docRows);
    }

    private void activateVersion(Long versionId, int chunkCount, String summary, LocalDateTime now) {
        DocumentVersion version = new DocumentVersion();
        version.setId(versionId);
        version.setStatus("READY");
        version.setChunkCount(chunkCount);
        version.setSummary(summary);
        version.setActivatedAt(now);
        version.setUpdatedAt(now);
        documentVersionMapper.updateById(version);
    }

    private String truncate(String message) {
        if (message == null || message.isBlank()) {
            return "未知入库错误";
        }
        return message.length() <= 1000 ? message : message.substring(0, 1000);
    }

    private String truncateSummary(String summary) {
        if (summary == null || summary.isBlank()) {
            return null;
        }
        String trimmed = summary.trim();
        return trimmed.length() <= 2000 ? trimmed : trimmed.substring(0, 2000);
    }
}
