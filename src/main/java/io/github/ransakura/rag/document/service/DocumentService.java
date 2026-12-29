package io.github.ransakura.rag.document.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import io.github.ransakura.rag.common.error.BizException;
import io.github.ransakura.rag.common.error.ErrorCode;
import io.github.ransakura.rag.common.trace.TraceContext;
import io.github.ransakura.rag.common.util.TimeUtils;
import io.github.ransakura.rag.common.web.PageResult;
import io.github.ransakura.rag.document.dto.ChunkVO;
import io.github.ransakura.rag.document.dto.DocumentUploadResponse;
import io.github.ransakura.rag.document.dto.DocumentVO;
import io.github.ransakura.rag.document.entity.Chunk;
import io.github.ransakura.rag.document.entity.Document;
import io.github.ransakura.rag.document.enums.DocumentStatus;
import io.github.ransakura.rag.document.mapper.ChunkMapper;
import io.github.ransakura.rag.document.mapper.DocumentMapper;
import io.github.ransakura.rag.document.storage.FileNames;
import io.github.ransakura.rag.document.storage.FileStorage;
import io.github.ransakura.rag.document.storage.StoredFile;
import io.github.ransakura.rag.ingest.entity.IngestTask;
import io.github.ransakura.rag.ingest.enums.IngestTaskStatus;
import io.github.ransakura.rag.ingest.mapper.IngestTaskMapper;
import io.github.ransakura.rag.ingest.mq.IngestTaskDispatcher;
import io.github.ransakura.rag.kb.service.KnowledgeBaseService;
import io.github.ransakura.rag.search.EsChunkIndexer;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class DocumentService {

    private static final Set<String> SUPPORTED_EXTENSIONS = Set.of("pdf", "docx", "md", "txt");
    private static final long MAX_FILE_SIZE = 20L * 1024 * 1024;
    private static final int DEFAULT_MAX_ATTEMPTS = 3;

    private final DocumentMapper documentMapper;
    private final IngestTaskMapper ingestTaskMapper;
    private final KnowledgeBaseService knowledgeBaseService;
    private final FileStorage fileStorage;
    private final ChunkMapper chunkMapper;
    private final ChunkStoreService chunkStoreService;
    private final EsChunkIndexer esChunkIndexer;
    private final IngestTaskDispatcher ingestTaskDispatcher;

    @Transactional(rollbackFor = Exception.class)
    public DocumentUploadResponse upload(Long kbId, Long userId, MultipartFile file) {
        knowledgeBaseService.requireOwned(kbId, userId);
        if (file == null || file.isEmpty()) {
            throw new BizException(ErrorCode.PARAM_ERROR, "上传文件不能为空");
        }
        if (file.getSize() > MAX_FILE_SIZE) {
            throw new BizException(ErrorCode.DOCUMENT_UNSUPPORTED, "文件大小超过 20 MB 限制");
        }
        String fileName = FileNames.sanitizeOriginalName(file.getOriginalFilename());
        if (fileName.length() > 255) {
            throw new BizException(ErrorCode.PARAM_ERROR, "文件名不能超过 255 个字符");
        }
        String extension = FileNames.extensionOf(fileName);
        if (!SUPPORTED_EXTENSIONS.contains(extension)) {
            throw new BizException(ErrorCode.DOCUMENT_UNSUPPORTED, "仅支持 pdf、docx、md、txt 文件");
        }

        StoredFile stored = fileStorage.store(kbId, file, fileName, extension);
        try {
            Document document = new Document();
            document.setKbId(kbId);
            document.setFileName(stored.fileName());
            document.setFileExt(stored.fileExt());
            document.setMimeType(stored.mimeType());
            document.setFileSize(stored.fileSize());
            document.setFileSha256(stored.fileSha256());
            document.setStorageKey(stored.storageKey());
            document.setStatus(DocumentStatus.PENDING.name());
            document.setRetryCount(0);
            document.setChunkCount(0);
            document.setCreatedBy(userId);
            documentMapper.insert(document);

            IngestTask task = createTask(document.getId(), kbId);
            ingestTaskDispatcher.publishAfterCommit(task, TraceContext.currentTraceId());
            return new DocumentUploadResponse(document.getId(), task.getId(), document.getFileName(), document.getStatus());
        } catch (RuntimeException ex) {
            fileStorage.delete(stored.storageKey());
            throw ex;
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public DocumentUploadResponse reindex(Long documentId, Long userId) {
        Document document = requireDocument(documentId, false);
        knowledgeBaseService.requireOwned(document.getKbId(), userId);
        LocalDateTime now = TimeUtils.now();
        if (documentMapper.prepareReindex(documentId, now) != 1) {
            throw new BizException(ErrorCode.CONFLICT, "当前文档状态不允许重建索引");
        }
        chunkStoreService.deleteByDocument(documentId);
        IngestTask task = createTask(documentId, document.getKbId());
        ingestTaskDispatcher.publishAfterCommit(task, TraceContext.currentTraceId());
        return new DocumentUploadResponse(documentId, task.getId(), document.getFileName(), DocumentStatus.PENDING.name());
    }

    @Transactional(rollbackFor = Exception.class)
    public void delete(Long documentId, Long userId) {
        Document document = requireDocument(documentId, false);
        knowledgeBaseService.requireOwned(document.getKbId(), userId);
        LocalDateTime now = TimeUtils.now();
        if (documentMapper.markDeleting(documentId, now) != 1) {
            throw new BizException(ErrorCode.CONFLICT, "当前文档状态不允许删除");
        }
        esChunkIndexer.deleteByDocument(documentId);
        chunkStoreService.deleteByDocument(documentId);
        ingestTaskMapper.deleteByDocument(documentId);
        if (documentMapper.markDeleted(documentId, now) != 1) {
            throw new BizException(ErrorCode.CONFLICT, "删除文档失败");
        }
        deleteFileAfterCommit(document.getStorageKey());
    }

    public PageResult<DocumentVO> list(Long kbId, Long userId, int page, int size) {
        knowledgeBaseService.requireReadable(kbId, userId);
        Page<Document> result = documentMapper.selectPage(
                new Page<>(page, size),
                Wrappers.<Document>lambdaQuery()
                        .eq(Document::getKbId, kbId)
                        .ne(Document::getStatus, DocumentStatus.DELETED.name())
                        .orderByDesc(Document::getCreatedAt)
                        .orderByDesc(Document::getId));
        List<DocumentVO> records = result.getRecords().stream().map(DocumentVO::from).toList();
        return PageResult.of(page, size, result.getTotal(), records);
    }

    public DocumentVO get(Long documentId, Long userId) {
        Document document = requireDocument(documentId, false);
        knowledgeBaseService.requireReadable(document.getKbId(), userId);
        return DocumentVO.from(document);
    }

    public PageResult<ChunkVO> listChunks(Long documentId, Long userId, int page, int size) {
        Document document = requireDocument(documentId, true);
        knowledgeBaseService.requireOwned(document.getKbId(), userId);
        Page<Chunk> result = chunkMapper.selectPage(
                new Page<>(page, size),
                Wrappers.<Chunk>lambdaQuery()
                        .eq(Chunk::getDocumentId, documentId)
                        .orderByAsc(Chunk::getChunkIndex));
        List<ChunkVO> records = result.getRecords().stream().map(ChunkVO::from).toList();
        return PageResult.of(page, size, result.getTotal(), records);
    }

    private Document requireDocument(Long documentId, boolean allowDeleting) {
        Document document = documentMapper.selectById(documentId);
        if (document == null || DocumentStatus.DELETED.name().equals(document.getStatus())) {
            throw new BizException(ErrorCode.NOT_FOUND, "文档不存在");
        }
        if (!allowDeleting && DocumentStatus.DELETING.name().equals(document.getStatus())) {
            throw new BizException(ErrorCode.CONFLICT, "文档正在删除");
        }
        return document;
    }

    private IngestTask createTask(Long documentId, Long kbId) {
        IngestTask task = new IngestTask();
        task.setDocumentId(documentId);
        task.setKbId(kbId);
        task.setStatus(IngestTaskStatus.PENDING.name());
        task.setAttempt(0);
        task.setMaxAttempts(DEFAULT_MAX_ATTEMPTS);
        task.setPublishAttempts(0);
        ingestTaskMapper.insert(task);
        return task;
    }

    private void deleteFileAfterCommit(String storageKey) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            fileStorage.delete(storageKey);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                fileStorage.delete(storageKey);
            }
        });
    }
}
