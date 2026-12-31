package io.github.ransakura.rag.chat.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.ransakura.rag.chat.client.AtomicChatStreamControl;
import io.github.ransakura.rag.chat.client.ChatClient;
import io.github.ransakura.rag.chat.client.ChatCompletionRequest;
import io.github.ransakura.rag.chat.client.ChatCompletionResult;
import io.github.ransakura.rag.chat.client.ChatStreamControl;
import io.github.ransakura.rag.chat.client.ChatTurn;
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
import io.github.ransakura.rag.common.util.TimeUtils;
import io.github.ransakura.rag.common.trace.TraceContext;
import io.github.ransakura.rag.config.ChatProperties;
import io.github.ransakura.rag.config.RetrievalProperties;
import io.github.ransakura.rag.embedding.ModelProviderException;
import io.github.ransakura.rag.observability.RagMetrics;
import io.github.ransakura.rag.retrieval.dto.RetrievalHit;
import io.github.ransakura.rag.retrieval.enums.RetrievalMode;
import io.github.ransakura.rag.retrieval.service.RetrievalOutcome;
import io.github.ransakura.rag.retrieval.service.RetrievalService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 问答核心：检索 → 证据判断 → Prompt → LLM → 引用解析 → 落库。
 * 非流式与 SSE 流式共用同一套规则；失败时用户消息保留，助手消息只在完整成功后保存。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatService {

    private final ChatSessionService chatSessionService;
    private final ChatSessionMapper chatSessionMapper;
    private final ChatMessageMapper chatMessageMapper;
    private final RetrievalService retrievalService;
    private final ChatPromptBuilder chatPromptBuilder;
    private final List<ChatClient> chatClients;
    private final ChatProperties chatProperties;
    private final RetrievalProperties retrievalProperties;
    private final ObjectMapper objectMapper;
    private final RagMetrics ragMetrics;

    public void requireAskable(Long sessionId, Long userId) {
        chatSessionService.requireOwned(sessionId, userId);
    }

    public ChatAskResponse ask(Long sessionId, Long userId, ChatAskRequest request) {
        long startedAt = System.nanoTime();
        String chatOutcome = "error";
        try {
            ChatSession session = chatSessionService.requireOwned(sessionId, userId);
            String question = normalizeQuestion(request);
            int topK = resolveTopK(request.topK());
            ChatRetrievalStrategy strategy = resolveStrategy(request);
            List<ChatTurn> history = loadHistory(sessionId);
            ChatMessage userMessage = saveUserMessage(sessionId, userId, question);
            RetrievalOutcome evidence = retrieveEvidence(session, userId, sessionId, question, topK, strategy);
            if (!hasEvidence(evidence)) {
                long latencyMs = elapsedMillis(startedAt);
                String refusal = chatProperties.getRefusalText();
                ChatMessage assistant = saveAssistantMessage(sessionId, userId, refusal,
                        List.of(), 0, 0, null, latencyMs);
                chatSessionMapper.touch(sessionId, TimeUtils.now());
                chatOutcome = "refusal";
                return new ChatAskResponse(userMessage.getId(), assistant.getId(), refusal,
                        List.of(), ChatUsage.zero(), latencyMs, null);
            }
            List<RetrievalHit> hits = evidence.response().hits();
            ChatCompletionRequest completionRequest = chatPromptBuilder.build(hits, history, question);
            ChatClient client = resolveClient();
            StringBuilder answerBuffer = new StringBuilder();
            ChatCompletionResult result;
            String answer;
            try {
                result = client.stream(completionRequest, new AtomicChatStreamControl(), answerBuffer::append);
                answer = finalAnswer(answerBuffer, result);
            } catch (ModelProviderException ex) {
                ragMetrics.recordLlmFailure(chatProperties.getModel());
                log.warn("模型服务调用失败: sessionId={}, provider={}", sessionId, chatProperties.getProvider(), ex);
                throw new BizException(ErrorCode.MODEL_PROVIDER_ERROR, "模型服务调用失败");
            } catch (BizException ex) {
                if (ex.getErrorCode() == ErrorCode.MODEL_PROVIDER_ERROR) {
                    ragMetrics.recordLlmFailure(chatProperties.getModel());
                }
                throw ex;
            }
            ragMetrics.recordLlmSuccess(result.model(), result.promptTokens(), result.completionTokens());
            List<ChatCitation> citations = CitationParser.parse(answer, hits);
            long latencyMs = elapsedMillis(startedAt);
            ChatMessage assistant = saveAssistantMessage(sessionId, userId, answer, citations,
                    result.promptTokens(), result.completionTokens(), result.model(), latencyMs);
            chatSessionMapper.touch(sessionId, TimeUtils.now());
            chatOutcome = "success";
            return new ChatAskResponse(
                    userMessage.getId(),
                    assistant.getId(),
                    answer,
                    citations,
                    new ChatUsage(result.promptTokens(), result.completionTokens()),
                    latencyMs,
                    result.model()
            );
        } finally {
            ragMetrics.recordChat(false, chatOutcome, System.nanoTime() - startedAt);
        }
    }

    public void askStream(Long sessionId, Long userId, ChatAskRequest request,
                          ChatStreamSink sink, ChatStreamControl control) {
        long startedAt = System.nanoTime();
        String chatOutcome = "error";
        try {
            ChatSession session = chatSessionService.requireOwned(sessionId, userId);
            String question = normalizeQuestion(request);
            int topK = resolveTopK(request.topK());
            ChatRetrievalStrategy strategy = resolveStrategy(request);
            List<ChatTurn> history = loadHistory(sessionId);
            saveUserMessage(sessionId, userId, question);
            if (control.isCancelled()) {
                chatOutcome = "cancelled";
                return;
            }
            RetrievalOutcome evidence = retrieveEvidence(session, userId, sessionId, question, topK, strategy);
            if (!hasEvidence(evidence)) {
                streamRefusal(sessionId, userId, sink, control, startedAt);
                chatOutcome = control.isCancelled() ? "cancelled" : "refusal";
                return;
            }
            List<RetrievalHit> hits = evidence.response().hits();
            ChatCompletionRequest completionRequest = chatPromptBuilder.build(hits, history, question);
            ChatClient client = resolveClient();
            StringBuilder answerBuffer = new StringBuilder();
            ChatCompletionResult result;
            String answer;
            try {
                result = client.stream(completionRequest, control, delta -> {
                    if (control.isCancelled()) {
                        throw new ModelProviderException("模型服务调用已取消", false);
                    }
                    answerBuffer.append(delta);
                    sink.onDelta(delta);
                });
                answer = finalAnswer(answerBuffer, result);
            } catch (ModelProviderException ex) {
                if (!control.isCancelled()) {
                    ragMetrics.recordLlmFailure(chatProperties.getModel());
                }
                throw ex;
            } catch (BizException ex) {
                if (!control.isCancelled() && ex.getErrorCode() == ErrorCode.MODEL_PROVIDER_ERROR) {
                    ragMetrics.recordLlmFailure(chatProperties.getModel());
                }
                throw ex;
            }
            ragMetrics.recordLlmSuccess(result.model(), result.promptTokens(), result.completionTokens());
            if (control.isCancelled()) {
                chatOutcome = "cancelled";
                return;
            }
            List<ChatCitation> citations = CitationParser.parse(answer, hits);
            long latencyMs = elapsedMillis(startedAt);
            ChatMessage assistant = saveAssistantMessage(sessionId, userId, answer, citations,
                    result.promptTokens(), result.completionTokens(), result.model(), latencyMs);
            chatSessionMapper.touch(sessionId, TimeUtils.now());
            ChatUsage usage = new ChatUsage(result.promptTokens(), result.completionTokens());
            sink.onCitations(citations);
            sink.onDone(assistant.getId(), usage, latencyMs);
            chatOutcome = "success";
        } catch (ChatStreamSinkException ex) {
            control.cancel();
            chatOutcome = "cancelled";
            log.info("SSE 连接断开，停止对话: sessionId={}, userId={}", sessionId, userId);
        } catch (BizException ex) {
            if (control.isCancelled()) {
                chatOutcome = "cancelled";
            } else {
                log.warn("流式对话业务失败: sessionId={}, userId={}, code={}",
                        sessionId, userId, ex.getErrorCode().getCode(), ex);
                emitStreamError(sink, control, ex.getErrorCode().getCode(), ex.getMessage());
            }
        } catch (ModelProviderException ex) {
            if (control.isCancelled()) {
                chatOutcome = "cancelled";
                log.info("模型服务调用已取消: sessionId={}, userId={}", sessionId, userId);
                return;
            }
            log.warn("模型服务调用失败: sessionId={}, userId={}", sessionId, userId, ex);
            emitStreamError(sink, control, ErrorCode.MODEL_PROVIDER_ERROR.getCode(), "模型服务调用失败");
        } catch (Exception ex) {
            if (control.isCancelled()) {
                chatOutcome = "cancelled";
                return;
            }
            log.error("流式对话异常: sessionId={}, userId={}", sessionId, userId, ex);
            emitStreamError(sink, control, ErrorCode.SYSTEM_ERROR.getCode(), "系统异常，请稍后重试");
        } finally {
            ragMetrics.recordChat(true, chatOutcome, System.nanoTime() - startedAt);
        }
    }

    private void streamRefusal(Long sessionId, Long userId, ChatStreamSink sink,
                               ChatStreamControl control, long startedAt) {
        if (control.isCancelled()) {
            return;
        }
        long latencyMs = elapsedMillis(startedAt);
        String refusal = chatProperties.getRefusalText();
        ChatMessage assistant = saveAssistantMessage(sessionId, userId, refusal,
                List.of(), 0, 0, null, latencyMs);
        chatSessionMapper.touch(sessionId, TimeUtils.now());
        sink.onDelta(refusal);
        sink.onCitations(List.of());
        sink.onDone(assistant.getId(), ChatUsage.zero(), latencyMs);
    }

    private boolean hasEvidence(RetrievalOutcome outcome) {
        return outcome != null
                && outcome.grounded()
                && outcome.response() != null
                && outcome.response().hits() != null
                && !outcome.response().hits().isEmpty();
    }

    private String normalizeQuestion(ChatAskRequest request) {
        if (request == null || request.question() == null || request.question().isBlank()) {
            throw new BizException(ErrorCode.PARAM_ERROR, "问题不能为空");
        }
        String question = request.question().trim();
        if (question.length() > 2000) {
            throw new BizException(ErrorCode.PARAM_ERROR, "问题不能超过 2000 个字符");
        }
        return question;
    }

    private int resolveTopK(Integer topK) {
        int maxTopK = Math.max(1, Math.min(20, retrievalProperties.getMaxTopK()));
        int resolved = topK == null
                ? Math.min(Math.max(1, retrievalProperties.getDefaultTopK()), maxTopK)
                : topK;
        if (resolved < 1 || resolved > maxTopK) {
            throw new BizException(ErrorCode.PARAM_ERROR, "topK 必须在 1 到 " + maxTopK + " 之间");
        }
        return resolved;
    }

    /** 可选的检索策略覆盖；缺省时保持 HYBRID + 服务端 rerank 配置。 */
    private ChatRetrievalStrategy resolveStrategy(ChatAskRequest request) {
        String rawMode = request.mode();
        Boolean rerank = request.rerank();
        boolean hasMode = rawMode != null && !rawMode.isBlank();
        if (!hasMode && rerank == null) {
            return null;
        }
        RetrievalMode mode = RetrievalMode.HYBRID;
        if (hasMode) {
            switch (rawMode.trim().toUpperCase(Locale.ROOT)) {
                case "VECTOR" -> mode = RetrievalMode.VECTOR;
                case "HYBRID" -> mode = RetrievalMode.HYBRID;
                case "HYBRID_RERANK" -> {
                    mode = RetrievalMode.HYBRID;
                    if (rerank == null) {
                        rerank = true;
                    }
                }
                default -> throw new BizException(ErrorCode.PARAM_ERROR,
                        "mode 仅支持 VECTOR、HYBRID、HYBRID_RERANK");
            }
        }
        if (rerank == null) {
            rerank = false;
        }
        return new ChatRetrievalStrategy(mode, rerank);
    }

    private RetrievalOutcome retrieveEvidence(ChatSession session, Long userId, Long sessionId,
                                              String question, int topK, ChatRetrievalStrategy strategy) {
        if (strategy == null) {
            return retrievalService.retrieveForChat(session.getKbId(), userId, sessionId, question, topK);
        }
        return retrievalService.retrieveForChat(session.getKbId(), userId, sessionId, question, topK,
                strategy.mode(), strategy.rerank());
    }

    private record ChatRetrievalStrategy(RetrievalMode mode, Boolean rerank) {
    }

    private List<ChatTurn> loadHistory(Long sessionId) {
        int rounds = Math.max(0, chatProperties.getHistoryRounds());
        if (rounds == 0) {
            return List.of();
        }
        int limit = rounds * 2 + 4;
        List<ChatMessage> recent = chatMessageMapper.selectRecentSuccessful(sessionId, limit);
        if (recent == null || recent.isEmpty()) {
            return List.of();
        }
        List<ChatMessage> chronological = new ArrayList<>(recent);
        Collections.reverse(chronological);
        return chatPromptBuilder.buildHistory(chronological);
    }

    private ChatClient resolveClient() {
        String provider = chatProperties.getProvider();
        String wanted = provider == null ? "mock" : provider.trim();
        for (ChatClient client : chatClients) {
            if (client.name().equals(wanted)) {
                return client;
            }
        }
        throw new BizException(ErrorCode.MODEL_PROVIDER_ERROR, "不支持的对话 provider: " + wanted);
    }

    private String finalAnswer(StringBuilder answerBuffer, ChatCompletionResult result) {
        if (result == null) {
            throw new BizException(ErrorCode.MODEL_PROVIDER_ERROR, "模型服务未返回结果");
        }
        String answer = answerBuffer.length() > 0
                ? answerBuffer.toString()
                : (result.content() == null ? "" : result.content());
        if (answer.isBlank()) {
            throw new BizException(ErrorCode.MODEL_PROVIDER_ERROR, "模型服务未返回内容");
        }
        return answer;
    }

    private ChatMessage saveUserMessage(Long sessionId, Long userId, String question) {
        ChatMessage message = new ChatMessage();
        message.setSessionId(sessionId);
        message.setUserId(userId);
        message.setRole(ChatRole.USER.name());
        message.setContent(question);
        message.setStatus("SUCCESS");
        insertMessage(message);
        return message;
    }

    private ChatMessage saveAssistantMessage(Long sessionId, Long userId, String answer,
                                             List<ChatCitation> citations, Integer promptTokens,
                                             Integer completionTokens, String model, long latencyMs) {
        ChatMessage message = new ChatMessage();
        message.setSessionId(sessionId);
        message.setUserId(userId);
        message.setRole(ChatRole.ASSISTANT.name());
        message.setContent(answer);
        message.setCitations(citationsJson(citations));
        message.setPromptTokens(promptTokens);
        message.setCompletionTokens(completionTokens);
        message.setModel(model);
        message.setLatencyMs((int) Math.min(Integer.MAX_VALUE, Math.max(0, latencyMs)));
        message.setStatus("SUCCESS");
        insertMessage(message);
        return message;
    }

    private void insertMessage(ChatMessage message) {
        if (chatMessageMapper.insert(message) != 1) {
            throw new BizException(ErrorCode.SYSTEM_ERROR, "保存对话消息失败");
        }
    }

    private String citationsJson(List<ChatCitation> citations) {
        try {
            return objectMapper.writeValueAsString(citations == null ? List.of() : citations);
        } catch (JsonProcessingException ex) {
            throw new BizException(ErrorCode.SYSTEM_ERROR, "保存回答引用失败");
        }
    }

    private void emitStreamError(ChatStreamSink sink, ChatStreamControl control, int code, String message) {
        if (control.isCancelled()) {
            return;
        }
        try {
            sink.onError(code, message, TraceContext.currentTraceId());
        } catch (ChatStreamSinkException ex) {
            control.cancel();
            log.info("发送 SSE 错误事件时连接已断开");
        }
    }

    private long elapsedMillis(long startedAt) {
        return Math.max(0, (System.nanoTime() - startedAt) / 1_000_000L);
    }
}
