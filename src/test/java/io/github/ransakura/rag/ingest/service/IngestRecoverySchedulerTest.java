package io.github.ransakura.rag.ingest.service;

import io.github.ransakura.rag.config.IngestProperties;
import io.github.ransakura.rag.document.entity.Document;
import io.github.ransakura.rag.document.mapper.DocumentMapper;
import io.github.ransakura.rag.ingest.entity.IngestTask;
import io.github.ransakura.rag.ingest.mapper.IngestTaskMapper;
import io.github.ransakura.rag.ingest.mq.IngestMessage;
import io.github.ransakura.rag.ingest.mq.IngestTaskDispatcher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class IngestRecoverySchedulerTest {

    @Mock
    private IngestTaskMapper ingestTaskMapper;
    @Mock
    private DocumentMapper documentMapper;
    @Mock
    private IngestTaskDispatcher dispatcher;
    @Mock
    private IngestLifecycleService lifecycleService;
    @Mock
    private IngestProperties properties;

    @InjectMocks
    private IngestRecoveryScheduler scheduler;

    @Test
    void shouldRepublishPendingTaskAndTouchIt() {
        IngestTask task = task("PENDING", 0, 3);
        Document document = document();
        when(ingestTaskMapper.selectList(any()))
                .thenReturn(List.of(task))
                .thenReturn(List.of());
        when(documentMapper.selectById(10L)).thenReturn(document);
        when(ingestTaskMapper.incrementPublishAttempts(eq(1L), any(LocalDateTime.class))).thenReturn(1);
        when(dispatcher.publishNow(any(IngestMessage.class))).thenReturn(true);

        scheduler.recover();

        ArgumentCaptor<IngestMessage> captor = ArgumentCaptor.forClass(IngestMessage.class);
        verify(ingestTaskMapper).incrementPublishAttempts(eq(1L), any(LocalDateTime.class));
        verify(dispatcher).publishNow(captor.capture());
        assertEquals(1L, captor.getValue().getTaskId());
        assertEquals(10L, captor.getValue().getDocumentId());
        assertEquals("recovery-1", captor.getValue().getTraceId());
        verify(ingestTaskMapper).touch(eq(1L), any(LocalDateTime.class));
    }

    @Test
    void shouldFailPendingTaskAfterPublishAttemptsExhausted() {
        IngestTask task = task("PENDING", 0, 3);
        task.setPublishAttempts(3);
        when(ingestTaskMapper.selectList(any()))
                .thenReturn(List.of(task))
                .thenReturn(List.of());
        when(documentMapper.selectById(10L)).thenReturn(document());

        scheduler.recover();

        verify(ingestTaskMapper, never()).incrementPublishAttempts(anyLong(), any(LocalDateTime.class));
        verify(dispatcher, never()).publishNow(any());
        verify(lifecycleService).markFailed(eq(1L), eq(10L), eq(0), anyString(), any(LocalDateTime.class));
    }

    @Test
    void shouldResetStaleProcessingTaskAndRepublish() {
        IngestTask task = task("PROCESSING", 1, 3);
        task.setStartedAt(LocalDateTime.now().minusMinutes(30));
        when(ingestTaskMapper.selectList(any()))
                .thenReturn(List.of())
                .thenReturn(List.of(task));
        when(ingestTaskMapper.resetStaleProcessing(eq(1L), anyString(), any(LocalDateTime.class))).thenReturn(1);
        when(documentMapper.selectById(10L)).thenReturn(document());
        when(dispatcher.publishNow(any(IngestMessage.class))).thenReturn(true);

        scheduler.recover();

        verify(ingestTaskMapper).resetStaleProcessing(eq(1L), anyString(), any(LocalDateTime.class));
        verify(dispatcher).publishNow(any(IngestMessage.class));
        verify(ingestTaskMapper).touch(eq(1L), any(LocalDateTime.class));
        verify(lifecycleService, never()).markFailed(anyLong(), anyLong(), anyInt(), anyString(), any());
    }

    @Test
    void shouldFailTaskWhenStaleAndAttemptsExhausted() {
        IngestTask task = task("PROCESSING", 3, 3);
        task.setStartedAt(LocalDateTime.now().minusMinutes(30));
        when(ingestTaskMapper.selectList(any()))
                .thenReturn(List.of())
                .thenReturn(List.of(task));

        scheduler.recover();

        verify(lifecycleService).markFailed(eq(1L), eq(10L), eq(3), anyString(), any(LocalDateTime.class));
        verify(dispatcher, never()).publishNow(any());
        verify(ingestTaskMapper, never()).resetStaleProcessing(any(), anyString(), any());
        verify(ingestTaskMapper, times(2)).selectList(any());
    }

    private IngestTask task(String status, int attempt, int maxAttempts) {
        IngestTask task = new IngestTask();
        task.setId(1L);
        task.setDocumentId(10L);
        task.setKbId(100L);
        task.setStatus(status);
        task.setAttempt(attempt);
        task.setMaxAttempts(maxAttempts);
        task.setPublishAttempts(0);
        task.setUpdatedAt(LocalDateTime.now().minusMinutes(30));
        return task;
    }

    private Document document() {
        Document document = new Document();
        document.setId(10L);
        document.setKbId(100L);
        document.setStatus("PENDING");
        return document;
    }
}
