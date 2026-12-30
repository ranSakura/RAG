package io.github.ransakura.rag.retrieval.service;

import io.github.ransakura.rag.common.error.BizException;
import io.github.ransakura.rag.common.error.ErrorCode;
import io.github.ransakura.rag.config.RerankProperties;
import io.github.ransakura.rag.config.RetrievalProperties;
import io.github.ransakura.rag.document.mapper.DocumentMapper;
import io.github.ransakura.rag.embedding.EmbeddingService;
import io.github.ransakura.rag.embedding.ModelProviderException;
import io.github.ransakura.rag.kb.service.KnowledgeBaseService;
import io.github.ransakura.rag.observability.RagMetrics;
import io.github.ransakura.rag.retrieval.dto.RetrievalRequest;
import io.github.ransakura.rag.retrieval.dto.RetrievalResponse;
import io.github.ransakura.rag.retrieval.entity.RetrievalLog;
import io.github.ransakura.rag.retrieval.enums.RetrievalMode;
import io.github.ransakura.rag.retrieval.mapper.RetrievalLogMapper;
import io.github.ransakura.rag.retrieval.rerank.RerankClient;
import io.github.ransakura.rag.retrieval.rerank.RerankResult;
import io.github.ransakura.rag.search.EsChunkHit;
import io.github.ransakura.rag.search.EsChunkSearcher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RetrievalServiceTest {

    @Mock
    private KnowledgeBaseService knowledgeBaseService;
    @Mock
    private DocumentMapper documentMapper;
    @Mock
    private EmbeddingService embeddingService;
    @Mock
    private EsChunkSearcher esChunkSearcher;
    @Mock
    private RerankClient rerankClient;
    @Mock
    private RetrievalLogMapper retrievalLogMapper;
    @Mock
    private RagMetrics ragMetrics;

    private RetrievalProperties retrievalProperties;
    private RerankProperties rerankProperties;
    private RetrievalService retrievalService;

    @BeforeEach
    void setUp() {
        retrievalProperties = new RetrievalProperties();
        retrievalProperties.setCandidateSize(3);
        rerankProperties = new RerankProperties();
        retrievalService = new RetrievalService(knowledgeBaseService, documentMapper,
                embeddingService, esChunkSearcher, retrievalProperties, rerankProperties, rerankClient,
                retrievalLogMapper, ragMetrics);
    }

    @Test
    void shouldReturnVectorHitsAndSwitchMode() {
        stubReadyDocuments();
        when(embeddingService.embedAll(List.of("查询"))).thenReturn(List.of(new float[]{0.1f, 0.2f}));
        when(esChunkSearcher.searchKnn(eq(5L), eq(List.of(1L, 2L)), any(float[].class), anyInt()))
                .thenReturn(List.of(hit("10:0", 10L, "A", 0.9), hit("20:0", 20L, "B", 0.8)));

        RetrievalRequest request = new RetrievalRequest("查询", 2, RetrievalMode.VECTOR, false);
        RetrievalResponse response = retrievalService.retrieve(5L, 7L, request);

        assertEquals("VECTOR", response.mode());
        assertEquals(2, response.hits().size());
        assertEquals(1, response.hits().get(0).refNo());
        assertEquals("10:0", response.hits().get(0).chunkId());
        assertEquals("A", response.hits().get(0).documentName());
        assertEquals(0.9, response.hits().get(0).score(), 1e-9);
        assertTrue(response.grounded());
        verify(esChunkSearcher, never()).searchBm25(anyLong(), anyList(), anyString(), anyInt());
        verify(ragMetrics).recordRetrieval(eq("VECTOR"), eq(false), eq(false), eq(true), eq("success"), anyLong());
    }

    @Test
    void shouldFuseBm25AndVectorWithRrf() {
        stubReadyDocuments();
        when(embeddingService.embedAll(anyList())).thenReturn(List.of(new float[]{0.1f}));
        when(esChunkSearcher.searchBm25(eq(5L), eq(List.of(1L, 2L)), eq("查询"), anyInt()))
                .thenReturn(List.of(hit("10:0", 10L, "A", 4.0), hit("30:0", 30L, "C", 3.0)));
        when(esChunkSearcher.searchKnn(eq(5L), eq(List.of(1L, 2L)), any(float[].class), anyInt()))
                .thenReturn(List.of(hit("20:0", 20L, "B", 0.9), hit("10:0", 10L, "A", 0.8)));

        RetrievalRequest request = new RetrievalRequest("查询", 3, RetrievalMode.HYBRID, false);
        RetrievalResponse response = retrievalService.retrieve(5L, 7L, request);

        assertEquals("HYBRID", response.mode());
        assertEquals(3, response.hits().size());
        assertEquals("10:0", response.hits().get(0).chunkId());
        assertEquals(1.0 / 61 + 1.0 / 62, response.hits().get(0).score(), 1e-9);
        assertEquals("20:0", response.hits().get(1).chunkId());
        assertEquals("30:0", response.hits().get(2).chunkId());
    }

    @Test
    void shouldRejectPrivateKbWithoutPermissionWith4030() {
        when(knowledgeBaseService.requireReadableForRetrieval(5L, 7L))
                .thenThrow(new BizException(ErrorCode.FORBIDDEN, "无权限访问该知识库"));

        BizException ex = assertThrows(BizException.class,
                () -> retrievalService.retrieve(5L, 7L,
                        new RetrievalRequest("查询", 2, RetrievalMode.HYBRID, null)));

        assertEquals(ErrorCode.FORBIDDEN.getCode(), ex.getErrorCode().getCode());
        verifyNoInteractions(documentMapper, embeddingService, esChunkSearcher);
    }

    @Test
    void shouldNotEmbedWhenThereAreNoReadyDocuments() {
        when(documentMapper.selectReadyDocumentIds(5L)).thenReturn(List.of());

        RetrievalOutcome outcome = retrievalService.retrieveForChat(5L, 7L, "查询", 5);

        assertTrue(outcome.response().hits().isEmpty());
        assertFalse(outcome.grounded());
        verifyNoInteractions(embeddingService, esChunkSearcher);
    }

    @Test
    void shouldMarkUngroundedWhenBm25EmptyAndVectorBelowThreshold() {
        stubReadyDocuments();
        when(embeddingService.embedAll(anyList())).thenReturn(List.of(new float[]{0.1f}));
        when(esChunkSearcher.searchBm25(eq(5L), eq(List.of(1L, 2L)), eq("查询"), anyInt()))
                .thenReturn(List.of());
        when(esChunkSearcher.searchKnn(eq(5L), eq(List.of(1L, 2L)), any(float[].class), anyInt()))
                .thenReturn(List.of(hit("10:0", 10L, "A", 0.5)));

        RetrievalOutcome outcome = retrievalService.retrieveForChat(5L, 7L, "查询", 5);

        assertFalse(outcome.grounded());
        assertEquals(0.5, outcome.topVectorScore(), 1e-9);
        assertEquals(1, outcome.response().hits().size());
    }

    @Test
    void shouldMarkGroundedWhenBm25HasHits() {
        stubReadyDocuments();
        when(embeddingService.embedAll(anyList())).thenReturn(List.of(new float[]{0.1f}));
        when(esChunkSearcher.searchBm25(eq(5L), eq(List.of(1L, 2L)), eq("查询"), anyInt()))
                .thenReturn(List.of(hit("10:0", 10L, "A", 4.0)));
        when(esChunkSearcher.searchKnn(eq(5L), eq(List.of(1L, 2L)), any(float[].class), anyInt()))
                .thenReturn(List.of(hit("10:0", 10L, "A", 0.2)));

        RetrievalOutcome outcome = retrievalService.retrieveForChat(5L, 7L, "查询", 5);

        assertTrue(outcome.grounded());
        assertEquals(1, outcome.bm25HitCount());
    }

    @Test
    void shouldUseRerankScoresAndOrderingWhenEnabled() {
        rerankProperties.setEnabled(true);
        stubReadyDocuments();
        when(embeddingService.embedAll(anyList())).thenReturn(List.of(new float[]{0.1f}));
        when(esChunkSearcher.searchBm25(eq(5L), eq(List.of(1L, 2L)), eq("查询"), anyInt()))
                .thenReturn(List.of(hit("10:0", 10L, "A", 4.0), hit("20:0", 20L, "B", 3.0)));
        when(esChunkSearcher.searchKnn(eq(5L), eq(List.of(1L, 2L)), any(float[].class), anyInt()))
                .thenReturn(List.of());
        when(rerankClient.rerank(eq("查询"), anyList(), eq(2)))
                .thenReturn(List.of(new RerankResult(1, 0.95), new RerankResult(0, 0.20)));

        RetrievalResponse response = retrievalService.retrieve(5L, 7L,
                new RetrievalRequest("查询", 2, RetrievalMode.HYBRID, true));

        assertEquals(2, response.hits().size());
        assertEquals("20:0", response.hits().get(0).chunkId());
        assertEquals(0.95, response.hits().get(0).score(), 1e-9);
        assertEquals("10:0", response.hits().get(1).chunkId());
        assertTrue(response.grounded());
        verify(rerankClient).rerank(eq("查询"), anyList(), eq(2));
    }

    @Test
    void shouldUseRerankScoreInsteadOfBm25PresenceForChatGrounding() {
        rerankProperties.setEnabled(true);
        stubReadyDocuments();
        when(embeddingService.embedAll(anyList())).thenReturn(List.of(new float[]{0.1f}));
        when(esChunkSearcher.searchBm25(eq(5L), eq(List.of(1L, 2L)), eq("查询"), anyInt()))
                .thenReturn(List.of(hit("10:0", 10L, "A", 4.0)));
        when(esChunkSearcher.searchKnn(eq(5L), eq(List.of(1L, 2L)), any(float[].class), anyInt()))
                .thenReturn(List.of());
        when(rerankClient.rerank(eq("查询"), anyList(), eq(1)))
                .thenReturn(List.of(new RerankResult(0, 0.4)));

        RetrievalOutcome outcome = retrievalService.retrieveForChat(5L, 7L, "查询", 2);

        assertFalse(outcome.grounded());
        assertFalse(outcome.response().grounded());
        verify(rerankClient).rerank(eq("查询"), anyList(), eq(1));
    }

    @Test
    void shouldPersistRetrievalAuditLog() {
        stubReadyDocuments();
        when(embeddingService.embedAll(anyList())).thenReturn(List.of(new float[]{0.1f}));
        when(esChunkSearcher.searchKnn(eq(5L), eq(List.of(1L, 2L)), any(float[].class), anyInt()))
                .thenReturn(List.of(hit("10:0", 10L, "A", 0.9)));

        retrievalService.retrieve(5L, 7L, new RetrievalRequest("查询", 2, RetrievalMode.VECTOR, false));

        ArgumentCaptor<RetrievalLog> captor = ArgumentCaptor.forClass(RetrievalLog.class);
        verify(retrievalLogMapper).insert(captor.capture());
        RetrievalLog saved = captor.getValue();
        assertEquals(5L, saved.getKbId());
        assertEquals(7L, saved.getUserId());
        assertNull(saved.getSessionId());
        assertEquals("查询", saved.getQueryText());
        assertEquals("VECTOR", saved.getMode());
        assertFalse(saved.getRerank());
        assertEquals(2, saved.getTopK());
        assertEquals(1, saved.getHitCount());
    }

    @Test
    void shouldKeepRetrievalSuccessfulWhenAuditInsertFails() {
        stubReadyDocuments();
        when(embeddingService.embedAll(anyList())).thenReturn(List.of(new float[]{0.1f}));
        when(esChunkSearcher.searchKnn(eq(5L), eq(List.of(1L, 2L)), any(float[].class), anyInt()))
                .thenReturn(List.of(hit("10:0", 10L, "A", 0.9)));
        when(retrievalLogMapper.insert(any(RetrievalLog.class))).thenThrow(new RuntimeException("db down"));

        RetrievalResponse response = retrievalService.retrieve(5L, 7L,
                new RetrievalRequest("查询", 2, RetrievalMode.VECTOR, false));

        assertEquals(1, response.hits().size());
        verify(ragMetrics).recordRetrievalAuditFailure();
    }

    @Test
    void shouldRejectExplicitRerankWhenRerankIsDisabled() {
        BizException ex = assertThrows(BizException.class,
                () -> retrievalService.retrieve(5L, 7L,
                        new RetrievalRequest("查询", 2, RetrievalMode.HYBRID, true)));

        assertEquals(ErrorCode.MODEL_PROVIDER_ERROR.getCode(), ex.getErrorCode().getCode());
        verifyNoInteractions(knowledgeBaseService, documentMapper, embeddingService, esChunkSearcher, rerankClient);
    }

    @Test
    void shouldMapEmbeddingFailureToModelProviderError() {
        stubReadyDocuments();
        when(embeddingService.embedAll(anyList())).thenThrow(new ModelProviderException("embedding down", true));

        BizException ex = assertThrows(BizException.class,
                () -> retrievalService.retrieve(5L, 7L,
                        new RetrievalRequest("查询", 2, RetrievalMode.HYBRID, false)));

        assertEquals(ErrorCode.MODEL_PROVIDER_ERROR.getCode(), ex.getErrorCode().getCode());
        verifyNoInteractions(esChunkSearcher, rerankClient);
    }

    private void stubReadyDocuments() {
        when(documentMapper.selectReadyDocumentIds(5L)).thenReturn(List.of(1L, 2L));
    }

    private EsChunkHit hit(String id, long documentId, String documentName, double score) {
        return new EsChunkHit(id, 1L, 5L, documentId, 0, documentName,
                documentName + " content", "章节", null, score);
    }
}
