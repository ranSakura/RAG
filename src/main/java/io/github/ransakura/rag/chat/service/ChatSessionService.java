package io.github.ransakura.rag.chat.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.ransakura.rag.chat.dto.ChatCitation;
import io.github.ransakura.rag.chat.dto.ChatMessageVO;
import io.github.ransakura.rag.chat.dto.ChatSessionCreateRequest;
import io.github.ransakura.rag.chat.dto.ChatSessionVO;
import io.github.ransakura.rag.chat.entity.ChatMessage;
import io.github.ransakura.rag.chat.entity.ChatSession;
import io.github.ransakura.rag.chat.mapper.ChatMessageMapper;
import io.github.ransakura.rag.chat.mapper.ChatSessionMapper;
import io.github.ransakura.rag.common.error.BizException;
import io.github.ransakura.rag.common.error.ErrorCode;
import io.github.ransakura.rag.common.web.PageResult;
import io.github.ransakura.rag.kb.service.KnowledgeBaseService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;

@Slf4j
@Service
@RequiredArgsConstructor
public class ChatSessionService {

    private final ChatSessionMapper chatSessionMapper;
    private final ChatMessageMapper chatMessageMapper;
    private final KnowledgeBaseService knowledgeBaseService;
    private final ObjectMapper objectMapper;

    public ChatSessionVO create(Long kbId, Long userId, ChatSessionCreateRequest request) {
        knowledgeBaseService.requireReadableForRetrieval(kbId, userId);
        ChatSession session = new ChatSession();
        session.setKbId(kbId);
        session.setUserId(userId);
        session.setTitle(normalizeTitle(request == null ? null : request.title()));
        chatSessionMapper.insert(session);
        return ChatSessionVO.from(session);
    }

    public PageResult<ChatSessionVO> list(Long kbId, Long userId, int page, int size) {
        validatePage(page, size);
        knowledgeBaseService.requireReadableForRetrieval(kbId, userId);
        long total = chatSessionMapper.countByKbAndUser(kbId, userId);
        List<ChatSessionVO> records = total == 0
                ? List.of()
                : chatSessionMapper.selectPageByKbAndUser(kbId, userId, offset(page, size), size)
                        .stream()
                        .map(ChatSessionVO::from)
                        .toList();
        return PageResult.of(page, size, total, records);
    }

    public PageResult<ChatMessageVO> messages(Long sessionId, Long userId, int page, int size) {
        validatePage(page, size);
        requireOwned(sessionId, userId);
        long total = chatMessageMapper.countBySessionId(sessionId);
        List<ChatMessageVO> records = total == 0
                ? List.of()
                : chatMessageMapper.selectPageBySessionId(sessionId, offset(page, size), size)
                        .stream()
                        .map(message -> ChatMessageVO.of(message,
                                parseCitations(message.getCitations(), sessionId)))
                        .toList();
        return PageResult.of(page, size, total, records);
    }

    public ChatSession requireOwned(Long sessionId, Long userId) {
        ChatSession session = chatSessionMapper.selectById(sessionId);
        if (session == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "会话不存在");
        }
        if (!Objects.equals(session.getUserId(), userId)) {
            throw new BizException(ErrorCode.FORBIDDEN, "无权限访问该会话");
        }
        return session;
    }

    private List<ChatCitation> parseCitations(String json, Long sessionId) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<ChatCitation> citations = objectMapper.readValue(json, new TypeReference<>() {
            });
            return citations == null ? List.of() : citations;
        } catch (JsonProcessingException ex) {
            log.warn("解析会话引用失败: sessionId={}", sessionId, ex);
            return List.of();
        }
    }

    private String normalizeTitle(String title) {
        if (title == null || title.isBlank()) {
            return "新对话";
        }
        String normalized = title.trim();
        if (normalized.length() > 255) {
            throw new BizException(ErrorCode.PARAM_ERROR, "会话标题不能超过 255 个字符");
        }
        return normalized;
    }

    private void validatePage(int page, int size) {
        if (page < 1 || size < 1 || size > 100) {
            throw new BizException(ErrorCode.PARAM_ERROR, "page 必须大于等于 1，size 必须在 1 到 100 之间");
        }
    }

    private long offset(int page, int size) {
        return (long) (page - 1) * size;
    }
}
