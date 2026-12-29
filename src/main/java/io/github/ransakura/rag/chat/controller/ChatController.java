package io.github.ransakura.rag.chat.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.ransakura.rag.auth.security.AuthUser;
import io.github.ransakura.rag.chat.client.AtomicChatStreamControl;
import io.github.ransakura.rag.chat.dto.ChatAskRequest;
import io.github.ransakura.rag.chat.dto.ChatAskResponse;
import io.github.ransakura.rag.chat.dto.ChatMessageVO;
import io.github.ransakura.rag.chat.dto.ChatSessionCreateRequest;
import io.github.ransakura.rag.chat.dto.ChatSessionVO;
import io.github.ransakura.rag.chat.service.ChatService;
import io.github.ransakura.rag.chat.service.ChatSessionService;
import io.github.ransakura.rag.chat.stream.ChatStreamSinkException;
import io.github.ransakura.rag.chat.stream.SseChatStreamSink;
import io.github.ransakura.rag.common.error.BizException;
import io.github.ransakura.rag.common.error.ErrorCode;
import io.github.ransakura.rag.common.trace.TraceContext;
import io.github.ransakura.rag.common.web.PageResult;
import io.github.ransakura.rag.common.web.Result;
import io.github.ransakura.rag.config.ChatProperties;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Slf4j
@RestController
@RequestMapping("/api/v1")
@Validated
public class ChatController {

    private final ChatSessionService chatSessionService;
    private final ChatService chatService;
    private final ChatProperties chatProperties;
    private final ThreadPoolTaskExecutor chatStreamExecutor;
    private final ObjectMapper objectMapper;

    public ChatController(ChatSessionService chatSessionService,
                          ChatService chatService,
                          ChatProperties chatProperties,
                          @Qualifier("chatStreamExecutor") ThreadPoolTaskExecutor chatStreamExecutor,
                          ObjectMapper objectMapper) {
        this.chatSessionService = chatSessionService;
        this.chatService = chatService;
        this.chatProperties = chatProperties;
        this.chatStreamExecutor = chatStreamExecutor;
        this.objectMapper = objectMapper;
    }

    @PostMapping("/knowledge-bases/{kbId}/chat-sessions")
    public Result<ChatSessionVO> createSession(@AuthenticationPrincipal AuthUser authUser,
                                               @PathVariable Long kbId,
                                               @Valid @RequestBody ChatSessionCreateRequest request) {
        return Result.success(chatSessionService.create(kbId, requireUser(authUser).id(), request));
    }

    @GetMapping("/knowledge-bases/{kbId}/chat-sessions")
    public Result<PageResult<ChatSessionVO>> listSessions(
            @AuthenticationPrincipal AuthUser authUser,
            @PathVariable Long kbId,
            @RequestParam(defaultValue = "1") @Min(value = 1, message = "page 必须大于等于 1") int page,
            @RequestParam(defaultValue = "20") @Min(value = 1, message = "size 必须大于等于 1")
            @Max(value = 100, message = "size 不能超过 100") int size) {
        return Result.success(chatSessionService.list(kbId, requireUser(authUser).id(), page, size));
    }

    @GetMapping("/chat-sessions/{sessionId}/messages")
    public Result<PageResult<ChatMessageVO>> listMessages(
            @AuthenticationPrincipal AuthUser authUser,
            @PathVariable Long sessionId,
            @RequestParam(defaultValue = "1") @Min(value = 1, message = "page 必须大于等于 1") int page,
            @RequestParam(defaultValue = "20") @Min(value = 1, message = "size 必须大于等于 1")
            @Max(value = 100, message = "size 不能超过 100") int size) {
        return Result.success(chatSessionService.messages(sessionId, requireUser(authUser).id(), page, size));
    }

    @PostMapping(value = "/chat-sessions/{sessionId}/messages", params = "stream=false")
    public Result<ChatAskResponse> askNonStream(@AuthenticationPrincipal AuthUser authUser,
                                                @PathVariable Long sessionId,
                                                @Valid @RequestBody ChatAskRequest request) {
        return Result.success(chatService.ask(sessionId, requireUser(authUser).id(), request));
    }

    @PostMapping(value = "/chat-sessions/{sessionId}/messages", params = "!stream")
    public SseEmitter askStreamDefault(@AuthenticationPrincipal AuthUser authUser,
                                       @PathVariable Long sessionId,
                                       @Valid @RequestBody ChatAskRequest request,
                                       HttpServletResponse response) {
        return startStream(authUser, sessionId, request, response);
    }

    @PostMapping(value = "/chat-sessions/{sessionId}/messages", params = "stream=true")
    public SseEmitter askStream(@AuthenticationPrincipal AuthUser authUser,
                                @PathVariable Long sessionId,
                                @Valid @RequestBody ChatAskRequest request,
                                HttpServletResponse response) {
        return startStream(authUser, sessionId, request, response);
    }

    private SseEmitter startStream(AuthUser authUser, Long sessionId, ChatAskRequest request,
                                   HttpServletResponse response) {
        Long userId = requireUser(authUser).id();
        chatService.requireAskable(sessionId, userId);
        String traceId = TraceContext.currentTraceId();
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("X-Accel-Buffering", "no");

        SseEmitter emitter = new SseEmitter(chatProperties.getSseTimeoutMs());
        AtomicChatStreamControl control = new AtomicChatStreamControl();
        emitter.onCompletion(control::cancel);
        emitter.onTimeout(() -> {
            control.cancel();
            try {
                emitter.complete();
            } catch (Exception ex) {
                log.debug("SSE 超时后完成响应失败: sessionId={}", sessionId, ex);
            }
            log.info("SSE 对话超时: sessionId={}, userId={}", sessionId, userId);
        });
        emitter.onError(ex -> control.cancel());

        chatStreamExecutor.execute(() -> {
            if (traceId != null) {
                MDC.put(TraceContext.MDC_KEY, traceId);
            }
            SseChatStreamSink sink = new SseChatStreamSink(emitter, objectMapper);
            try {
                chatService.askStream(sessionId, userId, request, sink, control);
            } catch (Exception ex) {
                if (!control.isCancelled()) {
                    log.warn("SSE 对话任务异常: sessionId={}, userId={}", sessionId, userId, ex);
                    try {
                        sink.onError(ErrorCode.SYSTEM_ERROR.getCode(), "系统异常，请稍后重试", traceId);
                    } catch (ChatStreamSinkException sinkException) {
                        control.cancel();
                        log.info("发送 SSE 异常事件失败: sessionId={}", sessionId);
                    }
                }
            } finally {
                if (!control.isCancelled()) {
                    try {
                        emitter.complete();
                    } catch (Exception ex) {
                        log.debug("完成 SSE 响应失败: sessionId={}", sessionId, ex);
                    }
                }
                MDC.remove(TraceContext.MDC_KEY);
            }
        });
        return emitter;
    }

    private AuthUser requireUser(AuthUser authUser) {
        if (authUser == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "未登录或 token 已失效");
        }
        return authUser;
    }
}
