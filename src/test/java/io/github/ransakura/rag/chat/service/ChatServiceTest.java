package io.github.ransakura.rag.chat.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.ransakura.rag.chat.client.AtomicChatStreamControl;
import io.github.ransakura.rag.chat.client.ChatClient;
import io.github.ransakura.rag.chat.client.ChatCompletionRequest;
import io.github.ransakura.rag.chat.client.ChatCompletionResult;
import io.github.ransakura.rag.chat.client.ChatStreamControl;
import io.github.ransakura.rag.chat.dto.ChatAskRequest;
import io.github.ransakura.rag.chat.dto.ChatAskResponse;
import io.github.ransakura.rag.chat.dto.ChatCitation;
import io.github.ransakura.rag.chat.dto.ChatUsage;
import io.github.ransakura.rag.chat.entity.ChatMessage;
import io.github.ransakura.rag.chat.entity.ChatSession;
import io.github.ransakura.rag.chat.enums.ChatRole;
import io.github.ransakura.rag.chat.mapper.ChatMessageMapper;
import io.github.ransakura.rag.chat.mapper.ChatSessionMapper;
import io.github.ransakura.rag.chat.stream.ChatStreamSink;
import io.github.ransakura.rag.chat.stream.ChatStreamSinkException;
import io.github.ransakura.rag.common.error.BizException;
import io.github.ransakura.rag.common.error.ErrorCode;
import io.github.ransakura.rag.config.ChatProperties;
import io.github.ransakura.rag.config.RetrievalProperties;
import io.github.ransakura.rag.embedding.ModelProviderException;
import io.github.ransakura.rag.observability.RagMetrics;
import io.github.ransakura.rag.retrieval.dto.RetrievalHit;
import io.github.ransakura.rag.retrieval.dto.RetrievalResponse;
import io.github.ransakura.rag.retrieval.enums.RetrievalMode;
import io.github.ransakura.rag.retrieval.service.RetrievalOutcome;
import io.github.ransakura.rag.retrieval.service.RetrievalService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ChatServiceTest {

    @Mock
    private ChatSessionService chatSessionService;
    @Mock
    private ChatSessionMapper chatSessionMapper;
    @Mock
    private ChatMessageMapper chatMessageMapper;
    @Mock
    private RetrievalService retrievalService;
    @Mock
    private ChatClient chatClient;
    @Mock
    private RagMetrics ragMetrics;

    private ChatProperties chatProperties;
    private ChatService chatService;
    private ChatSession session;
    private final AtomicInteger messageIds = new AtomicInteger(100);

    @BeforeEach
    void setUp() {
        chatProperties = new ChatProperties();
        chatProperties.setProvider("mock");
        chatProperties.setHistoryRounds(2);
        chatProperties.setHistoryMaxTokens(1000);
        ChatPromptBuilder promptBuilder = new ChatPromptBuilder(chatProperties);
        chatService = new ChatService(chatSessionService, chatSessionMapper, chatMessageMapper,
                retrievalService, promptBuilder, List.of(chatClient), chatProperties,
                new RetrievalProperties(), new ObjectMapper(), ragMetrics);
        session = new ChatSession();
        session.setId(9L);
        session.setKbId(5L);
        session.setUserId(7L);
    }

    @Test
    void shouldAnswerWithRetrievalHistoryCitationsAndPersistMessages() {
        stubAskContext();
        when(chatMessageMapper.selectRecentSuccessful(9L, 8)).thenReturn(List.of(
                message(ChatRole.ASSISTANT, "前答"), message(ChatRole.USER, "前问")));
        when(retrievalService.retrieveForChat(5L, 7L, 9L, "问题", 5)).thenReturn(groundedOutcome());
        when(chatClient.name()).thenReturn("mock");
        when(chatClient.stream(any(ChatCompletionRequest.class), any(ChatStreamControl.class), any()))
                .thenAnswer(invocation -> {
                    @SuppressWarnings("unchecked")
                    Consumer<String> onDelta = (Consumer<String>) invocation.getArgument(2);
                    onDelta.accept("回答 [1]");
                    return new ChatCompletionResult("回答 [1]", 10, 5, "test-model");
                });

        ChatAskResponse response = chatService.ask(9L, 7L, new ChatAskRequest("问题", null));

        assertEquals(100L, response.userMessageId());
        assertEquals(101L, response.assistantMessageId());
        assertEquals("回答 [1]", response.answer());
        assertEquals(1, response.citations().size());
        assertEquals(1, response.citations().get(0).refNo());
        assertEquals("10:0", response.citations().get(0).chunkId());
        assertEquals(10, response.usage().promptTokens());
        assertEquals(5, response.usage().completionTokens());
        assertEquals("test-model", response.model());
        assertTrue(response.latencyMs() >= 0);

        ArgumentCaptor<ChatMessage> inserted = ArgumentCaptor.forClass(ChatMessage.class);
        verify(chatMessageMapper, org.mockito.Mockito.times(2)).insert(inserted.capture());
        assertEquals(ChatRole.USER.name(), inserted.getAllValues().get(0).getRole());
        assertEquals("问题", inserted.getAllValues().get(0).getContent());
        assertEquals("SUCCESS", inserted.getAllValues().get(0).getStatus());
        assertEquals(ChatRole.ASSISTANT.name(), inserted.getAllValues().get(1).getRole());
        assertEquals("回答 [1]", inserted.getAllValues().get(1).getContent());
        assertEquals("test-model", inserted.getAllValues().get(1).getModel());
        assertTrue(inserted.getAllValues().get(1).getCitations().contains("\"refNo\":1"));
        assertTrue(inserted.getAllValues().get(1).getCitations().contains("\"chunkId\":\"10:0\""));
        verify(chatSessionMapper).touch(eq(9L), any(LocalDateTime.class));

        ArgumentCaptor<ChatCompletionRequest> requestCaptor =
                ArgumentCaptor.forClass(ChatCompletionRequest.class);
        verify(chatClient).stream(requestCaptor.capture(), any(ChatStreamControl.class), any());
        ChatCompletionRequest prompt = requestCaptor.getValue();
        assertEquals(1, prompt.sourceCount());
        assertEquals(4, prompt.messages().size());
        assertEquals("system", prompt.messages().get(0).role());
        assertEquals("前问", prompt.messages().get(1).content());
        assertEquals("前答", prompt.messages().get(2).content());
        assertEquals("user", prompt.messages().get(3).role());
        assertEquals("问题", prompt.messages().get(3).content());
    }

    @Test
    void shouldRefuseWithoutCallingLlmWhenRetrievalIsNotGrounded() {
        stubAskContext();
        when(chatMessageMapper.selectRecentSuccessful(9L, 8)).thenReturn(List.of());
        when(retrievalService.retrieveForChat(5L, 7L, 9L, "问题", 5))
                .thenReturn(new RetrievalOutcome(
                        new RetrievalResponse("问题", "HYBRID", 3L, false, List.of(hit())), false, 0.2, 0));

        ChatAskResponse response = chatService.ask(9L, 7L, new ChatAskRequest("问题", null));

        assertEquals(chatProperties.getRefusalText(), response.answer());
        assertTrue(response.citations().isEmpty());
        assertEquals(new ChatUsage(0, 0), response.usage());
        assertNull(response.model());
        assertEquals(100L, response.userMessageId());
        assertEquals(101L, response.assistantMessageId());
        verifyNoInteractions(chatClient);
        verify(chatSessionMapper).touch(eq(9L), any(LocalDateTime.class));
        ArgumentCaptor<ChatMessage> inserted = ArgumentCaptor.forClass(ChatMessage.class);
        verify(chatMessageMapper, org.mockito.Mockito.times(2)).insert(inserted.capture());
        assertEquals("[]", inserted.getAllValues().get(1).getCitations());
        assertEquals(0, inserted.getAllValues().get(1).getPromptTokens());
    }

    @Test
    void shouldMapModelFailureToModelProviderErrorAndKeepOnlyUserMessage() {
        stubAskContext();
        when(chatMessageMapper.selectRecentSuccessful(9L, 8)).thenReturn(List.of());
        when(retrievalService.retrieveForChat(5L, 7L, 9L, "问题", 5)).thenReturn(groundedOutcome());
        when(chatClient.name()).thenReturn("mock");
        when(chatClient.stream(any(ChatCompletionRequest.class), any(ChatStreamControl.class), any()))
                .thenThrow(new ModelProviderException("upstream down", true));

        BizException exception = assertThrows(BizException.class,
                () -> chatService.ask(9L, 7L, new ChatAskRequest("问题", null)));

        assertEquals(ErrorCode.MODEL_PROVIDER_ERROR, exception.getErrorCode());
        ArgumentCaptor<ChatMessage> inserted = ArgumentCaptor.forClass(ChatMessage.class);
        verify(chatMessageMapper).insert(inserted.capture());
        assertEquals(ChatRole.USER.name(), inserted.getValue().getRole());
        verify(chatSessionMapper, never()).touch(anyLong(), any());
    }

    @Test
    void shouldRejectInvalidTopKBeforeSavingQuestion() {
        when(chatSessionService.requireOwned(9L, 7L)).thenReturn(session);

        BizException exception = assertThrows(BizException.class,
                () -> chatService.ask(9L, 7L, new ChatAskRequest("问题", 21)));

        assertEquals(ErrorCode.PARAM_ERROR, exception.getErrorCode());
        verify(chatMessageMapper, never()).insert(any(ChatMessage.class));
        verifyNoInteractions(retrievalService, chatClient);
    }

    @Test
    void shouldRejectUnknownProvider() {
        stubAskContext();
        when(chatMessageMapper.selectRecentSuccessful(9L, 8)).thenReturn(List.of());
        when(retrievalService.retrieveForChat(5L, 7L, 9L, "问题", 5)).thenReturn(groundedOutcome());
        chatProperties.setProvider("unsupported");
        when(chatClient.name()).thenReturn("mock");

        BizException exception = assertThrows(BizException.class,
                () -> chatService.ask(9L, 7L, new ChatAskRequest("问题", null)));

        assertEquals(ErrorCode.MODEL_PROVIDER_ERROR, exception.getErrorCode());
        verify(chatMessageMapper).insert(any(ChatMessage.class));
        verify(chatClient, never()).stream(any(), any(), any());
    }

    @Test
    void shouldUseExplicitRetrievalStrategyWhenRequested() {
        stubAskContext();
        when(chatMessageMapper.selectRecentSuccessful(9L, 8)).thenReturn(List.of());
        when(retrievalService.retrieveForChat(5L, 7L, 9L, "问题", 5,
                RetrievalMode.HYBRID, true)).thenReturn(groundedOutcome());
        when(chatClient.name()).thenReturn("mock");
        when(chatClient.stream(any(ChatCompletionRequest.class), any(ChatStreamControl.class), any()))
                .thenAnswer(invocation -> {
                    @SuppressWarnings("unchecked")
                    Consumer<String> onDelta = (Consumer<String>) invocation.getArgument(2);
                    onDelta.accept("回答 [1]");
                    return new ChatCompletionResult("回答 [1]", 10, 5, "test-model");
                });

        ChatAskResponse response = chatService.ask(9L, 7L,
                new ChatAskRequest("问题", null, "HYBRID_RERANK", null));

        assertEquals("回答 [1]", response.answer());
        verify(retrievalService).retrieveForChat(5L, 7L, 9L, "问题", 5,
                RetrievalMode.HYBRID, true);
        verify(retrievalService, never()).retrieveForChat(5L, 7L, 9L, "问题", 5);
    }

    @Test
    void shouldRejectUnknownExplicitRetrievalStrategyBeforeSavingQuestion() {
        when(chatSessionService.requireOwned(9L, 7L)).thenReturn(session);

        BizException exception = assertThrows(BizException.class,
                () -> chatService.ask(9L, 7L, new ChatAskRequest("问题", null, "KEYWORD", null)));

        assertEquals(ErrorCode.PARAM_ERROR, exception.getErrorCode());
        verify(chatMessageMapper, never()).insert(any(ChatMessage.class));
        verifyNoInteractions(retrievalService, chatClient);
    }

    @Test
    void shouldStreamDeltasThenCitationsThenDone() {
        stubAskContext();
        when(chatMessageMapper.selectRecentSuccessful(9L, 8)).thenReturn(List.of());
        when(retrievalService.retrieveForChat(5L, 7L, 9L, "问题", 5)).thenReturn(groundedOutcome());
        when(chatClient.name()).thenReturn("mock");
        when(chatClient.stream(any(ChatCompletionRequest.class), any(ChatStreamControl.class), any()))
                .thenAnswer(invocation -> {
                    @SuppressWarnings("unchecked")
                    Consumer<String> onDelta = (Consumer<String>) invocation.getArgument(2);
                    onDelta.accept("回答 ");
                    onDelta.accept("[1]");
                    return new ChatCompletionResult("回答 [1]", 10, 5, "test-model");
                });
        RecordingSink sink = new RecordingSink();
        AtomicChatStreamControl control = new AtomicChatStreamControl();

        chatService.askStream(9L, 7L, new ChatAskRequest("问题", null), sink, control);

        assertEquals(List.of("delta:回答 ", "delta:[1]", "citations:1", "done:101:10:5"), sink.events);
        assertFalse(control.isCancelled());
        assertEquals(1, sink.citations.size());
        assertEquals("10:0", sink.citations.get(0).chunkId());
        verify(chatMessageMapper, org.mockito.Mockito.times(2)).insert(any(ChatMessage.class));
        verify(chatSessionMapper).touch(eq(9L), any(LocalDateTime.class));
    }

    @Test
    void shouldStreamRefusalWhenRetrievalIsNotGrounded() {
        stubAskContext();
        when(chatMessageMapper.selectRecentSuccessful(9L, 8)).thenReturn(List.of());
        when(retrievalService.retrieveForChat(5L, 7L, 9L, "问题", 5))
                .thenReturn(new RetrievalOutcome(
                        new RetrievalResponse("问题", "HYBRID", 3L, false, List.of(hit())), false, 0.2, 0));
        RecordingSink sink = new RecordingSink();
        AtomicChatStreamControl control = new AtomicChatStreamControl();

        chatService.askStream(9L, 7L, new ChatAskRequest("问题", null), sink, control);

        assertEquals(List.of(
                "delta:" + chatProperties.getRefusalText(),
                "citations:0",
                "done:101:0:0"), sink.events);
        assertFalse(control.isCancelled());
        verifyNoInteractions(chatClient);
        verify(chatMessageMapper, org.mockito.Mockito.times(2)).insert(any(ChatMessage.class));
    }

    @Test
    void shouldEmitErrorEventWhenLlmFailsInStreamingMode() {
        stubAskContext();
        when(chatMessageMapper.selectRecentSuccessful(9L, 8)).thenReturn(List.of());
        when(retrievalService.retrieveForChat(5L, 7L, 9L, "问题", 5)).thenReturn(groundedOutcome());
        when(chatClient.name()).thenReturn("mock");
        when(chatClient.stream(any(ChatCompletionRequest.class), any(ChatStreamControl.class), any()))
                .thenThrow(new ModelProviderException("down", true));
        RecordingSink sink = new RecordingSink();
        AtomicChatStreamControl control = new AtomicChatStreamControl();

        chatService.askStream(9L, 7L, new ChatAskRequest("问题", null), sink, control);

        assertEquals(List.of("error:6003"), sink.events);
        assertFalse(control.isCancelled());
        verify(chatMessageMapper).insert(any(ChatMessage.class));
        verify(chatSessionMapper, never()).touch(anyLong(), any());
    }

    @Test
    void shouldCancelAndNotEmitErrorWhenSseClientDisconnects() {
        stubAskContext();
        when(chatMessageMapper.selectRecentSuccessful(9L, 8)).thenReturn(List.of());
        when(retrievalService.retrieveForChat(5L, 7L, 9L, "问题", 5)).thenReturn(groundedOutcome());
        when(chatClient.name()).thenReturn("mock");
        when(chatClient.stream(any(ChatCompletionRequest.class), any(ChatStreamControl.class), any()))
                .thenAnswer(invocation -> {
                    @SuppressWarnings("unchecked")
                    Consumer<String> onDelta = (Consumer<String>) invocation.getArgument(2);
                    onDelta.accept("回答");
                    return new ChatCompletionResult("回答", 1, 1, "mock");
                });
        ChatStreamSink sink = mock(ChatStreamSink.class);
        doThrow(new ChatStreamSinkException("client disconnected", new RuntimeException()))
                .when(sink).onDelta(anyString());
        AtomicChatStreamControl control = new AtomicChatStreamControl();

        chatService.askStream(9L, 7L, new ChatAskRequest("问题", null), sink, control);

        assertTrue(control.isCancelled());
        verify(sink, never()).onError(anyInt(), anyString(), any());
        verify(chatMessageMapper).insert(any(ChatMessage.class));
        verify(chatSessionMapper, never()).touch(anyLong(), any());
    }

    private void stubAskContext() {
        when(chatSessionService.requireOwned(9L, 7L)).thenReturn(session);
        when(chatMessageMapper.insert(any(ChatMessage.class))).thenAnswer(invocation -> {
            ChatMessage message = invocation.getArgument(0);
            message.setId((long) messageIds.getAndIncrement());
            return 1;
        });
    }

    private RetrievalOutcome groundedOutcome() {
        return new RetrievalOutcome(
                new RetrievalResponse("问题", "HYBRID", 1L, true, List.of(hit())), true, 0.9, 1);
    }

    private RetrievalHit hit() {
        return new RetrievalHit(1, "10:0", 10L, "手册", 0, "第二章", 2, "Redis 预扣库存", 0.9);
    }

    private ChatMessage message(ChatRole role, String content) {
        ChatMessage message = new ChatMessage();
        message.setRole(role.name());
        message.setContent(content);
        return message;
    }

    private static class RecordingSink implements ChatStreamSink {

        private final List<String> events = new ArrayList<>();
        private final List<ChatCitation> citations = new ArrayList<>();

        @Override
        public void onDelta(String content) {
            events.add("delta:" + content);
        }

        @Override
        public void onCitations(List<ChatCitation> citations) {
            this.citations.clear();
            this.citations.addAll(citations);
            events.add("citations:" + citations.size());
        }

        @Override
        public void onDone(Long assistantMessageId, ChatUsage usage, long latencyMs) {
            events.add("done:" + assistantMessageId + ":" + usage.promptTokens() + ":" + usage.completionTokens());
        }

        @Override
        public void onError(int code, String message, String traceId) {
            events.add("error:" + code);
        }
    }
}
