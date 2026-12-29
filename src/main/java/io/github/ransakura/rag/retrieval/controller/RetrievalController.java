package io.github.ransakura.rag.retrieval.controller;

import io.github.ransakura.rag.auth.security.AuthUser;
import io.github.ransakura.rag.common.error.BizException;
import io.github.ransakura.rag.common.error.ErrorCode;
import io.github.ransakura.rag.common.web.Result;
import io.github.ransakura.rag.retrieval.dto.RetrievalRequest;
import io.github.ransakura.rag.retrieval.dto.RetrievalResponse;
import io.github.ransakura.rag.retrieval.service.RetrievalService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
@Validated
@RequiredArgsConstructor
public class RetrievalController {

    private final RetrievalService retrievalService;

    @PostMapping("/knowledge-bases/{kbId}/retrieval")
    public Result<RetrievalResponse> retrieve(@AuthenticationPrincipal AuthUser authUser,
                                               @PathVariable Long kbId,
                                               @Valid @RequestBody RetrievalRequest request) {
        AuthUser user = requireUser(authUser);
        return Result.success(retrievalService.retrieve(kbId, user.id(), request));
    }

    private AuthUser requireUser(AuthUser authUser) {
        if (authUser == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "未登录或 token 已失效");
        }
        return authUser;
    }
}
