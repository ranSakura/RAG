package io.github.ransakura.rag.ingest.service;

import io.github.ransakura.rag.document.chunk.TextChunk;
import io.github.ransakura.rag.document.chunk.TextChunker;
import io.github.ransakura.rag.document.entity.Chunk;
import io.github.ransakura.rag.document.entity.Document;
import io.github.ransakura.rag.document.entity.DocumentVersion;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class IngestProcessorTest {

    @Mock
    private IngestTaskMapper ingestTaskMapper;
    @Mock
    private DocumentMapper documentMapper;
    @Mock
    private DocumentVersionMapper documentVersionMapper;
    @Mock
    private FileStorage fileStorage;
    @Mock
    private DocumentParser documentParser;
    @Mock
    private TextChunker textChunker;
    @Mock
    private EmbeddingService embeddingService;
    @Mock
    private ChunkStoreService chunkStoreService;
    @Mock
    private EsChunkIndexer esChunkIndexer;
    @Mock
    private IngestLifecycleService ingestLifecycleService;
    @Mock
    private DocumentSummaryService documentSummaryService;

    @InjectMocks
    private IngestProcessor processor;

    @Test
    void shouldIgnoreDuplicateMessageWhenClaimFails() {
        IngestMessage message = new IngestMessage(1L, 10L, 100L, 0, "trace");
        when(ingestTaskMapper.claim(eq(1L), any(LocalDateTime.class))).thenReturn(0);

        processor.process(message);

        verifyNoInteractions(documentMapper, fileStorage, documentParser, textChunker,
                embeddingService, chunkStoreService, esChunkIndexer, ingestLifecycleService);
    }

    @Test
    void shouldRunPipelineAndCompleteSuccess() {
        IngestTask task = task();
        Document document = document();
        Chunk chunk = new Chunk();
        chunk.setId(5L);
        chunk.setDocumentId(10L);
        chunk.setChunkIndex(0);
        when(ingestTaskMapper.claim(eq(1L), any(LocalDateTime.class))).thenReturn(1);
        when(ingestTaskMapper.selectById(1L)).thenReturn(task);
        when(documentMapper.selectById(10L)).thenReturn(document);
        when(documentMapper.updateStage(eq(10L), anyString(), any(LocalDateTime.class))).thenReturn(1);
        when(fileStorage.read("kb/doc.md")).thenReturn("hello".getBytes(StandardCharsets.UTF_8));
        when(documentParser.parse(eq("md"), any(byte[].class)))
                .thenReturn(List.of(new ParsedBlock("hello", "H1", null)));
        when(textChunker.chunk(anyList(), any(), any(), any()))
                .thenReturn(List.of(new TextChunk("hello", "H1", null, 1)));
        when(embeddingService.embedAll(anyList())).thenReturn(List.of(new float[]{0.1f, 0.2f}));
        when(chunkStoreService.replaceChunks(eq(100L), eq(10L), anyList())).thenReturn(List.of(chunk));
        when(documentSummaryService.summarize(eq(document), anyList())).thenReturn("摘要");

        processor.process(new IngestMessage(1L, 10L, 100L, 0, "trace"));

        verify(fileStorage).read("kb/doc.md");
        verify(documentParser).parse(eq("md"), any(byte[].class));
        verify(textChunker).chunk(anyList(), any(), any(), any());
        verify(embeddingService).embedAll(List.of("hello"));
        verify(chunkStoreService).replaceChunks(eq(100L), eq(10L), anyList());
        verify(esChunkIndexer).deleteByDocument(10L);
        verify(esChunkIndexer).indexChunks(eq(document), eq(List.of(chunk)), anyList());
        verify(ingestLifecycleService).completeSuccess(eq(1L), eq(10L), isNull(), eq("摘要"),
                eq(1), eq(1), any(LocalDateTime.class));
        verify(ingestLifecycleService, never()).completeSuccess(anyLong(), anyLong(), anyInt(),
                anyInt(), any(LocalDateTime.class));
        verify(ingestLifecycleService, never()).markFailed(anyLong(), anyLong(), any(), anyInt(), anyString(),
                any(LocalDateTime.class));
    }

    @Test
    void shouldMarkFailedAndCleanupWhenPipelineFails() {
        IngestTask task = task();
        Document document = document();
        when(ingestTaskMapper.claim(eq(1L), any(LocalDateTime.class))).thenReturn(1);
        when(ingestTaskMapper.selectById(1L)).thenReturn(task);
        when(documentMapper.selectById(10L)).thenReturn(document);
        when(documentMapper.updateStage(eq(10L), anyString(), any(LocalDateTime.class))).thenReturn(1);
        when(fileStorage.read("kb/doc.md")).thenReturn("hello".getBytes(StandardCharsets.UTF_8));
        when(documentParser.parse(eq("md"), any(byte[].class)))
                .thenReturn(List.of(new ParsedBlock("hello", null, null)));
        when(textChunker.chunk(anyList(), any(), any(), any()))
                .thenReturn(List.of(new TextChunk("hello", null, null, 1)));
        when(embeddingService.embedAll(anyList())).thenThrow(new IllegalStateException("provider down"));

        processor.process(new IngestMessage(1L, 10L, 100L, 0, "trace"));

        verify(esChunkIndexer).deleteByDocument(10L);
        verify(ingestLifecycleService).markFailed(eq(1L), eq(10L), isNull(), eq(1),
                contains("provider down"), any(LocalDateTime.class));
        verify(ingestLifecycleService, never()).completeSuccess(anyLong(), anyLong(), any(),
                any(), anyInt(), anyInt(), any(LocalDateTime.class));
    }

    private IngestTask task() {
        IngestTask task = new IngestTask();
        task.setId(1L);
        task.setDocumentId(10L);
        task.setKbId(100L);
        task.setStatus("PROCESSING");
        task.setAttempt(1);
        task.setMaxAttempts(3);
        return task;
    }

    private Document document() {
        Document document = new Document();
        document.setId(10L);
        document.setKbId(100L);
        document.setFileExt("md");
        document.setStorageKey("kb/doc.md");
        document.setStatus("PENDING");
        return document;
    }
}
