package io.github.ransakura.rag.chat.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.ransakura.rag.chat.dto.ChatMessageVO;
import io.github.ransakura.rag.chat.dto.ChatSessionCreateRequest;
import io.github.ransakura.rag.chat.dto.ChatSessionVO;
import io.github.ransakura.rag.chat.entity.ChatMessage;
import io.github.ransakura.rag.chat.entity.ChatSession;
import io.github.ransakura.rag.chat.enums.ChatRole;
import io.github.ransakura.rag.chat.mapper.ChatMessageMapper;
import io.github.ransakura.rag.chat.mapper.ChatSessionMapper;
import io.github.ransakura.rag.common.error.BizException;
import io.github.ransakura.rag.common.error.ErrorCode;
import io.github.ransakura.rag.common.web.PageResult;
import io.github.ransakura.rag.kb.service.KnowledgeBaseService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ChatSessionServiceTest {

    @Mock
    private ChatSessionMapper chatSessionMapper;
    @Mock
    private ChatMessageMapper chatMessageMapper;
    @Mock
    private KnowledgeBaseService knowledgeBaseService;

    private ObjectMapper objectMapper;
    private ChatSessionService service;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        service = new ChatSessionService(chatSessionMapper, chatMessageMapper, knowledgeBaseService, objectMapper);
    }

    @Test
    void shouldCreateSessionWithTrimmedTitleOrDefaultTitle() {
        when(knowledgeBaseService.requireReadableForRetrieval(5L, 7L)).thenReturn(null);
        when(chatSessionMapper.insert(any(ChatSession.class))).thenAnswer(invocation -> {
            ChatSession session = invocation.getArgument(0);
            session.setId(3L);
            session.setCreatedAt(LocalDateTime.of(2026, 12, 29, 22, 0));
            session.setUpdatedAt(session.getCreatedAt());
            return 1;
        });

        ChatSessionVO withTitle = service.create(5L, 7L, new ChatSessionCreateRequest("  我的会话  "));
        ChatSessionVO withDefault = service.create(5L, 7L, new ChatSessionCreateRequest("   "));

        assertEquals(3L, withTitle.id());
        assertEquals("我的会话", withTitle.title());
        assertEquals(5L, withTitle.kbId());
        assertEquals(2026, withTitle.createdAt().getYear());
        assertEquals("新对话", withDefault.title());
        verify(knowledgeBaseService, org.mockito.Mockito.times(2)).requireReadableForRetrieval(5L, 7L);
    }

    @Test
    void shouldRejectTooLongTitleBeforeInserting() {
        when(knowledgeBaseService.requireReadableForRetrieval(5L, 7L)).thenReturn(null);

        BizException exception = assertThrows(BizException.class,
                () -> service.create(5L, 7L, new ChatSessionCreateRequest("x".repeat(256))));

        assertEquals(ErrorCode.PARAM_ERROR, exception.getErrorCode());
        verify(chatSessionMapper, never()).insert(any(ChatSession.class));
    }

    @Test
    void shouldListSessionsWithPagination() {
        ChatSession session = session(9L, 5L, 7L, "会话一");
        when(knowledgeBaseService.requireReadableForRetrieval(5L, 7L)).thenReturn(null);
        when(chatSessionMapper.countByKbAndUser(5L, 7L)).thenReturn(1L);
        when(chatSessionMapper.selectPageByKbAndUser(5L, 7L, 0L, 20)).thenReturn(List.of(session));

        PageResult<ChatSessionVO> result = service.list(5L, 7L, 1, 20);

        assertEquals(1, result.page());
        assertEquals(20, result.size());
        assertEquals(1L, result.total());
        assertEquals(1, result.records().size());
        assertEquals("会话一", result.records().get(0).title());
    }

    @Test
    void shouldReturnMessagesWithParsedCitations() {
        ChatSession session = session(9L, 5L, 7L, "会话一");
        ChatMessage message = new ChatMessage();
        message.setId(100L);
        message.setSessionId(9L);
        message.setUserId(7L);
        message.setRole(ChatRole.ASSISTANT.name());
        message.setContent("这是回答[1]");
        message.setCitations("[{\"refNo\":1,\"chunkId\":\"10:0\",\"documentId\":10,\"documentName\":\"手册\",\"sectionPath\":\"第二章\",\"pageNo\":2}]");
        message.setPromptTokens(12);
        message.setCompletionTokens(34);
        message.setModel("mock-chat");
        message.setLatencyMs(56);
        message.setCreatedAt(LocalDateTime.of(2026, 12, 29, 22, 1));
        when(chatSessionMapper.selectById(9L)).thenReturn(session);
        when(chatMessageMapper.countBySessionId(9L)).thenReturn(1L);
        when(chatMessageMapper.selectPageBySessionId(9L, 0L, 20)).thenReturn(List.of(message));

        PageResult<ChatMessageVO> result = service.messages(9L, 7L, 1, 20);

        assertEquals(1, result.records().size());
        ChatMessageVO vo = result.records().get(0);
        assertEquals("ASSISTANT", vo.role());
        assertEquals(1, vo.citations().size());
        assertEquals("10:0", vo.citations().get(0).chunkId());
        assertEquals(12, vo.promptTokens());
        assertEquals("mock-chat", vo.model());
        assertEquals(2026, vo.createdAt().getYear());
    }

    @Test
    void shouldReturnEmptyCitationsWhenStoredJsonIsInvalid() {
        ChatSession session = session(9L, 5L, 7L, "会话一");
        ChatMessage message = new ChatMessage();
        message.setSessionId(9L);
        message.setRole(ChatRole.ASSISTANT.name());
        message.setContent("回答");
        message.setCitations("not-json");
        when(chatSessionMapper.selectById(9L)).thenReturn(session);
        when(chatMessageMapper.countBySessionId(9L)).thenReturn(1L);
        when(chatMessageMapper.selectPageBySessionId(9L, 0L, 20)).thenReturn(List.of(message));

        PageResult<ChatMessageVO> result = service.messages(9L, 7L, 1, 20);

        assertTrue(result.records().get(0).citations().isEmpty());
    }

    @Test
    void shouldRejectSessionAccessForMissingOrForeignSession() {
        when(chatSessionMapper.selectById(9L)).thenReturn(null);
        BizException missing = assertThrows(BizException.class, () -> service.requireOwned(9L, 7L));
        assertEquals(ErrorCode.NOT_FOUND, missing.getErrorCode());

        ChatSession foreign = session(9L, 5L, 8L, "别人的会话");
        when(chatSessionMapper.selectById(9L)).thenReturn(foreign);
        BizException forbidden = assertThrows(BizException.class, () -> service.requireOwned(9L, 7L));
        assertEquals(ErrorCode.FORBIDDEN, forbidden.getErrorCode());
    }

    @Test
    void shouldRejectInvalidPageBeforeAnyDatabaseAccess() {
        BizException exception = assertThrows(BizException.class, () -> service.messages(9L, 7L, 0, 20));

        assertEquals(ErrorCode.PARAM_ERROR, exception.getErrorCode());
        verify(chatMessageMapper, never()).countBySessionId(any());
    }

    private ChatSession session(Long id, Long kbId, Long userId, String title) {
        ChatSession session = new ChatSession();
        session.setId(id);
        session.setKbId(kbId);
        session.setUserId(userId);
        session.setTitle(title);
        session.setCreatedAt(LocalDateTime.of(2026, 12, 29, 22, 0));
        session.setUpdatedAt(LocalDateTime.of(2026, 12, 29, 22, 0));
        return session;
    }
}
