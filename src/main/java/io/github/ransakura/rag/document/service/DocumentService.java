package io.github.ransakura.rag.document.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import io.github.ransakura.rag.common.error.BizException;
import io.github.ransakura.rag.common.error.ErrorCode;
import io.github.ransakura.rag.common.trace.TraceContext;
import io.github.ransakura.rag.common.util.TimeUtils;
import io.github.ransakura.rag.common.web.PageResult;
import io.github.ransakura.rag.document.dto.ChunkVO;
import io.github.ransakura.rag.document.dto.DocumentFileContent;
import io.github.ransakura.rag.document.dto.DocumentUploadResponse;
import io.github.ransakura.rag.document.dto.DocumentVO;
import io.github.ransakura.rag.document.dto.DocumentVersionVO;
import io.github.ransakura.rag.document.entity.Chunk;
import io.github.ransakura.rag.document.entity.Document;
import io.github.ransakura.rag.document.entity.DocumentVersion;
import io.github.ransakura.rag.document.enums.DocumentStatus;
import io.github.ransakura.rag.document.mapper.ChunkMapper;
import io.github.ransakura.rag.document.mapper.DocumentMapper;
import io.github.ransakura.rag.document.mapper.DocumentVersionMapper;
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
    private final DocumentVersionMapper documentVersionMapper;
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
        UploadFile uploadFile = validateUpload(file);

        StoredFile stored = fileStorage.store(kbId, file, uploadFile.fileName(), uploadFile.extension());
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

            DocumentVersion version = createVersion(document, 1);
            IngestTask task = createTask(document.getId(), kbId, version.getId(), null, null, null);
            ingestTaskDispatcher.publishAfterCommit(task, TraceContext.currentTraceId());
            return new DocumentUploadResponse(document.getId(), task.getId(), document.getFileName(), document.getStatus());
        } catch (RuntimeException ex) {
            fileStorage.delete(stored.storageKey());
            throw ex;
        }
    }

    /**
     * 为已有文档上传新版本：新文件立即入库并异步解析，处理成功后才会成为 active version。
     */
    @Transactional(rollbackFor = Exception.class)
    public DocumentUploadResponse uploadVersion(Long documentId, Long userId, MultipartFile file) {
        Document document = requireDocument(documentId, false);
        knowledgeBaseService.requireOwned(document.getKbId(), userId);
        if (!isIndexableStatus(document.getStatus())) {
            throw new BizException(ErrorCode.CONFLICT, "当前文档状态不允许上传新版本");
        }
        UploadFile uploadFile = validateUpload(file);
        StoredFile stored = fileStorage.store(document.getKbId(), file, uploadFile.fileName(), uploadFile.extension());
        try {
            int nextVersion = documentVersionMapper.selectList(
                            Wrappers.<DocumentVersion>lambdaQuery()
                                    .eq(DocumentVersion::getDocumentId, documentId)
                                    .orderByDesc(DocumentVersion::getVersionNo)
                                    .last("LIMIT 1"))
                    .stream().findFirst().map(v -> v.getVersionNo() + 1).orElse(1);
            DocumentVersion version = new DocumentVersion();
            version.setKbId(document.getKbId());
            version.setDocumentId(documentId);
            version.setVersionNo(nextVersion);
            version.setFileName(stored.fileName());
            version.setFileExt(stored.fileExt());
            version.setMimeType(stored.mimeType());
            version.setFileSize(stored.fileSize());
            version.setFileSha256(stored.fileSha256());
            version.setStorageKey(stored.storageKey());
            version.setStatus(DocumentStatus.PENDING.name());
            version.setChunkCount(0);
            documentVersionMapper.insert(version);

            LocalDateTime now = TimeUtils.now();
            if (documentMapper.prepareReindex(documentId, now) != 1) {
                throw new BizException(ErrorCode.CONFLICT, "当前文档状态不允许上传新版本");
            }
            updateDocumentFile(documentId, stored, now);
            chunkStoreService.deleteByDocument(documentId);
            IngestTask task = createTask(documentId, document.getKbId(), version.getId(), null, null, null);
            ingestTaskDispatcher.publishAfterCommit(task, TraceContext.currentTraceId());
            return new DocumentUploadResponse(documentId, task.getId(), stored.fileName(), DocumentStatus.PENDING.name());
        } catch (RuntimeException ex) {
            fileStorage.delete(stored.storageKey());
            throw ex;
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public DocumentUploadResponse reindex(Long documentId, Long userId) {
        return reindex(documentId, userId, null, null, null);
    }

    /**
     * 重建索引可带切片参数（供评测脚本对比 chunkSize/overlap/parentSize）；内容版本不变。
     */
    @Transactional(rollbackFor = Exception.class)
    public DocumentUploadResponse reindex(Long documentId, Long userId,
                                          Integer chunkSize, Integer chunkOverlap, Integer parentSize) {
        Document document = requireDocument(documentId, false);
        knowledgeBaseService.requireOwned(document.getKbId(), userId);
        validateChunkParameters(chunkSize, chunkOverlap, parentSize);
        LocalDateTime now = TimeUtils.now();
        if (documentMapper.prepareReindex(documentId, now) != 1) {
            throw new BizException(ErrorCode.CONFLICT, "当前文档状态不允许重建索引");
        }
        chunkStoreService.deleteByDocument(documentId);
        IngestTask task = createTask(documentId, document.getKbId(), resolveTaskVersionId(document),
                chunkSize, chunkOverlap, parentSize);
        ingestTaskDispatcher.publishAfterCommit(task, TraceContext.currentTraceId());
        return new DocumentUploadResponse(documentId, task.getId(), document.getFileName(), DocumentStatus.PENDING.name());
    }

    @Transactional(rollbackFor = Exception.class)
    public DocumentUploadResponse rollback(Long documentId, Long versionId, Long userId) {
        Document document = requireDocument(documentId, false);
        knowledgeBaseService.requireOwned(document.getKbId(), userId);
        DocumentVersion target = documentVersionMapper.selectById(versionId);
        if (target == null || !target.getDocumentId().equals(documentId)) {
            throw new BizException(ErrorCode.NOT_FOUND, "文档版本不存在");
        }
        if (!DocumentStatus.READY.name().equals(target.getStatus())) {
            throw new BizException(ErrorCode.CONFLICT, "只能回滚到已处理完成的版本");
        }
        LocalDateTime now = TimeUtils.now();
        if (!isIndexableStatus(document.getStatus())) {
            throw new BizException(ErrorCode.CONFLICT, "当前文档状态不允许回滚");
        }
        if (documentMapper.prepareReindex(documentId, now) != 1) {
            throw new BizException(ErrorCode.CONFLICT, "当前文档状态不允许回滚");
        }
        StoredFile stored = new StoredFile(target.getStorageKey(), target.getFileName(), target.getFileExt(),
                target.getMimeType(), target.getFileSize(), target.getFileSha256());
        updateDocumentFile(documentId, stored, now);
        chunkStoreService.deleteByDocument(documentId);
        IngestTask task = createTask(documentId, document.getKbId(), target.getId(), null, null, null);
        ingestTaskDispatcher.publishAfterCommit(task, TraceContext.currentTraceId());
        return new DocumentUploadResponse(documentId, task.getId(), target.getFileName(), DocumentStatus.PENDING.name());
    }

    public List<DocumentVersionVO> listVersions(Long documentId, Long userId) {
        Document document = requireDocument(documentId, false);
        knowledgeBaseService.requireReadable(document.getKbId(), userId);
        return documentVersionMapper.selectList(
                        Wrappers.<DocumentVersion>lambdaQuery()
                                .eq(DocumentVersion::getDocumentId, documentId)
                                .orderByDesc(DocumentVersion::getVersionNo))
                .stream()
                .map(version -> DocumentVersionVO.from(version, document.getActiveVersionId()))
                .toList();
    }

    public DocumentFileContent readContent(Long documentId, Long userId) {
        Document document = requireDocument(documentId, false);
        knowledgeBaseService.requireReadable(document.getKbId(), userId);
        byte[] bytes = fileStorage.read(document.getStorageKey());
        return new DocumentFileContent(document.getFileName(), document.getMimeType(),
                document.getFileExt(), bytes);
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
        List<DocumentVersion> versions = documentVersionMapper.selectList(
                Wrappers.<DocumentVersion>lambdaQuery().eq(DocumentVersion::getDocumentId, documentId));
        if (documentMapper.markDeleted(documentId, now) != 1) {
            throw new BizException(ErrorCode.CONFLICT, "删除文档失败");
        }
        deleteFilesAfterCommit(versions.stream().map(DocumentVersion::getStorageKey).toList());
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

    private UploadFile validateUpload(MultipartFile file) {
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
        return new UploadFile(fileName, extension);
    }

    private void validateChunkParameters(Integer chunkSize, Integer chunkOverlap, Integer parentSize) {
        if (chunkSize != null && (chunkSize < 100 || chunkSize > 4000)) {
            throw new BizException(ErrorCode.PARAM_ERROR, "chunkSize 必须在 100-4000 之间");
        }
        if (chunkOverlap != null && (chunkOverlap < 0 || chunkOverlap > 2000)) {
            throw new BizException(ErrorCode.PARAM_ERROR, "chunkOverlap 必须在 0-2000 之间");
        }
        if (chunkSize != null && chunkOverlap != null && chunkOverlap >= chunkSize / 2) {
            throw new BizException(ErrorCode.PARAM_ERROR, "chunkOverlap 必须小于 chunkSize 的一半");
        }
        if (parentSize != null && (parentSize < 100 || parentSize > 8000)) {
            throw new BizException(ErrorCode.PARAM_ERROR, "parentSize 必须在 100-8000 之间");
        }
        if (chunkSize != null && parentSize != null && parentSize < chunkSize) {
            throw new BizException(ErrorCode.PARAM_ERROR, "parentSize 不能小于 chunkSize");
        }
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

    private boolean isIndexableStatus(String status) {
        return DocumentStatus.READY.name().equals(status) || DocumentStatus.FAILED.name().equals(status);
    }

    private DocumentVersion createVersion(Document document, int versionNo) {
        DocumentVersion version = new DocumentVersion();
        version.setKbId(document.getKbId());
        version.setDocumentId(document.getId());
        version.setVersionNo(versionNo);
        version.setFileName(document.getFileName());
        version.setFileExt(document.getFileExt());
        version.setMimeType(document.getMimeType());
        version.setFileSize(document.getFileSize());
        version.setFileSha256(document.getFileSha256());
        version.setStorageKey(document.getStorageKey());
        version.setStatus(DocumentStatus.PENDING.name());
        version.setChunkCount(0);
        documentVersionMapper.insert(version);
        return version;
    }

    private void updateDocumentFile(Long documentId, StoredFile stored, LocalDateTime now) {
        if (documentMapper.updateFileMetadata(documentId, stored.fileName(), stored.fileExt(), stored.mimeType(),
                stored.fileSize(), stored.fileSha256(), stored.storageKey(), now) != 1) {
            throw new BizException(ErrorCode.CONFLICT, "文档状态已变化，无法更新文件");
        }
    }

    private Long resolveTaskVersionId(Document document) {
        if (document.getActiveVersionId() != null) {
            return document.getActiveVersionId();
        }
        List<DocumentVersion> versions = documentVersionMapper.selectList(
                Wrappers.<DocumentVersion>lambdaQuery()
                        .eq(DocumentVersion::getDocumentId, document.getId())
                        .orderByDesc(DocumentVersion::getVersionNo)
                        .last("LIMIT 1"));
        return versions.isEmpty() ? null : versions.get(0).getId();
    }

    private IngestTask createTask(Long documentId, Long kbId, Long versionId,
                                  Integer chunkSize, Integer chunkOverlap, Integer parentSize) {
        IngestTask task = new IngestTask();
        task.setDocumentId(documentId);
        task.setVersionId(versionId);
        task.setKbId(kbId);
        task.setChunkSize(chunkSize);
        task.setChunkOverlap(chunkOverlap);
        task.setParentSize(parentSize);
        task.setStatus(IngestTaskStatus.PENDING.name());
        task.setAttempt(0);
        task.setMaxAttempts(DEFAULT_MAX_ATTEMPTS);
        task.setPublishAttempts(0);
        ingestTaskMapper.insert(task);
        return task;
    }

    private void deleteFilesAfterCommit(List<String> storageKeys) {
        if (storageKeys == null || storageKeys.isEmpty()) {
            return;
        }
        Runnable deleteAll = () -> storageKeys.forEach(fileStorage::delete);
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            deleteAll.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                deleteAll.run();
            }
        });
    }

    private record UploadFile(String fileName, String extension) {
    }
}
