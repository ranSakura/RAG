package io.github.ransakura.rag.kb.controller;

import io.github.ransakura.rag.auth.security.AuthUser;
import io.github.ransakura.rag.common.error.BizException;
import io.github.ransakura.rag.common.error.ErrorCode;
import io.github.ransakura.rag.common.web.PageResult;
import io.github.ransakura.rag.common.web.Result;
import io.github.ransakura.rag.kb.dto.KnowledgeBaseCreateRequest;
import io.github.ransakura.rag.kb.dto.KnowledgeBaseUpdateRequest;
import io.github.ransakura.rag.kb.dto.KnowledgeBaseVO;
import io.github.ransakura.rag.kb.service.KnowledgeBaseService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/knowledge-bases")
@Validated
@RequiredArgsConstructor
public class KnowledgeBaseController {

    private final KnowledgeBaseService knowledgeBaseService;

    @PostMapping
    public Result<KnowledgeBaseVO> create(@AuthenticationPrincipal AuthUser authUser,
                                          @Valid @RequestBody KnowledgeBaseCreateRequest request) {
        return Result.success(knowledgeBaseService.create(requireUser(authUser).id(), request));
    }

    @GetMapping
    public Result<PageResult<KnowledgeBaseVO>> list(
            @AuthenticationPrincipal AuthUser authUser,
            @RequestParam(defaultValue = "1") @Min(value = 1, message = "page 必须大于等于 1") int page,
            @RequestParam(defaultValue = "20") @Min(value = 1, message = "size 必须大于等于 1")
            @Max(value = 100, message = "size 不能超过 100") int size) {
        return Result.success(knowledgeBaseService.list(requireUser(authUser).id(), page, size));
    }

    @GetMapping("/{kbId}")
    public Result<KnowledgeBaseVO> get(@AuthenticationPrincipal AuthUser authUser, @PathVariable Long kbId) {
        return Result.success(knowledgeBaseService.get(kbId, requireUser(authUser).id()));
    }

    @PatchMapping("/{kbId}")
    public Result<KnowledgeBaseVO> update(@AuthenticationPrincipal AuthUser authUser,
                                          @PathVariable Long kbId,
                                          @Valid @RequestBody KnowledgeBaseUpdateRequest request) {
        return Result.success(knowledgeBaseService.update(kbId, requireUser(authUser).id(), request));
    }

    @DeleteMapping("/{kbId}")
    public Result<Void> delete(@AuthenticationPrincipal AuthUser authUser, @PathVariable Long kbId) {
        knowledgeBaseService.delete(kbId, requireUser(authUser).id());
        return Result.success();
    }

    private AuthUser requireUser(AuthUser authUser) {
        if (authUser == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "未登录或 token 已失效");
        }
        return authUser;
    }
}
