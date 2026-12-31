package io.github.ransakura.rag.document.service;

import io.github.ransakura.rag.common.error.BizException;
import io.github.ransakura.rag.common.error.ErrorCode;
import io.github.ransakura.rag.document.dto.DocumentUploadResponse;
import io.github.ransakura.rag.document.entity.Document;
import io.github.ransakura.rag.document.entity.DocumentVersion;
import io.github.ransakura.rag.document.enums.DocumentStatus;
import io.github.ransakura.rag.document.mapper.ChunkMapper;
import io.github.ransakura.rag.document.mapper.DocumentMapper;
import io.github.ransakura.rag.document.mapper.DocumentVersionMapper;
import io.github.ransakura.rag.document.storage.FileStorage;
import io.github.ransakura.rag.document.storage.StoredFile;
import io.github.ransakura.rag.ingest.entity.IngestTask;
import io.github.ransakura.rag.ingest.enums.IngestTaskStatus;
import io.github.ransakura.rag.ingest.mapper.IngestTaskMapper;
import io.github.ransakura.rag.ingest.mq.IngestTaskDispatcher;
import io.github.ransakura.rag.kb.service.KnowledgeBaseService;
import io.github.ransakura.rag.search.EsChunkIndexer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DocumentServiceTest {

    @Mock
    private DocumentMapper documentMapper;

    @Mock
    private DocumentVersionMapper documentVersionMapper;

    @Mock
    private IngestTaskMapper ingestTaskMapper;

    @Mock
    private KnowledgeBaseService knowledgeBaseService;

    @Mock
    private FileStorage fileStorage;

    @Mock
    private ChunkMapper chunkMapper;

    @Mock
    private ChunkStoreService chunkStoreService;

    @Mock
    private EsChunkIndexer esChunkIndexer;

    @Mock
    private IngestTaskDispatcher ingestTaskDispatcher;

    @InjectMocks
    private DocumentService documentService;

    @Test
    void shouldStoreFileAndCreatePendingDocumentAndTask() {
        when(knowledgeBaseService.requireOwned(1L, 7L)).thenReturn(null);
        MockMultipartFile file = new MockMultipartFile("file", "manual.pdf", "application/pdf",
                "hello".getBytes(StandardCharsets.UTF_8));
        StoredFile stored = new StoredFile("1/uuid.pdf", "manual.pdf", "pdf", "application/pdf", 5L, "abc123");
        when(fileStorage.store(1L, file, "manual.pdf", "pdf")).thenReturn(stored);
        when(documentMapper.insert(any(Document.class))).thenAnswer(invocation -> {
            Document document = invocation.getArgument(0);
            document.setId(100L);
            return 1;
        });
        when(ingestTaskMapper.insert(any(IngestTask.class))).thenAnswer(invocation -> {
            IngestTask task = invocation.getArgument(0);
            task.setId(200L);
            return 1;
        });
        when(documentVersionMapper.insert(any(DocumentVersion.class))).thenAnswer(invocation -> {
            DocumentVersion version = invocation.getArgument(0);
            version.setId(300L);
            return 1;
        });

        DocumentUploadResponse response = documentService.upload(1L, 7L, file);

        assertEquals(100L, response.documentId());
        assertEquals(200L, response.taskId());
        assertEquals("manual.pdf", response.fileName());
        assertEquals(DocumentStatus.PENDING.name(), response.status());

        ArgumentCaptor<Document> documentCaptor = ArgumentCaptor.forClass(Document.class);
        verify(documentMapper).insert(documentCaptor.capture());
        Document document = documentCaptor.getValue();
        assertEquals(1L, document.getKbId());
        assertEquals(7L, document.getCreatedBy());
        assertEquals("pdf", document.getFileExt());
        assertEquals("application/pdf", document.getMimeType());
        assertEquals(5L, document.getFileSize());
        assertEquals("abc123", document.getFileSha256());
        assertEquals(DocumentStatus.PENDING.name(), document.getStatus());
        assertEquals(0, document.getRetryCount());
        assertEquals(0, document.getChunkCount());

        ArgumentCaptor<DocumentVersion> versionCaptor = ArgumentCaptor.forClass(DocumentVersion.class);
        verify(documentVersionMapper).insert(versionCaptor.capture());
        assertEquals(1, versionCaptor.getValue().getVersionNo());
        assertEquals(100L, versionCaptor.getValue().getDocumentId());

        ArgumentCaptor<IngestTask> taskCaptor = ArgumentCaptor.forClass(IngestTask.class);
        verify(ingestTaskMapper).insert(taskCaptor.capture());
        IngestTask task = taskCaptor.getValue();
        assertEquals(100L, task.getDocumentId());
        assertEquals(1L, task.getKbId());
        assertEquals(300L, task.getVersionId());
        assertEquals(IngestTaskStatus.PENDING.name(), task.getStatus());
        assertEquals(0, task.getAttempt());
        assertEquals(3, task.getMaxAttempts());
        verify(ingestTaskDispatcher).publishAfterCommit(eq(task), isNull());
    }

    @Test
    void shouldPrepareReindexAndPublishNewTask() {
        when(knowledgeBaseService.requireOwned(1L, 7L)).thenReturn(null);
        Document document = new Document();
        document.setId(100L);
        document.setKbId(1L);
        document.setFileName("manual.pdf");
        document.setStatus(DocumentStatus.READY.name());
        document.setActiveVersionId(50L);
        when(documentMapper.selectById(100L)).thenReturn(document);
        when(documentMapper.prepareReindex(eq(100L), any(LocalDateTime.class))).thenReturn(1);
        when(ingestTaskMapper.insert(any(IngestTask.class))).thenAnswer(invocation -> {
            IngestTask task = invocation.getArgument(0);
            task.setId(300L);
            return 1;
        });

        DocumentUploadResponse response = documentService.reindex(100L, 7L);

        assertEquals(100L, response.documentId());
        assertEquals(300L, response.taskId());
        assertEquals(DocumentStatus.PENDING.name(), response.status());
        verify(chunkStoreService).deleteByDocument(100L);
        ArgumentCaptor<IngestTask> taskCaptor = ArgumentCaptor.forClass(IngestTask.class);
        verify(ingestTaskMapper).insert(taskCaptor.capture());
        assertEquals(0, taskCaptor.getValue().getAttempt());
        assertEquals(50L, taskCaptor.getValue().getVersionId());
        verify(ingestTaskDispatcher).publishAfterCommit(any(IngestTask.class), isNull());
    }

    @Test
    void shouldDeleteIndexChunksTasksAndFile() {
        when(knowledgeBaseService.requireOwned(1L, 7L)).thenReturn(null);
        Document document = new Document();
        document.setId(100L);
        document.setKbId(1L);
        document.setStorageKey("1/uuid.pdf");
        document.setStatus(DocumentStatus.READY.name());
        when(documentMapper.selectById(100L)).thenReturn(document);
        when(documentMapper.markDeleting(eq(100L), any(LocalDateTime.class))).thenReturn(1);
        when(documentMapper.markDeleted(eq(100L), any(LocalDateTime.class))).thenReturn(1);
        DocumentVersion v1 = new DocumentVersion();
        v1.setStorageKey("1/uuid.pdf");
        DocumentVersion v2 = new DocumentVersion();
        v2.setStorageKey("1/older.pdf");
        when(documentVersionMapper.selectList(any())).thenReturn(List.of(v1, v2));

        documentService.delete(100L, 7L);

        verify(esChunkIndexer).deleteByDocument(100L);
        verify(chunkStoreService).deleteByDocument(100L);
        verify(ingestTaskMapper).deleteByDocument(100L);
        verify(fileStorage).delete("1/uuid.pdf");
        verify(fileStorage).delete("1/older.pdf");
    }

    @Test
    void shouldRejectUnsupportedFileExtension() {
        when(knowledgeBaseService.requireOwned(1L, 7L)).thenReturn(null);
        MockMultipartFile file = new MockMultipartFile("file", "run.exe", "application/octet-stream",
                new byte[]{1, 2, 3});

        BizException ex = assertThrows(BizException.class, () -> documentService.upload(1L, 7L, file));

        assertEquals(ErrorCode.DOCUMENT_UNSUPPORTED.getCode(), ex.getErrorCode().getCode());
        verify(fileStorage, never()).store(anyLong(), any(), anyString(), anyString());
        verify(documentMapper, never()).insert(any(Document.class));
    }

    @Test
    void shouldRejectEmptyFile() {
        when(knowledgeBaseService.requireOwned(1L, 7L)).thenReturn(null);
        MockMultipartFile file = new MockMultipartFile("file", "note.md", "text/markdown", new byte[0]);

        BizException ex = assertThrows(BizException.class, () -> documentService.upload(1L, 7L, file));

        assertEquals(ErrorCode.PARAM_ERROR.getCode(), ex.getErrorCode().getCode());
        verify(fileStorage, never()).store(anyLong(), any(), anyString(), anyString());
    }

    @Test
    void shouldDeleteStoredFileWhenDatabaseWriteFails() {
        when(knowledgeBaseService.requireOwned(1L, 7L)).thenReturn(null);
        MockMultipartFile file = new MockMultipartFile("file", "note.md", "text/markdown",
                "hello".getBytes(StandardCharsets.UTF_8));
        StoredFile stored = new StoredFile("1/uuid.md", "note.md", "md", "text/markdown", 5L, "digest");
        when(fileStorage.store(1L, file, "note.md", "md")).thenReturn(stored);
        when(documentMapper.insert(any(Document.class))).thenThrow(new IllegalStateException("db down"));

        assertThrows(IllegalStateException.class, () -> documentService.upload(1L, 7L, file));

        verify(fileStorage).delete("1/uuid.md");
    }

    @Test
    void shouldRejectBlankOriginalFilename() {
        when(knowledgeBaseService.requireOwned(1L, 7L)).thenReturn(null);
        MockMultipartFile file = new MockMultipartFile("file", " ", "text/markdown",
                "hello".getBytes(StandardCharsets.UTF_8));

        BizException ex = assertThrows(BizException.class, () -> documentService.upload(1L, 7L, file));

        assertEquals(ErrorCode.DOCUMENT_UNSUPPORTED.getCode(), ex.getErrorCode().getCode());
    }
}
