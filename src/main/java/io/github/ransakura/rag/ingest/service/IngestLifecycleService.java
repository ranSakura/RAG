package io.github.ransakura.rag.ingest.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import io.github.ransakura.rag.common.error.BizException;
import io.github.ransakura.rag.common.error.ErrorCode;
import io.github.ransakura.rag.document.entity.Chunk;
import io.github.ransakura.rag.document.mapper.ChunkMapper;
import io.github.ransakura.rag.document.mapper.DocumentMapper;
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

    @Transactional(rollbackFor = Exception.class)
    public void completeSuccess(Long taskId, Long documentId, int chunkCount, int attempt, LocalDateTime now) {
        int docRows = documentMapper.markReady(documentId, chunkCount, attempt, now);
        int taskRows = ingestTaskMapper.markSuccess(taskId, now);
        if (docRows != 1 || taskRows != 1) {
            throw new BizException(ErrorCode.CONFLICT, "文档状态已变化，无法完成入库任务");
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public void markFailed(Long taskId, Long documentId, int attempt, String errorMessage, LocalDateTime now) {
        String message = truncate(errorMessage);
        int taskRows = ingestTaskMapper.markFailed(taskId, message, now);
        int docRows = documentMapper.markFailed(documentId, attempt, message, now);
        chunkMapper.delete(Wrappers.<Chunk>lambdaQuery().eq(Chunk::getDocumentId, documentId));
        log.info("入库任务标记失败: taskId={}, documentId={}, taskRows={}, docRows={}",
                taskId, documentId, taskRows, docRows);
    }

    private String truncate(String message) {
        if (message == null || message.isBlank()) {
            return "未知入库错误";
        }
        return message.length() <= 1000 ? message : message.substring(0, 1000);
    }
}
